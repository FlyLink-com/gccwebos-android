package com.gccwebos.android.portal

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Formal identity wiring (2026-12-09): login authority is the production
 * Cognito pool `flylink-cognito-portal-prod` in Tokyo (ap-northeast-1).
 * Hash-imported users first complete a bootstrap-client
 * USER_PASSWORD_AUTH login whose tokens are discarded (the bootstrap
 * client is not accepted by the backend), then SRP on the main client
 * `flylink-portal-prod-web` in the same interaction. This mirrors the
 * production web portal client exactly; no BWH password session is
 * created and no dual recognition exists.
 */
internal object PortalCognitoConfig {
    const val REGION = "ap-northeast-1"
    const val USER_POOL_ID = "ap-northeast-1_k52Oj4Qhc"
    const val MAIN_CLIENT_ID = "bdajqt4ifjkb5cfmlsn9emtv4"
    const val BOOTSTRAP_CLIENT_ID = "2tpmd7u9phuh5bgddibtumeaps"
    const val ENDPOINT = "https://cognito-idp.ap-northeast-1.amazonaws.com/"
    val poolName: String get() = USER_POOL_ID.substringAfter('_')
}

internal class CognitoTokens(val accessToken: Secret, val refreshToken: Secret?, val expiresInSeconds: Long) {
    override fun toString() = "CognitoTokens([REDACTED])"
}

internal sealed interface CognitoLoginOutcome {
    class Authenticated(val tokens: CognitoTokens) : CognitoLoginOutcome
    class TotpRequired(val cognitoSession: Secret, val username: String) : CognitoLoginOutcome
}

internal interface CognitoAuthClient {
    suspend fun login(email: String, password: String): CognitoLoginOutcome
    suspend fun totp(cognitoSession: Secret, username: String, code: String): CognitoTokens
    suspend fun refresh(refreshToken: Secret): CognitoTokens
}

/** Cognito SRP-6a client maths (3072-bit group, same as amazon-cognito-identity-js). */
internal object CognitoSrp {
    private val nHex = listOf(
        "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD1",
        "29024E088A67CC74020BBEA63B139B22514A08798E3404DD",
        "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245",
        "E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED",
        "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3D",
        "C2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F",
        "83655D23DCA3AD961C62F356208552BB9ED529077096966D",
        "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B",
        "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9",
        "DE2BCBF6955817183995497CEA956AE515D2261898FA0510",
        "15728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64",
        "ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7",
        "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6B",
        "F12FFA06D98A0864D87602733EC86A64521F2B18177B200C",
        "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB31",
        "43DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF",
    ).joinToString("")
    val bigN: BigInteger = BigInteger(nHex, 16)
    private val g: BigInteger = BigInteger.valueOf(2)
    private val k: BigInteger = BigInteger(hexHash("00" + nHex + "02"), 16)

    fun padHex(value: BigInteger): String = padHex(value.toString(16))
    fun padHex(hex: String): String {
        var result = hex.lowercase()
        if (result.length % 2 == 1) result = "0$result"
        else if (result.isNotEmpty() && result[0] in "89abcdef") result = "00$result"
        return result
    }
    fun hexToBytes(hex: String): ByteArray {
        val clean = if (hex.length % 2 == 1) "0$hex" else hex
        return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    fun hexHash(hex: String): String = sha256Hex(hexToBytes(hex))

    private fun hmac(key: ByteArray, message: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(message)

    /** HKDF-SHA256, 16-byte output, info "Caldera Derived Key". */
    fun hkdf(ikm: ByteArray, salt: ByteArray): ByteArray {
        val prk = hmac(salt, ikm)
        return hmac(prk, "Caldera Derived Key".toByteArray(Charsets.UTF_8) + byteArrayOf(1)).copyOf(16)
    }

    class ClientKey(val smallA: BigInteger, val largeA: BigInteger)

    fun clientKey(random: SecureRandom = SecureRandom()): ClientKey {
        val bytes = ByteArray(128).also(random::nextBytes)
        val smallA = BigInteger(1, bytes).mod(bigN)
        bytes.fill(0)
        require(smallA.signum() > 0)
        val largeA = g.modPow(smallA, bigN)
        require(largeA.mod(bigN).signum() != 0)
        return ClientKey(smallA, largeA)
    }

    /** Password claim signature for the PASSWORD_VERIFIER challenge. */
    fun signature(poolName: String, userIdForSrp: String, password: String, key: ClientKey,
                  serverBHex: String, saltHex: String, secretBlockBase64: String, timestamp: String): String {
        val serverB = BigInteger(serverBHex, 16)
        val u = BigInteger(hexHash(padHex(key.largeA) + padHex(serverB)), 16)
        require(u.signum() != 0)
        val usernamePasswordHash = sha256Hex("$poolName$userIdForSrp:$password".toByteArray(Charsets.UTF_8))
        val x = BigInteger(hexHash(padHex(saltHex) + usernamePasswordHash), 16)
        val s = serverB.subtract(k.multiply(g.modPow(x, bigN)))
            .modPow(key.smallA.add(u.multiply(x)), bigN)
        val derived = hkdf(hexToBytes(padHex(s)), hexToBytes(padHex(u)))
        val secretBlock = Base64.getDecoder().decode(secretBlockBase64)
        val message = poolName.toByteArray(Charsets.UTF_8) + userIdForSrp.toByteArray(Charsets.UTF_8) +
            secretBlock + timestamp.toByteArray(Charsets.UTF_8)
        return Base64.getEncoder().encodeToString(hmac(derived, message))
    }

    private val timestampFormat = DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss 'UTC' yyyy", Locale.US)
        .withZone(ZoneOffset.UTC)
    fun timestamp(now: Instant): String = timestampFormat.format(now)
}

internal class HttpsCognitoAuthClient(
    private val now: () -> Instant = Instant::now,
) : CognitoAuthClient {
    private val client = OkHttpClient.Builder().cookieJar(CookieJar.NO_COOKIES).cache(null)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS).build()

    override suspend fun login(email: String, password: String): CognitoLoginOutcome {
        bootstrapFirstLogin(email, password)
        val key = CognitoSrp.clientKey()
        val initiate = call("InitiateAuth", JSONObject()
            .put("AuthFlow", "USER_SRP_AUTH")
            .put("ClientId", PortalCognitoConfig.MAIN_CLIENT_ID)
            .put("AuthParameters", JSONObject().put("USERNAME", email).put("SRP_A", key.largeA.toString(16))))
        if (initiate.optString("ChallengeName") != "PASSWORD_VERIFIER") throw loginFailure(initiate)
        val params = initiate.getJSONObject("ChallengeParameters")
        val userId = params.getString("USER_ID_FOR_SRP")
        val timestamp = CognitoSrp.timestamp(now())
        val signature = CognitoSrp.signature(PortalCognitoConfig.poolName, userId, password, key,
            params.getString("SRP_B"), params.getString("SALT"), params.getString("SECRET_BLOCK"), timestamp)
        val response = call("RespondToAuthChallenge", JSONObject()
            .put("ChallengeName", "PASSWORD_VERIFIER")
            .put("ClientId", PortalCognitoConfig.MAIN_CLIENT_ID)
            .put("ChallengeResponses", JSONObject()
                .put("USERNAME", userId)
                .put("PASSWORD_CLAIM_SECRET_BLOCK", params.getString("SECRET_BLOCK"))
                .put("PASSWORD_CLAIM_SIGNATURE", signature)
                .put("TIMESTAMP", timestamp)))
        return outcome(response, email)
    }

    override suspend fun totp(cognitoSession: Secret, username: String, code: String): CognitoTokens {
        val response = call("RespondToAuthChallenge", JSONObject()
            .put("ChallengeName", "SOFTWARE_TOKEN_MFA")
            .put("ClientId", PortalCognitoConfig.MAIN_CLIENT_ID)
            .put("Session", cognitoSession.value)
            .put("ChallengeResponses", JSONObject()
                .put("USERNAME", username)
                .put("SOFTWARE_TOKEN_MFA_CODE", code)))
        return when (val result = outcome(response, username)) {
            is CognitoLoginOutcome.Authenticated -> result.tokens
            is CognitoLoginOutcome.TotpRequired -> throw PortalFailure(PortalFailure.Reason.LOGIN_FAILED)
        }
    }

    override suspend fun refresh(refreshToken: Secret): CognitoTokens {
        val response = call("InitiateAuth", JSONObject()
            .put("AuthFlow", "REFRESH_TOKEN_AUTH")
            .put("ClientId", PortalCognitoConfig.MAIN_CLIENT_ID)
            .put("AuthParameters", JSONObject().put("REFRESH_TOKEN", refreshToken.value)))
        val tokens = tokens(response)
        return CognitoTokens(tokens.accessToken, tokens.refreshToken ?: refreshToken, tokens.expiresInSeconds)
    }

    /** First login for hash-imported users; tokens discarded by design. */
    private suspend fun bootstrapFirstLogin(email: String, password: String) {
        val response = try {
            call("InitiateAuth", JSONObject()
                .put("AuthFlow", "USER_PASSWORD_AUTH")
                .put("ClientId", PortalCognitoConfig.BOOTSTRAP_CLIENT_ID)
                .put("AuthParameters", JSONObject().put("USERNAME", email).put("PASSWORD", password)),
                tolerateFailure = true)
        } catch (_: PortalFailure) {
            return // SRP below is authoritative, exactly as the web client.
        }
        when (bootstrapChallengeAction(response.optString("ChallengeName"))) {
            BootstrapChallengeAction.PROCEED -> return
            BootstrapChallengeAction.PASSWORD_CHANGE_REQUIRED ->
                throw PortalFailure(PortalFailure.Reason.PASSWORD_CHANGE_REQUIRED)
            BootstrapChallengeAction.SURFACE_FAILURE -> throw PortalFailure(PortalFailure.Reason.LOGIN_FAILED)
        }
    }

    internal fun outcome(response: JSONObject, username: String): CognitoLoginOutcome {
        if (response.has("AuthenticationResult")) return CognitoLoginOutcome.Authenticated(tokens(response))
        if (response.optString("ChallengeName") == "SOFTWARE_TOKEN_MFA") {
            val session = response.optString("Session")
            if (session.isNotBlank()) return CognitoLoginOutcome.TotpRequired(Secret(session), username)
        }
        if (response.optString("ChallengeName") == "NEW_PASSWORD_REQUIRED")
            throw PortalFailure(PortalFailure.Reason.PASSWORD_CHANGE_REQUIRED)
        throw loginFailure(response)
    }

    private fun tokens(response: JSONObject): CognitoTokens {
        val result = response.optJSONObject("AuthenticationResult") ?: throw loginFailure(response)
        val access = result.optString("AccessToken")
        val expires = result.optLong("ExpiresIn", 0)
        if (access.isBlank() || expires <= 0) throw PortalFailure(PortalFailure.Reason.PROTOCOL)
        val refresh = result.optString("RefreshToken").takeIf { it.isNotBlank() }
        return CognitoTokens(Secret(access), refresh?.let(::Secret), expires)
    }

    private fun loginFailure(response: JSONObject): PortalFailure =
        PortalFailure(cognitoErrorReason(response.optString("__type")))

    private suspend fun call(action: String, body: JSONObject, tolerateFailure: Boolean = false): JSONObject =
        withContext(Dispatchers.IO) {
            val request = Request.Builder().url(PortalCognitoConfig.ENDPOINT)
                .header("Content-Type", "application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWSCognitoIdentityProviderService.$action")
                .header("Cache-Control", "no-store")
                .post(body.toString().toRequestBody("application/x-amz-json-1.1".toMediaType()))
                .build()
            try {
                client.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (text.length > 65536) throw PortalFailure(PortalFailure.Reason.PROTOCOL)
                    val parsed = try { JSONObject(text) } catch (_: Exception) { JSONObject() }
                    if (!response.isSuccessful && !tolerateFailure) throw loginFailure(parsed)
                    parsed
                }
            } catch (_: IOException) {
                throw PortalFailure(PortalFailure.Reason.NETWORK)
            }
        }
}

/** What the bootstrap login should do with the challenge Cognito returned, if any. */
internal enum class BootstrapChallengeAction { PROCEED, PASSWORD_CHANGE_REQUIRED, SURFACE_FAILURE }

/**
 * Cognito issues an MFA challenge only after the password has been
 * verified, so an MFA challenge means the bootstrap's purpose is served:
 * proceed to SRP, where the main client's outcome returns TotpRequired
 * with a main-client session and the existing second-factor flow takes
 * over. Dying on the bootstrap challenge would lock every MFA account
 * out of the app even though its password is correct. A forced password
 * change cannot be bypassed via SRP either, so it surfaces as its own
 * outcome; any other challenge keeps the old rule — it must surface,
 * not be bypassed via SRP.
 */
internal fun bootstrapChallengeAction(challengeName: String): BootstrapChallengeAction = when (challengeName) {
    "", "SOFTWARE_TOKEN_MFA" -> BootstrapChallengeAction.PROCEED
    "NEW_PASSWORD_REQUIRED" -> BootstrapChallengeAction.PASSWORD_CHANGE_REQUIRED
    else -> BootstrapChallengeAction.SURFACE_FAILURE
}

/** Maps a Cognito error `__type` to the portal failure reason the UI renders. */
internal fun cognitoErrorReason(type: String): PortalFailure.Reason = when {
    "TooManyRequests" in type || "LimitExceeded" in type -> PortalFailure.Reason.RATE_LIMITED
    // A rejected password claim and an unknown account share one reason:
    // the UI copy ("邮箱或密码不正确") is truthful for both and does not
    // reveal which accounts exist.
    "NotAuthorizedException" in type || "UserNotFoundException" in type -> PortalFailure.Reason.INVALID_CREDENTIALS
    "PasswordResetRequiredException" in type -> PortalFailure.Reason.PASSWORD_CHANGE_REQUIRED
    else -> PortalFailure.Reason.LOGIN_FAILED
}
