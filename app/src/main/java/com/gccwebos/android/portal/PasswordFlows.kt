package com.gccwebos.android.portal

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.gccwebos.android.design.Brand
import com.gccwebos.android.design.BrandButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Forgot-password (email code) and signed-in change-password, against the
 * same production Cognito pool/client as login (see CognitoAuth.kt).
 * ForgotPassword/ConfirmForgotPassword are unauthenticated; ChangePassword
 * needs a fresh access token, minted here from the session's refresh token
 * and never persisted. Passwords/codes live only in memory and are wiped
 * on submit. No account-existence signal: UserNotFound on forgot is
 * reported exactly like success.
 */
internal class PasswordFailure(val kind: Kind) : Exception(kind.name) {
    enum class Kind { EMAIL, CODE, PASSWORD, CONFIRM_MISMATCH, CODE_MISMATCH, CODE_EXPIRED,
        WRONG_CURRENT, RATE_LIMITED, NETWORK, UNAVAILABLE }
}

internal fun passwordFailureMessage(kind: PasswordFailure.Kind): String = when (kind) {
    PasswordFailure.Kind.EMAIL -> "请输入正确的邮箱地址"
    PasswordFailure.Kind.CODE -> "请输入邮件中的 6 位验证码"
    PasswordFailure.Kind.PASSWORD -> "新密码需 8–160 位，含大写字母、数字和符号"
    PasswordFailure.Kind.CONFIRM_MISMATCH -> "两次输入的新密码不一致"
    PasswordFailure.Kind.CODE_MISMATCH -> "验证码不正确，请核对后重试"
    PasswordFailure.Kind.CODE_EXPIRED -> "验证码已过期，请重新发送"
    PasswordFailure.Kind.WRONG_CURRENT -> "当前密码不正确"
    PasswordFailure.Kind.RATE_LIMITED -> "操作太频繁，请稍后再试"
    PasswordFailure.Kind.NETWORK -> "无网络，请检查连接后重试"
    PasswordFailure.Kind.UNAVAILABLE -> "暂时无法完成，请稍后再试"
}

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

    /** Map a Cognito error body to a UI-safe kind; never echoes server text. */
    fun failureKind(type: String, forChange: Boolean = false): PasswordFailure.Kind = when {
        "CodeMismatch" in type -> PasswordFailure.Kind.CODE_MISMATCH
        "ExpiredCode" in type -> PasswordFailure.Kind.CODE_EXPIRED
        "InvalidPassword" in type -> PasswordFailure.Kind.PASSWORD
        "TooManyRequests" in type || "LimitExceeded" in type -> PasswordFailure.Kind.RATE_LIMITED
        "NotAuthorized" in type && forChange -> PasswordFailure.Kind.WRONG_CURRENT
        else -> PasswordFailure.Kind.UNAVAILABLE
    }
    fun isUserNotFound(type: String) = "UserNotFound" in type
}

internal interface PasswordGateway {
    suspend fun forgot(email: String)
    suspend fun confirm(email: String, code: String, newPassword: String)
    suspend fun change(refreshToken: Secret, current: String, newPassword: String)
}

internal class HttpsPasswordGateway : PasswordGateway {
    private val client = OkHttpClient.Builder().cookieJar(CookieJar.NO_COOKIES).cache(null)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS).build()

    override suspend fun forgot(email: String) {
        val response = call("ForgotPassword", PasswordRequests.forgot(email), tolerateUserNotFound = true)
        if (response != null && !PasswordRequests.isUserNotFound(response.optString("__type")))
            throw PasswordFailure(PasswordRequests.failureKind(response.optString("__type")))
    }
    override suspend fun confirm(email: String, code: String, newPassword: String) {
        call("ConfirmForgotPassword", PasswordRequests.confirm(email, code, newPassword))
    }
    override suspend fun change(refreshToken: Secret, current: String, newPassword: String) {
        val refreshed = call("InitiateAuth", PasswordRequests.refresh(refreshToken.value))
        val access = refreshed?.optJSONObject("AuthenticationResult")?.optString("AccessToken").orEmpty()
        if (access.isBlank()) throw PasswordFailure(PasswordFailure.Kind.UNAVAILABLE)
        call("ChangePassword", PasswordRequests.change(access, current, newPassword), forChange = true)
    }

    /** Returns the parsed body on success (or a tolerated error body); throws otherwise. */
    private suspend fun call(action: String, body: JSONObject, forChange: Boolean = false,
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
                throw PasswordFailure(PasswordRequests.failureKind(parsed.optString("__type"), forChange))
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

/** UI state for both flows; actions are injected so tests use a fake. */
internal class PasswordFlowController(
    private val scope: CoroutineScope,
    private val forgotAction: suspend (String) -> Unit,
    private val confirmAction: suspend (String, String, String) -> Unit,
    private val changeAction: suspend (String, String) -> Unit,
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

    fun sendCode() = run {
        val target = PasswordRules.email(email); email = target
        forgotAction(target); codeSent = true
        notice = "如果该邮箱已注册，验证码已发送到邮箱"
    }
    fun confirmReset() = run {
        val target = PasswordRules.email(email)
        val submittedCode = PasswordRules.code(code)
        val submittedNew = PasswordRules.newPassword(newPassword, confirmPassword)
        code = ""; newPassword = ""; confirmPassword = ""
        confirmAction(target, submittedCode, submittedNew)
        done = true; notice = "密码已重置，请用新密码登录"
    }
    fun change() = run {
        val submittedCurrent = normalizedLoginPassword(currentPassword)
        if (submittedCurrent.isEmpty()) throw PasswordFailure(PasswordFailure.Kind.WRONG_CURRENT)
        val submittedNew = PasswordRules.newPassword(newPassword, confirmPassword)
        currentPassword = ""; newPassword = ""; confirmPassword = ""
        changeAction(submittedCurrent, submittedNew)
        done = true; notice = "密码已修改"
    }
    fun reset() {
        code = ""; newPassword = ""; confirmPassword = ""; currentPassword = ""
        codeSent = false; error = null; notice = null; done = false
    }
    private fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true; error = null; notice = null
        scope.launch {
            try { action() }
            catch (failure: PasswordFailure) { error = passwordFailureMessage(failure.kind) }
            catch (_: PortalFailure) { error = passwordFailureMessage(PasswordFailure.Kind.UNAVAILABLE) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = passwordFailureMessage(PasswordFailure.Kind.UNAVAILABLE) }
            finally { busy = false }
        }
    }
}

@Composable
internal fun ForgotPasswordPanel(flow: PasswordFlowController, onBack: () -> Unit) {
    Column(Modifier.fillMaxWidth().testTag("forgot-password-panel"),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("忘记密码", style = MaterialTheme.typography.headlineSmall)
        Text("输入注册邮箱，我们会发送 6 位验证码。", color = Brand.Muted,
            style = MaterialTheme.typography.bodyMedium)
        CompactLoginField(flow.email, { flow.email = it }, "邮箱", "forgot-email",
            enabled = !flow.busy && !flow.done, keyboardType = KeyboardType.Email)
        if (!flow.codeSent) {
            BrandButton("发送验证码", flow::sendCode,
                enabled = !flow.busy && flow.email.isNotBlank(),
                modifier = Modifier.testTag("forgot-send"))
        } else if (!flow.done) {
            CompactLoginField(flow.code, { flow.code = it }, "邮箱验证码", "forgot-code",
                enabled = !flow.busy, keyboardType = KeyboardType.NumberPassword)
            CompactLoginField(flow.newPassword, { flow.newPassword = it }, "新密码", "forgot-new-password",
                enabled = !flow.busy, keyboardType = KeyboardType.Password, password = true)
            CompactLoginField(flow.confirmPassword, { flow.confirmPassword = it }, "确认新密码",
                "forgot-confirm-password", enabled = !flow.busy,
                keyboardType = KeyboardType.Password, password = true)
            BrandButton("重置密码", flow::confirmReset, enabled = !flow.busy,
                modifier = Modifier.testTag("forgot-confirm"))
            TextButton(onClick = flow::sendCode, enabled = !flow.busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("forgot-resend")) {
                Text("重新发送验证码") }
        }
        PasswordFlowStatus(flow)
        TextButton(onClick = onBack, enabled = !flow.busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("forgot-back")) {
            Text(if (flow.done) "返回登录" else "取消") }
    }
}

@Composable
internal fun ChangePasswordPanel(flow: PasswordFlowController, onClose: () -> Unit) {
    Column(Modifier.fillMaxWidth().testTag("change-password-panel"),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("修改密码", style = MaterialTheme.typography.titleMedium)
        if (!flow.done) {
            CompactLoginField(flow.currentPassword, { flow.currentPassword = it }, "当前密码",
                "change-current-password", enabled = !flow.busy,
                keyboardType = KeyboardType.Password, password = true)
            CompactLoginField(flow.newPassword, { flow.newPassword = it }, "新密码", "change-new-password",
                enabled = !flow.busy, keyboardType = KeyboardType.Password, password = true)
            CompactLoginField(flow.confirmPassword, { flow.confirmPassword = it }, "确认新密码",
                "change-confirm-password", enabled = !flow.busy,
                keyboardType = KeyboardType.Password, password = true)
            BrandButton("确认修改", flow::change, enabled = !flow.busy,
                modifier = Modifier.testTag("change-confirm"))
        }
        PasswordFlowStatus(flow)
        TextButton(onClick = onClose, enabled = !flow.busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("change-close")) {
            Text(if (flow.done) "完成" else "取消") }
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
