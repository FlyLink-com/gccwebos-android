package com.gccwebos.android.notifications

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.gccwebos.android.portal.AccountController
import com.gccwebos.android.portal.PortalFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
 * under another and a re-login is never stuck on a dead binding.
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
    private var countRefreshNeeded = false

    /** Immediate clear on account switch / sign-out / expiry (no cross-account residue). */
    fun clear() {
        unreadRequest++; listRequest++; mutationSequence++
        unreadJob?.cancel(); listJob?.cancel()
        writeJobs.forEach { it.cancel() }; writeJobs.clear()
        unreadJob = null; listJob = null
        pendingWrites = 0; pendingReadIds.clear(); pendingReadAllIds.clear(); countRefreshNeeded = false
        repo = injectedRepository
        unreadCount = 0; items = emptyList(); nextCursor = null
        loaded = false; listBusy = false; error = null
        boundEpoch = account.authSessionGeneration
    }

    /**
     * Rebind after a generation change that did not go through [clear]
     * (foreground revalidation of the same account also bumps the generation).
     * Stale in-flight results still fail their captured-epoch check.
     */
    private fun syncEpoch() {
        if (boundEpoch != account.authSessionGeneration) clear()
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

    /** Server rows merged with still-pending optimistic reads. */
    private fun mergePending(rows: List<AppNotification>): List<AppNotification> =
        rows.map { if (it.id in pendingReadIds || it.id in pendingReadAllIds) it.copy(read = true) else it }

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
                items = items.map { if (it.id == item.id) it.copy(read = true) else it }
                if (sequence == mutationSequence) unreadCount = count
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                if (epoch == account.authSessionGeneration) {
                    // Roll back only this item and its count delta.
                    pendingReadIds -= item.id
                    items = items.map { if (it.id == item.id) it.copy(read = false) else it }
                    unreadCount += 1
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
        val unreadIds = items.filter { !it.read }.map { it.id }.toSet()
        pendingWrites++
        pendingReadAllIds += unreadIds
        items = items.map { if (it.id in unreadIds) it.copy(read = true) else it }
        unreadCount = 0
        launchWrite {
            try {
                val count = writeMutex.withLock { repository(epoch).markAllRead() }
                ensureCurrent(epoch)
                pendingReadAllIds -= unreadIds
                items = items.map { if (it.id in unreadIds) it.copy(read = true) else it }
                if (sequence == mutationSequence) unreadCount = count
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                if (epoch == account.authSessionGeneration) {
                    // Roll back only the rows and count this write took.
                    pendingReadAllIds -= unreadIds
                    items = items.map { if (it.id in unreadIds) it.copy(read = false) else it }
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
        lateinit var job: Job
        job = scope.launch {
            try { block() } finally { writeJobs -= job }
        }
        writeJobs += job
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
