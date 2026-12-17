package app.linkflow.android.billing

import android.content.Context
import app.linkflow.android.data.AuthStore
import app.linkflow.android.data.NoSubscriptionBilling
import app.linkflow.android.data.SubscriptionBilling

/** git 版: 課金なし。play 版は src/play の同名ファイルが Play Billing の実装を返す */
@Suppress("UNUSED_PARAMETER")
fun createSubscriptionBilling(
    context: Context,
    authStore: AuthStore,
    onEntitlementChanged: () -> Unit,
): SubscriptionBilling = NoSubscriptionBilling()
