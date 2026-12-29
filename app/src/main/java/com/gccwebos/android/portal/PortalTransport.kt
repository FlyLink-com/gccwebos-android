package com.gccwebos.android.portal

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import java.util.concurrent.TimeUnit
import java.io.IOException

class WireResponse(val status: Int, val body: String) { override fun toString() = "WireResponse(status=$status)" }
interface PortalTransport {
    suspend fun request(path: String, body: String? = null, session: Secret? = null): WireResponse
    suspend fun commerce(path: String, body: String?, session: Secret, key: String?): WireResponse =
        if (key == null) request(path, body, session) else throw PortalFailure(PortalFailure.Reason.PROTOCOL)
    suspend fun referral(path: String, body: String?, session: Secret): WireResponse {
        require(ReferralJson.validRequest(path, body))
        return request(path, body, session)
    }
    suspend fun notifications(path: String, body: String?, session: Secret): WireResponse {
        require(com.gccwebos.android.notifications.NotificationJson.validRequest(path, body))
        return request(path, body, session)
    }
}
/**
 * Entitlements + usage in parallel for the account overview. The
 * entitlements response decides success; usage is advisory, so a
 * transport failure or non-200 there only means "pending" usage.
 */
internal suspend fun fetchOverview(
    fetchEntitlements: suspend () -> WireResponse,
    fetchUsage: suspend () -> WireResponse,
): WireResponse = coroutineScope {
    val entitlements = async { fetchEntitlements() }
    val usage = async {
        try { fetchUsage().takeIf { it.status == 200 }?.body }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
    }
    val response = entitlements.await()
    if (response.status != 200) {
        usage.cancel()
        return@coroutineScope response
    }
    WireResponse(200, FormalBackend.adaptReadBody(
        "/api/portal/resources/current/overview", response.body, usage.await()))
}

/** Audited referral requests only, translated to the formal read/write routes with a Bearer token. */
internal fun portalReferralRequest(policy: OriginPolicy, path: String, body: String?, accessToken: Secret): Request {
    require(ReferralJson.validRequest(path, body))
    require(Regex("[A-Za-z0-9][A-Za-z0-9._-]{15,4095}").matches(accessToken.value))
    val mapped = if (body == null) FormalBackend.Mapped(requireNotNull(FormalBackend.mapRead(path)), null, null)
        else requireNotNull(FormalBackend.mapWrite(path, body, null) { "referral-fixture-key" })
    val builder = Request.Builder().url(policy.apiUrl(mapped.path)).header("Accept", "application/json")
        .header("Cache-Control", "no-store").header("Authorization", "Bearer " + accessToken.value)
    mapped.idempotencyKey?.let { builder.header("Idempotency-Key", it) }
    if (mapped.body != null) builder.post(mapped.body.toRequestBody("application/json; charset=utf-8".toMediaType()))
    return builder.build()
}

/**
 * Production transport: formal backend only. Login is Cognito (see
 * CognitoAuth.kt); business calls are translated by FormalBackend to
 * portal.gccwebos.com /api/read/v1/... and /api/write/v1/... with the
 * Cognito access token as Bearer. The session reference handed to the
 * repository is the Cognito refresh token (persisted encrypted by the
 * existing session store); short-lived access tokens live only here
 * and are renewed from it. Unmapped legacy calls fail closed locally.
 */
internal class HttpsPortalTransport(
    private val policy: OriginPolicy,
    private val cognito: CognitoAuthClient = HttpsCognitoAuthClient(),
    private val now: () -> java.time.Instant = java.time.Instant::now,
) : PortalTransport {
    private val client = isolatedClient()
    private val lock = Any()
    private var accessToken: Secret? = null
    private var accessExpiresAt: java.time.Instant? = null
    private var knownRefresh: Secret? = null
    private val pendingTotp = mutableMapOf<String, Pair<Secret, String>>()

    override suspend fun referral(path: String, body: String?, session: Secret): WireResponse {
        require(ReferralJson.validRequest(path, body))
        return formal(path, body, session, null, 65536)
    }
    override suspend fun notifications(path: String, body: String?, session: Secret): WireResponse {
        require(com.gccwebos.android.notifications.NotificationJson.validRequest(path, body))
        // 10-row pages; this 64 KB bound is the transport hard limit.
        return formal(path, body, session, null, 65536)
    }
    override suspend fun commerce(path: String, body: String?, session: Secret, key: String?): WireResponse =
        formal(path, body, session, key, 262144)
    override suspend fun request(path: String, body: String?, session: Secret?): WireResponse =
        formal(path, body, session, null, 65536)

    private suspend fun formal(path: String, body: String?, session: Secret?, key: String?, limit: Int): WireResponse {
        when (path) {
            // No human-challenge question exists in the formal login;
            // legacy internal callers get a local, network-free answer.
            "/api/portal/human-challenges" -> return WireResponse(201,
                "{\"challenge\":{\"challengeRef\":\"cognito\",\"prompt\":\"\",\"expiresInSeconds\":3600}}")
            "/api/portal/password/session" -> return login(body)
            "/api/portal/password/second-factor" -> return totp(body)
        }
        if (session == null) return unavailable()
        // Formal subscription delivery: setup reads the current order
        // list (stored URL wins, so a reset link is what imports) and
        // only mints via generate when no URL exists yet. The formal
        // surface has no ack; delivery is already stored server-side.
        if (path == "/api/portal/resources/current/setup/ack") return WireResponse(204, "")
        if (path == "/api/portal/resources/current/setup") {
            val list = executeFormal("/api/read/v1/me/subscription/requests", null, session, null, limit)
            if (list.status != 200) return list
            FormalBackend.subscriptionDeliveryFromRequests(list.body)?.let {
                return WireResponse(200, it)
            }
            val generateBody = FormalBackend.subscriptionGenerateBody(list.body)
                ?: return unavailable()
            val generated = executeFormal("/api/write/v1/me/subscription/generate",
                generateBody, session, null, limit)
            if (generated.status != 200) return generated
            val delivery = FormalBackend.subscriptionDeliveryFromGenerate(generated.body)
                ?: return unavailable()
            return WireResponse(200, delivery)
        }
        if (body == null) {
            // Commerce model is config-derived, not on the formal read
            // surface; legacy is the read-only degradation (web parity).
            if (path == "/api/portal/commerce/model") return WireResponse(200, "{\"commerceModel\":\"legacy\"}")
            // Overview needs entitlements + current-cycle usage; fetch
            // both in parallel (web parity). Usage failure degrades to
            // the pending card inside fetchOverview, never the overview.
            if (path == "/api/portal/resources/current/overview") return fetchOverview(
                fetchEntitlements = { executeFormal("/api/read/v1/me/entitlements", null, session, null, limit) },
                fetchUsage = { executeFormal("/api/read/v1/me/usage", null, session, null, limit) })
            val mapped = FormalBackend.mapRead(path) ?: return unavailable()
            val response = executeFormal(mapped, null, session, null, limit)
            return if (response.status == 200) WireResponse(200, FormalBackend.adaptReadBody(path, response.body))
                else response
        }
        val mapped = FormalBackend.mapWrite(path, body, key) ?: return unavailable()
        val response = executeFormal(mapped.path, mapped.body, session, mapped.idempotencyKey, limit)
        return if (response.status == 200) WireResponse(200, FormalBackend.adaptWriteBody(path, response.body))
            else response
    }

    private fun unavailable() = WireResponse(503, "{\"error\":{\"code\":\"business_unavailable\"}}")

    private suspend fun login(body: String?): WireResponse {
        val record = try { org.json.JSONObject(body ?: "") } catch (_: Exception) {
            throw PortalFailure(PortalFailure.Reason.LOGIN_FAILED)
        }
        val account = record.optString("accountId"); val password = record.optString("password")
        if (account.isBlank() || password.isEmpty()) throw PortalFailure(PortalFailure.Reason.LOGIN_FAILED)
        return when (val outcome = cognito.login(account, password)) {
            is CognitoLoginOutcome.Authenticated -> sessionResponse(outcome.tokens)
            is CognitoLoginOutcome.TotpRequired -> {
                val reference = "totp_" + java.util.UUID.randomUUID().toString().replace("-", "")
                synchronized(lock) { pendingTotp[reference] = outcome.cognitoSession to outcome.username }
                val expires = now().plusSeconds(300)
                WireResponse(202, org.json.JSONObject().put("challenge", org.json.JSONObject()
                    .put("status", "second_factor_required")
                    .put("availableFactors", org.json.JSONArray().put("totp"))
                    .put("challengeRef", reference)
                    .put("expiresAt", expires.toString())).toString())
            }
        }
    }

    private suspend fun totp(body: String?): WireResponse {
        val record = try { org.json.JSONObject(body ?: "") } catch (_: Exception) {
            throw PortalFailure(PortalFailure.Reason.LOGIN_FAILED)
        }
        val pending = synchronized(lock) { pendingTotp.remove(record.optString("challengeRef")) }
            ?: throw PortalFailure(PortalFailure.Reason.LOGIN_FAILED)
        return sessionResponse(cognito.totp(pending.first, pending.second, record.optString("code")))
    }

    /** Confirm the bound account on the formal read surface, then hand
     *  the repository a session whose reference is the refresh token. */
    private suspend fun sessionResponse(tokens: CognitoTokens): WireResponse {
        val refresh = tokens.refreshToken ?: throw PortalFailure(PortalFailure.Reason.PROTOCOL)
        synchronized(lock) {
            accessToken = tokens.accessToken
            accessExpiresAt = now().plusSeconds(tokens.expiresInSeconds)
            knownRefresh = refresh
        }
        val me = withContext(Dispatchers.IO) {
            executeBounded(client, formalRequest("/api/read/v1/me", null, tokens.accessToken, null), 65536)
        }
        if (me.status != 200) return WireResponse(401, "{\"error\":{\"code\":\"unauthorized\"}}")
        val account = try { org.json.JSONObject(me.body).getJSONObject("account") } catch (_: Exception) {
            throw PortalFailure(PortalFailure.Reason.PROTOCOL)
        }
        val accountId = account.optString("id")
        if (accountId.isBlank() || account.optString("status") != "active")
            return WireResponse(401, "{\"error\":{\"code\":\"unauthorized\"}}")
        val issued = now()
        // Refresh-token validity on the production client is 30 days;
        // share the persisted-session cap so login survives process death.
        val expires = issued.plusSeconds(SavedSession.REFRESH_TOKEN_VALIDITY_SECONDS)
        return WireResponse(200, org.json.JSONObject().put("session", org.json.JSONObject()
            .put("sessionRef", refresh.value).put("accountId", accountId)
            .put("issuedAt", issued.toString()).put("expiresAt", expires.toString())).toString())
    }

    private fun formalRequest(path: String, body: String?, access: Secret, key: String?): Request {
        val builder = Request.Builder().url(policy.apiUrl(path)).header("Accept", "application/json")
            .header("Cache-Control", "no-store").header("Authorization", "Bearer " + access.value)
        if (key != null) { require(Regex("[A-Za-z0-9._:-]{1,128}").matches(key)); builder.header("Idempotency-Key", key) }
        if (body != null) builder.post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
        return builder.build()
    }

    private suspend fun executeFormal(path: String, body: String?, session: Secret, key: String?, limit: Int): WireResponse {
        val access = ensureAccess(session, force = false)
            ?: return WireResponse(401, "{\"error\":{\"code\":\"unauthorized\"}}")
        val first = withContext(Dispatchers.IO) { executeBounded(client, formalRequest(path, body, access, key), limit) }
        if (first.status != 401) return first
        val renewed = ensureAccess(session, force = true)
            ?: return first
        if (renewed.value == access.value) return first
        return withContext(Dispatchers.IO) { executeBounded(client, formalRequest(path, body, renewed, key), limit) }
    }

    private suspend fun ensureAccess(session: Secret, force: Boolean): Secret? {
        synchronized(lock) {
            val current = accessToken; val expiry = accessExpiresAt
            if (!force && current != null && expiry != null && expiry.isAfter(now().plusSeconds(30))) return current
        }
        val refresh = synchronized(lock) { knownRefresh } ?: session
        val tokens = try { cognito.refresh(refresh) } catch (_: PortalFailure) { return null }
        synchronized(lock) {
            accessToken = tokens.accessToken
            accessExpiresAt = now().plusSeconds(tokens.expiresInSeconds)
            tokens.refreshToken?.let { knownRefresh = it }
        }
        return tokens.accessToken
    }
}
/** Separate client never accepts Portal session headers or a shared CookieJar. */
class SubscriptionTransport(private val policy: OriginPolicy) : SubscriptionSource {
    private val client = isolatedClient()
    override suspend fun download(url: Secret): ByteArray = read(url).bytes
    override suspend fun read(url: Secret): SubscriptionRead = receiveSubscriptionRead {
        val response = executeBytes(client, Request.Builder().url(policy.subscription(url.value))
            .header("Accept", "application/x-yaml").header("Cache-Control", "no-store").build(), 2 * 1024 * 1024)
        decodeSubscriptionResponse(response.status, response.bytes, response.validUntil, response.userinfo)
    }
}
/** Takes ownership of bytes on failure; successful caller owns the returned buffer. */
internal fun decodeSubscriptionResponse(status: Int, bytes: ByteArray, validUntil: String?,
    userinfo: List<String> = emptyList()): SubscriptionRead {
    var transferred = false
    try {
        if (status != 200) {
            val error = bytes.toString(Charsets.UTF_8).trim()
            val reason = when {
                status == 403 && Regex("\\{\\s*\"error\"\\s*:\\s*\"Subscription expired\"\\s*}").matches(error) -> PortalFailure.Reason.SUBSCRIPTION_EXPIRED
                status in setOf(401, 404, 410) || (status == 403 && Regex("\\{\\s*\"error\"\\s*:\\s*\"Subscription link expired\"\\s*}").matches(error)) -> PortalFailure.Reason.SUBSCRIPTION_REVOKED
                status == 403 -> PortalFailure.Reason.SUBSCRIPTION_UNAVAILABLE
                else -> PortalFailure.Reason.UNAVAILABLE
            }
            throw PortalFailure(reason)
        }
        val until = validUntil?.let {
            require(it.length <= 64)
            java.time.Instant.parse(it)
        }
        // Expiry keeps its existing contract; malformed or zero usage metadata is only "unknown".
        val usage = SubscriptionUserinfoParser.lenientUsage(userinfo)
        transferred = true
        return SubscriptionRead(bytes, until, usage)
    } catch (failure: PortalFailure) { throw failure }
    catch (_: Exception) { throw PortalFailure(PortalFailure.Reason.PROTOCOL) }
    finally { if (!transferred) bytes.fill(0) }
}

private suspend fun receiveSubscriptionRead(read: () -> SubscriptionRead): SubscriptionRead {
    var owned: SubscriptionRead? = null
    try {
        val result = withContext(Dispatchers.IO) { read().also { owned = it } }
        owned = null
        return result
    } finally { owned?.bytes?.fill(0) }
}
/** Owns IO results even when withContext discards them after caller cancellation. */
internal suspend fun receiveSubscriptionBytes(read: () -> ByteArray): ByteArray {
    var owned: ByteArray? = null
    try {
        val result = withContext(Dispatchers.IO) { read().also { owned = it } }
        owned = null // No suspension between transfer and return.
        return result
    } finally { owned?.fill(0) }
}
private class SecretBuffer : java.io.ByteArrayOutputStream() {
    fun wipe() { buf.fill(0); reset() }
}
private fun isolatedClient() = OkHttpClient.Builder().cookieJar(CookieJar.NO_COOKIES)
    .followRedirects(false).followSslRedirects(false).cache(null)
    .connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
    .callTimeout(30, TimeUnit.SECONDS).retryOnConnectionFailure(false)
    // Official portal / subscription only: their HTTPS Date anchors subscription-expiry time.
    .addNetworkInterceptor(com.gccwebos.android.time.TrustedClock.dateInterceptor).build()
private class BinaryResponse(val status: Int, val bytes: ByteArray, val validUntil: String? = null,
    val userinfo: List<String> = emptyList()) {
    override fun toString() = "BinaryResponse(status=$status)"
}
private fun executeBounded(client: OkHttpClient, request: Request, limit: Int): WireResponse {
    val response = executeBytes(client, request, limit)
    try { return WireResponse(response.status, response.bytes.toString(Charsets.UTF_8)) }
    finally { response.bytes.fill(0) }
}
private fun executeBytes(client: OkHttpClient, request: Request, limit: Int): BinaryResponse {
    try {
        client.newCall(request).execute().use { response ->
            if (response.code in 300..399) throw PortalFailure(PortalFailure.Reason.PROTOCOL)
            val body = response.body ?: return BinaryResponse(response.code, ByteArray(0))
            if (body.contentLength() > limit) throw PortalFailure(PortalFailure.Reason.PROTOCOL)
            val bytes = body.byteStream().use { input ->
                val output = SecretBuffer()
                val buffer = ByteArray(8192)
                try {
                    while (output.size() <= limit) {
                        val count = input.read(buffer, 0, minOf(buffer.size, limit + 1 - output.size()))
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                } finally { buffer.fill(0); output.wipe() }
            }
            if (bytes.size > limit) { bytes.fill(0); throw PortalFailure(PortalFailure.Reason.PROTOCOL) }
            return BinaryResponse(response.code, bytes, response.header("X-Subscription-Valid-Until"),
                response.headers("Subscription-Userinfo"))
        }
    } catch (_: IOException) { throw PortalFailure(PortalFailure.Reason.NETWORK) }
}
