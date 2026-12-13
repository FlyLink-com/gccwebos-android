package com.gccwebos.android.portal

/**
 * Timing/failure marks for the connection-preparation and configuration-import paths. Marks carry
 * only a fixed phase name, an enum/class name and, for spans, a millisecond duration; never a URL,
 * hostname, address, credential or configuration byte. As defense in depth, every line is passed
 * through [SensitiveLogRedaction] before the sink.
 *
 * Debug builds log every mark on GCCPrep. Release builds log only [releaseVisible] marks on
 * GCCDiag: the connect-path phases and failure subclasses a support log needs to tell a download
 * failure from a projection, lease, DNS or staleness rejection. Response summaries (byte counts,
 * media types) and lock-wait thread names stay debug-only.
 */
internal object PrepTrace {
    @Volatile var sink: ((String) -> Unit)? = null
    fun mark(phase: String) { sink?.invoke(SensitiveLogRedaction.redact(phase)) }

    /** Builds the text only when a sink is installed, so sinkless builds never format it. */
    inline fun markLazy(text: () -> String) { sink?.invoke(SensitiveLogRedaction.redact(text())) }

    /** Runs [block]; with a sink installed it also records "<phase>-begin" and "<phase>-end +N ms". */
    inline fun <T> span(phase: String, block: () -> T): T {
        val out = sink ?: return block()
        out(SensitiveLogRedaction.redact("$phase-begin"))
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            out(SensitiveLogRedaction.redact("$phase-end +${(System.nanoTime() - start) / 1_000_000} ms"))
        }
    }

    /** Takes [lock] and, with a sink installed, records how long this thread waited for it (only waits of 16 ms or more). */
    inline fun <T> lockWait(phase: String, lock: Any, block: () -> T): T {
        val out = sink ?: return synchronized(lock) { block() }
        val start = System.nanoTime()
        return synchronized(lock) {
            val waited = (System.nanoTime() - start) / 1_000_000
            if (waited >= 16) out(SensitiveLogRedaction.redact("$phase-lock-wait +$waited ms thread=${Thread.currentThread().name}"))
            block()
        }
    }

    private val releasePrefixes = listOf(
        "prepare-", "refresh-", "address-", "read-result", "read-hedge-start",
        "import-reject", "gateway-fail")

    /** True when [line] may be logged by a release build: fixed phase/enum text only. */
    fun releaseVisible(line: String): Boolean =
        releasePrefixes.any { line.startsWith(it) } && !line.contains("lock-wait")
}
