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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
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

    /** writeJobs is private; read it reflectively to assert writes unregister. */
    @Suppress("UNCHECKED_CAST")
    private fun writeJobs(controller: NotificationController): Set<*> =
        NotificationController::class.java.getDeclaredField("writeJobs")
            .apply { isAccessible = true }.get(controller) as Set<*>

    @Test fun unreadListPaginationAndMarkReadReconcile() = runTest {
        var unread = 3
        val fixture = Fixture(this) { path, _ ->
            when {
                path.startsWith(NotificationJson.UNREAD_COUNT) ->
                    WireResponse(200, """{"unreadCount":$unread}""")
                path.startsWith(NotificationJson.READ_ALL + "?") -> {
                    unread = 0; WireResponse(200, """{"ok":true,"unreadCount":0}""")
                }
                path.contains("/read?") -> {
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
            if (path.contains("/read?")) WireResponse(503, "")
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
        // (A real identity switch also clear()s first, in AccountController.)
        fixture.account.authSessionGeneration++
        gate.complete(Unit); runCurrent()
        assertEquals(0, fixture.controller.unreadCount)
        fixture.controller.clear()
        assertEquals(0, fixture.controller.unreadCount)
        assertTrue(fixture.controller.items.isEmpty())
        assertFalse(fixture.controller.loaded)
    }

    @Test fun concurrentMarkReadsSerialiseAndFailedWriteRollsBackOnlyItsDelta() = runTest {
        val gate = CompletableDeferred<Unit>()
        var readCalls = 0
        val fixture = Fixture(this) { path, _ ->
            when {
                path.contains("/n1/read?") -> {
                    readCalls++
                    withContext(NonCancellable) { gate.await() }
                    WireResponse(503, "")
                }
                path.contains("/n2/read?") -> { readCalls++; WireResponse(200, """{"ok":true,"unreadCount":1}""") }
                else -> WireResponse(200,
                    """{"notifications":[${row("n1")},${row("n2")}],"nextCursor":null,"unreadCount":2}""")
            }
        }
        fixture.controller.loadFirst(); runCurrent()
        fixture.controller.markRead(fixture.controller.items.first { it.id == "n1" })
        fixture.controller.markRead(fixture.controller.items.first { it.id == "n2" })
        runCurrent()
        // Serialised: the second write has not reached the server yet.
        assertEquals(1, readCalls)
        assertEquals(0, fixture.controller.unreadCount)
        gate.complete(Unit); runCurrent()
        assertEquals(2, readCalls)
        assertFalse(fixture.controller.items.first { it.id == "n1" }.read)
        assertTrue(fixture.controller.items.first { it.id == "n2" }.read)
        assertEquals(1, fixture.controller.unreadCount)
        assertNull(fixture.controller.error)
    }

    @Test fun staleRefreshCountNeverOverwritesSettledWrite() = runTest {
        val gate = CompletableDeferred<Unit>()
        var unreadCalls = 0
        val fixture = Fixture(this) { path, _ ->
            when {
                path.startsWith(NotificationJson.UNREAD_COUNT) -> {
                    // First fetch raced the write and returns a stale count; the
                    // reconciliation fetch after the drop sees the settled count.
                    if (++unreadCalls == 1) {
                        withContext(NonCancellable) { gate.await() }
                        WireResponse(200, """{"unreadCount":5}""")
                    } else WireResponse(200, """{"unreadCount":1}""")
                }
                path.contains("/read?") -> WireResponse(200, """{"ok":true,"unreadCount":1}""")
                else -> WireResponse(200,
                    """{"notifications":[${row("n1")},${row("n2")}],"nextCursor":null,"unreadCount":2}""")
            }
        }
        fixture.controller.loadFirst(); runCurrent()
        fixture.controller.refreshUnread(); runCurrent()
        fixture.controller.markRead(fixture.controller.items.first { it.id == "n1" }); runCurrent()
        assertEquals(1, fixture.controller.unreadCount)
        gate.complete(Unit); runCurrent()
        assertEquals(1, fixture.controller.unreadCount)
    }

    @Test fun clearAndAccountSwitchRebuildRepositoryAgainstNewSession() = runTest {
        // Real repository() path (no injected repository): the session-bound
        // closure must be dropped on clear/switch or every later request
        // dies on the stale epoch forever.
        val sessions = MemorySessionStore()
        var id = "account_notif_a"; var token = "native_notif_a"
        val seenTokens = mutableListOf<String>()
        val account = AccountController(PortalRepository(object : PortalTransport {
            override suspend fun request(path: String, body: String?, session: Secret?) = when (path) {
                "/api/portal/password/session" -> WireResponse(200, """{"session":{"sessionRef":"$token",
                    "accountId":"$id","issuedAt":"2026-12-28T00:00:00.000Z",
                    "expiresAt":"2026-12-28T00:30:00.000Z"}}""")
                "/api/portal/resources/current/overview" ->
                    WireResponse(200, """{"resource":{"state":"none"}}""")
                else -> throw AssertionError("No other Portal request in this offline fixture: $path")
            }
            override suspend fun notifications(path: String, body: String?, session: Secret): WireResponse {
                seenTokens += session.value
                val count = if (session.value.endsWith("_a")) 3 else 7
                return WireResponse(200, """{"unreadCount":$count}""")
            }
        }, object : DeliveryStore {
            override fun read(): DeliveryRecord? = null
            override fun save(record: DeliveryRecord) = throw AssertionError("No delivery writes")
            override fun clear() = Unit
        }, OriginPolicy("https://portal.invalid", setOf("https://sub.invalid")), { 0L }, { now },
            subscription = SubscriptionSource { throw AssertionError("No subscription requests") },
            sessions = sessions, profiles = MemoryLocalProfileStore()), this)
        fun login() {
            account.account = "fixture@example.invalid"; account.password = "fixture"; account.answer = "3"
            account.challenge = com.gccwebos.android.portal.HumanChallenge("q", "1 + 2"); account.login()
        }
        login(); runCurrent()
        assertTrue(account.authenticated)
        account.notifications.refreshUnread(); runCurrent()
        assertEquals(3, account.notifications.unreadCount)
        // Switch account through foreground revalidation of a replaced session.
        sessions.save(com.gccwebos.android.portal.SavedSession(
            Secret("native_notif_b"), "account_notif_b", now.plusSeconds(1800), 1800000, now, 0))
        account.onForeground(); runCurrent()
        assertEquals("account_notif_b", account.authenticatedAccountId)
        assertEquals(0, account.notifications.unreadCount)
        account.notifications.refreshUnread(); runCurrent()
        assertEquals(7, account.notifications.unreadCount)
        assertEquals(listOf("native_notif_a", "native_notif_b"), seenTokens)
        // Explicit logout + re-login also rebuilds instead of staying dead.
        account.logout(); runCurrent()
        id = "account_notif_b"; token = "native_notif_b"
        login(); runCurrent()
        account.notifications.refreshUnread(); runCurrent()
        assertEquals(7, account.notifications.unreadCount)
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

    @Test fun loadMoreDuringPendingMarkAllKeepsNewRowUnread() = runTest {
        val gate = CompletableDeferred<Unit>()
        val fixture = Fixture(this) { path, _ ->
            when {
                path.startsWith(NotificationJson.UNREAD_COUNT) ->
                    WireResponse(200, """{"unreadCount":1}""")
                path.startsWith(NotificationJson.READ_ALL + "?") -> {
                    withContext(NonCancellable) { gate.await() }
                    WireResponse(200, """{"ok":true,"unreadCount":1}""")
                }
                path.contains("cursor=") -> WireResponse(200,
                    """{"notifications":[${row("n3")}],"nextCursor":null,"unreadCount":3}""")
                else -> WireResponse(200,
                    """{"notifications":[${row("n1")},${row("n2")}],"nextCursor":"c2","unreadCount":2}""")
            }
        }
        fixture.controller.loadFirst(); runCurrent()
        val stale = fixture.controller.items.first()
        fixture.controller.markAllRead(); runCurrent()
        fixture.controller.markRead(stale); runCurrent()
        assertEquals(0, fixture.calls.count { it.first.contains("/read?") })
        fixture.controller.loadMore(); runCurrent()
        // Only the ids captured by mark-all merge as read; the appended row stays unread.
        assertEquals(listOf(true, true, false), fixture.controller.items.map { it.read })
        gate.complete(Unit); runCurrent()
        assertEquals(listOf(true, true, false), fixture.controller.items.map { it.read })
        assertEquals(1, fixture.controller.unreadCount)
    }

    @Test fun markAllFailureAfterLoadMoreRollsBackOnlyCapturedAndReconcilesCount() = runTest {
        val gate = CompletableDeferred<Unit>()
        val fixture = Fixture(this) { path, _ ->
            when {
                path.startsWith(NotificationJson.UNREAD_COUNT) ->
                    WireResponse(200, """{"unreadCount":3}""")
                path.startsWith(NotificationJson.READ_ALL + "?") -> {
                    withContext(NonCancellable) { gate.await() }
                    WireResponse(503, "")
                }
                path.contains("cursor=") -> WireResponse(200,
                    """{"notifications":[${row("n3")}],"nextCursor":null,"unreadCount":3}""")
                else -> WireResponse(200,
                    """{"notifications":[${row("n1")},${row("n2")}],"nextCursor":"c2","unreadCount":2}""")
            }
        }
        fixture.controller.loadFirst(); runCurrent()
        fixture.controller.markAllRead(); runCurrent()
        fixture.controller.loadMore(); runCurrent()
        assertEquals(listOf(true, true, false), fixture.controller.items.map { it.read })
        gate.complete(Unit); runCurrent()
        assertEquals(listOf(false, false, false), fixture.controller.items.map { it.read })
        // Dropped load count is reconciled by a fresh unread fetch after the write settles.
        assertEquals(3, fixture.controller.unreadCount)
    }

    @Test fun markReadDoubleDispatchIsGuarded() = runTest {
        val gate = CompletableDeferred<Unit>()
        val fixture = Fixture(this) { path, _ ->
            if (path.contains("/read?")) {
                withContext(NonCancellable) { gate.await() }
                WireResponse(200, """{"ok":true,"unreadCount":0}""")
            } else WireResponse(200,
                """{"notifications":[${row("n1")}],"nextCursor":null,"unreadCount":1}""")
        }
        fixture.controller.loadFirst(); runCurrent()
        val stale = fixture.controller.items.single()
        fixture.controller.markRead(stale)
        fixture.controller.markRead(stale)
        runCurrent()
        assertEquals(1, fixture.calls.count { it.first.contains("/read?") })
        assertEquals(0, fixture.controller.unreadCount)
        gate.complete(Unit); runCurrent()
        assertEquals(0, fixture.controller.unreadCount)
        assertTrue(fixture.controller.items.single().read)
    }

    @Test fun sameAccountForegroundRevalidationKeepsCountAndListWhenRefreshFails() = runTest {
        val gate = CompletableDeferred<Unit>()
        var gated = false
        var failing = false
        var unread = 2
        val fixture = Fixture(this) { path, _ ->
            when {
                failing -> WireResponse(503, "")
                path.startsWith(NotificationJson.UNREAD_COUNT) -> {
                    if (gated) withContext(NonCancellable) { gate.await() }
                    WireResponse(200, """{"unreadCount":${if (gated) 7 else unread}}""")
                }
                else -> WireResponse(200,
                    """{"notifications":[${row("n1")},${row("n2")}],"nextCursor":null,"unreadCount":2}""")
            }
        }
        fixture.controller.loadFirst(); runCurrent()
        assertEquals(2, fixture.controller.unreadCount)
        // A refresh dispatched before revalidation is dropped as stale, but
        // the same account's count/list are not cleared with it.
        gated = true
        fixture.controller.refreshUnread(); runCurrent()
        fixture.account.authSessionGeneration++ // acceptAuthenticated, same identity: no clear()
        gate.complete(Unit); runCurrent()
        assertEquals(2, fixture.controller.unreadCount)
        assertEquals(listOf("n1", "n2"), fixture.controller.items.map { it.id })
        // Network failure after revalidation retains this session's values.
        gated = false; failing = true
        fixture.controller.refreshUnread(); runCurrent()
        assertEquals(2, fixture.controller.unreadCount)
        assertEquals(listOf("n1", "n2"), fixture.controller.items.map { it.id })
        fixture.controller.loadFirst(); runCurrent()
        assertEquals(2, fixture.controller.unreadCount)
        assertEquals(listOf("n1", "n2"), fixture.controller.items.map { it.id })
        assertTrue(fixture.controller.loaded)
        assertNotNull(fixture.controller.error)
        // The rebound epoch is live, not wedged on the old binding.
        failing = false; unread = 4
        fixture.controller.refreshUnread(); runCurrent()
        assertEquals(4, fixture.controller.unreadCount)
    }

    @Test fun markReadFailureUnderPendingMarkAllEndsConsistent() = runTest {
        val gate = CompletableDeferred<Unit>()
        val fixture = Fixture(this) { path, _ ->
            when {
                path.startsWith(NotificationJson.UNREAD_COUNT) ->
                    WireResponse(200, """{"unreadCount":0}""")
                path.startsWith(NotificationJson.READ_ALL + "?") ->
                    WireResponse(200, """{"ok":true,"unreadCount":0}""")
                path.contains("/n1/read?") -> {
                    withContext(NonCancellable) { gate.await() }
                    WireResponse(503, "")
                }
                else -> WireResponse(200,
                    """{"notifications":[${row("n1")},${row("n2")}],"nextCursor":null,"unreadCount":2}""")
            }
        }
        fixture.controller.loadFirst(); runCurrent()
        fixture.controller.markRead(fixture.controller.items.first { it.id == "n1" })
        fixture.controller.markAllRead(); runCurrent()
        assertEquals(0, fixture.controller.unreadCount)
        gate.complete(Unit); runCurrent()
        // The single write failed but mark-all read everything server-side:
        // no row may stay unread under a zero count.
        assertEquals(0, fixture.controller.unreadCount)
        assertTrue(fixture.controller.items.all { it.read })
        assertNull(fixture.controller.error)
    }

    @Test fun markReadSuccessUnderFailingMarkAllKeepsRowRead() = runTest {
        val gate = CompletableDeferred<Unit>()
        val fixture = Fixture(this) { path, _ ->
            when {
                path.startsWith(NotificationJson.UNREAD_COUNT) ->
                    WireResponse(200, """{"unreadCount":1}""")
                path.startsWith(NotificationJson.READ_ALL + "?") -> WireResponse(503, "")
                path.contains("/n1/read?") -> {
                    withContext(NonCancellable) { gate.await() }
                    WireResponse(200, """{"ok":true,"unreadCount":1}""")
                }
                else -> WireResponse(200,
                    """{"notifications":[${row("n1")},${row("n2")}],"nextCursor":null,"unreadCount":2}""")
            }
        }
        fixture.controller.loadFirst(); runCurrent()
        fixture.controller.markRead(fixture.controller.items.first { it.id == "n1" })
        fixture.controller.markAllRead(); runCurrent()
        gate.complete(Unit); runCurrent()
        // Mark-all captured n1 but failed; n1 was confirmed read by its own
        // write and must not roll back with the rest.
        assertTrue(fixture.controller.items.first { it.id == "n1" }.read)
        assertFalse(fixture.controller.items.first { it.id == "n2" }.read)
        assertEquals(1, fixture.controller.unreadCount)
        assertNotNull(fixture.controller.error)
    }

    @Test fun synchronousDispatcherWritesCompleteInlineAndUnregister() {
        // Regression: launchWrite referenced a lateinit job from its own
        // finally, so a write that completed synchronously inside launch()
        // (Main.immediate + already-answered request, as in
        // NotificationUiTest) threw UninitializedPropertyAccessException
        // before the assignment landed. Unconfined reproduces that inline
        // completion; runTest's queued dispatcher cannot.
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        try {
            var unread = 2
            val fixture = Fixture(scope) { path, _ ->
                when {
                    path.startsWith(NotificationJson.READ_ALL + "?") -> {
                        unread = 0; WireResponse(200, """{"ok":true,"unreadCount":0}""")
                    }
                    path.contains("/read?") -> {
                        unread--; WireResponse(200, """{"ok":true,"unreadCount":$unread}""")
                    }
                    else -> WireResponse(200,
                        """{"notifications":[${row("n1")},${row("n2")}],"nextCursor":null,"unreadCount":$unread}""")
                }
            }
            fixture.controller.loadFirst()
            assertEquals(2, fixture.controller.unreadCount)
            // No scheduler to advance: each write must already be settled —
            // and unregistered — by the time the call returns.
            fixture.controller.markRead(fixture.controller.items.first { it.id == "n1" })
            assertTrue(fixture.controller.items.first { it.id == "n1" }.read)
            assertEquals(1, fixture.controller.unreadCount)
            assertTrue(writeJobs(fixture.controller).isEmpty())
            fixture.controller.markAllRead()
            assertTrue(fixture.controller.items.all { it.read })
            assertEquals(0, fixture.controller.unreadCount)
            assertTrue(writeJobs(fixture.controller).isEmpty())
            assertNull(fixture.controller.error)
        } finally {
            scope.cancel()
        }
    }
}
