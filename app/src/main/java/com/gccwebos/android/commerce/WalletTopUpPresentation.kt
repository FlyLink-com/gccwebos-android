package com.gccwebos.android.commerce

/**
 * Pure presentation rules for the wallet top-up (钱包充值) screen. No pricing, bonus tier or
 * payment method is invented here: everything is derived from server-returned offers/wallet.
 */

/** Promotion labels a server-provided offer may carry. Nothing assigns them on the client. */
enum class RechargePromotion(val label: String) { Value("超值"), Popular("热门推荐") }

/**
 * Payment methods this client can actually complete. The order API accepts
 * paymentMethod "alipay" or "wechat_pay" alongside offerRef + idempotencyKey, and both have a
 * real order/handoff path (aggregate payment page, then the Alipay / WeChat app). Client order
 * is the default priority: Alipay first, so it stays the default whenever an offer lists it.
 * Add entries here only together with a real order/handoff path for that method.
 */
internal enum class RechargePaymentMethod(val wire: String, val title: String, val subtitle: String, val tabTitle: String) {
    Alipay("alipay", "支付宝支付", "安全便捷的在线支付方式", "支付宝"),
    WechatPay("wechat_pay", "微信支付", "使用微信完成付款", "微信支付"),
}

internal val ClientRechargePaymentMethods: List<RechargePaymentMethod> =
    listOf(RechargePaymentMethod.Alipay, RechargePaymentMethod.WechatPay)

/** Default method for the methods on offer: Alipay when listed, otherwise the first available. */
internal fun defaultRechargeMethod(methods: List<RechargePaymentMethod>): RechargePaymentMethod? =
    methods.firstOrNull()

/** Short customer-facing name for a wire payment method, e.g. in order details. */
internal fun rechargeMethodLabel(wire: String): String = when (wire) {
    RechargePaymentMethod.Alipay.wire -> "支付宝"
    RechargePaymentMethod.WechatPay.wire -> "微信支付"
    else -> "PayPal"
}

/**
 * The WeChat channel only accepts fixed CNY 30 / CNY 50 orders, even when the server lists
 * wechat_pay for every tier. Alipay has no such client-side amount restriction. This is a
 * channel limit, not a price the client invents: the offer's own server amount decides.
 */
internal const val WechatRechargeAmountNote = "微信支付仅支持30/50元，其他金额请使用支付宝。"

internal fun rechargeAmountSupported(offer: RechargeOffer, method: RechargePaymentMethod?): Boolean {
    if (method != RechargePaymentMethod.WechatPay) return true
    if (offer.currency != "CNY" || offer.currencyExponent !in 0..9) return false
    var scale = 1L
    repeat(offer.currencyExponent) { scale *= 10L }
    return offer.amountMinor == 30L * scale || offer.amountMinor == 50L * scale
}

/** Tile note when an offer cannot be paid with the selected method. */
internal fun rechargeUnsupportedNote(offer: RechargeOffer, method: RechargePaymentMethod?): String? = when {
    method == null -> null
    method == RechargePaymentMethod.WechatPay && !rechargeAmountSupported(offer, method) ->
        WechatRechargeAmountNote
    else -> "暂不支持" + method.title.removeSuffix("支付")
}

/** Methods payable for at least one current server offer AND completable by this client, in client order. */
internal fun availableRechargeMethods(offers: List<RechargeOffer>,
    client: List<RechargePaymentMethod> = ClientRechargePaymentMethods): List<RechargePaymentMethod> =
    client.filter { method -> offers.any { rechargeOfferPayable(it, method) } }

/**
 * An offer is payable with [method] only when the server lists that method for it and the
 * channel accepts its amount (WeChat: CNY 30 / 50 only; Alipay: every server tier).
 */
internal fun rechargeOfferPayable(offer: RechargeOffer, method: RechargePaymentMethod?): Boolean =
    method != null && method.wire in offer.paymentMethods && rechargeAmountSupported(offer, method)

/** A tier can be picked when at least one client-completable channel can pay it. */
internal fun rechargeOfferSelectable(offer: RechargeOffer): Boolean =
    ClientRechargePaymentMethods.any { rechargeOfferPayable(offer, it) }

/**
 * Six-tier + bottom-settlement layout (Yi 2026-12-25, same structure as web/mobile):
 * picking a tier never names a channel. An explicit choice wins while it is still a
 * current, selectable offer; otherwise the first selectable offer (server order) is
 * pre-selected, but only while [defaultAllowed]. A changed directory never silently
 * adopts a new price: the user must choose again.
 */
internal fun effectiveRechargeTierSelection(offers: List<RechargeOffer>, explicit: RechargeOffer?,
    defaultAllowed: Boolean = true): RechargeOffer? {
    explicit?.takeIf { chosen -> offers.any { it == chosen } && rechargeOfferSelectable(chosen) }?.let { return it }
    if (!defaultAllowed) return null
    return offers.firstOrNull { rechargeOfferSelectable(it) }
}

/**
 * Channel for the picked tier: the user's channel while that tier can pay with it,
 * otherwise the first channel the tier can pay with (Alipay priority). A stale WeChat
 * choice therefore falls back to Alipay on a non-30/50 tier instead of blocking it.
 */
internal fun resolveRechargeMethod(offer: RechargeOffer?, selected: RechargePaymentMethod?): RechargePaymentMethod? {
    offer ?: return null
    if (selected != null && rechargeOfferPayable(offer, selected)) return selected
    return ClientRechargePaymentMethods.firstOrNull { rechargeOfferPayable(offer, it) }
}

/**
 * Highlighted tile: an explicit user choice wins while it is still a current, payable offer.
 * Otherwise the first payable offer (server order, no upsell bias) is pre-selected, but only while
 * [defaultAllowed] — i.e. the directory is still the one first shown on this visit. A changed
 * directory never silently adopts a new price: the user must choose again.
 * Retained as a pure rule for tests; the six-tier layout selects via [effectiveRechargeTierSelection].
 */
internal fun effectiveRechargeSelection(offers: List<RechargeOffer>, explicit: RechargeOffer?,
    method: RechargePaymentMethod?, defaultAllowed: Boolean = true): RechargeOffer? {
    explicit?.takeIf { chosen -> offers.any { it == chosen } && rechargeOfferPayable(chosen, method) }?.let { return it }
    if (!defaultAllowed) return null
    return offers.firstOrNull { rechargeOfferPayable(it, method) }
}

/** The default may apply only to the first directory loaded on this visit. */
internal fun rechargeDefaultAllowed(initialDirectory: List<RechargeOffer>?, shown: List<RechargeOffer>): Boolean =
    initialDirectory != null && initialDirectory.isNotEmpty() && initialDirectory == shown

/** Bonus badge text, shown only when the server supplied a positive bonus. */
internal fun rechargeBonusBadge(offer: RechargeOffer): String? =
    offer.bonusCoinUnits?.takeIf { it > 0 }?.let { "送$it Coins" }

/** Customer-facing price: "￥100.00" for CNY, otherwise the existing fixed-point "USD 1.00" form. */
internal fun rechargePriceText(amountMinor: Long, currency: String, currencyExponent: Int): String {
    val formatted = formatMoney(amountMinor, currency, currencyExponent)
    return if (currency == "CNY") "￥" + formatted.removePrefix("CNY ") else formatted
}

internal fun rechargePriceText(offer: RechargeOffer): String =
    rechargePriceText(offer.amountMinor, offer.currency, offer.currencyExponent)

/**
 * One-line composition of the spendable balance from the real wallet buckets. Reward coins are
 * part of spendable funds, so they are listed whenever non-zero to keep the line truthful.
 * Held / pending funds are not spendable and live in the balance-detail view only.
 */
internal fun walletCompositionLine(wallet: Wallet?): String? {
    wallet ?: return null
    val parts = mutableListOf("已购 ${wallet.paidCoins}", "赠送 ${wallet.bonusCoins}")
    if (wallet.rewardCoins > 0) parts += "奖励 ${wallet.rewardCoins}"
    return "含 " + parts.joinToString(" · ")
}
