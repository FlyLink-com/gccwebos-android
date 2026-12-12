package com.gccwebos.android.portal

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.gccwebos.android.core.ConnectionSelection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Owns only a local-config read. It never owns authentication, permission or a tunnel task. */
internal class NodeSelectionController(private val manager: LocalSubscriptionManager,
    private val scope: CoroutineScope, private val authGeneration: () -> Long,
    private val allowed: () -> Boolean = { true },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Upper bound for one node-list refresh; a hung read ends as a recoverable error instead of endless loading. */
    private val refreshTimeoutMillis: Long = RefreshTimeoutMillis,
    private val onSnapshot: (LocalSubscriptionSnapshot) -> Unit = {}) {
    companion object {
        const val RefreshTimeoutMillis = 45_000L
        const val RefreshTimeoutMessage = "加载节点超时，请检查网络后重试"
        const val RefreshFailedMessage = "加载节点失败，请重试"
    }
    var snapshot by mutableStateOf(NodeSelectionSnapshot(LocalSubscriptionStatus.MISSING))
        private set
    var busy by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    private var generation = 0L
    private var accountGeneration = authGeneration()
    private var task: Job? = null
    private var localReadOnly = false

    fun sync() {
        if (accountGeneration != authGeneration()) invalidate()
        if (!busy) snapshot = manager.nodeSelectionSnapshot()
    }
    /** Presentation only; selection and connection still perform their full capability checks. */
    fun expireIfNeeded() {
        if (accountGeneration != authGeneration()) invalidate()
        if (!busy) snapshot = manager.nodeSelectionDisplaySnapshot()
    }
    /** A healthy page visit reads local authority once on IO, without a subscription request. */
    fun refreshIfNeeded(canRefresh: () -> Boolean = { true }) {
        if (!allowed() || busy || !canRefresh()) return
        if (accountGeneration != authGeneration()) invalidate()
        val request = ++generation
        val account = authGeneration()
        busy = true; message = null; localReadOnly = true
        task = scope.launch {
            var needsRefresh = false
            try {
                withContext(ioDispatcher) { manager.nodeSelectionSnapshot() }
                coroutineContext.ensureActive()
                if (request != generation || account != authGeneration() || !allowed() || !canRefresh()) return@launch
                // Re-read only the in-memory registry after the suspension: a source/clear operation
                // may have superseded the IO result. Cached handles never become new authority here.
                snapshot = manager.nodeSelectionDisplaySnapshot()
                val local = manager.snapshot()
                onSnapshot(local.copy(status = snapshot.status))
                needsRefresh = snapshot.status != LocalSubscriptionStatus.STORAGE_ERROR &&
                    (snapshot.status != LocalSubscriptionStatus.READY || snapshot.choices.isEmpty())
            } finally { if (request == generation) { busy = false; localReadOnly = false } }
            if (needsRefresh && request == generation && account == authGeneration() && allowed() && canRefresh()) refresh()
        }
    }
    fun refresh() {
        if (!allowed()) return
        if (accountGeneration != authGeneration()) invalidate()
        val request = ++generation
        val account = authGeneration()
        manager.invalidatePending()
        task?.cancel()
        busy = true; message = null; localReadOnly = false
        task = scope.launch {
            try {
                val value = kotlinx.coroutines.withTimeout(refreshTimeoutMillis) { manager.refresh() }
                coroutineContext.ensureActive()
                if (request != generation || account != authGeneration()) return@launch
                val previous = snapshot.selected
                snapshot = manager.nodeSelectionSnapshot()
                onSnapshot(value)
                if (previous != null && snapshot.selected == null && snapshot.status == LocalSubscriptionStatus.READY)
                    message = "配置已变化，请重新选择节点。"
            } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                if (request == generation) { manager.invalidatePending(); message = RefreshTimeoutMessage }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                // Never let a refresh failure escape the page scope; the list stays recoverable via 重试.
                if (request == generation) message = RefreshFailedMessage
            }
            finally { if (request == generation) busy = false }
        }
    }
    fun select(selection: ConnectionSelection): Boolean {
        if (busy || !allowed()) return false
        if (accountGeneration != authGeneration()) { invalidate(); return false }
        val accepted = manager.selectNode(selection)
        snapshot = manager.nodeSelectionSnapshot()
        // Permanent trace: the READY-path tap goes through select() directly, so
        // without this line a successful tap leaves no logcat trace at all.
        // Guarded: unit tests run on the JVM where android.util.Log is a stub that
        // throws; the trace must never break them.
        try {
            Log.i("GCCDiag", "select accepted=$accepted status=${snapshot.status} selected=${snapshot.selected != null}")
        } catch (_: RuntimeException) { }
        message = if (accepted) null else "节点已失效，请刷新后重新选择。"
        return accepted
    }
    /**
     * Select a node that is on screen only as a plain summary (the registry has no opaque handle for
     * it yet, e.g. after login/restore invalidated the handles while the cached nodes stayed listed):
     * rebuild the registry from local cached material, then select exactly the tapped node. No network,
     * no subscription download. A node whose local material is gone stays unselected with the same
     * failure message as a stale handle; any other state refuses before launching.
     */
    fun selectByTarget(target: NodeTarget, onSelected: () -> Unit = {}): Boolean {
        if (busy || !allowed()) return false
        if (accountGeneration != authGeneration()) { invalidate(); return false }
        // Fast path: a refresh landed between render and tap and the registry already has the node.
        val direct = matchNodeTarget(snapshot.choices, target)
        if (direct != null) {
            val accepted = select(direct)
            if (accepted) onSelected()
            return accepted
        }
        if (snapshot.status != LocalSubscriptionStatus.READY) return false
        val request = ++generation
        val account = authGeneration()
        busy = true; message = null; localReadOnly = true
        task = scope.launch {
            try {
                val rebuilt = withContext(ioDispatcher) { manager.rebuildNodeSelectionFromLocal() }
                coroutineContext.ensureActive()
                if (request != generation || account != authGeneration() || !allowed()) return@launch
                // Release the busy gate before selecting: select() refuses while busy, and the
                // rebuild is done (the registry is the authority again).
                if (request == generation) { busy = false; localReadOnly = false }
                snapshot = manager.nodeSelectionDisplaySnapshot()
                val local = manager.snapshot()
                onSnapshot(local.copy(status = snapshot.status))
                val match = matchNodeTarget(snapshot.choices, target)
                if (rebuilt && match != null) {
                    if (select(match)) onSelected()
                } else message = "节点已失效，请刷新后重新选择。"
            } finally { if (request == generation) { busy = false; localReadOnly = false } }
        }
        return true
    }
    /**
     * Rebuild selectable node handles from local cache only. Used when opaque handles were
     * revoked (login / foreground) while Connecting/Connected/Disconnecting blocks HTTP refresh.
     */
    fun rebuildLocallyIfNeeded() {
        if (!allowed() || busy) return
        if (accountGeneration != authGeneration()) accountGeneration = authGeneration()
        if (snapshot.status == LocalSubscriptionStatus.READY && snapshot.choices.isNotEmpty()) return
        val request = ++generation
        val account = authGeneration()
        busy = true; message = null; localReadOnly = true
        task = scope.launch {
            try {
                withContext(ioDispatcher) { manager.rebuildNodeSelectionFromLocal() }
                coroutineContext.ensureActive()
                if (request != generation || account != authGeneration() || !allowed()) return@launch
                snapshot = manager.nodeSelectionDisplaySnapshot()
                val local = manager.snapshot()
                onSnapshot(local.copy(status = snapshot.status))
                if (snapshot.choices.isEmpty()) message = "连接中无法刷新节点列表，断开后可重新选择。"
            } finally {
                if (request == generation) { busy = false; localReadOnly = false }
            }
        }
    }
    fun cancel() {
        if (localReadOnly) {
            generation++; task?.cancel(); task = null
            busy = false; localReadOnly = false
            expireIfNeeded()
        } else invalidate("读取已取消，请刷新后重新选择。")
    }
    fun invalidate(reason: String? = null) {
        generation++
        accountGeneration = authGeneration()
        manager.invalidateNodeSelection()
        task?.cancel(); task = null
        busy = false; localReadOnly = false
        snapshot = NodeSelectionSnapshot(LocalSubscriptionStatus.MISSING)
        message = reason
    }
}
