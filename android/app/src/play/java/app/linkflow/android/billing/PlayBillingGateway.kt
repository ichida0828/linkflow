package app.linkflow.android.billing

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import app.linkflow.android.data.AuthStore
import app.linkflow.android.data.Entitlement
import app.linkflow.android.data.SubscriptionBilling
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Period

/** play 版: Play Billing の定期購入 `linkflow_cloud` を扱う実装 */
fun createSubscriptionBilling(
    context: Context,
    authStore: AuthStore,
    onEntitlementChanged: () -> Unit,
): SubscriptionBilling = PlayBillingGateway(context.applicationContext, authStore, onEntitlementChanged)

/**
 * 外出先の通信の定期購入（Play Billing）。
 * - 購入・状態の取得・acknowledge を行い、purchaseToken を AuthStore に保存する（中継へ送るヘッダーに使う）。
 * - 無料期間は Play Console のオファーで決める。Play は「この人が使えるオファー」だけを返すので、
 *   無料期間付きがあれば優先して選び、その期間を画面に伝える（なければ無料とは出さない）。
 */
internal class PlayBillingGateway(
    private val context: Context,
    private val authStore: AuthStore,
    private val onEntitlementChanged: () -> Unit,
) : SubscriptionBilling {

    private val _state = MutableStateFlow(SubscriptionBilling.State())
    override val state: StateFlow<SubscriptionBilling.State> = _state.asStateFlow()

    private val trial = TrialReminderNotifier(context, authStore, manageSubscriptionUrl())

    @Volatile
    private var productDetails: ProductDetails? = null

    private val purchasesListener = PurchasesUpdatedListener { result, purchases ->
        when (result.responseCode) {
            BillingClient.BillingResponseCode.OK -> handlePurchases(purchases.orEmpty())
            BillingClient.BillingResponseCode.USER_CANCELED -> Unit
            else -> _state.value = _state.value.copy(message = "購入を完了できませんでした（コード ${result.responseCode}）")
        }
    }

    private val client: BillingClient = BillingClient.newBuilder(context)
        .setListener(purchasesListener)
        .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
        .enableAutoServiceReconnection()
        .build()

    /** Play へ接続してから block を実行する。接続できなければ状態に理由を出す */
    private fun withConnection(block: () -> Unit) {
        if (client.isReady) {
            block()
            return
        }
        client.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    block()
                } else {
                    _state.value = _state.value.copy(
                        status = if (_state.value.status == SubscriptionBilling.Status.UNKNOWN) {
                            SubscriptionBilling.Status.NOT_SUBSCRIBED
                        } else {
                            _state.value.status
                        },
                        plans = emptyList(),
                        message = "Google Play に接続できませんでした（コード ${result.responseCode}）",
                    )
                }
            }

            override fun onBillingServiceDisconnected() = Unit
        })
    }

    override fun refresh() {
        trial.schedule()
        withConnection {
            queryPurchases()
            queryProduct()
        }
    }

    private fun queryPurchases() {
        val params = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.SUBS)
            .build()
        client.queryPurchasesAsync(params) { result, purchases ->
            if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                handlePurchases(purchases)
            } else {
                _state.value = _state.value.copy(message = "購入状態を取得できませんでした（コード ${result.responseCode}）")
            }
        }
    }

    private fun queryProduct() {
        val product = QueryProductDetailsParams.Product.newBuilder()
            .setProductId(Entitlement.PLAY_PRODUCT_ID)
            .setProductType(BillingClient.ProductType.SUBS)
            .build()
        val params = QueryProductDetailsParams.newBuilder().setProductList(listOf(product)).build()
        client.queryProductDetailsAsync(params) { result, queryResult ->
            val details = queryResult.productDetailsList.firstOrNull()
            if (result.responseCode == BillingClient.BillingResponseCode.OK && details != null) {
                productDetails = details
                _state.value = _state.value.copy(plans = pickOffers(details).mapNotNull(::toPlan))
            } else {
                _state.value = _state.value.copy(plans = emptyList())
            }
        }
    }

    /** オファーの無料期間（ISO 8601）。なければ null */
    private fun freeTrialPeriod(offer: ProductDetails.SubscriptionOfferDetails): String? =
        offer.pricingPhases.pricingPhaseList.firstOrNull { it.priceAmountMicros == 0L }?.billingPeriod

    /** 基本プラン（月払い・年払い）ごとに 1 つ、無料期間のあるオファーを優先して選ぶ。期間の短い順 */
    private fun pickOffers(details: ProductDetails): List<ProductDetails.SubscriptionOfferDetails> =
        details.subscriptionOfferDetails.orEmpty()
            .groupBy { it.basePlanId }
            .values
            .map { offers -> offers.firstOrNull { freeTrialPeriod(it) != null } ?: offers.first() }
            .sortedBy { toPlan(it)?.months ?: Int.MAX_VALUE }

    private fun toPlan(offer: ProductDetails.SubscriptionOfferDetails): SubscriptionBilling.Plan? {
        val phase = offer.pricingPhases.pricingPhaseList.lastOrNull() ?: return null
        return SubscriptionBilling.Plan(
            id = offer.basePlanId,
            months = runCatching { Period.parse(phase.billingPeriod) }.getOrNull()
                ?.takeIf { it.days == 0 }?.toTotalMonths()?.toInt()?.takeIf { it > 0 },
            priceText = offerPriceText(offer) ?: return null,
            priceMicros = phase.priceAmountMicros,
            freeTrialPeriod = freeTrialPeriod(offer),
        )
    }

    /** 無料期間のあとの通常価格を表示用の文字にする */
    private fun offerPriceText(offer: ProductDetails.SubscriptionOfferDetails): String? {
        val phase = offer.pricingPhases.pricingPhaseList.lastOrNull() ?: return null
        val unit = when (phase.billingPeriod) {
            "P1M" -> "月"
            "P1Y" -> "年"
            else -> null
        }
        return if (unit != null) "${phase.formattedPrice} / $unit" else phase.formattedPrice
    }

    /** 購入の一覧から資格の状態を決め、有効な購入の token を保存する。未 acknowledge なら acknowledge する */
    private fun handlePurchases(purchases: List<Purchase>) {
        val mine = purchases.filter { purchase -> purchase.productsList.any { it.productId == Entitlement.PLAY_PRODUCT_ID } }
        val purchased = mine.firstOrNull { it.purchaseState == Purchase.PurchaseState.PURCHASED }
        val pending = mine.firstOrNull { it.purchaseState == Purchase.PurchaseState.PENDING }
        val before = authStore.playPurchaseToken to authStore.playSubscriptionActive
        when {
            purchased != null -> {
                authStore.playPurchaseToken = purchased.purchaseToken
                authStore.playSubscriptionActive = true
                _state.value = _state.value.copy(status = SubscriptionBilling.Status.ACTIVE, message = null)
                if (!purchased.isAcknowledged) acknowledge(purchased)
                trial.onPurchased(purchased.purchaseTime, willRenew = purchased.isAutoRenewing)
                checkTrialReminder()
            }
            pending != null -> {
                _state.value = _state.value.copy(status = SubscriptionBilling.Status.PENDING, message = null)
            }
            else -> {
                authStore.playPurchaseToken = null
                authStore.playSubscriptionActive = false
                trial.onNoPurchase()
                _state.value = _state.value.copy(
                    status = SubscriptionBilling.Status.NOT_SUBSCRIBED,
                    trialReminder = null,
                    message = null,
                )
            }
        }
        if (before != (authStore.playPurchaseToken to authStore.playSubscriptionActive)) {
            onEntitlementChanged()
        }
    }

    /** 無料期間の終わりが近ければ知らせる */
    fun checkTrialReminder() {
        _state.value = _state.value.copy(trialReminder = trial.check())
    }

    override fun onTrialReminderSeen() {
        trial.markShown()
        _state.value = _state.value.copy(trialReminder = null)
    }

    private fun acknowledge(purchase: Purchase) {
        val params = AcknowledgePurchaseParams.newBuilder()
            .setPurchaseToken(purchase.purchaseToken)
            .build()
        client.acknowledgePurchase(params) { result ->
            if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                _state.value = _state.value.copy(message = "購入の確認に失敗しました。あとで自動的に再試行します")
            }
        }
    }

    override fun launchPurchase(activity: Activity, planId: String) {
        val details = productDetails
        val offer = details?.let(::pickOffers)?.firstOrNull { it.basePlanId == planId }
        if (details == null || offer == null) {
            _state.value = _state.value.copy(message = "購入できる商品を取得できていません。少し待ってからもう一度お試しください")
            refresh()
            return
        }
        val productParams = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(details)
            .setOfferToken(offer.offerToken)
            .build()
        val flowParams = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(productParams))
            .build()
        trial.onLaunchPurchase(freeTrialPeriod(offer), offerPriceText(offer))
        val result = client.launchBillingFlow(activity, flowParams)
        if (result.responseCode != BillingClient.BillingResponseCode.OK) {
            _state.value = _state.value.copy(message = "購入画面を開けませんでした（コード ${result.responseCode}）")
        }
    }

    override fun manageSubscriptionUrl(): String =
        "https://play.google.com/store/account/subscriptions?sku=${Entitlement.PLAY_PRODUCT_ID}&package=${context.packageName}"
}
