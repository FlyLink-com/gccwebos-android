package com.gccwebos.android.notifications

import com.gccwebos.android.portal.AccountController
import com.gccwebos.android.portal.DeliveryRecord
import com.gccwebos.android.portal.DeliveryStore
import com.gccwebos.android.portal.MemoryLocalProfileStore
import com.gccwebos.android.portal.MemorySessionStore
import com.gccwebos.android.portal.OriginPolicy
import com.gccwebos.android.portal.PortalRepository
import com.gccwebos.android.portal.PortalTransport
import com.gccwebos.android.portal.Secret
import com.gccwebos.android.portal.SubscriptionSource
import com.gccwebos.android.portal.WireResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class NotificationControllerTest {
    private val now = Instant.parse("2026-12-28T00:00:00Z")

    private fun row(id: String, kind: String = "announcement", read: Boolean = false) =
        """{"id":"$id","kind":"$kind","titleZh":"标题$id","titleEn":"Title","bodyZh":"正文","bodyEn":"Body",""" +
            """"actionType":null,"actionRef":null,"actionUrl":null,"appVersion":null,"versionCode":null,""" +
            """"downloadUrl":null,"createdAtMs":1767225600000,"read":$read}"""

    private fun account(scope: CoroutineScope) = AccountController(PortalRepository(
        object : PortalTransport {
            override suspend fun request(path: String, body: String?, session: Secret?): WireResponse =
                throw AssertionError("No real Portal transport")
        }, object : DeliveryStore {
            override fun read(): DeliveryRecord? = null
            override fun save(record: DeliveryRecord) = throw AssertionError("No delivery writes")
            override fun clear() = Unit
        }, OriginPolicy("https://portal.invalid", setOf("https://sub.invalid")), { 0L }, { now },
        subscription = SubscriptionSource { throw AssertionError("No subscription requests") },
        sessions = MemorySessionStore(), profiles = MemoryLocalProfileStore()), scope)
        .apply { authenticated = true }

    private inner class Fixture(
        scope: CoroutineScope,
        reply: suspend (String, String?) -> WireResponse,
    ) {
        val account = this@NotificationControllerTest.account(scope)
        val calls = mutableListOf<Pair<String, String?>>()
        val repository = NotificationRepository { path, body ->
            calls += path to body
            assertTrue(NotificationJson.validRequest(path, body))
            reply(path, body)
        }
        val controller = NotificationController(account, scope, repository)
    }

    @Test fun unreadListPaginationAndMarkReadReconcile() = runTest {
        var unread = 3
        val fixture = Fixture(this) { path, _ ->
            when {
                path.startsWith(NotificationJson.UNREAD_COUNT) ->
                    WireResponse(200, """{"unreadCount":$unread}""")
                path == NotificationJson.READ_ALL -> {
                    unread = 0; WireResponse(200, """{"ok":true,"unreadCount":0}""")
                }
                path.endsWith("/read") -> {
                    unread--; WireResponse(200, """{"ok":true,"unreadCount":$unread}""")
                }
                path.contains("cursor=") -> WireResponse(200,
                    """{"notifications":[${row("n3")}],"nextCursor":null,"unreadCount":$unread}""")
                else -> WireResponse(200,
                    """{"notifications":[${row("n1")},${row("ver", "version_update")}],"nextCursor":"c2","unreadCount":$unread}""")
            }
        }
        fixture.controller.refreshUnread(); runCurrent()
        assertEquals(3, fixture.controller.unreadCount)
        fixture.controller.loadFirst(); runCurrent()
        assertEquals(listOf("ver", "n1"), fixture.controller.items.map { it.id })
        assertEquals("c2", fixture.controller.nextCursor)
        fixture.controller.loadMore(); runCurrent()
        assertEquals(listOf("ver", "n1", "n3"), fixture.controller.items.map { it.id })
        assertNull(fixture.controller.nextCursor)
        fixture.controller.markRead(fixture.controller.items.first { it.id == "n1" }); runCurrent()
        assertTrue(fixture.controller.items.first { it.id == "n1" }.read)
        assertEquals(2, fixture.controller.unreadCount)
        fixture.controller.markAllRead(); runCurrent()
        assertEquals(0, fixture.controller.unreadCount)
        assertTrue(fixture.controller.items.all { it.read })
    }

    @Test fun failedMarkReadRollsBackOptimisticState() = runTest {
        val fixture = Fixture(this) { path, _ ->
            if (path.endsWith("/read")) WireResponse(503, "")
            else WireResponse(200,
                """{"notifications":[${row("n1")}],"nextCursor":null,"unreadCount":1}""")
        }
        fixture.controller.loadFirst(); runCurrent()
        fixture.controller.markRead(fixture.controller.items.single()); runCurrent()
        assertFalse(fixture.controller.items.single().read)
        assertEquals(1, fixture.controller.unreadCount)
        assertNotNull(fixture.controller.error)
    }

    @Test fun accountSwitchAndClearDropStaleResults() = runTest {
        val gate = CompletableDeferred<Unit>()
        val fixture = Fixture(this) { _, _ ->
            withContext(NonCancellable) { gate.await() }
            WireResponse(200, """{"unreadCount":7}""")
        }
        fixture.controller.refreshUnread(); runCurrent()
        // Same controller, new auth generation: the in-flight result is stale.
        fixture.account.authSessionGeneration++
        gate.complete(Unit); runCurrent()
        assertEquals(0, fixture.controller.unreadCount)
        fixture.controller.clear()
        assertEquals(0, fixture.controller.unreadCount)
        assertTrue(fixture.controller.items.isEmpty())
        assertFalse(fixture.controller.loaded)
    }

    @Test fun signedOutControllerNeverRequests() = runTest {
        val fixture = Fixture(this) { _, _ -> throw AssertionError("must not request") }
        fixture.account.authenticated = false
        fixture.controller.refreshUnread()
        fixture.controller.loadFirst()
        fixture.controller.markAllRead()
        runCurrent()
        assertTrue(fixture.calls.isEmpty())
        assertEquals(0, fixture.controller.unreadCount)
    }
}
