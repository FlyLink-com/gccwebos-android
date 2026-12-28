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

/**
 * Account-scoped notification state, hung off [AccountController] so the
 * bottom-bar badge, the Mine row and the list page all read one source.
 * Session-generation guard mirrors ReferralController: every request captures
 * the auth generation at dispatch and its result is dropped if the account
 * changed underneath it; switching or signing out clears everything so one
 * account's unread count can never surface under another.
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
    var error by mutableStateOf<String?>(null)
        private set

    private var repo = initialRepository
    private var boundEpoch = account.authSessionGeneration
    private var unreadJob: Job? = null
    private var listJob: Job? = null
    private var writeJob: Job? = null
    private var unreadRequest = 0L
    private var listRequest = 0L

    /** Immediate clear on account switch / sign-out / expiry (no cross-account residue). */
    fun clear() {
        unreadRequest++; listRequest++
        unreadJob?.cancel(); listJob?.cancel(); writeJob?.cancel()
        unreadJob = null; listJob = null; writeJob = null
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

    /** Unread count only; failures stay silent so the badge never blocks the shell. */
    fun refreshUnread() {
        if (!ready() || unreadJob?.isActive == true) return
        val epoch = boundEpoch
        val request = ++unreadRequest
        unreadJob = scope.launch {
            try {
                val count = repository(epoch).unreadCount()
                ensureCurrent(epoch)
                if (unreadRequest == request) unreadCount = count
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

    private fun load(cursor: String?, append: Boolean) {
        if (!ready() || listBusy) return
        val epoch = boundEpoch
        val request = ++listRequest
        listBusy = true; error = null
        listJob = scope.launch {
            try {
                val page = repository(epoch).list(cursor)
                ensureCurrent(epoch)
                if (listRequest != request) return@launch
                items = if (append) {
                    val known = items.map { it.id }.toSet()
                    NotificationJson.pinnedFirst(items + page.notifications.filter { it.id !in known })
                } else page.notifications
                nextCursor = page.nextCursor
                unreadCount = page.unreadCount
                loaded = true
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                if (epoch == account.authSessionGeneration && listRequest == request) {
                    error = failureMessage(failure)
                    expireSessionIfNeeded(failure)
                }
            } finally {
                if (listRequest == request) listBusy = false
            }
        }
    }

    fun markRead(item: AppNotification) {
        if (!ready() || item.read) return
        val epoch = boundEpoch
        val beforeItems = items; val beforeCount = unreadCount
        items = items.map { if (it.id == item.id) it.copy(read = true) else it }
        unreadCount = (unreadCount - 1).coerceAtLeast(0)
        writeJob = scope.launch {
            try {
                val count = repository(epoch).markRead(item.id)
                ensureCurrent(epoch)
                unreadCount = count
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                if (epoch == account.authSessionGeneration) {
                    items = beforeItems; unreadCount = beforeCount
                    error = failureMessage(failure)
                    expireSessionIfNeeded(failure)
                }
            }
        }
    }

    fun markAllRead() {
        if (!ready() || unreadCount == 0 && items.none { !it.read }) return
        val epoch = boundEpoch
        val beforeItems = items; val beforeCount = unreadCount
        items = items.map { it.copy(read = true) }
        unreadCount = 0
        writeJob = scope.launch {
            try {
                val count = repository(epoch).markAllRead()
                ensureCurrent(epoch)
                unreadCount = count
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                if (epoch == account.authSessionGeneration) {
                    items = beforeItems; unreadCount = beforeCount
                    error = failureMessage(failure)
                    expireSessionIfNeeded(failure)
                }
            }
        }
    }

    private fun failureMessage(failure: Exception): String = when {
        failure is PortalFailure && failure.reason == PortalFailure.Reason.SESSION_EXPIRED ->
            "登录已到期，请重新登录。"
        failure is NotificationFailure && failure.status == 404 ->
            "消息通知当前未开放或暂不可用。"
        else -> "消息暂时无法获取，请稍后重试。"
    }

    private fun expireSessionIfNeeded(failure: Exception) {
        if (failure is PortalFailure && failure.reason == PortalFailure.Reason.SESSION_EXPIRED) {
            clear()
            account.commerceSessionExpired()
        }
    }
}
