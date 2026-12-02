package com.funpixelnest.mgp.billing

/**
 * A Google Play purchase of a coin pack that the server still has to credit (and the device to consume).
 * [originalJson] and [signature] are Google Play's signed purchase data; the server checks the signature.
 */
data class CoinPurchase(val productId: String, val purchaseToken: String, val originalJson: String = "", val signature: String = "")

/**
 * Coin packs sold through the platform store (Google Play on Android). Product ids are the store pack ids
 * (store_packs.id, e.g. "coins_10k"). The coins are only ever added by the server after it checked the
 * purchase with Google Play; this class only runs the payment sheet and consumes purchases afterwards.
 */
interface CoinStore {
    /** Google Play is connected and the packs were found (read in composition: changes recompose). */
    val available: Boolean

    /** The localized price Google Play shows for [packId] (e.g. "$0.99"), or null while unknown. */
    fun price(packId: String): String?

    /**
     * Opens the Google Play payment sheet for [packId]. [accountId] (the player id) is attached to the purchase so
     * the server can check the purchase was made by this player. [onPurchased] runs for a finished payment,
     * [onPending] when Google Play is still waiting for the money, [onError] with a message for the player
     * (null when the player simply closed the sheet).
     */
    fun buy(
        packId: String,
        accountId: String,
        onPurchased: (CoinPurchase) -> Unit,
        onPending: () -> Unit,
        onError: (String?) -> Unit,
    )

    /** Paid purchases Google Play still holds unconsumed (e.g. the app closed before the coins were added). */
    fun unfinished(onResult: (List<CoinPurchase>) -> Unit)

    /** Marks a credited purchase as used on Google Play, so the pack can be bought again. */
    fun consume(purchase: CoinPurchase)

    /** Receives purchases that finish outside [buy] (a pending payment completing later, an older purchase). */
    var lateHandler: ((CoinPurchase) -> Unit)?
}

/** Platforms without a store (web, demo): no packs for sale. */
object NoCoinStore : CoinStore {
    override val available: Boolean = false
    override fun price(packId: String): String? = null
    override fun buy(packId: String, accountId: String, onPurchased: (CoinPurchase) -> Unit, onPending: () -> Unit, onError: (String?) -> Unit) =
        onError("Coin packs can be bought in the Android app from Google Play.")
    override fun unfinished(onResult: (List<CoinPurchase>) -> Unit) = onResult(emptyList())
    override fun consume(purchase: CoinPurchase) = Unit
    override var lateHandler: ((CoinPurchase) -> Unit)? = null
}
