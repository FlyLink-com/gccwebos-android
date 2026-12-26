package com.gccwebos.android.commerce

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.gccwebos.android.design.*
import com.gccwebos.android.design.dialog.GccDialogAction
import com.gccwebos.android.design.dialog.GccSecondaryButton
import com.gccwebos.android.design.dialog.GccSheet
import com.gccwebos.android.portal.AccountController
import java.time.Instant

/** Server amounts, local confirmations, and read-only status are separate steps. */
@Composable
internal fun WalletPanel(account: AccountController, state: CommerceController, mode: CommerceMode,
    now: Instant, paymentOpener: (String) -> Unit, onRecharge: (() -> Unit)? = null, onLedger: (() -> Unit)? = null,
    embeddedBalance: Boolean = false, onBack: (() -> Unit)? = null, onRechargeRecords: (() -> Unit)? = null) {
    val opener by rememberUpdatedState(paymentOpener)
    val flow = remember(account.authSessionGeneration, state, mode) { RechargeFlowController(account, state) { opener(it) } }
    DisposableEffect(flow) { onDispose { flow.dispose() } }
    var recoveryConfirmation by remember(account.authSessionGeneration, state) { mutableStateOf(false) }
    var selectedRechargeMethod by remember(account.authSessionGeneration, state) { mutableStateOf<RechargePaymentMethod?>(null) }
    var selectedRechargeOffer by remember(account.authSessionGeneration, state) { mutableStateOf<RechargeOffer?>(null) }
    var initialRechargeDirectory by remember(account.authSessionGeneration, state) { mutableStateOf<List<RechargeOffer>?>(null) }
    val displayOwner = account.commerceSessionIdentity ?: account.authSessionGeneration
    var lastDisplayedWallet by remember(state, displayOwner) { mutableStateOf<Wallet?>(null) }
    var lastDisplayedOffers by remember(state, displayOwner) { mutableStateOf<List<RechargeOffer>>(emptyList()) }
    val wallet = if (!state.currentSession()) null else state.wallet ?: lastDisplayedWallet.takeIf { state.busy || state.walletError != null || state.error != null }
    val displayOffers = when {
        !state.currentSession() -> emptyList()
        state.rechargeOffersLoaded -> state.rechargeOffers
        state.busy || state.rechargeOffersError != null || state.error != null -> lastDisplayedOffers
        else -> emptyList()
    }
    SideEffect {
        if (state.currentSession() && state.wallet != null) lastDisplayedWallet = state.wallet
        if (state.currentSession() && state.rechargeOffersLoaded) lastDisplayedOffers = state.rechargeOffers
    }
    val walletFailure = state.walletError ?: state.error?.takeIf { !state.walletLoaded && !state.busy }
    val offersFailure = state.rechargeOffersError ?: state.error?.takeIf { !state.rechargeOffersLoaded && !state.busy }
    var balanceDetails by remember(account.authSessionGeneration, state) { mutableStateOf(false) }
    if (mode == CommerceMode.Wallet) WalletTopBar("钱包充值", onBack, onRechargeRecords, enabled = !state.busy)
    BalanceCard(Modifier.testTag("wallet-card"), embedded = embeddedBalance) {
        if (mode == CommerceMode.Mine) {
            MineBalanceHeading()
            MineSpendableBalance(wallet)
        } else WalletTopUpBalance(wallet, onDetails = { balanceDetails = true }, enabled = true)
        CommerceReadNotice(state, walletFailure?.takeUnless { state.busy }, "wallet-error")
        wallet?.let { w ->
            if (w.status != "active") SupportingText(when (w.status) {
                "not_created" -> "钱包尚未创建"
                "frozen" -> "钱包已冻结"
                else -> "钱包已关闭"
            }, Modifier.testTag("wallet-status"))
        }
        if (mode == CommerceMode.Mine) MineWalletActions(enabled = !state.busy,
            onRecharge = { onRecharge?.invoke() }, onLedger = { onLedger?.invoke() })
    }
    if (mode != CommerceMode.Wallet) return
    flow.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("recharge-flow-error")) }
    // An unpaid order is not shown here: it lives in 订单明细 (with 立即支付). The only local leftover this screen still
    // mentions is a create whose result is unknown: there is no order to list yet, so it can be queried, recovered or cleared.
    if (state.pendingRecharge && state.recharge == null) BrandCard(Modifier.testTag("recharge-order")) {
        Text("上一笔充值", style = MaterialTheme.typography.titleMedium)
        Text("提交结果尚未确认，可直接重新充值，或点下方查询。", modifier = Modifier.testTag("recharge-status"))
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("recharge-error")) }
        BrandButton("查询到账状态", state::readRechargeStatus, enabled = !state.busy,
            modifier = Modifier.testTag("recharge-status-query"))
        TextButton(onClick = { state.abandonRecharge(now) }, enabled = !state.busy,
            colors = ButtonDefaults.textButtonColors(contentColor = Brand.Cyan),
            modifier = Modifier.heightIn(min = 48.dp).testTag("recharge-abandon")) { Text("清除此记录", fontWeight = FontWeight.SemiBold) }
        TextButton(onClick = { recoveryConfirmation = true }, enabled = !state.busy,
            colors = ButtonDefaults.textButtonColors(contentColor = Brand.Cyan),
            modifier = Modifier.heightIn(min = 48.dp).testTag("recharge-recover")) { Text("恢复原创建请求", fontWeight = FontWeight.SemiBold) }
    }
    flow.requestedPaymentFor?.let {
        SupportingText("已打开付款页面。付款结果请在「订单明细」查看。", Modifier.testTag("recharge-payment-requested"))
        onRechargeRecords?.let { open -> TextButton(onClick = open, modifier = Modifier.heightIn(min = 48.dp)
            .testTag("recharge-open-records")) { Text("查看订单明细") } }
    }
    run {
        // Six tiers + bottom settlement (Yi 2026-12-25, same structure as web/mobile):
        // tier cards only select; the channel switch stays visible for every tier with
        // WeChat greyed outside CNY 30/50 (stale WeChat choice falls back to Alipay);
        // the bottom settlement bar creates the order through the original flow.
        val methods = availableRechargeMethods(displayOffers)
        SideEffect {
            if (state.currentSession() && state.rechargeOffersLoaded && displayOffers.isNotEmpty() &&
                initialRechargeDirectory == null) initialRechargeDirectory = displayOffers
        }
        val selectedOffer = effectiveRechargeTierSelection(displayOffers, selectedRechargeOffer,
            defaultAllowed = rechargeDefaultAllowed(initialRechargeDirectory, displayOffers))
        val method = resolveRechargeMethod(selectedOffer, selectedRechargeMethod)
        val liveDirectory = state.rechargeOffersLoaded && offersFailure == null && !state.busy &&
            state.canOperate()
        BrandCard(Modifier.testTag("recharge-amount-card"), contentPadding = PaddingValues(12.dp)) {
        Text("充值 Coins", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        SupportingText("选择充值额度，确认金额后完成支付。", Modifier.testTag("recharge-subtitle"))
        CommerceReadNotice(state, offersFailure?.takeUnless { state.busy }, "recharge-offers-error")
        when {
            // First read in flight with nothing to show: skeleton cards; the grid then fades in.
            displayOffers.isEmpty() && state.busy && offersFailure == null ->
                SkeletonCards(count = 2, cardHeight = 64.dp, spacing = 10.dp, shape = RoundedCornerShape(12.dp), lines = 1,
                    modifier = Modifier.testTag("recharge-offer-skeleton"))
            displayOffers.isEmpty() && (!state.rechargeOffersLoaded || state.busy || offersFailure != null) -> Unit
            displayOffers.isEmpty() -> Text("当前暂无充值档位", modifier = Modifier.testTag("recharge-offers-empty"))
            else -> {
                // WeChat channel limit, stated whenever some tier can pay with WeChat;
                // an Alipay-only catalog never mentions it and shows no switch.
                if (RechargePaymentMethod.WechatPay in methods) SupportingText(WechatRechargeAmountNote,
                    Modifier.testTag("recharge-wechat-amount-note"))
                BoxWithConstraints(Modifier.fillMaxWidth().enterMotion(rememberEnterMotion()).testTag("recharge-offer-grid")) {
                    val columns = if (LocalDensity.current.fontScale > 1.6f || maxWidth < 230.dp) 1 else 2
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.selectableGroup()) {
                        displayOffers.chunked(columns).forEach { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                row.forEach { offer ->
                                    // Selection is live only for the exact server-listed snapshot
                                    // on screen; a retained card during refresh stays visible
                                    // but cannot be picked or create an order.
                                    val selectable = liveDirectory && state.rechargeOffers.any { it == offer } &&
                                        rechargeOfferSelectable(offer)
                                    RechargeOfferCard(offer, selected = offer == selectedOffer,
                                        enabled = selectable,
                                        unsupportedNote = if (!rechargeOfferSelectable(offer))
                                            "暂不支持支付宝/微信" else null,
                                        onSelect = { selectedRechargeOffer = offer },
                                        modifier = Modifier.weight(1f).testTag("recharge-select-${offer.offerRef}"))
                                }
                                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
                if (methods.size > 1) RechargeMethodSwitch(methods, method,
                    disabledMethods = methods.filter { selectedOffer == null || !rechargeOfferPayable(selectedOffer, it) }.toSet(),
                    enabled = !state.busy) { selectedRechargeMethod = it }
                RechargeSettlement(selectedOffer,
                    enabled = liveDirectory && selectedOffer != null && method != null &&
                        state.rechargeOffers.any { it == selectedOffer },
                    busy = state.busy,
                    onSubmit = {
                        val offer = selectedOffer; val chosen = method
                        if (offer != null && chosen != null) flow.rechargeNow(offer, chosen)
                    })
            }
        }
        }
    }
    // Read-only breakdown: a swipe-dismissable bottom sheet over the top-up page (same tags and fields).
    if (balanceDetails && mode == CommerceMode.Wallet) GccSheet(onDismissRequest = { balanceDetails = false },
        modifier = Modifier.testTag("wallet-balance-details-dialog"), title = "余额明细",
        actions = { close -> GccSecondaryButton(GccDialogAction("知道了", close, testTag = "wallet-balance-details-close"),
            modifier = Modifier.fillMaxWidth()) }) {
        WalletBalanceMetrics(wallet)
        SupportingText("订单预留和待确认奖励不计入可用余额。")
    }
    if (recoveryConfirmation) AlertDialog(onDismissRequest = { recoveryConfirmation = false }, containerColor = Brand.SurfaceRaised, shape = Brand.Shape, title = { Text("恢复原创建请求？") },
        text = { Text("仅沿用本机原幂等记录。未获得订单编号时可能重发原创建请求；这不是付款或到账确认。") },
        confirmButton = { TextButton(onClick = { recoveryConfirmation = false; state.queryRecharge() }, enabled = !state.busy,
            modifier = Modifier.testTag("recharge-recover-confirm")) { Text("沿用原记录恢复") } },
        dismissButton = { TextButton(onClick = { recoveryConfirmation = false }) { Text("返回") } })
}

@Composable
private fun BalanceCard(modifier: Modifier, embedded: Boolean, content: @Composable ColumnScope.() -> Unit) {
    // Mine: a standalone wallet card (blue/gold glass wash), separate from the header card.
    if (embedded) MineWalletCard(modifier, content)
    else BrandCard(modifier, contentPadding = PaddingValues(12.dp), content = content)
}

/** The overview highlights only spendable funds; the full wallet keeps every independent metric. */
@Composable
private fun MineSpendableBalance(wallet: Wallet?) {
    val formatted = wallet?.spendableUnits?.let(::formatCoins) ?: "— Coins"
    val amount = formatted.removeSuffix(" Coins")
    val amountStyle = if (amount.length > 9) MaterialTheme.typography.displayMedium else MaterialTheme.typography.displayLarge
    val unitStyle = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold, color = MineStyle.Gold)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GccSpacing.Medium)) {
        CoinIcon(30.dp)
        Text(buildAnnotatedString {
            withStyle(amountStyle.toSpanStyle()) { append(amount) }
            withStyle(unitStyle.toSpanStyle()) { append(" Coins") }
        }, style = amountStyle, color = Brand.Text, modifier = Modifier.weight(1f).testTag("wallet-balance"))
    }
}

/** Each figure is a separate authoritative field. Held and pending funds are never added to availability. */
@Composable
private fun WalletBalanceMetrics(wallet: Wallet?) {
    val metrics = listOf(
        Triple("总可用", wallet?.spendableUnits, "wallet-detail-total"),
        Triple("已购可用", wallet?.paidCoins, "wallet-paid"),
        Triple("赠送可用", wallet?.bonusCoins, "wallet-bonus"),
        Triple("奖励可用", wallet?.rewardCoins, "wallet-reward"),
        Triple("订单预留", wallet?.heldUnits, "wallet-held"),
        Triple("待确认奖励", wallet?.pendingUnits, "wallet-pending"),
    )
    BoxWithConstraints(Modifier.fillMaxWidth().testTag("wallet-metrics")) {
        val columns = when {
            LocalDensity.current.fontScale > 1.6f || maxWidth < 230.dp -> 1
            LocalDensity.current.fontScale > 1.15f || maxWidth < 280.dp -> 2
            else -> 3
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            metrics.chunked(columns).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { metric ->
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(metric.first, style = MaterialTheme.typography.labelMedium, color = Brand.Muted)
                            Text(metric.second?.let(::formatCoins) ?: "— Coins",
                                style = if (metric.third == "wallet-detail-total") MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium,
                                color = if (metric.third == "wallet-detail-total") Brand.Cyan else Brand.Text,
                                fontWeight = FontWeight.Bold, modifier = Modifier.testTag(metric.third))
                        }
                    }
                }
            }
        }
    }
}
