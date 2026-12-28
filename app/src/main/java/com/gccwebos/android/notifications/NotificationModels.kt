package com.gccwebos.android.notifications

import com.gccwebos.android.BuildConfig
import com.gccwebos.android.portal.PortalFailure
import com.gccwebos.android.portal.WireResponse
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Message notifications (2026-12-28). The frozen backend contract is
 * `GET /v1/me/notifications`, `GET /v1/me/notifications/unread-count`,
 * `POST /v1/me/notifications/:id/read` and `POST /v1/me/notifications/read-all`;
 * on Android those travel the relay whitelist like every other business call,
 * so the internal paths below are translated by FormalBackend to
 * `/api/read/v1/me/notifications...` and `/api/write/v1/me/notifications...`.
 * One page is capped at [NotificationJson.PAGE_SIZE] rows; the transport
 * hard-bounds every response at 64 KB, so the page size keeps a page of
 * bilingual titles/bodies comfortably under that bound.
 */
internal data class AppNotification(
    val id: String,
    val kind: String,
    val titleZh: String,
    val titleEn: String,
    val bodyZh: String,
    val bodyEn: String,
    val actionType: String?,
    val actionRef: String?,
    val actionUrl: String?,
    val appVersion: String?,
    val versionCode: Long?,
    /** Parsed for completeness only: never opened. Version entries always go
     * through the official-manifest in-app update flow instead. */
    val downloadUrl: String?,
    val createdAtMs: Long,
    val read: Boolean,
) {
    /** Locale-selected copy; the other language is only a blank fallback. */
    fun title(english: Boolean): String =
        if (english) titleEn.ifBlank { titleZh } else titleZh.ifBlank { titleEn }
    fun body(english: Boolean): String =
        if (english) bodyEn.ifBlank { bodyZh } else bodyZh.ifBlank { bodyEn }
    val isVersionUpdate: Boolean get() = kind == NotificationJson.KIND_VERSION_UPDATE
}

internal data class NotificationPage(
    val notifications: List<AppNotification>,
    val nextCursor: String?,
    val unreadCount: Int,
)

internal class NotificationFailure(val status: Int) : Exception("Notification response $status")

/** Where tapping a notification goes; decided locally, never from a raw URL alone. */
internal enum class NotificationDestination { VersionUpdate, Orders, Plans, Ticket, Expand }

internal object NotificationJson {
    const val PAGE_SIZE = 10
    const val KIND_VERSION_UPDATE = "version_update"
    const val LIST = "/api/portal/notifications"
    const val UNREAD_COUNT = "/api/portal/notifications/unread-count"
    const val READ_ALL = "/api/portal/notifications/read-all"
    /** Web user centre fallback for ticket entries without a usable deep link. */
    const val TICKET_FALLBACK_URL = "https://web.flinkvpn.com/#portal=notifications"

    private val idPattern = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
    private val versionPattern = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,31}")
    private val cursorPattern = Regex("[A-Za-z0-9._~+/=-]{1,512}")

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun clientQuery(): String =
        "platform=android&appVersion=${encode(BuildConfig.VERSION_NAME)}&versionCode=${BuildConfig.VERSION_CODE}"

    fun listPath(cursor: String? = null): String {
        require(cursor == null || cursorPattern.matches(cursor))
        val base = "$LIST?limit=$PAGE_SIZE&${clientQuery()}"
        return if (cursor == null) base else "$base&cursor=${encode(cursor)}"
    }

    fun unreadCountPath(): String = "$UNREAD_COUNT?${clientQuery()}"

    fun readPath(id: String): String {
        require(idPattern.matches(id))
        // The read writes carry the same client view parameters as the reads
        // so the backend can scope the version entry it marks read.
        return "$LIST/$id/read?${clientQuery()}"
    }

    fun readAllPath(): String = "$READ_ALL?${clientQuery()}" 

    /** Exact internal request shapes; anything else fails closed in the repository gate. */
    fun validRequest(path: String, body: String?): Boolean {
        val base = path.substringBefore('?')
        val query = if ('?' in path) path.substringAfter('?') else null
        return when {
            base == LIST && body == null -> validListQuery(query)
            base == UNREAD_COUNT && body == null -> validClientQuery(query)
            base == READ_ALL && body == "{}" -> validClientQuery(query)
            body == "{}" && readId(base) != null -> validClientQuery(query)
            else -> false
        }
    }

    /** The notification id of a `.../notifications/:id/read` path, or null. */
    fun readId(base: String): String? {
        val match = Regex("^/api/portal/notifications/([^/]+)/read$").matchEntire(base) ?: return null
        return match.groupValues[1].takeIf { idPattern.matches(it) && it != "read-all" && it != "unread-count" }
    }

    private fun queryValues(query: String?): Map<String, String>? {
        if (query == null) return null
        val parts = query.split('&').map { it.split('=', limit = 2) }
        if (parts.any { it.size != 2 }) return null
        val values = parts.associate { it[0] to java.net.URLDecoder.decode(it[1], "UTF-8") }
        return values.takeIf { it.size == parts.size }
    }

    private fun validClientValues(values: Map<String, String>): Boolean {
        if (values["platform"] != "android") return false
        val appVersion = values["appVersion"] ?: return false
        if (!versionPattern.matches(appVersion)) return false
        val versionCode = values["versionCode"]?.toLongOrNull() ?: return false
        return versionCode in 1..2_100_000_000L
    }

    private fun validClientQuery(query: String?): Boolean {
        val values = queryValues(query) ?: return false
        return values.keys == setOf("platform", "appVersion", "versionCode") && validClientValues(values)
    }

    private fun validListQuery(query: String?): Boolean {
        val values = queryValues(query) ?: return false
        val limit = values["limit"]?.toIntOrNull() ?: return false
        if (limit !in 1..PAGE_SIZE) return false
        val cursor = values["cursor"]
        if (cursor != null && !cursorPattern.matches(cursor)) return false
        val keys = setOf("limit", "platform", "appVersion", "versionCode") +
            if (cursor == null) emptySet() else setOf("cursor")
        return values.keys == keys && validClientValues(values)
    }

    private fun JSONObject.text(key: String, maxLength: Int): String {
        val value = opt(key)
        require(value is String && value.length <= maxLength)
        return value
    }

    private fun JSONObject.optionalText(key: String, maxLength: Int): String? {
        if (!has(key) || isNull(key)) return null
        return text(key, maxLength).ifBlank { null }
    }

    private fun JSONObject.integer(key: String, minimum: Long, maximum: Long): Long {
        val raw = get(key)
        require(raw is Number && raw.toDouble().isFinite())
        val value = raw.toLong()
        require(value in minimum..maximum && value.toDouble() == raw.toDouble())
        return value
    }

    private fun notification(value: JSONObject): AppNotification {
        val id = value.text("id", 128).also { require(idPattern.matches(it)) }
        val kind = value.text("kind", 64).also { require(it.isNotBlank()) }
        val titleZh = value.text("titleZh", 500)
        val titleEn = value.text("titleEn", 500)
        require(titleZh.isNotBlank() || titleEn.isNotBlank())
        val versionCode = if (!value.has("versionCode") || value.isNull("versionCode")) null
            else value.integer("versionCode", 1, 2_100_000_000L)
        val read = value.get("read"); require(read is Boolean)
        return AppNotification(
            id = id,
            kind = kind,
            titleZh = titleZh,
            titleEn = titleEn,
            bodyZh = value.text("bodyZh", 4000),
            bodyEn = value.text("bodyEn", 4000),
            actionType = value.optionalText("actionType", 64),
            actionRef = value.optionalText("actionRef", 128),
            actionUrl = value.optionalText("actionUrl", 2048),
            appVersion = value.optionalText("appVersion", 64),
            versionCode = versionCode,
            downloadUrl = value.optionalText("downloadUrl", 2048),
            createdAtMs = value.integer("createdAtMs", 0, 4_102_444_800_000L),
            read = read,
        )
    }

    /** Version entries pin to the top; server order is otherwise preserved. */
    fun pinnedFirst(items: List<AppNotification>): List<AppNotification> =
        items.filter { it.isVersionUpdate } + items.filter { !it.isVersionUpdate }

    fun page(body: String): NotificationPage {
        val root = JSONObject(body)
        val rows = root.getJSONArray("notifications")
        require(rows.length() <= PAGE_SIZE)
        val items = (0 until rows.length()).map { notification(rows.getJSONObject(it)) }
        require(items.map { it.id }.distinct().size == items.size)
        val cursor = root.optionalText("nextCursor", 512)
        require(cursor == null || cursorPattern.matches(cursor))
        return NotificationPage(pinnedFirst(items), cursor,
            root.integer("unreadCount", 0, 1_000_000).toInt())
    }

    fun unreadCount(body: String): Int =
        JSONObject(body).integer("unreadCount", 0, 1_000_000).toInt()

    /** `{ok:true,unreadCount}` from both read endpoints. */
    fun readResult(body: String): Int {
        val root = JSONObject(body)
        require(root.get("ok") == true)
        return root.integer("unreadCount", 0, 1_000_000).toInt()
    }

    /**
     * Exact backend kind enum; actionType is consulted only as the same exact
     * enum when kind is unrecognised. Unknown kinds expand in place.
     */
    fun destination(item: AppNotification): NotificationDestination {
        fun exact(value: String?): NotificationDestination? = when (value) {
            KIND_VERSION_UPDATE -> NotificationDestination.VersionUpdate
            "support_reply", "support_resolved" -> NotificationDestination.Ticket
            "payment_credited", "wallet_credit" -> NotificationDestination.Orders
            "plan_expiring" -> NotificationDestination.Plans
            "announcement" -> NotificationDestination.Expand
            else -> null
        }
        return exact(item.kind) ?: exact(item.actionType) ?: NotificationDestination.Expand
    }

    /**
     * Only the web user centre may be opened from a ticket entry; any other
     * actionUrl (including a download URL) falls back to the fixed centre link.
     */
    fun ticketUrl(item: AppNotification): String {
        val url = item.actionUrl ?: return TICKET_FALLBACK_URL
        val uri = try { java.net.URI(url) } catch (_: Exception) { return TICKET_FALLBACK_URL }
        return if (uri.scheme == "https" && uri.host == "web.flinkvpn.com" && uri.userInfo == null &&
            (uri.port == -1 || uri.port == 443)) url
            else TICKET_FALLBACK_URL
    }

    /** Badge capsule label: exact count up to 99, then 99+. */
    fun badgeLabel(count: Int): String = if (count > 99) "99+" else count.toString()
}

internal class NotificationRepository(private val request: suspend (String, String?) -> WireResponse) {
    suspend fun list(cursor: String? = null): NotificationPage =
        read(NotificationJson.listPath(cursor), null, NotificationJson::page)

    suspend fun unreadCount(): Int =
        read(NotificationJson.unreadCountPath(), null, NotificationJson::unreadCount)

    suspend fun markRead(id: String): Int =
        read(NotificationJson.readPath(id), "{}", NotificationJson::readResult)

    suspend fun markAllRead(): Int =
        read(NotificationJson.readAllPath(), "{}", NotificationJson::readResult)

    private suspend fun <T> read(path: String, body: String?, project: (String) -> T): T {
        val response = request(path, body)
        if (response.status == 401) throw PortalFailure(PortalFailure.Reason.SESSION_EXPIRED)
        if (response.status != 200) throw NotificationFailure(response.status)
        return try { project(response.body) } catch (_: Exception) {
            throw PortalFailure(PortalFailure.Reason.PROTOCOL)
        }
    }
}
