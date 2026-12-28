package com.gccwebos.android.notifications

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gccwebos.android.BuildConfig
import com.gccwebos.android.R
import com.gccwebos.android.design.Brand
import com.gccwebos.android.design.BrandCard
import com.gccwebos.android.design.GccShapes
import com.gccwebos.android.design.GccSpacing
import com.gccwebos.android.design.SkeletonCards
import com.gccwebos.android.design.SupportingText
import com.gccwebos.android.portal.AccountController
import com.gccwebos.android.portal.TransientReadError
import com.gccwebos.android.update.OfficialReleases
import com.gccwebos.android.update.OfficialUpdateDialog
import com.gccwebos.android.update.UpdateController
import com.gccwebos.android.update.UpdateRepository
import com.gccwebos.android.update.UpdateResult
import com.gccwebos.android.update.UpdateState
import com.gccwebos.android.update.rememberInAppUpdateController
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Red unread capsule (99+ cap); renders nothing at zero. */
@Composable
internal fun UnreadBadge(count: Int, tag: String, modifier: Modifier = Modifier) {
    if (count <= 0) return
    Box(
        modifier.clip(GccShapes.pill).background(Color(0xFFE5484D))
            .widthIn(min = 18.dp).heightIn(min = 18.dp)
            .padding(horizontal = 5.dp, vertical = 1.dp).testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            NotificationJson.badgeLabel(count), color = Color.White,
            style = MaterialTheme.typography.labelSmall, fontSize = 10.sp,
            fontWeight = FontWeight.Bold, maxLines = 1,
        )
    }
}

private val notificationTimeFormat =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT).withZone(ZoneId.systemDefault())

internal fun notificationTimeLabel(createdAtMs: Long): String =
    notificationTimeFormat.format(Instant.ofEpochMilli(createdAtMs))

/**
 * Notification list sub-page. Version entries pin to the top and their
 * 下载更新 button re-checks the official manifest and opens the existing
 * OfficialUpdateDialog (in-app download, verify, install); the downloadUrl
 * carried by a notification is never opened.
 */
@Composable
internal fun NotificationPanel(
    account: AccountController,
    autoLoad: Boolean = true,
    refreshRequest: Int = 0,
    stateOverride: NotificationController? = null,
    onOpenOrders: (String?) -> Unit = {},
    onOpenPlans: () -> Unit = {},
    browserOpener: ((String) -> Unit)? = null,
) {
    val state = stateOverride ?: account.notifications
    val context = LocalContext.current
    LaunchedEffect(state, autoLoad, account.authenticated, account.restoring,
        account.foregroundCheckPending, refreshRequest) {
        if (autoLoad && account.authenticated && !account.restoring && !account.foregroundCheckPending)
            state.loadFirst()
    }
    if (!account.authenticated || account.restoring || account.foregroundCheckPending) {
        BrandCard(Modifier.testTag("notifications-account-confirmation")) {
            Text(
                if (account.restoring || account.foregroundCheckPending) "—"
                else stringResource(R.string.notifications_login_hint),
                modifier = Modifier.testTag("notifications-account-confirmation-status"),
            )
        }
        return
    }

    // Official-manifest update check behind the version entry's button.
    val scope = rememberCoroutineScope()
    val updateController = remember(scope) {
        UpdateController(scope, UpdateRepository(), BuildConfig.VERSION_CODE.toLong(), BuildConfig.APPLICATION_ID)
    }
    DisposableEffect(updateController) { onDispose { updateController.close() } }
    val installer = rememberInAppUpdateController()
    val updateState by updateController.state.collectAsState()
    var updateNotice by remember { mutableStateOf<Int?>(null) }
    val english = LocalConfiguration.current.locales[0].language == "en" 
    var browserError by remember { mutableStateOf(false) }
    fun openBrowser(url: String) {
        browserError = try {
            if (browserOpener != null) browserOpener(url)
            else context.startActivity(
                Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
            false
        } catch (_: ActivityNotFoundException) { true } catch (_: SecurityException) { true }
    }
    fun downloadUpdate(item: AppNotification) {
        state.markRead(item)
        updateNotice = null
        updateController.check()
    }
    LaunchedEffect(updateState) {
        val result = (updateState as? UpdateState.Finished)?.result ?: return@LaunchedEffect
        updateNotice = when (result) {
            UpdateResult.UpToDate -> R.string.notifications_update_up_to_date
            UpdateResult.Unavailable -> R.string.notifications_update_unavailable
            UpdateResult.InvalidManifest -> R.string.notifications_update_invalid
            UpdateResult.NetworkError -> R.string.notifications_update_network
            UpdateResult.UnsupportedBuild -> R.string.notifications_update_unsupported
            is UpdateResult.NewVersion -> null
        }
    }

    var expandedId by remember(account.authSessionGeneration) { mutableStateOf<String?>(null) }
    fun open(item: AppNotification) {
        when (NotificationJson.destination(item)) {
            NotificationDestination.VersionUpdate -> downloadUpdate(item)
            NotificationDestination.Orders -> { state.markRead(item); onOpenOrders(item.actionRef) }
            NotificationDestination.Plans -> { state.markRead(item); onOpenPlans() }
            NotificationDestination.Ticket -> { state.markRead(item); openBrowser(NotificationJson.ticketUrl(item)) }
            NotificationDestination.Expand -> {
                state.markRead(item)
                expandedId = if (expandedId == item.id) null else item.id
            }
        }
    }

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(R.string.notifications_title),
            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
            modifier = Modifier.weight(1f).semantics { heading() }.testTag("notifications-title"),
        )
        TextButton(
            onClick = state::markAllRead,
            enabled = state.unreadCount > 0 && !state.listBusy,
            modifier = Modifier.heightIn(min = 48.dp).testTag("notifications-read-all"),
        ) { Text(stringResource(R.string.notifications_read_all)) }
    }
    TransientReadError(state.error?.let { kind ->
        stringResource(when (kind) {
            NotificationError.SessionExpired -> R.string.notifications_error_session_expired
            NotificationError.Unavailable -> R.string.notifications_error_unavailable
            NotificationError.Generic -> R.string.notifications_error_generic
        })
    }, Modifier.testTag("notifications-error"))
    if (state.error != null && !state.loaded) {
        TextButton(
            onClick = state::loadFirst, enabled = !state.listBusy,
            modifier = Modifier.heightIn(min = 48.dp).testTag("notifications-retry"),
        ) { Text(stringResource(R.string.notifications_retry)) }
    }
    updateNotice?.let { SupportingText(stringResource(it), Modifier.testTag("notifications-update-notice")) }
    if (browserError) SupportingText(stringResource(R.string.notifications_browser_error),
        Modifier.testTag("notifications-browser-error"))

    when {
        !state.loaded && state.listBusy ->
            SkeletonCards(count = 3, cardHeight = 72.dp, spacing = 8.dp,
                shape = RoundedCornerShape(14.dp), lines = 0,
                modifier = Modifier.testTag("notifications-skeleton"))
        state.loaded && state.items.isEmpty() -> BrandCard(Modifier.testTag("notifications-empty")) {
            Text(stringResource(R.string.notifications_empty), style = MaterialTheme.typography.titleMedium)
            SupportingText(stringResource(R.string.notifications_empty_hint))
        }
        else -> Column(
            Modifier.fillMaxWidth().testTag("notifications-list"),
            verticalArrangement = Arrangement.spacedBy(GccSpacing.Small),
        ) {
            state.items.forEach { item ->
                NotificationRow(
                    item = item,
                    english = english,
                    expanded = expandedId == item.id,
                    onOpen = { open(item) },
                    onDownload = { downloadUpdate(item) },
                )
            }
            if (state.nextCursor != null) {
                TextButton(
                    onClick = state::loadMore, enabled = !state.listBusy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("notifications-more"),
                ) { Text(stringResource(R.string.notifications_load_more)) }
            }
        }
    }

    val result = (updateState as? UpdateState.Finished)?.result
    if (result is UpdateResult.NewVersion && BuildConfig.APPLICATION_ID == OfficialReleases.RELEASE_APPLICATION_ID) {
        OfficialUpdateDialog(
            result,
            onDismiss = updateController::dismiss,
            openWebsite = { url -> openBrowser(url) },
            onBrowserFailure = { browserError = true },
            installer = installer,
        )
    }
}

@Composable
private fun NotificationRow(
    item: AppNotification,
    english: Boolean,
    expanded: Boolean,
    onOpen: () -> Unit,
    onDownload: () -> Unit,
) {
    val unreadDescription = stringResource(R.string.notifications_unread_item)
    BrandCard(
        Modifier.testTag("notification-${item.id}")
            .clickable(role = Role.Button, onClick = onOpen),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
            if (!item.read) {
                Box(
                    Modifier.padding(top = 6.dp).size(8.dp).clip(CircleShape)
                        .background(Color(0xFFE5484D))
                        .semantics { contentDescription = unreadDescription }
                        .testTag("notification-unread-${item.id}"),
                )
                Spacer(Modifier.width(GccSpacing.Small))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(GccSpacing.ExtraSmall)) {
                Text(
                    item.title(english),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = if (item.read) FontWeight.Normal else FontWeight.SemiBold,
                    color = if (item.read) Brand.Muted else Brand.Text,
                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("notification-title-${item.id}"),
                )
                if (item.body(english).isNotBlank()) {
                    Text(
                        item.body(english),
                        style = MaterialTheme.typography.bodySmall, color = Brand.Muted,
                        maxLines = if (expanded) Int.MAX_VALUE else 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("notification-body-${item.id}"),
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SupportingText(notificationTimeLabel(item.createdAtMs))
                    if (item.isVersionUpdate) {
                        item.appVersion?.let {
                            Spacer(Modifier.width(GccSpacing.Small))
                            SupportingText(it, Modifier.testTag("notification-version-${item.id}"))
                        }
                    }
                }
                if (item.isVersionUpdate) {
                    // Blue outline pill: transparent fill, Brand.Cyan border and text.
                    OutlinedButton(
                        onClick = onDownload,
                        shape = GccShapes.pill,
                        border = BorderStroke(1.dp, Brand.Cyan),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = Color.Transparent, contentColor = Brand.Cyan),
                        modifier = Modifier.heightIn(min = 40.dp).testTag("notification-download-${item.id}"),
                    ) { Text(stringResource(R.string.notifications_download_update), fontWeight = FontWeight.SemiBold) }
                }
            }
        }
    }
}
