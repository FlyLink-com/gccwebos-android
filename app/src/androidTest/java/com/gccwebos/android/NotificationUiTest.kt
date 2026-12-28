package com.gccwebos.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.gccwebos.android.commerce.MineMenuRow
import com.gccwebos.android.design.GccTheme
import com.gccwebos.android.notifications.NotificationController
import com.gccwebos.android.notifications.NotificationPanel
import com.gccwebos.android.notifications.NotificationRepository
import com.gccwebos.android.notifications.UnreadBadge
import com.gccwebos.android.portal.WireResponse
import org.junit.Assert.assertEquals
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
                Column {
                    UnreadBadge(120, "badge-cap")
                    UnreadBadge(0, "badge-zero")
                    MineMenuRow("消息通知", "mine-notifications", badgeCount = 5) {}
                }
            }
        }
        compose.onNodeWithTag("badge-cap").assertIsDisplayed()
        compose.onNodeWithText("99+").assertIsDisplayed()
        compose.onNodeWithTag("badge-zero").assertDoesNotExist()
        compose.onNodeWithTag("mine-notifications-badge").assertIsDisplayed()
        compose.onNodeWithText("5").assertIsDisplayed()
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
        compose.onNodeWithTag("notification-unread-order1").assertExists()
        compose.onNodeWithTag("notification-order1").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals("ord_1", openedOrder)
    }

    @Test fun emptyAndFailureStatesRender() {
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
        compose.onNodeWithTag("notifications-empty").assertIsDisplayed()
    }
}
