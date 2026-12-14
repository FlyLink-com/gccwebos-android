package com.gccwebos.android.portal

import com.gccwebos.android.BuildConfig

/**
 * The only path from app code to logcat. [i]/[w]/[lazy] are debug-only: release builds never
 * format or write them. [releaseDiag] is the single release-visible exception, for fixed
 * phase/enum diagnostic marks only. Every line goes through [SensitiveLogRedaction] first, so a
 * call site cannot leak a subscription URL, token or payment link by mistake. A logging failure
 * never reaches the caller.
 */
internal object DebugLog {
    @Volatile var enabled: Boolean = BuildConfig.DEBUG
    @Volatile var writer: (tag: String, line: String) -> Unit = { tag, line -> android.util.Log.i(tag, line) }
    @Volatile var warnWriter: (tag: String, line: String) -> Unit = { tag, line -> android.util.Log.w(tag, line) }

    fun i(tag: String, line: String) { if (enabled) emit(writer, tag, line) }

    /** Release-visible GCCDiag mark; callers must pass fixed phase/enum text only. Still redacted. */
    fun releaseDiag(line: String) { emit(writer, "GCCDiag", line) }
    fun w(tag: String, line: String) { if (enabled) emit(warnWriter, tag, line) }

    /** Builds the text only when logging is enabled. */
    inline fun lazy(tag: String, text: () -> String) { if (enabled) i(tag, text()) }

    private fun emit(out: (String, String) -> Unit, tag: String, line: String) {
        runCatching { out(tag, SensitiveLogRedaction.redact(line)) }
    }
}
