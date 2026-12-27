package com.gccwebos.android.portal

import androidx.compose.ui.test.assertExists
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w420dp-h1400dp")
class ForgotPasswordPanelTest {
    @get:Rule val compose = createComposeRule()

    private fun flow(store: MemoryPasswordResetGuardStore, now: Long): PasswordFlowController {
        val flow = PasswordFlowController(CoroutineScope(Dispatchers.Unconfined),
            forgotAction = {}, confirmAction = { _, _, _ -> }, changeAction = { _, _ -> },
            guardStore = store, nowMillis = { now })
        flow.updateEmail("a@example.com")
        return flow
    }

    @Test fun hintsAreAlwaysVisibleUnderFields() {
        compose.mainClock.autoAdvance = false
        val flow = flow(MemoryPasswordResetGuardStore(), 1_000_000L)
        compose.setContent { ForgotPasswordPanel(flow, onBack = {}) }
        compose.onNodeWithTag("forgot-email-hint").assertIsDisplayed()
            .assertTextContains("不会透露是否已注册", substring = true)
        compose.onNodeWithTag("forgot-send").assertIsEnabled()
        flow.sendCode()
        compose.mainClock.advanceTimeBy(100)
        compose.onNodeWithTag("forgot-code-hint").assertIsDisplayed()
            .assertTextContains("最新一封", substring = true)
            .assertTextContains("1 小时", substring = true)
        compose.onNodeWithTag("forgot-password-hint").assertIsDisplayed()
            .assertTextContains("8–160", substring = true)
        // Cooldown: resend disabled with the remaining seconds on the button,
        // while submitting the code stays available.
        compose.onNodeWithTag("forgot-resend").assertIsNotEnabled()
        compose.onNodeWithText("重新发送验证码（60 秒）").assertExists()
        compose.onNodeWithTag("forgot-confirm").assertIsEnabled()
    }

    @Test fun rateLimitPauseDisablesSendAndSubmitWithCountdown() {
        compose.mainClock.autoAdvance = false
        val now = 1_000_000L
        val store = MemoryPasswordResetGuardStore()
        store.save(passwordResetEmailHash("a@example.com"),
            PasswordResetGuard(blockedUntilMillis = now + 754_000))
        val flow = flow(store, now)
        compose.setContent { ForgotPasswordPanel(flow, onBack = {}) }
        compose.onNodeWithTag("forgot-blocked-hint").assertIsDisplayed()
            .assertTextContains("12:34", substring = true)
            .assertTextContains("约 1 小时", substring = true)
            .assertTextContains("旧密码仍可登录", substring = true)
        compose.onNodeWithTag("forgot-confirm").assertIsNotEnabled()
        compose.onNodeWithTag("forgot-resend").assertIsNotEnabled()
        compose.onNodeWithText("已暂停，还剩 12:34").assertExists()
    }
}
