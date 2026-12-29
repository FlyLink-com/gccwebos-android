package com.gccwebos.android.portal

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Formal backend routing (2026-12-09). The app's internal repository
 * contracts still name the legacy `/api/portal/...` shapes; this layer is
 * the only place that knows the wire, and it translates every call to
 * the production routes on portal.gccwebos.com:
 * reads `/api/read/v1/...`, money writes `/api/write/v1/...`, Bearer
 * Cognito access token. Anything without a formal equivalent fails
 * closed locally (503, no network) instead of falling back to the old
 * BWH session routes -- no dual recognition, no dual write. The mapping
 * and body adaptations mirror the production web portal client.
 */
internal object FormalBackend {
    class Mapped(val path: String, val body: String?, val idempotencyKey: String?)

    private val refPattern = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
    private val keyPattern = Regex("[A-Za-z0-9._:-]{16,128}")

    /** GET translation; null = no formal equivalent (fail closed). */
    fun mapRead(path: String): String? {
        val base = path.substringBefore('?')
        val query = if ('?' in path) path.substringAfter('?') else null
        // Notifications carry their own client query (platform/appVersion/
        // versionCode) plus an opaque pagination cursor; whitelist exactly
        // those keys before the generic limit/cursor translation below.
        if (base == "/api/portal/notifications" || base == "/api/portal/notifications/unread-count") {
            val suffix = notificationQuerySuffix(base, query) ?: return null
            return if (base.endsWith("unread-count")) "/api/read/v1/me/notifications/unread-count$suffix"
                else "/api/read/v1/me/notifications$suffix"
        }
        fun suffix(): String? {
            if (query == null) return ""
            val parts = query.split('&').map { it.split('=', limit = 2) }
            if (parts.any { it.size != 2 }) return null
            val values = parts.associate { it[0] to java.net.URLDecoder.decode(it[1], "UTF-8") }
            val limit = values["limit"]?.toIntOrNull() ?: return null
            if (limit !in 1..100) return null
            val cursorKeys = when (base) {
                "/api/portal/coins/wallet/ledger" -> listOf("afterOccurredAt", "afterEntryRef")
                "/api/portal/commerce/orders" -> listOf("afterCreatedAt", "afterOrderRef")
                else -> emptyList()
            }
            return when {
                values.keys == setOf("limit") -> "?limit=$limit"
                cursorKeys.isNotEmpty() && values.keys == setOf("limit") + cursorKeys -> {
                    val stamp = values.getValue(cursorKeys[0]); val ref = values.getValue(cursorKeys[1])
                    if (!Regex("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z").matches(stamp) ||
                        !refPattern.matches(ref)) null
                    else "?limit=$limit&${cursorKeys[0]}=${java.net.URLEncoder.encode(stamp, "UTF-8")}" +
                        "&${cursorKeys[1]}=${java.net.URLEncoder.encode(ref, "UTF-8")}"
                }
                else -> null
            }
        }
        val suffix = suffix() ?: return null
        when (base) {
            "/api/portal/coins/wallet" -> return "/api/read/v1/me/wallet"
            "/api/portal/coins/recharge/offers" -> return "/api/read/v1/recharge/offers"
            "/api/portal/catalog/offers", "/api/portal/commerce/deferred/offers" ->
                return "/api/read/v1/catalog/offers"
            "/api/portal/coins/wallet/ledger" -> return "/api/read/v1/me/wallet/ledger$suffix"
            "/api/portal/commerce/orders" -> return "/api/read/v1/me/commerce/orders$suffix"
            "/api/portal/commerce/deferred/transitions" -> return "/api/read/v1/me/deferred/transitions$suffix"
            "/api/portal/coins/recharge/orders" -> return "/api/read/v1/me/recharge/orders$suffix"
            "/api/portal/referral/profile" -> return "/api/read/v1/me/referral/profile"
            "/api/portal/referral/performance" -> return "/api/read/v1/me/referral/performance"
            // Resource overview has no delivery-shaped formal equivalent;
            // entitlements are the formal read (adapted below).
            "/api/portal/resources/current/overview" -> return "/api/read/v1/me/entitlements"
        }
        Regex("^/api/portal/(?:catalog|commerce/deferred)/offers/([^/]+)$").matchEntire(base)?.let {
            if (refPattern.matches(it.groupValues[1])) return "/api/read/v1/catalog/offers/${it.groupValues[1]}"
        }
        Regex("^/api/portal/commerce/orders/([^/]+)$").matchEntire(base)?.let {
            if (refPattern.matches(it.groupValues[1])) return "/api/read/v1/me/commerce/orders/${it.groupValues[1]}"
        }
        Regex("^/api/portal/commerce/deferred/transitions/([^/]+)$").matchEntire(base)?.let {
            if (refPattern.matches(it.groupValues[1])) return "/api/read/v1/me/deferred/transitions/${it.groupValues[1]}"
        }
        Regex("^/api/portal/coins/recharge/orders/([^/]+)$").matchEntire(base)?.let {
            if (refPattern.matches(it.groupValues[1])) return "/api/read/v1/me/recharge/orders/${it.groupValues[1]}"
        }
        return null
    }

    /**
     * Notification query whitelist: `limit` (list only, capped at one
     * 10-row page; the transport hard-bounds responses at 64 KB),
     * the exact client triple, and an opaque cursor. Anything else is null.
     */
    private fun notificationQuerySuffix(base: String, query: String?): String? {
        if (query == null) return null
        val parts = query.split('&').map { it.split('=', limit = 2) }
        if (parts.any { it.size != 2 }) return null
        val values = parts.associate { it[0] to java.net.URLDecoder.decode(it[1], "UTF-8") }
        if (values.size != parts.size) return null
        if (values["platform"] != "android") return null
        val appVersion = values["appVersion"] ?: return null
        if (!Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,31}").matches(appVersion)) return null
        val versionCode = values["versionCode"]?.toLongOrNull() ?: return null
        if (versionCode !in 1..2_100_000_000L) return null
        val client = "platform=android&appVersion=${java.net.URLEncoder.encode(appVersion, "UTF-8")}" +
            "&versionCode=$versionCode"
        if (base.endsWith("unread-count")) {
            return if (values.keys == setOf("platform", "appVersion", "versionCode")) "?$client" else null
        }
        val limit = values["limit"]?.toIntOrNull() ?: return null
        if (limit !in 1..10) return null
        val cursor = values["cursor"]
        if (cursor != null && !Regex("[A-Za-z0-9._~+/=-]{1,512}").matches(cursor)) return null
        val keys = setOf("limit", "platform", "appVersion", "versionCode") +
            if (cursor == null) emptySet() else setOf("cursor")
        if (values.keys != keys) return null
        return "?limit=$limit&$client" +
            if (cursor == null) "" else "&cursor=${java.net.URLEncoder.encode(cursor, "UTF-8")}"
    }

    /** Exact client triple for the notification read writes; anything else is null. */
    private fun notificationClientSuffix(query: String?): String? {
        if (query == null) return null
        val parts = query.split('&').map { it.split('=', limit = 2) }
        if (parts.any { it.size != 2 }) return null
        val values = parts.associate { it[0] to java.net.URLDecoder.decode(it[1], "UTF-8") }
        if (values.size != parts.size || values.keys != setOf("platform", "appVersion", "versionCode"))
            return null
        if (values["platform"] != "android") return null
        val appVersion = values["appVersion"] ?: return null
        if (!Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,31}").matches(appVersion)) return null
        val versionCode = values["versionCode"]?.toLongOrNull() ?: return null
        if (versionCode !in 1..2_100_000_000L) return null
        return "?platform=android&appVersion=${java.net.URLEncoder.encode(appVersion, "UTF-8")}" +
            "&versionCode=$versionCode"
    }

    /** The five user money writes plus the two notification read writes; anything else fails closed. */
    fun mapWrite(path: String, body: String?, key: String?, newKey: () -> String = { UUID.randomUUID().toString() }): Mapped? {
        val record = try { JSONObject(body ?: "") } catch (_: Exception) { return null }
        val keys = record.keys().asSequence().toSet()
        fun ref(name: String): String? = (record.opt(name) as? String)?.takeIf { it.length in 1..128 }
        fun keyOk(value: String?) = value != null && keyPattern.matches(value)
        if (path == "/api/portal/commerce/checkout-preview" && keys == setOf("offerRef")) {
            val offerRef = ref("offerRef") ?: return null
            return Mapped("/api/write/v1/me/checkout/quote",
                JSONObject().put("offerRef", offerRef).toString(), "quote-${newKey()}")
        }
        if (path == "/api/portal/commerce/orders" && keys == setOf("quoteRef") && keyOk(key)) {
            val quoteRef = ref("quoteRef") ?: return null
            return Mapped("/api/write/v1/me/checkout/confirm",
                JSONObject().put("quoteRef", quoteRef).toString(), key)
        }
        Regex("^/api/portal/commerce/orders/([^/]+)/cancel$").matchEntire(path)?.let {
            if (keys.isEmpty() && refPattern.matches(it.groupValues[1]) && keyOk(key)) {
                return Mapped("/api/write/v1/me/checkout/cancel",
                    JSONObject().put("orderRef", it.groupValues[1]).toString(), key)
            }
            return null
        }
        if (path == "/api/portal/referral/link" && keys.isEmpty()) {
            return Mapped("/api/write/v1/me/referral/link", "{}", "referral-${newKey()}")
        }
        // Notification read writes carry the client view parameters in the
        // query; strip, whitelist-validate and forward exactly those three.
        val writeBase = path.substringBefore('?')
        val writeQuery = if ('?' in path) path.substringAfter('?') else null
        if (writeBase == "/api/portal/notifications/read-all" && keys.isEmpty()) {
            val suffix = notificationClientSuffix(writeQuery) ?: return null
            return Mapped("/api/write/v1/me/notifications/read-all$suffix", "{}", "notification-${newKey()}")
        }
        Regex("^/api/portal/notifications/([^/]+)/read$").matchEntire(writeBase)?.let {
            val id = it.groupValues[1]
            if (keys.isEmpty() && refPattern.matches(id) && id != "read-all" && id != "unread-count") {
                val suffix = notificationClientSuffix(writeQuery) ?: return null
                return Mapped("/api/write/v1/me/notifications/$id/read$suffix", "{}", "notification-${newKey()}")
            }
            return null
        }
        if (path == "/api/portal/coins/recharge/orders" &&
            (keys == setOf("offerRef", "idempotencyKey") || keys == setOf("offerRef", "idempotencyKey", "paymentMethod"))) {
            val offerRef = ref("offerRef") ?: return null
            val idempotencyKey = ref("idempotencyKey")?.takeIf { keyPattern.matches(it) } ?: return null
            // Only the two methods the backend accepts; anything else fails closed locally.
            val paymentMethod = if ("paymentMethod" in keys)
                (record.opt("paymentMethod") as? String)?.takeIf { it in setOf("alipay", "wechat_pay") } ?: return null
            else null
            val mapped = JSONObject().put("offerRef", offerRef)
            paymentMethod?.let { mapped.put("paymentMethod", it) }
            return Mapped("/api/write/v1/me/recharge/orders", mapped.toString(), idempotencyKey)
        }
        return null
    }

    /** Adapt only where the formal projection is lossless for the app contract. */
    fun adaptReadBody(legacyPath: String, body: String, usageBody: String? = null): String {
        val base = legacyPath.substringBefore('?')
        val record = try { JSONObject(body) } catch (_: Exception) { return body }
        return when (base) {
            "/api/portal/coins/wallet" -> adaptWallet(record)
            "/api/portal/coins/recharge/offers" -> adaptRechargeOffers(record)
            "/api/portal/coins/wallet/ledger" -> adaptLedger(record)
            "/api/portal/referral/profile" -> adaptReferralProfile(record)
            "/api/portal/resources/current/overview" -> adaptOverview(record, usageBody)
            else -> body
        }
    }

    fun adaptWriteBody(legacyPath: String, body: String): String =
        if (legacyPath == "/api/portal/referral/link") adaptReadBody("/api/portal/referral/profile", body) else body

    private fun adaptWallet(record: JSONObject): String {
        val balances = JSONObject().put("paidCoins", 0L).put("bonusCoins", 0L).put("rewardCoins", 0L)
        var spendable = 0L; var held = 0L
        val rows = record.optJSONArray("balances") ?: JSONArray()
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val available = row.optLong("availableUnits", 0); val heldUnits = row.optLong("heldUnits", 0)
            when (row.optString("coinType")) {
                "paid_coins" -> balances.put("paidCoins", available)
                "bonus_coins" -> balances.put("bonusCoins", available)
                "reward_coins" -> balances.put("rewardCoins", available)
                else -> continue
            }
            spendable += available; held += heldUnits
        }
        val wallet = record.optJSONObject("wallet")
        val adapted = if (wallet != null) JSONObject()
            .put("status", wallet.opt("status")).put("version", wallet.optLong("version", 0))
            .put("balances", balances).put("spendableUnits", spendable).put("heldUnits", held)
            // The formal wallet projection does not expose pending units.
            .put("pendingUnits", 0L)
        else JSONObject().put("status", "not_created").put("version", 0L).put("balances", balances)
            .put("spendableUnits", 0L).put("heldUnits", 0L).put("pendingUnits", 0L)
        return JSONObject().put("wallet", adapted).toString()
    }

    private fun adaptRechargeOffers(record: JSONObject): String {
        val offers = record.optJSONArray("offers") ?: JSONArray()
        val adapted = JSONArray()
        for (index in 0 until offers.length()) {
            val offer = offers.optJSONObject(index) ?: JSONObject()
            val row = JSONObject()
            for (field in listOf("offerRef", "quoteVersion", "paidCoinUnits", "amountMinor",
                "currency", "currencyExponent", "paymentMethods")) {
                if (offer.has(field)) row.put(field, offer.get(field))
            }
            adapted.put(row)
        }
        return JSONObject().put("offers", adapted).toString()
    }

    private fun adaptLedger(record: JSONObject): String {
        fun deltas(operation: String, amount: Long): List<Long?> = when (operation) {
            "credit" -> listOf(null, null, null, amount)
            "pending_to_reversed" -> listOf(0L, -amount, 0L, -amount)
            "available_to_reversed", "available_to_expired" -> listOf(-amount, 0L, 0L, -amount)
            "pending_to_available" -> listOf(amount, -amount, 0L, 0L)
            "available_to_held" -> listOf(-amount, 0L, amount, 0L)
            "held_to_available" -> listOf(amount, 0L, -amount, 0L)
            "held_to_consumed", "held_to_expired" -> listOf(0L, 0L, -amount, -amount)
            else -> listOf(null, null, null, null)
        }
        val entries = record.optJSONArray("entries") ?: JSONArray()
        val adapted = JSONArray()
        for (index in 0 until entries.length()) {
            val entry = entries.optJSONObject(index) ?: JSONObject()
            val amount = entry.optLong("amountUnits", 0)
            val (available, pending, held, total) = deltas(entry.optString("operation"), amount)
            adapted.put(JSONObject()
                .put("entryRef", entry.opt("entryRef"))
                .put("category", entry.opt("operation"))
                .put("coinType", entry.opt("coinType"))
                .put("amountUnits", entry.opt("amountUnits"))
                .put("availableDeltaUnits", available ?: JSONObject.NULL)
                .put("pendingDeltaUnits", pending ?: JSONObject.NULL)
                .put("heldDeltaUnits", held ?: JSONObject.NULL)
                .put("totalDeltaUnits", total ?: JSONObject.NULL)
                .put("relatedOrderRef", if (entry.has("orderRef")) entry.get("orderRef") else JSONObject.NULL)
                .put("occurredAt", entry.opt("occurredAt")))
        }
        return JSONObject().put("entries", adapted)
            .put("nextCursor", if (record.has("nextCursor")) record.get("nextCursor") else JSONObject.NULL)
            .toString()
    }

    private fun adaptReferralProfile(record: JSONObject): String {
        // Worker/BFF variants: wrapped {profile:{...}} or flat fields.
        val profile = record.optJSONObject("profile") ?: JSONObject().also { flat ->
            for (field in listOf("eligible", "linkPath", "policy", "attributionDays"))
                if (record.has(field)) flat.put(field, record.get(field))
        }
        // Preserve the Worker's policy/attribution projection; only a
        // genuinely absent field is the contract's explicit "unavailable".
        if (!profile.has("policy")) profile.put("policy", JSONObject.NULL)
        if (!profile.has("attributionDays")) profile.put("attributionDays", JSONObject.NULL)
        return JSONObject().put("profile", profile).toString()
    }

    /**
     * Overview = entitlements + current-cycle usage (`/me/usage`, fetched
     * in parallel by the transport, web parity). Usage is display-only
     * and advisory: a failed/absent/malformed usage body, no row for the
     * chosen entitlement, or a `cycleUnknown` row (legacy rollup with no
     * cycle baseline, so this cycle's bytes are genuinely unknown) all
     * degrade to the honest "pending" card instead of failing overview.
     */
    private fun adaptOverview(record: JSONObject, usageBody: String?): String {
        val entitlements = record.optJSONArray("entitlements")
        if (entitlements == null || entitlements.length() == 0)
            return JSONObject().put("resource", JSONObject().put("state", "none")).toString()
        val now = Instant.now()
        var malformedActive = false
        for (index in 0 until entitlements.length()) {
            val row = entitlements.optJSONObject(index) ?: continue
            if (row.optString("status") != "active") continue
            val id = row.optString("id"); val plan = row.optString("plan")
            val from = parseInstant(row.optString("validFrom"))
            val until = parseInstant(row.optString("validUntil"))
            if (id.isBlank() || plan.isBlank() || from == null || until == null || from >= until) {
                malformedActive = true; continue
            }
            if (now < from || now >= until) continue
            val traffic = row.optLong("trafficLimitBytes", 0).coerceAtLeast(0)
            val measured = measuredUsage(usageBody, id)
            val (cycleStart, cycleEnd) = currentCycle(plan, from, until, now)
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(id.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
            val resource = JSONObject()
                .put("state", "available")
                .put("plan", JSONObject().put("id", plan)
                    .put("durationDays", ChronoUnit.DAYS.between(from, until).coerceAtLeast(1))
                    .put("monthlyTrafficGb", traffic / 1_000_000_000.0))
                .put("validUntil", formatInstant(until))
                // Subscription delivery is on the formal surface now
                // (requests/generate); setup is translated in transport.
                .put("setupAvailable", true)
                .put("resourceRef", "resource_$digest")
                .put("usage", JSONObject()
                    .put("totalBytes", traffic)
                    // me/usage totalBytes is this cycle's used bytes.
                    // traffic 0 means unlimited: remaining stays null.
                    .put("usedBytes", measured?.usedBytes ?: JSONObject.NULL)
                    .put("remainingBytes", when {
                        measured == null || traffic == 0L -> JSONObject.NULL
                        else -> (traffic - measured.usedBytes).coerceAtLeast(0)
                    })
                    .put("collectionStatus", when {
                        measured == null -> "pending"
                        measured.usedBytes == 0L -> "measured_zero"
                        else -> "measured"
                    })
                    .put("updatedAt", measured?.let { formatInstant(it.updatedAt) } ?: JSONObject.NULL)
                    // The usage number is this cycle's, so the cycle row
                    // shows this cycle's bounds, not the whole term.
                    .put("cycleStartedAt", formatInstant(cycleStart))
                    .put("cycleEndsAt", formatInstant(cycleEnd)))
            return JSONObject().put("resource", resource).toString()
        }
        val state = if (malformedActive) "reconciliation_required" else "none"
        return JSONObject().put("resource", JSONObject().put("state", state)).toString()
    }

    private class MeasuredUsage(val usedBytes: Long, val updatedAt: Instant)

    /** The usage row for [entitlementId], only when it is a trustworthy
     *  current-cycle measurement; anything else is null (pending). */
    private fun measuredUsage(usageBody: String?, entitlementId: String): MeasuredUsage? {
        val rows = try { JSONObject(usageBody ?: return null).optJSONArray("usage") }
            catch (_: Exception) { return null } ?: return null
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            if (row.optString("entitlementId") != entitlementId) continue
            if (row.has("cycleUnknown") && row.opt("cycleUnknown") !is Boolean) return null
            if (row.optBoolean("cycleUnknown", false)) return null
            val used = row.opt("totalBytes") as? Number ?: return null
            val usedBytes = used.toLong()
            if (usedBytes !in 0..Usage.MAX_SAFE || usedBytes.toDouble() != used.toDouble()) return null
            // A measured card must carry its sample time (Usage contract);
            // without one the honest state is still pending.
            val updatedAt = parseInstant(row.optString("lastObservedAt")) ?: return null
            return MeasuredUsage(usedBytes, updatedAt)
        }
        return null
    }

    private val fixed30DayPlans = setOf(
        "offerv_plan_30d_50gb_monthly_v1", "offerv_plan_30d_100gb_monthly_v1")
    private val lifetimePlans = setOf(
        "admin_generated_link",
        "offerv_pack_100gb_v1", "offerv_pack_200gb_v1", "offerv_pack_500gb_v1")

    /**
     * Current usage cycle for display, mirroring the backend's
     * usageCycleForBinding: lifetime packs / admin links run the whole
     * term, the two fixed plans roll every 30 days, everything else
     * rolls on the monthly anniversary of validFrom (UTC, day clamped).
     */
    private fun currentCycle(plan: String, from: Instant, until: Instant, now: Instant): Pair<Instant, Instant> {
        if (plan in lifetimePlans) return from to until
        val effective = if (now >= until) until.minusMillis(1) else now
        val (start, end) = if (plan in fixed30DayPlans) {
            val cycleMillis = 30L * 24 * 60 * 60 * 1000
            val index = maxOf(0L, (effective.toEpochMilli() - from.toEpochMilli()) / cycleMillis)
            val cycleStart = from.plusMillis(index * cycleMillis)
            cycleStart to cycleStart.plusMillis(cycleMillis)
        } else {
            val anchor = from.atZone(java.time.ZoneOffset.UTC)
            var index = 0L
            while (!anchor.plusMonths(index + 1).toInstant().isAfter(effective)) index++
            anchor.plusMonths(index).toInstant() to anchor.plusMonths(index + 1).toInstant()
        }
        val cappedEnd = if (until < end) until else end
        return if (start < cappedEnd) start to cappedEnd else from to until
    }

    private fun parseInstant(value: String): Instant? =
        try { Instant.parse(value) } catch (_: Exception) { null }

    private fun formatInstant(value: Instant): String =
        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(java.time.ZoneOffset.UTC).format(value)

    private val planIds = setOf("trial", "monthly", "monthly_basic", "monthly_plus", "yearly")

    /**
     * Request rows that can still carry a live link, newest entitlement
     * first. The list endpoint returns every historical row oldest-first
     * with its stored URL, so taking the first URL resurrects an expired
     * or superseded link. Rows without status/date fields stay eligible
     * (older projections); explicitly ineligible rows are excluded.
     */
    private fun eligibleRequests(body: String): List<JSONObject> {
        val items = try { JSONObject(body).optJSONArray("items") } catch (_: Exception) { null }
            ?: return emptyList()
        val now = Instant.now()
        val rows = mutableListOf<JSONObject>()
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            val status = item.optString("status")
            if (status.isNotBlank() && status !in setOf("delivered", "issued")) continue
            val from = parseInstant(item.optString("validFrom"))
            if (from != null && from > now) continue
            val until = parseInstant(item.optString("validUntil"))
                ?: parseInstant(item.optString("expiresAt"))
            if (until != null && until <= now) continue
            rows += item
        }
        return rows.sortedWith(compareByDescending<JSONObject> {
            parseInstant(it.optString("validUntil")) ?: parseInstant(it.optString("expiresAt")) ?: Instant.MIN
        }.thenByDescending { it.optString("updatedAt") })
    }

    /** Delivery body from a subscription/requests list, if a current URL exists. */
    fun subscriptionDeliveryFromRequests(body: String): String? {
        for (item in eligibleRequests(body)) {
            val url = item.optString("subscriptionUrl")
            if (url.isNotBlank()) return deliveryBody(item.optString("id").ifBlank { "formal" }, url)
        }
        return null
    }

    /** Generate request body derived from the first eligible order row. */
    fun subscriptionGenerateBody(body: String): String? {
        val items = try { JSONObject(body).optJSONArray("items") } catch (_: Exception) { null }
            ?: return null
        val all = (0 until items.length()).mapNotNull { items.optJSONObject(it) }
        // Prefer an eligible row; the server re-checks eligibility, so a
        // historical row is only a last-resort plan hint.
        for (item in eligibleRequests(body) + all) {
            val plan = item.optString("plan")
            if (plan !in planIds) continue
            val target = item.optString("clientTarget").takeIf { it == "clash" || it == "karing" }
                ?: "clash"
            return JSONObject().put("planId", plan).put("clientTarget", target).toString()
        }
        return null
    }

    /** Delivery body from a generate/reveal response ({request:{...}}). */
    fun subscriptionDeliveryFromGenerate(body: String): String? {
        val request = try { JSONObject(body).optJSONObject("request") } catch (_: Exception) { null }
            ?: return null
        val url = request.optString("subscriptionUrl")
        if (url.isBlank()) return null
        return deliveryBody(request.optString("id").ifBlank { "formal" }, url)
    }

    private fun deliveryBody(handoffRef: String, url: String): String {
        // The legacy recovery journal only accepts handoff refs of the
        // form legacy_setup_<sha256>; the formal request id is not one,
        // and saving the journal then fails as STORAGE before any
        // download. Derive a stable compliant ref from the request id;
        // the formal ack is a local no-op and never sends it upstream.
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(handoffRef.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return JSONObject().put("delivery", JSONObject()
            .put("handoffRef", "legacy_setup_$digest")
            .put("kind", "subscription_url")
            .put("subscriptionUrl", url)).toString()
    }
}
