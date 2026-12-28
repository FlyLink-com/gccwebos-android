package com.gccwebos.android.notifications

import com.gccwebos.android.portal.FormalBackend
import org.junit.Assert.*
import org.junit.Test

class NotificationModelsTest {
    private fun row(
        id: String = "n1", kind: String = "announcement", read: Boolean = false,
        actionType: String? = null, actionRef: String? = null, actionUrl: String? = null,
        extra: String = "",
    ): String {
        fun opt(name: String, value: String?) =
            "\"$name\":${value?.let { "\"$it\"" } ?: "null"}"
        return """{"id":"$id","kind":"$kind","titleZh":"标题$id","titleEn":"Title $id",""" +
            """"bodyZh":"正文","bodyEn":"Body",${opt("actionType", actionType)},${opt("actionRef", actionRef)},""" +
            """${opt("actionUrl", actionUrl)},"appVersion":null,"versionCode":null,"downloadUrl":null,""" +
            """"createdAtMs":1767225600000,"read":$read$extra}"""
    }

    private fun page(vararg rows: String, cursor: String? = null, unread: Int = 2) =
        """{"notifications":[${rows.joinToString(",")}],"nextCursor":${cursor?.let { "\"$it\"" } ?: "null"},"unreadCount":$unread}"""

    @Test fun parsesContractAndPinsVersionUpdateFirst() {
        val parsed = NotificationJson.page(page(
            row(id = "order1", kind = "wallet_credit", actionType = "order", actionRef = "ord_1"),
            row(id = "ver1", kind = "version_update")
                .replace("\"appVersion\":null,\"versionCode\":null,\"downloadUrl\":null",
                    "\"appVersion\":\"0.4.9\",\"versionCode\":16,\"downloadUrl\":\"https://example.invalid/x.apk\""),
            cursor = "cursor_abc-123", unread = 2))
        assertEquals(listOf("ver1", "order1"), parsed.notifications.map { it.id })
        assertEquals("cursor_abc-123", parsed.nextCursor)
        assertEquals(2, parsed.unreadCount)
        val version = parsed.notifications.first()
        assertTrue(version.isVersionUpdate)
        assertEquals("0.4.9", version.appVersion)
        assertEquals(16L, version.versionCode)
        assertEquals(NotificationDestination.VersionUpdate, NotificationJson.destination(version))
    }

    @Test fun rejectsMalformedPages() {
        for (body in listOf(
            page(row(id = "bad id!")),
            page(row(), row()), // duplicate ids
            page(row(), cursor = "has space"),
            """{"notifications":[],"nextCursor":null,"unreadCount":-1}""",
            """{"notifications":[{"id":"n1"}],"nextCursor":null,"unreadCount":0}""",
        )) {
            try {
                NotificationJson.page(body)
                fail("expected rejection: $body")
            } catch (_: Exception) {
                // expected
            }
        }
        assertEquals(3, NotificationJson.unreadCount("""{"unreadCount":3}"""))
        assertEquals(0, NotificationJson.readResult("""{"ok":true,"unreadCount":0}"""))
        try {
            NotificationJson.readResult("""{"ok":false,"unreadCount":0}""")
            fail("ok:false must reject")
        } catch (_: Exception) {
        }
    }

    @Test fun destinationsFollowKindAndActionType() {
        fun destination(kind: String, actionType: String? = null) = NotificationJson.destination(
            NotificationJson.page(page(row(kind = kind, actionType = actionType), unread = 1))
                .notifications.single())
        assertEquals(NotificationDestination.Orders, destination("wallet_credit"))
        assertEquals(NotificationDestination.Orders, destination("order_paid", "order"))
        assertEquals(NotificationDestination.Plans, destination("plan_expiry"))
        assertEquals(NotificationDestination.Plans, destination("notice", "plans"))
        assertEquals(NotificationDestination.Ticket, destination("ticket_reply", "ticket"))
        assertEquals(NotificationDestination.Expand, destination("announcement"))
        assertEquals(NotificationDestination.Expand, destination("system_notice", "announcement"))
    }

    @Test fun ticketUrlOnlyAllowsWebUserCentre() {
        fun url(actionUrl: String?) = NotificationJson.ticketUrl(
            NotificationJson.page(page(row(kind = "ticket_reply", actionUrl = actionUrl), unread = 1))
                .notifications.single())
        assertEquals("https://web.flinkvpn.com/#portal=tickets/9",
            url("https://web.flinkvpn.com/#portal=tickets/9"))
        assertEquals(NotificationJson.TICKET_FALLBACK_URL, url(null))
        assertEquals(NotificationJson.TICKET_FALLBACK_URL, url("https://evil.example/#portal=tickets/9"))
        assertEquals(NotificationJson.TICKET_FALLBACK_URL, url("http://web.flinkvpn.com/#portal=tickets/9"))
        assertEquals(NotificationJson.TICKET_FALLBACK_URL, url("https://web.flinkvpn.com.evil.example/"))
    }

    @Test fun badgeLabelCapsAt99Plus() {
        assertEquals("1", NotificationJson.badgeLabel(1))
        assertEquals("99", NotificationJson.badgeLabel(99))
        assertEquals("99+", NotificationJson.badgeLabel(100))
        assertEquals("99+", NotificationJson.badgeLabel(10_000))
    }

    @Test fun requestShapesAndRelayMappingAreWhitelisted() {
        val list = NotificationJson.listPath()
        assertTrue(NotificationJson.validRequest(list, null))
        assertTrue(NotificationJson.validRequest(NotificationJson.listPath("abc+/=_-"), null))
        assertTrue(NotificationJson.validRequest(NotificationJson.unreadCountPath(), null))
        assertTrue(NotificationJson.validRequest(NotificationJson.readPath("n1"), "{}"))
        assertTrue(NotificationJson.validRequest(NotificationJson.READ_ALL, "{}"))
        assertFalse(NotificationJson.validRequest("/api/portal/notifications?limit=100&platform=android&appVersion=0.4.8&versionCode=15", null))
        assertFalse(NotificationJson.validRequest("/api/portal/notifications?limit=20&platform=ios&appVersion=0.4.8&versionCode=15", null))
        assertFalse(NotificationJson.validRequest(NotificationJson.readPath("n1"), null))
        assertFalse(NotificationJson.validRequest("/api/portal/notifications/read-all/read", "{}"))

        val mappedList = FormalBackend.mapRead(list)
        assertNotNull(mappedList)
        assertTrue(mappedList!!.startsWith("/api/read/v1/me/notifications?limit=20&platform=android&appVersion="))
        assertTrue(mappedList.contains("&versionCode="))
        val mappedCursor = FormalBackend.mapRead(NotificationJson.listPath("abc+/="))
        assertTrue(mappedCursor!!.contains("&cursor=abc%2B%2F%3D"))
        assertTrue(FormalBackend.mapRead(NotificationJson.unreadCountPath())!!
            .startsWith("/api/read/v1/me/notifications/unread-count?platform=android&"))
        assertNull(FormalBackend.mapRead("/api/portal/notifications?limit=21&platform=android&appVersion=0.4.8&versionCode=15"))
        assertNull(FormalBackend.mapRead("/api/portal/notifications/unread-count?platform=android&appVersion=0.4.8&versionCode=15&extra=1"))

        val read = FormalBackend.mapWrite(NotificationJson.readPath("n1"), "{}", null) { "fixture-key" }
        assertEquals("/api/write/v1/me/notifications/n1/read", read!!.path)
        assertEquals("{}", read.body)
        assertEquals("notification-fixture-key", read.idempotencyKey)
        val readAll = FormalBackend.mapWrite(NotificationJson.READ_ALL, "{}", null) { "fixture-key" }
        assertEquals("/api/write/v1/me/notifications/read-all", readAll!!.path)
        assertNull(FormalBackend.mapWrite("/api/portal/notifications/read-all/read", "{}", null))
        assertNull(FormalBackend.mapWrite(NotificationJson.readPath("n1"), """{"x":1}""", null))
    }
}
