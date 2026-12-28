package com.gccwebos.android.notifications

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.gccwebos.android.portal.AccountController
import com.gccwebos.android.portal.PortalFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Panel-localised failure kinds; the controller carries no UI copy. */
internal enum class NotificationError { SessionExpired, Unavailable, Generic }

/**
 * Account-scoped notification state, hung off [AccountController] so the
 * bottom-bar badge, the Mine row and the list page all read one source.
 * Session-generation guard mirrors ReferralController: every request captures
 * the auth generation at dispatch and its result is dropped if the account
 * changed underneath it; switching or signing out clears everything —
 * including the session-bound repository, which is rebuilt against the new
 * session on next use — so one account's unread count can never surface
 * under another and a re-login is never stuck on a dead binding. A same-account
 * foreground revalidation also bumps the generation but is not an identity
 * change (those clear first, in AccountController): it only rebinds the epoch
 * and drops in-flight results, keeping this session's count and list so a
 * failed refresh never blanks the badge.
 *
 * Optimistic read writes are serialised and sequence-numbered: only the
 * latest write's server count reconciles the badge, a failed write rolls
 * back only its own item(s) and count delta, and a refresh/load that raced
 * a mutation never writes its stale count back.
 */
internal class NotificationController(
    private val account: AccountController,
    private val scope: CoroutineScope,
    initialRepository: NotificationRepository? = null,
) {
    var unreadCount by mutableStateOf(0)
        private set
    var items by mutableStateOf<List<AppNotification>>(emptyList())
        private set
    var nextCursor by mutableStateOf<String?>(null)
        private set
    /** True once a first page has landed for the current session. */
    var loaded by mutableStateOf(false)
        private set
    var listBusy by mutableStateOf(false)
        private set
    var error by mutableStateOf<NotificationError?>(null)
        private set

    /** Test-injected repository survives [clear]; the production one is session-bound and rebuilt. */
    private val injectedRepository = initialRepository
    private var repo = initialRepository
    private var boundEpoch = account.authSessionGeneration
    private var unreadJob: Job? = null
    private var listJob: Job? = null
    private val writeJobs = mutableSetOf<Job>()
    private val writeMutex = Mutex()
    private var unreadRequest = 0L
    private var listRequest = 0L
    /** Bumped by every optimistic mutation; stale counts check against it. */
    private var mutationSequence = 0L
    private var pendingWrites = 0
    private val pendingReadIds = mutableSetOf<String>()
    /** Ids captured by in-flight mark-all writes; only these merge as read. */
    private val pendingReadAllIds = mutableSetOf<String>()
    /** Ids the server has confirmed read this session; rollbacks never un-read them. */
    private val confirmedReadIds = mutableSetOf<String>()
    private var countRefreshNeeded = false

    /** Immediate clear on account switch / sign-out / expiry (no cross-account residue). */
    fun clear() {
        unreadRequest++; listRequest++; mutationSequence++
        unreadJob?.cancel(); listJob?.cancel()
        // Copy first: a synchronous dispatcher can complete a cancelled write
        // inline, and its completion handler removes it from writeJobs.
        writeJobs.toList().forEach { it.cancel() }; writeJobs.clear()
        unreadJob = null; listJob = null
        pendingWrites = 0; pendingReadIds.clear(); pendingReadAllIds.clear(); confirmedReadIds.clear()
        countRefreshNeeded = false
        repo = injectedRepository
        unreadCount = 0; items = emptyList(); nextCursor = null
        loaded = false; listBusy = false; error = null
        boundEpoch = account.authSessionGeneration
    }

    /**
     * Rebind after a generation change. Identity changes (account switch,
     * sign-out, expiry, session gone) already went through [clear] before the
     * generation moved, so what reaches here with state intact is a
     * same-account foreground revalidation: keep the count, list and loaded
     * flag (a failed refresh must retain this session's last values), drop
     * only the old epoch's in-flight work and its pending-write bookkeeping,
     * and rebuild the session-bound repository against the new epoch — its
     * closure captures the old one and would reject every later request.
     */
    private fun syncEpoch() {
        if (boundEpoch == account.authSessionGeneration) return
        unreadRequest++; listRequest++; mutationSequence++
        unreadJob?.cancel(); listJob?.cancel()
        writeJobs.toList().forEach { it.cancel() }; writeJobs.clear()
        unreadJob = null; listJob = null
        pendingWrites = 0; pendingReadIds.clear(); pendingReadAllIds.clear(); countRefreshNeeded = false
        repo = injectedRepository
        listBusy = false
        boundEpoch = account.authSessionGeneration
    }

    private fun ready(): Boolean {
        syncEpoch()
        return scope.isActive && account.authenticated && !account.restoring &&
            !account.foregroundCheckPending && !account.clearing
    }

    private suspend fun ensureCurrent(epoch: Long) {
        currentCoroutineContext().ensureActive()
        if (epoch != account.authSessionGeneration || !account.authenticated)
            throw CancellationException("Notification account changed")
    }

    private suspend fun repository(epoch: Long): NotificationRepository {
        repo?.let { return it }
        val binding = account.commerceSessionBinding()
        ensureCurrent(epoch)
        return NotificationRepository { path, body ->
            currentCoroutineContext().ensureActive()
            if (epoch != account.authSessionGeneration)
                throw CancellationException("Notification account changed")
            account.notificationsRequest(path, body, binding).also {
                currentCoroutineContext().ensureActive()
                if (epoch != account.authSessionGeneration)
                    throw CancellationException("Notification account changed")
            }
        }.also { repo = it }
    }

    /** A count may publish only if no mutation raced it and no write is still settling. */
    private fun countPublishable(mutationAtDispatch: Long): Boolean =
        mutationAtDispatch == mutationSequence && pendingWrites == 0

    /** A dropped stale count is reconciled by a fresh unread fetch once writes settle. */
    private fun noteDroppedCount() {
        if (pendingWrites > 0) countRefreshNeeded = true
        else scope.launch { refreshUnread() }
    }

    private fun writeSettled(epoch: Long) {
        if (epoch == account.authSessionGeneration && pendingWrites > 0) {
            pendingWrites--
            if (pendingWrites == 0 && countRefreshNeeded) { countRefreshNeeded = false; refreshUnread() }
        }
    }

    /** Unread count only; failures stay silent so the badge never blocks the shell. */
    fun refreshUnread() {
        if (!ready() || unreadJob?.isActive == true) return
        val epoch = boundEpoch
        val request = ++unreadRequest
        val mutationAtDispatch = mutationSequence
        unreadJob = scope.launch {
            try {
                val count = repository(epoch).unreadCount()
                ensureCurrent(epoch)
                if (unreadRequest == request) {
                    if (countPublishable(mutationAtDispatch)) unreadCount = count else noteDroppedCount()
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                if (epoch == account.authSessionGeneration) expireSessionIfNeeded(failure)
            }
        }
    }

    fun loadFirst() = load(cursor = null, append = false)

    fun loadMore() {
        val cursor = nextCursor ?: return
        load(cursor = cursor, append = true)
    }

    /** Server rows merged with pending optimistic and already-confirmed reads. */
    private fun mergePending(rows: List<AppNotification>): List<AppNotification> =
        rows.map {
            if (it.id in pendingReadIds || it.id in pendingReadAllIds || it.id in confirmedReadIds)
                it.copy(read = true) else it
        }

    private fun load(cursor: String?, append: Boolean) {
        if (!ready() || listBusy) return
        val epoch = boundEpoch
        val request = ++listRequest
        val mutationAtDispatch = mutationSequence
        listBusy = true; error = null
        listJob = scope.launch {
            try {
                val page = repository(epoch).list(cursor)
                ensureCurrent(epoch)
                if (listRequest != request) return@launch
                val merged = mergePending(page.notifications)
                items = if (append) {
                    val known = items.map { it.id }.toSet()
                    NotificationJson.pinnedFirst(items + merged.filter { it.id !in known })
                } else merged
                nextCursor = page.nextCursor
                if (countPublishable(mutationAtDispatch)) unreadCount = page.unreadCount else noteDroppedCount()
                loaded = true
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                if (epoch == account.authSessionGeneration && listRequest == request) {
                    error = failureKind(failure)
                    expireSessionIfNeeded(failure)
                }
            } finally {
                if (listRequest == request) listBusy = false
            }
        }
    }

    fun markRead(item: AppNotification) {
        if (!ready() || item.read || item.id in pendingReadIds || item.id in pendingReadAllIds) return
        val epoch = boundEpoch
        val sequence = ++mutationSequence
        pendingWrites++
        pendingReadIds += item.id
        items = items.map { if (it.id == item.id) it.copy(read = true) else it }
        unreadCount = (unreadCount - 1).coerceAtLeast(0)
        launchWrite {
            try {
                val count = writeMutex.withLock { repository(epoch).markRead(item.id) }
                ensureCurrent(epoch)
                pendingReadIds -= item.id
                confirmedReadIds += item.id
                items = items.map { if (it.id == item.id) it.copy(read = true) else it }
                if (sequence == mutationSequence) unreadCount = count
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                if (epoch == account.authSessionGeneration) {
                    // Roll back only this item and its count delta — unless a
                    // mark-all captured the row meanwhile: then the mark-all
                    // decides the row (its success must not leave a stale
                    // unread row under a zero count), and only the count
                    // delta rolls back so a mark-all failure still adds up.
                    // A row already confirmed read server-side rolls back
                    // neither.
                    pendingReadIds -= item.id
                    when {
                        item.id in confirmedReadIds -> Unit
                        item.id in pendingReadAllIds -> unreadCount += 1
                        else -> {
                            items = items.map { if (it.id == item.id) it.copy(read = false) else it }
                            unreadCount += 1
                        }
                    }
                    if (sequence == mutationSequence) error = failureKind(failure)
                    expireSessionIfNeeded(failure)
                }
            } finally {
                writeSettled(epoch)
            }
        }
    }

    fun markAllRead() {
        if (!ready() || unreadCount == 0 && items.none { !it.read }) return
        val epoch = boundEpoch
        val sequence = ++mutationSequence
        val beforeCount = unreadCount
        // Capture rows an in-flight single mark-read already flipped read:
        // the server marks them read too, so this write owns their final
        // state even if that single write goes on to fail.
        val unreadIds = items.filter { !it.read || it.id in pendingReadIds }.map { it.id }.toSet()
        pendingWrites++
        pendingReadAllIds += unreadIds
        items = items.map { if (it.id in unreadIds) it.copy(read = true) else it }
        unreadCount = 0
        launchWrite {
            try {
                val count = writeMutex.withLock { repository(epoch).markAllRead() }
                ensureCurrent(epoch)
                pendingReadAllIds -= unreadIds
                confirmedReadIds += unreadIds
                items = items.map { if (it.id in unreadIds) it.copy(read = true) else it }
                if (sequence == mutationSequence) unreadCount = count
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                if (epoch == account.authSessionGeneration) {
                    // Roll back only the rows and count this write took; a
                    // captured row a single mark-read confirmed meanwhile
                    // stays read.
                    pendingReadAllIds -= unreadIds
                    val rollbackIds = unreadIds - confirmedReadIds - pendingReadIds
                    items = items.map { if (it.id in rollbackIds) it.copy(read = false) else it }
                    unreadCount += beforeCount
                    if (sequence == mutationSequence) error = failureKind(failure)
                    expireSessionIfNeeded(failure)
                }
            } finally {
                writeSettled(epoch)
            }
        }
    }

    private fun launchWrite(block: suspend () -> Unit) {
        // Register before starting: on a synchronous dispatcher (e.g.
        // Main.immediate with an already-answered request) the block can run
        // to completion inside launch(), so a self-referencing lateinit job
        // would still be unassigned when its finally tried to unregister it
        // and throw UninitializedPropertyAccessException. LAZY + register +
        // start keeps the job in writeJobs for its whole run, so clear() /
        // syncEpoch() can still cancel it; invokeOnCompletion also
        // unregisters a job that never runs because the scope was cancelled.
        val job = scope.launch(start = CoroutineStart.LAZY) { block() }
        writeJobs += job
        job.invokeOnCompletion { writeJobs -= job }
        job.start()
    }

    private fun failureKind(failure: Exception): NotificationError = when {
        failure is PortalFailure && failure.reason == PortalFailure.Reason.SESSION_EXPIRED ->
            NotificationError.SessionExpired
        failure is NotificationFailure && failure.status == 404 ->
            NotificationError.Unavailable
        else -> NotificationError.Generic
    }

    private fun expireSessionIfNeeded(failure: Exception) {
        if (failure is PortalFailure && failure.reason == PortalFailure.Reason.SESSION_EXPIRED) {
            clear()
            account.commerceSessionExpired()
        }
    }
}
