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

// Card checkout (2026-12-25 unified design, same structure as mobile): channel tabs on top,
// two-column tier cards, each card carries its own full-width channel pay button. Light
// blue-white gradient cards with reduced corner radius sit on the dark wallet surface.
private val CardInk = Color(0xFF173F4D)
private val CardMuted = Color(0xFF7A8B99)
private val CardBorder = Color(0xFFDCEBF2)
private val CardDisabledInk = Color(0xFF9DB2BE)
private val AlipayTeal = listOf(Color(0xFF0D93AC), Color(0xFF19B8CC))
private val WechatGreen = listOf(Color(0xFF07C160), Color(0xFF05A84F))
private val CardShape = RoundedCornerShape(12.dp)
private val CardButtonShape = RoundedCornerShape(10.dp)

private fun channelGradient(method: RechargePaymentMethod): List<Color> = when (method) {
    RechargePaymentMethod.Alipay -> AlipayTeal
    RechargePaymentMethod.WechatPay -> WechatGreen
}

/** 支付宝 / 微信支付 channel tabs. Switching only changes which channel each card pays with. */
@Composable
internal fun RechargeMethodTabs(methods: List<RechargePaymentMethod>, selected: RechargePaymentMethod?,
    enabled: Boolean, onSelect: (RechargePaymentMethod) -> Unit) {
    Row(Modifier.fillMaxWidth().selectableGroup().testTag("recharge-payment-methods"),
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        methods.forEach { method ->
            val chosen = method == selected
            Box(Modifier.weight(1f).heightIn(min = 52.dp).clip(CardButtonShape)
                .background(if (chosen) Brush.horizontalGradient(channelGradient(method))
                    else Brush.horizontalGradient(listOf(Color(0xFFFFFFFF), Color(0xFFF4FAFC))))
                .border(1.dp, if (chosen) Color.Transparent else CardBorder, CardButtonShape)
                .selectable(selected = chosen, enabled = enabled, role = Role.RadioButton,
                    onClick = { onSelect(method) })
                .testTag("recharge-method-${method.wire}"),
                contentAlignment = Alignment.Center) {
                Text(method.tabTitle, fontSize = 17.sp, fontWeight = FontWeight.Bold,
                    color = if (chosen) Color.White else CardInk)
            }
        }
    }
}

/**
 * One tier card: Coins, CNY amount, and a full-width channel pay button. Tapping the button
 * creates the order for exactly this tier + channel (the flow re-checks the offer snapshot).
 * Unsupported tiers (e.g. WeChat non-30/50) render greyed with the button disabled.
 */
@Composable
internal fun RechargeOfferCard(offer: RechargeOffer, method: RechargePaymentMethod?, enabled: Boolean,
    unsupportedNote: String?, onPay: () -> Unit, modifier: Modifier = Modifier) {
    val payable = enabled && method != null
    Column(modifier.clip(CardShape)
        .background(Brush.linearGradient(listOf(Color(0xFFFFFFFF), Color(0xFFEAF6FB))))
        .border(1.dp, CardBorder, CardShape)
        .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        offer.promotion?.let { promotion ->
            Text(promotion.label, style = MaterialTheme.typography.labelSmall, fontSize = 10.sp,
                color = Color(0xFF7A4A0C), fontWeight = FontWeight.Bold,
                modifier = Modifier.background(Brush.horizontalGradient(listOf(TopUpGold, TopUpGoldDeep)),
                    RoundedCornerShape(6.dp)).padding(horizontal = 7.dp, vertical = 2.dp)
                    .testTag("recharge-promotion-${offer.offerRef}"))
        }
        Text(formatCoins(offer.paidCoinUnits), fontSize = 20.sp, fontWeight = FontWeight.ExtraBold,
            color = if (payable) CardInk else CardDisabledInk, maxLines = 1)
        Text(formatMoney(offer.amountMinor, offer.currency, offer.currencyExponent),
            style = MaterialTheme.typography.bodyMedium,
            color = if (payable) CardMuted else CardDisabledInk, maxLines = 1,
            modifier = Modifier.testTag("recharge-price-${offer.offerRef}"))
        rechargeBonusBadge(offer)?.let { badge ->
            Text(badge, style = MaterialTheme.typography.labelSmall, color = Color(0xFFB7791F),
                fontWeight = FontWeight.SemiBold, modifier = Modifier.testTag("recharge-bonus-${offer.offerRef}"))
        }
        Spacer(Modifier.height(8.dp))
        Button(onClick = onPay, enabled = payable, shape = CardButtonShape,
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(CardButtonShape)
                .background(if (payable && method != null) Brush.horizontalGradient(channelGradient(method))
                    else Brush.horizontalGradient(listOf(Color(0xFFC9D4DB), Color(0xFFC9D4DB))))
                .testTag("recharge-pay-${offer.offerRef}"),
            colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent, contentColor = Color.White,
                disabledContainerColor = Color.Transparent, disabledContentColor = Color.White.copy(alpha = .85f)),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)) {
            if (method != null) {
                PaymentMethodMark(method)
                Spacer(Modifier.width(8.dp))
                Text(method.title, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            } else Text("暂不可用", fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        }
        unsupportedNote?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = CardMuted,
                modifier = Modifier.testTag("recharge-unsupported-${offer.offerRef}"))
        }
    }
}

@Composable
private fun PaymentMethodMark(method: RechargePaymentMethod) {
    when (method) {
        RechargePaymentMethod.Alipay -> Surface(color = Color(0xFFF0F9FF), shape = RoundedCornerShape(9.dp), modifier = Modifier.size(36.dp)) {
            Image(painterResource(R.drawable.brand_alipay), null, modifier = Modifier.padding(4.dp))
        }
        RechargePaymentMethod.WechatPay -> WechatPayMark(36.dp)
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
