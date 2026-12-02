package com.funpixelnest.mgp.billing

import android.app.Activity
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams

/**
 * Coin packs as consumable Google Play in-app products ([packIds] = Play product ids = store_packs.ids).
 * Coins are added by the server ("verify-purchase") after it checked the purchase with Google Play; this class
 * only shows the payment sheet, hands finished purchases to the app and consumes them once credited.
 */
class CoinPackBilling(private val activity: Activity, private val packIds: List<String>) : CoinStore {
    override var available by mutableStateOf(false)
        private set
    private val prices = mutableStateMapOf<String, String>()
    private val details = mutableMapOf<String, ProductDetails>()

    private class Pending(
        val packId: String,
        val onPurchased: (CoinPurchase) -> Unit,
        val onPending: () -> Unit,
        val onError: (String?) -> Unit,
    )
    private var pending: Pending? = null

    private val client: BillingClient = BillingClient.newBuilder(activity)
        .setListener { result, purchases -> onPurchasesUpdated(result, purchases) }
        .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
        .enableAutoServiceReconnection()
        .build()

    init {
        start()
    }

    private fun start() {
        client.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                    Log.w(TAG, "billing setup: ${result.debugMessage}")
                    return
                }
                loadProducts()
            }

            override fun onBillingServiceDisconnected() = Unit
        })
    }

    private fun loadProducts() {
        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(
                packIds.map {
                    QueryProductDetailsParams.Product.newBuilder()
                        .setProductId(it)
                        .setProductType(BillingClient.ProductType.INAPP)
                        .build()
                },
            )
            .build()
        client.queryProductDetailsAsync(params) { result, query ->
            val list = query.productDetailsList
            activity.runOnUiThread {
                list.forEach { d ->
                    details[d.productId] = d
                    d.oneTimePurchaseOfferDetails?.formattedPrice?.let { prices[d.productId] = it }
                }
                available = result.responseCode == BillingClient.BillingResponseCode.OK && list.isNotEmpty()
                if (!available) Log.w(TAG, "no coin packs from Play: ${result.debugMessage} (${list.size} found)")
            }
        }
    }

    override fun price(packId: String): String? = prices[packId]

    override fun buy(
        packId: String,
        accountId: String,
        onPurchased: (CoinPurchase) -> Unit,
        onPending: () -> Unit,
        onError: (String?) -> Unit,
    ) {
        val d = details[packId]
        if (!client.isReady || d == null) {
            onError("The store isn't available right now. Please check that Google Play is installed and you're signed in, then try again.")
            if (client.isReady && details.isEmpty()) loadProducts()
            return
        }
        if (pending != null) return
        pending = Pending(packId, onPurchased, onPending, onError)
        val params = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(d).build()))
            // Lets the server check that the purchase belongs to this player.
            .setObfuscatedAccountId(accountId)
            .build()
        val launch = client.launchBillingFlow(activity, params)
        if (launch.responseCode != BillingClient.BillingResponseCode.OK) {
            pending = null
            onError("Couldn't open Google Play (${launch.debugMessage.ifBlank { "code ${launch.responseCode}" }}).")
        }
    }

    private fun onPurchasesUpdated(result: BillingResult, purchases: List<Purchase>?) {
        val p = pending
        pending = null
        when (result.responseCode) {
            BillingClient.BillingResponseCode.OK -> {
                val mine = purchases.orEmpty().filter { pu -> pu.products.any { it in packIds } }
                val done = mine.filter { it.purchaseState == Purchase.PurchaseState.PURCHASED }
                activity.runOnUiThread {
                    when {
                        done.isNotEmpty() -> done.forEach { pu ->
                            val purchase = CoinPurchase(pu.products.first { it in packIds }, pu.purchaseToken, pu.originalJson, pu.signature)
                            (p?.onPurchased ?: lateHandler)?.invoke(purchase)
                        }
                        mine.isNotEmpty() -> p?.onPending?.invoke()
                        else -> p?.onError?.invoke(null)
                    }
                }
            }
            BillingClient.BillingResponseCode.USER_CANCELED -> activity.runOnUiThread { p?.onError?.invoke(null) }
            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> activity.runOnUiThread {
                // An earlier purchase of this pack wasn't consumed yet: finish it first.
                p?.onError?.invoke("Your previous purchase of this pack is still being added. Please try again in a moment.")
                unfinished { list -> list.forEach { lateHandler?.invoke(it) } }
            }
            else -> activity.runOnUiThread {
                p?.onError?.invoke("The purchase didn't go through (${result.debugMessage.ifBlank { "code ${result.responseCode}" }}).")
            }
        }
    }

    /** Receives purchases that complete outside a buy() call (pending payments finishing later, recoveries). */
    override var lateHandler: ((CoinPurchase) -> Unit)? = null

    override fun unfinished(onResult: (List<CoinPurchase>) -> Unit) {
        if (!client.isReady) {
            onResult(emptyList())
            return
        }
        val params = QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.INAPP).build()
        client.queryPurchasesAsync(params) { result, purchases ->
            val list = if (result.responseCode != BillingClient.BillingResponseCode.OK) emptyList() else purchases
                .filter { it.purchaseState == Purchase.PurchaseState.PURCHASED }
                .mapNotNull { pu -> pu.products.firstOrNull { it in packIds }?.let { CoinPurchase(it, pu.purchaseToken, pu.originalJson, pu.signature) } }
            activity.runOnUiThread { onResult(list) }
        }
    }

    override fun consume(purchase: CoinPurchase) {
        val params = ConsumeParams.newBuilder().setPurchaseToken(purchase.purchaseToken).build()
        client.consumeAsync(params) { r, _ ->
            // ITEM_NOT_OWNED: the server already consumed it.
            if (r.responseCode != BillingClient.BillingResponseCode.OK && r.responseCode != BillingClient.BillingResponseCode.ITEM_NOT_OWNED) {
                Log.w(TAG, "consume: ${r.debugMessage}")
            }
        }
    }

    private companion object {
        const val TAG = "FpnCoinBilling"
    }
}
