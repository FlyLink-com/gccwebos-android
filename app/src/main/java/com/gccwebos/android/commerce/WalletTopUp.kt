package com.gccwebos.android.commerce

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gccwebos.android.R
import com.gccwebos.android.design.*

private val TopUpGold = Color(0xFFFFD36E)
private val TopUpGoldDeep = Color(0xFFE79A2B)

/** Standalone navigation bar: back chevron, centred title, optional record link. Never overlaps the brand header. */
@Composable
internal fun WalletTopBar(title: String, onBack: (() -> Unit)?, onRecords: (() -> Unit)?, enabled: Boolean = true) {
    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("wallet-topbar")) {
        if (onBack != null) IconButton(onClick = onBack,
            modifier = Modifier.align(Alignment.CenterStart).size(48.dp).testTag("mine-back")
                .semantics { contentDescription = "返回我的" }) {
            Canvas(Modifier.size(18.dp)) {
                val w = size.width; val h = size.height
                val stroke = 2.2.dp.toPx()
                drawLine(Brand.Text, Offset(w * .66f, h * .14f), Offset(w * .30f, h * .5f), stroke, StrokeCap.Round)
                drawLine(Brand.Text, Offset(w * .30f, h * .5f), Offset(w * .66f, h * .86f), stroke, StrokeCap.Round)
            }
        }
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Brand.Text,
            textAlign = TextAlign.Center, maxLines = 1,
            modifier = Modifier.align(Alignment.Center).padding(horizontal = 96.dp).semantics { heading() }
                .testTag("wallet-topbar-title"))
        if (onRecords != null) TextButton(onClick = onRecords, enabled = enabled,
            contentPadding = PaddingValues(horizontal = 8.dp),
            modifier = Modifier.align(Alignment.CenterEnd).heightIn(min = 48.dp).testTag("wallet-recharge-records")) {
            Text("充值记录", style = MaterialTheme.typography.labelLarge, color = Brand.Cyan)
        }
    }
}

/** Drawn glowing coin; decorative only. */
@Composable
internal fun GlowingCoinIcon(size: Dp, modifier: Modifier = Modifier) {
    Canvas(modifier.size(size)) {
        val r = this.size.minDimension / 2f
        drawCircle(Brush.radialGradient(listOf(TopUpGold.copy(alpha = .45f), Color.Transparent), center, r), r)
        val coin = r * .68f
        drawCircle(Brush.linearGradient(listOf(TopUpGold, TopUpGoldDeep), Offset(center.x - coin, center.y - coin),
            Offset(center.x + coin, center.y + coin)), coin)
        drawCircle(Color.White.copy(alpha = .55f), coin * .72f, style = Stroke(coin * .10f))
        // A stylised "C" mark.
        drawArc(Color(0xFF7A4A0C), startAngle = 45f, sweepAngle = 270f, useCenter = false,
            topLeft = Offset(center.x - coin * .38f, center.y - coin * .38f), size = Size(coin * .76f, coin * .76f),
            style = Stroke(coin * .14f, cap = StrokeCap.Round))
    }
}

/** Only the available balance is prominent; held/pending figures live in the detail view. */
@Composable
internal fun WalletTopUpBalance(wallet: Wallet?, onDetails: () -> Unit, enabled: Boolean) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("当前可用余额", style = MaterialTheme.typography.labelLarge, color = Brand.Muted, modifier = Modifier.weight(1f))
        TextButton(onClick = onDetails, enabled = enabled, contentPadding = PaddingValues(horizontal = 6.dp),
            modifier = Modifier.heightIn(min = 48.dp).testTag("wallet-balance-details")) {
            Text("余额明细 ›", style = MaterialTheme.typography.labelLarge, color = Brand.Cyan)
        }
    }
    val formatted = wallet?.spendableUnits?.let(::formatCoins) ?: "— Coins"
    val amount = formatted.removeSuffix(" Coins")
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        GlowingCoinIcon(44.dp)
        Text(buildAnnotatedString {
            withStyle(SpanStyle(fontSize = if (amount.length > 9) 30.sp else 38.sp, fontWeight = FontWeight.ExtraBold)) { append(amount) }
            withStyle(SpanStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = TopUpGold)) { append(" Coins") }
        }, style = MaterialTheme.typography.headlineLarge.copy(lineHeight = 46.sp), color = Brand.Text,
            modifier = Modifier.weight(1f).testTag("wallet-balance"))
    }
    walletCompositionLine(wallet)?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = Brand.Muted, modifier = Modifier.testTag("wallet-composition"))
    }
}

// Six-tier + bottom-settlement checkout (Yi 2026-12-25, same structure as web/mobile):
// selectable tier cards (selected = blue border + top-right blue check), a channel switch
// with real brand icons that stays visible for every tier (WeChat greyed outside CNY
// 30/50, stale WeChat choice falls back to Alipay), and a bottom settlement bar
// (应付金额 / 预计到账 / 立即充值) that enters the original order flow. Light blue-white
// cards sit on the dark wallet surface.
private val CardInk = Color(0xFF173F4D)
private val CardMuted = Color(0xFF7A8B99)
private val CardBorder = Color(0xFFDCEBF2)
private val CardDisabledInk = Color(0xFF9DB2BE)
private val CardSelectedBlue = Color(0xFF155CFF)
private val CardShape = RoundedCornerShape(12.dp)
private val CardButtonShape = RoundedCornerShape(10.dp)
private val GreyFilter = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) })

/** Real brand icon for a channel; greyed (desaturated) when the tier cannot use it. */
@Composable
private fun PaymentMethodBrandIcon(method: RechargePaymentMethod, greyed: Boolean, size: Dp = 28.dp) {
    Image(painterResource(when (method) {
        RechargePaymentMethod.Alipay -> R.drawable.brand_alipay
        RechargePaymentMethod.WechatPay -> R.drawable.brand_wechat_pay
    }), null, modifier = Modifier.size(size),
        alpha = if (greyed) .45f else 1f,
        colorFilter = if (greyed) GreyFilter else null)
}

@Composable
private fun SelectedCheckBadge(modifier: Modifier = Modifier) {
    Box(modifier.size(20.dp).clip(RoundedCornerShape(50)).background(CardSelectedBlue),
        contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(12.dp)) {
            val w = size.width; val h = size.height; val stroke = 2.dp.toPx()
            drawLine(Color.White, Offset(w * .16f, h * .54f), Offset(w * .42f, h * .78f), stroke, StrokeCap.Round)
            drawLine(Color.White, Offset(w * .42f, h * .78f), Offset(w * .86f, h * .24f), stroke, StrokeCap.Round)
        }
    }
}

/**
 * 支付宝 / 微信支付 channel switch. Rendered whenever the catalog offers more than one
 * channel; a channel the picked tier cannot use (WeChat outside CNY 30/50) stays
 * visible, greyed and disabled with its 仅30/50元 hint, instead of vanishing.
 */
@Composable
internal fun RechargeMethodSwitch(methods: List<RechargePaymentMethod>, selected: RechargePaymentMethod?,
    disabledMethods: Set<RechargePaymentMethod>, enabled: Boolean,
    onSelect: (RechargePaymentMethod) -> Unit) {
    Row(Modifier.fillMaxWidth().selectableGroup().testTag("recharge-payment-methods"),
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        methods.forEach { method ->
            val unavailable = method in disabledMethods
            val chosen = !unavailable && method == selected
            Box(Modifier.weight(1f).heightIn(min = 56.dp).clip(CardButtonShape)
                .background(if (unavailable) Color(0xFFE8EEF2) else Color(0xFFFFFFFF))
                .border(if (chosen) 2.dp else 1.dp,
                    if (chosen) CardSelectedBlue else CardBorder, CardButtonShape)
                .selectable(selected = chosen, enabled = enabled && !unavailable, role = Role.RadioButton,
                    onClick = { onSelect(method) })
                .testTag("recharge-method-${method.wire}"),
                contentAlignment = Alignment.Center) {
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                    PaymentMethodBrandIcon(method, greyed = unavailable)
                    Column {
                        Text(method.tabTitle, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                            color = if (unavailable) CardDisabledInk else CardInk)
                        if (unavailable && method == RechargePaymentMethod.WechatPay)
                            Text("仅30/50元", fontSize = 11.sp, color = CardDisabledInk, maxLines = 1,
                                modifier = Modifier.testTag("recharge-method-wechat-hint"))
                    }
                }
                if (chosen) SelectedCheckBadge(Modifier.align(Alignment.TopEnd).padding(6.dp))
            }
        }
    }
}

/**
 * One selectable tier card: Coins + CNY amount (+ server bonus/promotion when present).
 * Picking a card never creates an order and never names a channel; the bottom
 * settlement bar owns order creation for the picked tier + resolved channel.
 */
@Composable
internal fun RechargeOfferCard(offer: RechargeOffer, selected: Boolean, enabled: Boolean,
    unsupportedNote: String?, onSelect: () -> Unit, modifier: Modifier = Modifier) {
    Box(modifier.clip(CardShape)
        .background(Brush.linearGradient(listOf(Color(0xFFFFFFFF), Color(0xFFEAF6FB))))
        .border(if (selected) 2.dp else 1.dp, if (selected) CardSelectedBlue else CardBorder, CardShape)
        .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
        .padding(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.fillMaxWidth().padding(end = 22.dp)) {
            offer.promotion?.let { promotion ->
                Text(promotion.label, style = MaterialTheme.typography.labelSmall, fontSize = 10.sp,
                    color = Color(0xFF7A4A0C), fontWeight = FontWeight.Bold,
                    modifier = Modifier.background(Brush.horizontalGradient(listOf(TopUpGold, TopUpGoldDeep)),
                        RoundedCornerShape(6.dp)).padding(horizontal = 7.dp, vertical = 2.dp)
                        .testTag("recharge-promotion-${offer.offerRef}"))
            }
            Text(formatCoins(offer.paidCoinUnits), fontSize = 20.sp, fontWeight = FontWeight.ExtraBold,
                color = if (enabled || selected) CardInk else CardDisabledInk, maxLines = 1)
            Text(formatMoney(offer.amountMinor, offer.currency, offer.currencyExponent),
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled || selected) CardMuted else CardDisabledInk, maxLines = 1,
                modifier = Modifier.testTag("recharge-price-${offer.offerRef}"))
            rechargeBonusBadge(offer)?.let { badge ->
                Text(badge, style = MaterialTheme.typography.labelSmall, color = Color(0xFFB7791F),
                    fontWeight = FontWeight.SemiBold, modifier = Modifier.testTag("recharge-bonus-${offer.offerRef}"))
            }
            unsupportedNote?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = CardMuted,
                    modifier = Modifier.testTag("recharge-unsupported-${offer.offerRef}"))
            }
        }
        if (selected) SelectedCheckBadge(Modifier.align(Alignment.TopEnd)
            .testTag("recharge-selected-check-${offer.offerRef}"))
    }
}

/**
 * Bottom settlement: 应付金额 / 预计到账 for the picked tier and the single
 * 立即充值 capsule. Tapping it enters the original guarded order flow
 * (create order for exactly this tier + channel, then open its payment entry).
 */
@Composable
internal fun RechargeSettlement(offer: RechargeOffer?, enabled: Boolean, busy: Boolean, onSubmit: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth().testTag("recharge-settlement")) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text("应付金额", style = MaterialTheme.typography.labelMedium, color = Brand.Muted)
                Text(offer?.let { rechargePriceText(it) } ?: "—", fontSize = 20.sp,
                    fontWeight = FontWeight.ExtraBold, color = Brand.Text, maxLines = 1,
                    modifier = Modifier.testTag("recharge-payable"))
            }
            Column(Modifier.weight(1f)) {
                Text("预计到账", style = MaterialTheme.typography.labelMedium, color = Brand.Muted)
                Text(offer?.let { formatCoins(it.paidCoinUnits) } ?: "—", fontSize = 20.sp,
                    fontWeight = FontWeight.ExtraBold, color = Brand.Text, maxLines = 1,
                    modifier = Modifier.testTag("recharge-arrival"))
            }
        }
        Button(onClick = onSubmit, enabled = enabled, shape = RoundedCornerShape(50),
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(RoundedCornerShape(50))
                .background(if (enabled) Brush.horizontalGradient(
                    listOf(Brand.ActionStart, Brand.ActionMiddle, Brand.ActionEnd))
                    else Brush.horizontalGradient(listOf(Brand.Disabled, Brand.Disabled)))
                .testTag("recharge-submit"),
            colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent, contentColor = Color.White,
                disabledContainerColor = Color.Transparent, disabledContentColor = Brand.DisabledText),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp)) {
            Text(if (busy) "正在创建订单…" else "立即充值", fontSize = 17.sp, fontWeight = FontWeight.Bold)
        }
        Text("支付成功后，Coins 将到账至您的账户。", style = MaterialTheme.typography.bodySmall,
            color = Brand.Muted, modifier = Modifier.testTag("recharge-arrival-note"))
    }
}

/** Drawn WeChat-style mark: two overlapping green speech bubbles on a white plate. Decorative only. */
@Composable
internal fun WechatPayMark(size: Dp) {
    Surface(color = Color.White, shape = RoundedCornerShape(9.dp), modifier = Modifier.size(size)) {
        Canvas(Modifier.fillMaxSize().padding(size * 0.14f)) {
            val w = this.size.width; val h = this.size.height
            // Back bubble (upper left) and front bubble (lower right), each with two eye dots.
            drawOval(Color(0xFF07C160), topLeft = Offset(w * .02f, h * .06f), size = Size(w * .66f, h * .52f))
            drawCircle(Color.White, radius = w * .045f, center = Offset(w * .24f, h * .30f))
            drawCircle(Color.White, radius = w * .045f, center = Offset(w * .46f, h * .30f))
            drawOval(Color(0xFF07C160).copy(alpha = .92f), topLeft = Offset(w * .34f, h * .40f), size = Size(w * .64f, h * .50f))
            drawCircle(Color.White, radius = w * .04f, center = Offset(w * .56f, h * .62f))
            drawCircle(Color.White, radius = w * .04f, center = Offset(w * .76f, h * .62f))
        }
    }
}
