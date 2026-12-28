package com.gccwebos.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.gccwebos.android.commerce.CommerceController
import com.gccwebos.android.commerce.CommerceRecovery
import com.gccwebos.android.commerce.LedgerPanel
import com.gccwebos.android.commerce.MineMenuRow
import com.gccwebos.android.commerce.PendingCommerce
import com.gccwebos.android.commerce.WalletLedgerEntry
import com.gccwebos.android.commerce.WalletLedgerPage
import com.gccwebos.android.design.GccTheme
import com.gccwebos.android.notifications.NotificationController
import com.gccwebos.android.notifications.NotificationPanel
import com.gccwebos.android.notifications.NotificationRepository
import com.gccwebos.android.notifications.UnreadBadge
import com.gccwebos.android.portal.WireResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import java.time.Instant
import org.junit.Rule
import org.junit.Test

class NotificationUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun row(id: String, kind: String, title: String, actionType: String? = null,
                    actionRef: String? = null) =
        """{"id":"$id","kind":"$kind","titleZh":"$title","titleEn":"$title","bodyZh":"正文$id","bodyEn":"Body",""" +
            """"actionType":${actionType?.let { "\"$it\"" } ?: "null"},"actionRef":${actionRef?.let { "\"$it\"" } ?: "null"},""" +
            """"actionUrl":null,"appVersion":${if (kind == "version_update") "\"0.4.9\"" else "null"},""" +
            """"versionCode":${if (kind == "version_update") "16" else "null"},"downloadUrl":null,""" +
            """"createdAtMs":1767225600000,"read":false}"""

    @Test fun badgeCapsAndMineRowShowsUnreadCapsule() {
        compose.setContent {
            GccTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    UnreadBadge(120, "badge-cap")
                    UnreadBadge(0, "badge-zero")
                    MineMenuRow("消息通知", "mine-notifications", badgeCount = 5) {}
                }
            }
        }
        compose.onNodeWithTag("badge-cap").assertIsDisplayed()
        compose.onNodeWithText("99+").assertIsDisplayed()
        compose.onNodeWithTag("badge-zero").assertDoesNotExist()
        // The badge sits inside the MineMenuRow TextButton, whose merged
        // semantics swallow child tags/text; look in the unmerged tree.
        compose.onNodeWithTag("mine-notifications-badge", useUnmergedTree = true)
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("5", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun listPinsVersionEntryWithDownloadButtonAndOpensOrders() {
        var openedOrder: String? = "unset"
        compose.setContent {
            val scope = rememberCoroutineScope()
            val account = remember { offlineUiAccount(scope) }
            val controller = remember {
                NotificationController(account, scope, NotificationRepository { path, _ ->
                    when {
                        path.endsWith("/read") -> WireResponse(200, """{"ok":true,"unreadCount":2}""")
                        else -> WireResponse(200, """{"notifications":[""" +
                            row("order1", "wallet_credit", "充值到账", "order", "ord_1") + "," +
                            row("ver1", "version_update", "新版本 0.4.9 已发布") + "," +
                            row("ann1", "announcement", "系统公告") +
                            """],"nextCursor":null,"unreadCount":3}""")
                    }
                })
            }
            GccTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    NotificationPanel(account, stateOverride = controller,
                        onOpenOrders = { openedOrder = it })
                }
            }
        }
        compose.onNodeWithTag("notifications-title").assertIsDisplayed()
        compose.onNodeWithTag("notification-ver1").assertIsDisplayed()
        compose.onNodeWithTag("notification-download-ver1").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("notification-download-ver1").assertIsDisplayed()
        compose.onNodeWithTag("notification-order1").performScrollTo()
        // The unread dot sits inside the clickable row card, whose merged
        // semantics swallow child tags; look in the unmerged tree.
        compose.onNodeWithTag("notification-unread-order1", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("notification-order1").performClick()
        compose.waitForIdle()
        assertEquals("ord_1", openedOrder)
    }

    @Test fun emptyStateRenders() {
        compose.setContent {
            val scope = rememberCoroutineScope()
            val account = remember { offlineUiAccount(scope) }
            val controller = remember {
                NotificationController(account, scope, NotificationRepository { _, _ ->
                    WireResponse(200, """{"notifications":[],"nextCursor":null,"unreadCount":0}""")
                })
            }
            GccTheme { Column { NotificationPanel(account, stateOverride = controller) } }
        }
        compose.onNodeWithTag("notifications-empty").assertIsDisplayed()
        compose.onNodeWithTag("notifications-retry").assertDoesNotExist()
    }

    @Test fun failureStateRendersWithRetry() {
        compose.setContent {
            val scope = rememberCoroutineScope()
            val account = remember { offlineUiAccount(scope) }
            val controller = remember {
                NotificationController(account, scope, NotificationRepository { _, _ ->
                    WireResponse(503, "")
                })
            }
            GccTheme { Column { NotificationPanel(account, stateOverride = controller) } }
        }
        compose.onNodeWithTag("notifications-retry").assertIsDisplayed()
        compose.onNodeWithTag("notifications-empty").assertDoesNotExist()
    }

    @Test fun ledgerInitialOrderConsumedOnceAndCleared() {
        var consumed = 0
        var ref by mutableStateOf<String?>("ord_1")
        compose.setContent {
            val scope = rememberCoroutineScope()
            val account = remember { offlineUiAccount(scope) }
            val state = remember {
                val recovery = object : CommerceRecovery {
                    override fun read(binding: String, kind: String): PendingCommerce? = null
                    override fun save(binding: String, value: PendingCommerce) = Unit
                    override fun clear(binding: String, kind: String) = Unit
                }
                CommerceController(account, scope, recovery).apply {
                    ledgerPage = WalletLedgerPage(listOf(WalletLedgerEntry(
                        "entry_1", "credit", "paid_coins", 20, 20, 0, 0, 20,
                        "ord_1", Instant.parse("2026-12-28T00:00:00Z"))), null)
                }
            }
            GccTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LedgerPanel(account, state, initialOrderRef = ref,
                        onInitialOrderConsumed = { consumed++; ref = null })
                }
            }
        }
        compose.onNodeWithTag("ledger-detail").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, consumed); assertNull(ref) }
        compose.onNodeWithTag("ledger-detail-close").performClick()
        compose.onNodeWithTag("ledger-detail").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, consumed) }
    }
}
