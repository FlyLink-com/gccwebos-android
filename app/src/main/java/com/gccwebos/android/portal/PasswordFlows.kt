package com.gccwebos.android.portal

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.gccwebos.android.design.Brand
import com.gccwebos.android.design.BrandButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Forgot-password (email code) and signed-in change-password, against the
 * same production Cognito pool/client as login (see CognitoAuth.kt).
 * ForgotPassword/ConfirmForgotPassword are unauthenticated; ChangePassword
 * needs a fresh access token, minted here from the session's refresh token
 * and never persisted. Passwords/codes live only in memory; they are kept
 * after a failed submit so the user need not retype them, and wiped only
 * on success (or when the flow is reset/closed). No account-existence
 * signal: UserNotFound on forgot is reported exactly like success.
 *
 * Mistap guard: Cognito counts ForgotPassword and ConfirmForgotPassword
 * against one shared per-account hourly allowance, so a successful send
 * starts a 60-second resend cooldown and a rate-limit answer pauses both
 * sending and submitting locally for 15 minutes. Only a hash of the
 * normalized email plus the two deadlines is persisted — never the email
 * in plain text, the code, or any password — so the guard survives page
 * and process recreation for the same email.
 */
internal class PasswordFailure(val kind: Kind) : Exception(kind.name) {
    enum class Kind { EMAIL, CODE, PASSWORD, PASSWORD_REUSED, CONFIRM_MISMATCH, CODE_MISMATCH,
        CODE_EXPIRED, WRONG_CURRENT, RATE_LIMITED, NETWORK, UNAVAILABLE }
}

/** All user-facing copy for both flows, Chinese and English kept in sync. */
internal class PasswordFlowTexts(val english: Boolean) {
    val title = if (english) "Forgot password" else "忘记密码"
    val intro = if (english) "Enter your registered email and we will send a 6-digit code."
        else "输入注册邮箱，我们会发送 6 位验证码。"
    val emailLabel = if (english) "Email" else "邮箱"
    val emailHint = if (english)
        "The code is sent to your registered email. To protect accounts, an unregistered " +
            "email shows the same message, so this never reveals whether an email is registered."
        else "验证码会发到注册邮箱；为保护账号，未注册邮箱也会显示相同提示，不会透露是否已注册。"
    val send = if (english) "Send code" else "发送验证码"
    val resend = if (english) "Resend code" else "重新发送验证码"
    val codeLabel = if (english) "Email code" else "邮箱验证码"
    val codeHint = if (english)
        "Use the code from the newest email; older codes may no longer work. Codes are valid " +
            "for 1 hour. Sending and verifying share one attempt limit, so please do not tap repeatedly."
        else "请使用最新一封邮件里的验证码，旧码可能已失效；验证码 1 小时内有效。" +
            "发送和验证共用次数限制，请勿连续点击。"
    val newPasswordLabel = if (english) "New password" else "新密码"
    val passwordHint = if (english)
        "8–160 characters, including an uppercase letter, a digit, and a symbol."
        else "新密码需 8–160 位，含大写字母、数字和符号。"
    val confirmPasswordLabel = if (english) "Confirm new password" else "确认新密码"
    val reset = if (english) "Reset password" else "重置密码"
    val backToLogin = if (english) "Back to sign in" else "返回登录"
    val cancel = if (english) "Cancel" else "取消"
    val sentNotice = if (english)
        "If this email is registered, a code has been sent. Use the code from the newest " +
            "email; older codes may no longer work. Sending and verifying attempts are " +
            "limited, so please do not tap repeatedly."
        else "如果该邮箱已注册，验证码已发送。请使用最新一封邮件的验证码，旧码可能已失效；" +
            "发送和验证次数有限，请勿连续点击。"
    val resetDone = if (english) "Password reset. Please sign in with your new password."
        else "密码已重置，请用新密码登录"
    val changeTitle = if (english) "Change password" else "修改密码"
    val currentPasswordLabel = if (english) "Current password" else "当前密码"
    val changeConfirm = if (english) "Confirm change" else "确认修改"
    val changeDone = if (english) "Password changed" else "密码已修改"
    val done = if (english) "Done" else "完成"
    val changeRateLimited = if (english)
        "Too many attempts. Please wait a while before trying to change your password again, " +
            "and do not tap repeatedly."
        else "操作次数过多，请稍等一会儿再修改密码，请勿连续点击。"
    /** Stable screen-reader labels for countdown buttons (no per-second values). */
    val cooldownDescription = if (english) "Please wait for the resend cooldown to finish"
        else "请等待重发冷却结束"
    val blockedDescription = if (english) "Paused after too many attempts"
        else "操作次数过多，已暂停"

    fun sendIn(seconds: Int) = if (english) "Send code (${seconds}s)" else "发送验证码（${seconds} 秒）"
    fun resendIn(seconds: Int) = if (english) "Resend code (${seconds}s)" else "重新发送验证码（${seconds} 秒）"
    fun cooldownError(seconds: Int) = if (english)
        "A code was just sent. Please wait ${seconds}s before resending, and use the newest email."
        else "验证码刚发送，请等待 ${seconds} 秒后再重新发送，并使用最新一封邮件的验证码。"
    fun blockedButton(seconds: Int) = if (english) "Paused, ${clock(seconds)} left"
        else "已暂停，还剩 ${clock(seconds)}"
    fun blockedHint(seconds: Int) = if (english)
        "Sending and submitting are paused here for ${clock(seconds)}. If the limit is still " +
            "reached after that, you may need to wait about 1 hour in total. Your old password " +
            "still works until the reset succeeds."
        else "本地已暂停发送与提交，还剩 ${clock(seconds)}；之后若仍超限，可能需等待约 1 小时。" +
            "重置成功前，旧密码仍可登录。"

    fun failure(kind: PasswordFailure.Kind): String = when (kind) {
        PasswordFailure.Kind.EMAIL -> if (english) "Enter a valid email address" else "请输入正确的邮箱地址"
        PasswordFailure.Kind.CODE -> if (english) "Enter the 6-digit code from the email"
            else "请输入邮件中的 6 位验证码"
        PasswordFailure.Kind.PASSWORD -> passwordHint
        PasswordFailure.Kind.PASSWORD_REUSED -> if (english)
            "The new password cannot be one you used recently. Please choose a different password."
            else "新密码不能与近期用过的密码相同，请换一个新密码。"
        PasswordFailure.Kind.CONFIRM_MISMATCH -> if (english) "The two new passwords do not match"
            else "两次输入的新密码不一致"
        PasswordFailure.Kind.CODE_MISMATCH -> if (english)
            "That code is not correct. Check the 6-digit code in the newest email and try again; " +
                "please do not submit repeatedly."
            else "验证码不正确：请核对最新一封邮件的 6 位验证码后再试，请勿连续提交。"
        PasswordFailure.Kind.CODE_EXPIRED -> if (english)
            "That code has expired. Please resend and use the code from the newest email."
            else "验证码已过期：请重新发送，并使用最新一封邮件的验证码。"
        PasswordFailure.Kind.WRONG_CURRENT -> if (english) "The current password is not correct"
            else "当前密码不正确"
        PasswordFailure.Kind.RATE_LIMITED -> if (english)
            "Too many attempts: sending and verifying share one limit, and you may need to wait " +
                "about 1 hour. Please do not keep tapping while you wait; your old password " +
                "still works until the reset succeeds."
            else "操作次数过多：发送和验证共用限额，可能需等待约 1 小时。等待期间请勿连续点击；" +
                "重置成功前，旧密码仍可登录。"
        PasswordFailure.Kind.NETWORK -> if (english) "No network. Check your connection and try again."
            else "无网络，请检查连接后重试"
        PasswordFailure.Kind.UNAVAILABLE -> if (english)
            "This could not be completed right now. Please wait a while before trying again, " +
                "and do not tap repeatedly."
            else "暂时无法完成，请稍等一会儿再试，请勿连续点击。"
    }

    private fun clock(seconds: Int): String =
        "%d:%02d".format(seconds / 60, seconds % 60)

    companion object {
        val ZH = PasswordFlowTexts(english = false)
        val EN = PasswordFlowTexts(english = true)
        fun forLanguage(language: String?): PasswordFlowTexts =
            if (language?.lowercase()?.startsWith("zh") == true) ZH else EN
    }
}

internal fun passwordFailureMessage(kind: PasswordFailure.Kind): String =
    PasswordFlowTexts.ZH.failure(kind)

/** Pure request builders so the wire contract is unit-testable offline. */
internal object PasswordRequests {
    fun forgot(email: String): JSONObject = JSONObject()
        .put("ClientId", PortalCognitoConfig.MAIN_CLIENT_ID).put("Username", email)
    fun confirm(email: String, code: String, newPassword: String): JSONObject = JSONObject()
        .put("ClientId", PortalCognitoConfig.MAIN_CLIENT_ID).put("Username", email)
        .put("ConfirmationCode", code).put("Password", newPassword)
    fun change(accessToken: String, current: String, newPassword: String): JSONObject = JSONObject()
        .put("AccessToken", accessToken).put("PreviousPassword", current)
        .put("ProposedPassword", newPassword)
    fun refresh(refreshToken: String): JSONObject = JSONObject()
        .put("AuthFlow", "REFRESH_TOKEN_AUTH").put("ClientId", PortalCognitoConfig.MAIN_CLIENT_ID)
        .put("AuthParameters", JSONObject().put("REFRESH_TOKEN", refreshToken))

    /**
     * Map a Cognito error to a UI-safe kind; server text is used only to
     * classify (e.g. password-history reuse) and is never echoed.
     */
    fun failureKind(type: String, message: String = "", forChange: Boolean = false,
                    forConfirm: Boolean = false): PasswordFailure.Kind = when {
        "CodeMismatch" in type -> PasswordFailure.Kind.CODE_MISMATCH
        "ExpiredCode" in type -> PasswordFailure.Kind.CODE_EXPIRED
        "LimitExceeded" in type || "TooManyRequests" in type ||
            "TooManyFailedAttempts" in type -> PasswordFailure.Kind.RATE_LIMITED
        "PasswordHistoryPolicyViolation" in type -> PasswordFailure.Kind.PASSWORD_REUSED
        "InvalidPassword" in type && isPasswordReuse(message) -> PasswordFailure.Kind.PASSWORD_REUSED
        "InvalidPassword" in type -> PasswordFailure.Kind.PASSWORD
        // Confirm-side anti-enumeration: an unknown account must look exactly
        // like a wrong code, never like "this email is not registered".
        forConfirm && ("UserNotFound" in type || "NotAuthorized" in type) ->
            PasswordFailure.Kind.CODE_MISMATCH
        "NotAuthorized" in type && forChange -> PasswordFailure.Kind.WRONG_CURRENT
        else -> PasswordFailure.Kind.UNAVAILABLE
    }

    private fun isPasswordReuse(message: String): Boolean {
        val text = message.lowercase()
        return "reused" in text || "reuse" in text || "previous password" in text ||
            "password history" in text || "history" in text && "password" in text
    }

    fun isUserNotFound(type: String) = "UserNotFound" in type
}

interface PasswordGateway {
    suspend fun forgot(email: String)
    suspend fun confirm(email: String, code: String, newPassword: String)
    suspend fun change(refreshToken: Secret, current: String, newPassword: String)
}

class HttpsPasswordGateway : PasswordGateway {
    private val client = OkHttpClient.Builder().cookieJar(CookieJar.NO_COOKIES).cache(null)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS).build()

    override suspend fun forgot(email: String) {
        val response = call("ForgotPassword", PasswordRequests.forgot(email), tolerateUserNotFound = true)
        if (response != null && !PasswordRequests.isUserNotFound(response.optString("__type")))
            throw PasswordFailure(PasswordRequests.failureKind(
                response.optString("__type"), response.optString("message")))
    }
    override suspend fun confirm(email: String, code: String, newPassword: String) {
        call("ConfirmForgotPassword", PasswordRequests.confirm(email, code, newPassword), forConfirm = true)
    }
    override suspend fun change(refreshToken: Secret, current: String, newPassword: String) {
        val refreshed = call("InitiateAuth", PasswordRequests.refresh(refreshToken.value))
        val access = refreshed?.optJSONObject("AuthenticationResult")?.optString("AccessToken").orEmpty()
        if (access.isBlank()) throw PasswordFailure(PasswordFailure.Kind.UNAVAILABLE)
        call("ChangePassword", PasswordRequests.change(access, current, newPassword), forChange = true)
    }

    /** Returns the parsed body on success (or a tolerated error body); throws otherwise. */
    private suspend fun call(action: String, body: JSONObject, forChange: Boolean = false,
                             forConfirm: Boolean = false,
                             tolerateUserNotFound: Boolean = false): JSONObject? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(PortalCognitoConfig.ENDPOINT)
            .header("Content-Type", "application/x-amz-json-1.1")
            .header("X-Amz-Target", "AWSCognitoIdentityProviderService.$action")
            .header("Cache-Control", "no-store")
            .post(body.toString().toRequestBody("application/x-amz-json-1.1".toMediaType())).build()
        try {
            client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (text.length > 65536) throw PasswordFailure(PasswordFailure.Kind.UNAVAILABLE)
                val parsed = try { JSONObject(text) } catch (_: Exception) { JSONObject() }
                if (response.isSuccessful) return@use parsed
                if (tolerateUserNotFound && PasswordRequests.isUserNotFound(parsed.optString("__type")))
                    return@use parsed
                throw PasswordFailure(PasswordRequests.failureKind(
                    parsed.optString("__type"), parsed.optString("message"), forChange, forConfirm))
            }
        } catch (_: IOException) { throw PasswordFailure(PasswordFailure.Kind.NETWORK) }
    }
}

/** Validates with the registration rules; translates to password kinds. */
internal object PasswordRules {
    fun email(value: String): String = try { RegistrationRules.email(value) }
        catch (_: RegistrationFailure) { throw PasswordFailure(PasswordFailure.Kind.EMAIL) }
    fun code(value: String): String = try { RegistrationRules.code(value) }
        catch (_: RegistrationFailure) { throw PasswordFailure(PasswordFailure.Kind.CODE) }
    fun newPassword(value: String, confirm: String): String {
        val normalized = try { RegistrationRules.password(value) }
            catch (_: RegistrationFailure) { throw PasswordFailure(PasswordFailure.Kind.PASSWORD) }
        if (normalizedLoginPassword(confirm) != normalized)
            throw PasswordFailure(PasswordFailure.Kind.CONFIRM_MISMATCH)
        return normalized
    }
}

/** Deadlines for one email; [emailHash] is a SHA-256 of the normalized email. */
internal data class PasswordResetGuard(
    val sendAvailableAtMillis: Long = 0L,
    val blockedUntilMillis: Long = 0L,
    val lastSentAtMillis: Long = 0L,
    val resetCompletedAtMillis: Long = 0L,
)

internal interface PasswordResetGuardStore {
    fun load(emailHash: String): PasswordResetGuard?
    fun save(emailHash: String, guard: PasswordResetGuard)
}

internal class MemoryPasswordResetGuardStore : PasswordResetGuardStore {
    private val entries = mutableMapOf<String, PasswordResetGuard>()
    override fun load(emailHash: String): PasswordResetGuard? = entries[emailHash]
    override fun save(emailHash: String, guard: PasswordResetGuard) { entries[emailHash] = guard }
}

/** Persists only the email hash and deadlines; expired entries are pruned on save. */
internal class SharedPrefsPasswordResetGuardStore(context: Context) : PasswordResetGuardStore {
    private val prefs = context.applicationContext
        .getSharedPreferences("forgot_password_guard", Context.MODE_PRIVATE)

    override fun load(emailHash: String): PasswordResetGuard? {
        val guard = PasswordResetGuard(
            sendAvailableAtMillis = prefs.getLong("send_$emailHash", 0L),
            blockedUntilMillis = prefs.getLong("blocked_$emailHash", 0L),
            lastSentAtMillis = prefs.getLong("sent_$emailHash", 0L),
            resetCompletedAtMillis = prefs.getLong("done_$emailHash", 0L),
        )
        return if (guard == PasswordResetGuard()) null else guard
    }

    override fun save(emailHash: String, guard: PasswordResetGuard) {
        val now = System.currentTimeMillis()
        val editor = prefs.edit()
        for (key in prefs.all.keys) {
            val value = prefs.getLong(key, 0L)
            val expired = when {
                key.startsWith("send_") || key.startsWith("blocked_") -> value in 1..now
                // sent_/done_ are event timestamps, kept a day for the
                // completed-reset check; they are not deadlines.
                else -> value in 1..(now - 24 * 60 * 60_000L)
            }
            if (expired) editor.remove(key)
        }
        editor.putLong("send_$emailHash", guard.sendAvailableAtMillis)
            .putLong("blocked_$emailHash", guard.blockedUntilMillis)
            .putLong("sent_$emailHash", guard.lastSentAtMillis)
            .putLong("done_$emailHash", guard.resetCompletedAtMillis)
            .commit()
    }
}

internal fun passwordResetEmailHash(normalizedEmail: String): String =
    MessageDigest.getInstance("SHA-256").digest(normalizedEmail.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

internal const val PASSWORD_SEND_COOLDOWN_MILLIS = 60_000L
internal const val PASSWORD_RATE_LIMIT_BLOCK_MILLIS = 15 * 60_000L

/** UI state for both flows; actions are injected so tests use a fake. */
internal class PasswordFlowController(
    private val scope: CoroutineScope,
    private val forgotAction: suspend (String) -> Unit,
    private val confirmAction: suspend (String, String, String) -> Unit,
    private val changeAction: suspend (String, String) -> Unit,
    private val guardStore: PasswordResetGuardStore = MemoryPasswordResetGuardStore(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
    val texts: PasswordFlowTexts = PasswordFlowTexts.ZH,
) {
    var email by mutableStateOf("")
    var code by mutableStateOf("")
    var newPassword by mutableStateOf("")
    var confirmPassword by mutableStateOf("")
    var currentPassword by mutableStateOf("")
    var codeSent by mutableStateOf(false); private set
    var busy by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    var notice by mutableStateOf<String?>(null); private set
    var done by mutableStateOf(false); private set
    /** Seconds until resending is allowed again for the current email. */
    var sendCooldownSeconds by mutableStateOf(0); private set
    /** Seconds left in the local pause after a rate-limit answer. */
    var blockedSeconds by mutableStateOf(0); private set
    /** Guard deadlines for the current email; the panel ticker keys on these
     *  so a newly imposed/extended pause restarts the countdown effect. */
    var sendAvailableAtMillis by mutableStateOf(0L); private set
    var blockedUntilMillis by mutableStateOf(0L); private set

    val canSend: Boolean get() = !busy && !done && sendCooldownSeconds == 0 && blockedSeconds == 0
    val canConfirm: Boolean get() = !busy && !done && blockedSeconds == 0

    /** Email whose in-flight forgot/confirm a rate-limit answer would pause. */
    private var guardEmail: String? = null
    /** Normalized email the visible code fields/notice belong to. */
    private var contextEmail: String? = null

    fun updateEmail(value: String) {
        email = value
        refreshGuard()
    }

    /** Recompute countdowns for the current email; called by the panel ticker. */
    fun refreshGuard() {
        val target = try { PasswordRules.email(email) } catch (_: PasswordFailure) { null }
        if (target == null) {
            sendCooldownSeconds = 0; blockedSeconds = 0
            sendAvailableAtMillis = 0L; blockedUntilMillis = 0L; return
        }
        if (contextEmail != null && target != contextEmail) {
            // Switching email isolates the flow: a code sent to the old email
            // must never be submittable against the new one (that would burn
            // the new account's shared allowance on a guaranteed mismatch).
            codeSent = false; notice = null; error = null
            code = ""; newPassword = ""; confirmPassword = ""
        }
        contextEmail = target
        applyGuard(target)
    }

    private fun applyGuard(target: String) {
        val guard = guardStore.load(passwordResetEmailHash(target))
        val now = nowMillis()
        sendAvailableAtMillis = guard?.sendAvailableAtMillis ?: 0L
        blockedUntilMillis = guard?.blockedUntilMillis ?: 0L
        sendCooldownSeconds = remainingSeconds(sendAvailableAtMillis, now)
        blockedSeconds = remainingSeconds(blockedUntilMillis, now)
        // A live cooldown/block means a code was already sent for this email,
        // so after page/process recreation the code fields come back too —
        // unless that code already completed a reset, in which case reopening
        // during the cooldown must not resurrect the code fields.
        val completedSinceSend = guard != null && guard.lastSentAtMillis > 0L &&
            guard.resetCompletedAtMillis >= guard.lastSentAtMillis
        if ((sendCooldownSeconds > 0 || blockedSeconds > 0) && !done && !completedSinceSend)
            codeSent = true
    }

    private fun remainingSeconds(deadlineMillis: Long, now: Long): Int =
        if (deadlineMillis <= now) 0 else ((deadlineMillis - now + 999) / 1000).toInt()

    private fun saveGuard(target: String, sendAvailableAt: Long? = null, blockedUntil: Long? = null,
                          lastSentAt: Long? = null, resetCompletedAt: Long? = null) {
        val hash = passwordResetEmailHash(target)
        val existing = guardStore.load(hash) ?: PasswordResetGuard()
        guardStore.save(hash, PasswordResetGuard(
            sendAvailableAtMillis = maxOf(existing.sendAvailableAtMillis, sendAvailableAt ?: 0L),
            blockedUntilMillis = maxOf(existing.blockedUntilMillis, blockedUntil ?: 0L),
            lastSentAtMillis = maxOf(existing.lastSentAtMillis, lastSentAt ?: 0L),
            resetCompletedAtMillis = maxOf(existing.resetCompletedAtMillis, resetCompletedAt ?: 0L),
        ))
        contextEmail = target
        applyGuard(target)
    }

    fun sendCode() = run {
        val target = PasswordRules.email(email); email = target; guardEmail = target
        contextEmail = target; applyGuard(target)
        if (blockedSeconds > 0) {
            error = texts.failure(PasswordFailure.Kind.RATE_LIMITED); return@run
        }
        if (sendCooldownSeconds > 0) {
            error = texts.cooldownError(sendCooldownSeconds); return@run
        }
        forgotAction(target); codeSent = true
        val sentAt = nowMillis()
        saveGuard(target, sendAvailableAt = sentAt + PASSWORD_SEND_COOLDOWN_MILLIS, lastSentAt = sentAt)
        notice = texts.sentNotice
    }

    fun confirmReset() = run {
        val target = PasswordRules.email(email); email = target; guardEmail = target
        contextEmail = target; applyGuard(target)
        if (blockedSeconds > 0) {
            error = texts.failure(PasswordFailure.Kind.RATE_LIMITED); return@run
        }
        val submittedCode = PasswordRules.code(code)
        val submittedNew = PasswordRules.newPassword(newPassword, confirmPassword)
        // Keep the typed code/passwords until success: a failed submit must
        // not force retyping (and retyping invites more attempts).
        confirmAction(target, submittedCode, submittedNew)
        code = ""; newPassword = ""; confirmPassword = ""
        codeSent = false
        saveGuard(target, resetCompletedAt = nowMillis())
        done = true; notice = texts.resetDone
    }

    fun change() = run(rateLimitedMessage = texts.changeRateLimited) {
        val submittedCurrent = normalizedLoginPassword(currentPassword)
        if (submittedCurrent.isEmpty()) throw PasswordFailure(PasswordFailure.Kind.WRONG_CURRENT)
        val submittedNew = PasswordRules.newPassword(newPassword, confirmPassword)
        changeAction(submittedCurrent, submittedNew)
        currentPassword = ""; newPassword = ""; confirmPassword = ""
        done = true; notice = texts.changeDone
    }

    fun reset() {
        code = ""; newPassword = ""; confirmPassword = ""; currentPassword = ""
        codeSent = false; error = null; notice = null; done = false
        // The guard is deliberately not cleared: reopening the page must not
        // reset the cooldown or the rate-limit pause.
        refreshGuard()
    }

    private fun run(rateLimitedMessage: String? = null, action: suspend () -> Unit) {
        if (busy) return
        busy = true; error = null; notice = null
        guardEmail = null
        scope.launch {
            try { action() }
            catch (failure: PasswordFailure) {
                if (failure.kind == PasswordFailure.Kind.RATE_LIMITED) {
                    guardEmail?.let { target ->
                        saveGuard(target, blockedUntil = nowMillis() + PASSWORD_RATE_LIMIT_BLOCK_MILLIS)
                    }
                }
                error = if (failure.kind == PasswordFailure.Kind.RATE_LIMITED &&
                        rateLimitedMessage != null) rateLimitedMessage
                    else texts.failure(failure.kind)
            }
            catch (_: PortalFailure) { error = texts.failure(PasswordFailure.Kind.UNAVAILABLE) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = texts.failure(PasswordFailure.Kind.UNAVAILABLE) }
            finally { busy = false; guardEmail = null }
        }
    }
}

@Composable
internal fun rememberPasswordFlowTexts(): PasswordFlowTexts {
    val language = LocalConfiguration.current.locales[0]?.language
    return remember(language) { PasswordFlowTexts.forLanguage(language) }
}

@Composable
internal fun rememberPasswordResetGuardStore(): PasswordResetGuardStore {
    val context = LocalContext.current
    return remember(context) { SharedPrefsPasswordResetGuardStore(context) }
}

/** Always-visible helper text under a field; plain text so screen readers reach it.
 *  Never a live region: countdown hints must not be re-announced every second. */
@Composable
private fun FieldHint(text: String, tag: String) {
    Text(text, color = Brand.Muted, style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.fillMaxWidth().testTag(tag)
            .semantics { liveRegion = LiveRegionMode.None })
}

/** Countdown button labels; pure so the blocked/cooldown choice is unit-testable. */
internal fun sendButtonLabel(texts: PasswordFlowTexts, cooldownSeconds: Int, blockedSeconds: Int): String = when {
    blockedSeconds > 0 -> texts.blockedButton(blockedSeconds)
    cooldownSeconds > 0 -> texts.sendIn(cooldownSeconds)
    else -> texts.send
}

internal fun resendButtonLabel(texts: PasswordFlowTexts, cooldownSeconds: Int, blockedSeconds: Int): String = when {
    blockedSeconds > 0 -> texts.blockedButton(blockedSeconds)
    cooldownSeconds > 0 -> texts.resendIn(cooldownSeconds)
    else -> texts.resend
}

/** Stable screen-reader description for a countdown button, or null when idle.
 *  Keeps the per-second value out of announcements; the blocked hint text
 *  still carries the remaining time for anyone who navigates to it. */
internal fun countdownDescription(texts: PasswordFlowTexts, cooldownSeconds: Int,
                                  blockedSeconds: Int): String? = when {
    blockedSeconds > 0 -> texts.blockedDescription
    cooldownSeconds > 0 -> texts.cooldownDescription
    else -> null
}

@Composable
internal fun ForgotPasswordPanel(flow: PasswordFlowController, onBack: () -> Unit) {
    val texts = flow.texts
    // Restore countdowns after recreation, then tick only while one is live.
    // The tick count is bounded by the remaining time so the effect always
    // terminates even if the clock does not advance (e.g. under test).
    LaunchedEffect(flow, flow.email) { flow.refreshGuard() }
    val guardActive = flow.sendCooldownSeconds > 0 || flow.blockedSeconds > 0
    // Key on the deadlines themselves: submitting during the cooldown can
    // impose a 15-minute block, and the ticker must restart for the longer
    // deadline instead of freezing when the original cooldown ticks run out.
    LaunchedEffect(flow, flow.email, flow.sendAvailableAtMillis, flow.blockedUntilMillis) {
        if (guardActive) {
            val ticks = maxOf(flow.sendCooldownSeconds, flow.blockedSeconds) * 2 + 4
            repeat(ticks) {
                delay(500)
                flow.refreshGuard()
                if (flow.sendCooldownSeconds == 0 && flow.blockedSeconds == 0) return@LaunchedEffect
            }
        }
    }
    Column(Modifier.fillMaxWidth().testTag("forgot-password-panel"),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(texts.title, style = MaterialTheme.typography.headlineSmall)
        Text(texts.intro, color = Brand.Muted, style = MaterialTheme.typography.bodyMedium)
        CompactLoginField(flow.email, flow::updateEmail, texts.emailLabel, "forgot-email",
            enabled = !flow.busy && !flow.done, keyboardType = KeyboardType.Email)
        FieldHint(texts.emailHint, "forgot-email-hint")
        if (!flow.codeSent) {
            val sendDescription = countdownDescription(
                texts, flow.sendCooldownSeconds, flow.blockedSeconds)
            BrandButton(
                sendButtonLabel(texts, flow.sendCooldownSeconds, flow.blockedSeconds),
                flow::sendCode,
                enabled = flow.canSend && flow.email.isNotBlank(),
                modifier = Modifier.testTag("forgot-send").semantics {
                    liveRegion = LiveRegionMode.None
                    if (sendDescription != null) contentDescription = sendDescription
                })
        } else if (!flow.done) {
            CompactLoginField(flow.code, { flow.code = it }, texts.codeLabel, "forgot-code",
                enabled = !flow.busy, keyboardType = KeyboardType.NumberPassword)
            FieldHint(texts.codeHint, "forgot-code-hint")
            CompactLoginField(flow.newPassword, { flow.newPassword = it }, texts.newPasswordLabel,
                "forgot-new-password", enabled = !flow.busy,
                keyboardType = KeyboardType.Password, password = true)
            FieldHint(texts.passwordHint, "forgot-password-hint")
            CompactLoginField(flow.confirmPassword, { flow.confirmPassword = it },
                texts.confirmPasswordLabel, "forgot-confirm-password", enabled = !flow.busy,
                keyboardType = KeyboardType.Password, password = true)
            val blockedDescription = countdownDescription(texts, 0, flow.blockedSeconds)
            BrandButton(
                if (flow.blockedSeconds > 0) texts.blockedButton(flow.blockedSeconds) else texts.reset,
                flow::confirmReset, enabled = flow.canConfirm,
                modifier = Modifier.testTag("forgot-confirm").semantics {
                    liveRegion = LiveRegionMode.None
                    if (blockedDescription != null) contentDescription = blockedDescription
                })
            val resendDescription = countdownDescription(
                texts, flow.sendCooldownSeconds, flow.blockedSeconds)
            TextButton(onClick = flow::sendCode, enabled = flow.canSend,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("forgot-resend")
                    .semantics {
                        liveRegion = LiveRegionMode.None
                        if (resendDescription != null) contentDescription = resendDescription
                    }) {
                Text(resendButtonLabel(texts, flow.sendCooldownSeconds, flow.blockedSeconds)) }
        }
        if (flow.blockedSeconds > 0 && !flow.done)
            FieldHint(texts.blockedHint(flow.blockedSeconds), "forgot-blocked-hint")
        PasswordFlowStatus(flow)
        TextButton(onClick = onBack, enabled = !flow.busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("forgot-back")) {
            Text(if (flow.done) texts.backToLogin else texts.cancel) }
    }
}

@Composable
internal fun ChangePasswordPanel(flow: PasswordFlowController, onClose: () -> Unit) {
    val texts = flow.texts
    Column(Modifier.fillMaxWidth().testTag("change-password-panel"),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(texts.changeTitle, style = MaterialTheme.typography.titleMedium)
        if (!flow.done) {
            CompactLoginField(flow.currentPassword, { flow.currentPassword = it },
                texts.currentPasswordLabel, "change-current-password", enabled = !flow.busy,
                keyboardType = KeyboardType.Password, password = true)
            CompactLoginField(flow.newPassword, { flow.newPassword = it }, texts.newPasswordLabel,
                "change-new-password", enabled = !flow.busy,
                keyboardType = KeyboardType.Password, password = true)
            FieldHint(texts.passwordHint, "change-password-hint")
            CompactLoginField(flow.confirmPassword, { flow.confirmPassword = it },
                texts.confirmPasswordLabel, "change-confirm-password", enabled = !flow.busy,
                keyboardType = KeyboardType.Password, password = true)
            BrandButton(texts.changeConfirm, flow::change, enabled = !flow.busy,
                modifier = Modifier.testTag("change-confirm"))
        }
        PasswordFlowStatus(flow)
        TextButton(onClick = onClose, enabled = !flow.busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("change-close")) {
            Text(if (flow.done) texts.done else texts.cancel) }
    }
}

@Composable
private fun PasswordFlowStatus(flow: PasswordFlowController) {
    flow.error?.let { Text(it, color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.testTag("password-flow-error")
            .semantics { liveRegion = LiveRegionMode.Polite }) }
    flow.notice?.let { Text(it, color = Brand.Muted, style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.testTag("password-flow-notice")
            .semantics { liveRegion = LiveRegionMode.Polite }) }
}
