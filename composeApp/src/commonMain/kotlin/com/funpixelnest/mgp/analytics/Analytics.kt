package com.funpixelnest.mgp.analytics

/**
 * App analytics (Firebase Analytics on Android). Event and parameter names use Firebase's rules:
 * lowercase letters, digits and underscores, up to 40 characters.
 */
interface Analytics {
    fun event(name: String, params: Map<String, Any?> = emptyMap())

    /** A page the player is looking at ("games", "store", "game_detail"…). */
    fun screen(name: String)

    /** Signed-in player (also used for crash reports). */
    fun setUser(playerId: String?)

    /** A fact about the player used to split reports (level, league, sign-in method…). Up to 36 characters. */
    fun setUserProperty(name: String, value: String?) = Unit
}

/** Does nothing (web, iOS for now, previews). */
object NoAnalytics : Analytics {
    override fun event(name: String, params: Map<String, Any?>) = Unit
    override fun screen(name: String) = Unit
    override fun setUser(playerId: String?) = Unit
}

/**
 * Event names used by the app, in one place. Parameters are listed next to each event.
 * Common parameters: game_id, tournament_id, mode (tournament | duel | practice), entry_fee (coins).
 * Firebase's own event names are used where one exists (login, sign_up, earn_virtual_currency,
 * spend_virtual_currency), so they show up in Firebase's standard reports too.
 */
object AnalyticsEvents {
    // Account
    const val LOGIN = "login"                                // method (guest | google | apple …)
    const val SIGN_UP = "sign_up"                            // method (first time this player plays)
    const val LOGOUT = "logout"
    const val ACCOUNT_DELETED = "account_deleted"

    // Choosing and playing games
    const val GAME_SELECTED = "game_selected"                // game_id, source (lobby | all_games | leaderboard)
    const val HOW_TO_PLAY = "how_to_play_viewed"             // game_id, where (game_detail | pause)
    const val TOURNAMENT_JOINED = "tournament_joined"        // game_id, tournament_id, entry_fee, pool_size, mode, coins_before
    const val TOURNAMENT_JOIN_FAILED = "tournament_join_failed" // game_id, tournament_id, entry_fee, reason (no_coins | error)
    const val PRACTICE_START = "practice_start"              // game_id
    const val MATCH_START = "match_start"                    // game_id, tournament_id, mode, entry_fee
    const val MATCH_PAUSED = "match_paused"                  // game_id, mode
    const val MATCH_QUIT = "match_quit"                      // game_id, mode (player ended the match from the pause menu)
    const val MATCH_END = "match_end"                        // game_id, mode, score, duration_s, ended_early
    const val SCORE_SUBMITTED = "score_submitted"            // game_id, mode, score
    const val SCORE_SUBMIT_FAILED = "score_submit_failed"    // game_id
    const val TOURNAMENT_RESULT = "tournament_result"        // game_id, tournament_id, mode, entry_fee, rank, prize, won
    const val PLAY_AGAIN = "play_again"                      // game_id, source (leaderboard | practice_result)
    const val PRACTICE_TO_TOURNAMENT = "practice_to_tournament" // game_id (Play for coins after practice)

    // Coins and rewards
    const val EARN_CURRENCY = "earn_virtual_currency"        // virtual_currency_name (coins | gems), value, source
    const val SPEND_CURRENCY = "spend_virtual_currency"      // virtual_currency_name, value, item_name (game_id)
    const val REWARD_CLAIMED = "reward_claimed"              // source (welcome | daily_bonus | lucky_spin | chest | challenge | free_coins | level_up), coins, gems
    const val REWARD_CLAIM_FAILED = "reward_claim_failed"    // source
    const val LEVEL_UP = "level_up_reached"                  // level, coins, gems
    const val NEED_COINS = "need_coins_shown"                // game_id, entry_fee, coins
    const val NEED_COINS_TO_STORE = "need_coins_to_store"

    // Ads
    const val REWARDED_WATCHED = "rewarded_watched"          // placement (free_coins | double_<source>)
    const val REWARD_DOUBLED = "reward_doubled"              // source, coins, gems
    const val AD_UNAVAILABLE = "ad_unavailable"              // placement
    const val INTERSTITIAL_SHOWN = "interstitial_shown"

    // Store and purchases
    const val COIN_PACK_TAPPED = "coin_pack_tapped"          // pack_id, price
    const val PURCHASE = "coin_pack_purchased"               // product_id, coins
    const val PURCHASE_CANCELLED = "purchase_cancelled"      // product_id
    const val PURCHASE_FAILED = "purchase_failed"            // product_id, reason
    const val PURCHASE_PENDING = "purchase_pending"          // product_id
    const val REMOVE_ADS_TAPPED = "remove_ads_tapped"
    const val REMOVE_ADS_PURCHASED = "remove_ads_purchased"
    const val RESTORE_PURCHASES = "restore_purchases_tapped"

    // Social, menu and settings
    const val INVITE_OPENED = "invite_opened"                // source
    const val REFERRAL_CODE_COPIED = "referral_code_copied"
    const val RATE_TAPPED = "rate_app_tapped"                // where
    const val MENU_ITEM = "menu_item_tapped"                 // item
    const val SETTING_CHANGED = "setting_changed"            // setting (music | sound | vibration | notifications | dark_mode), value
}

/** User properties (Firebase: register each as a custom dimension to filter reports by it). */
object AnalyticsUserProps {
    const val LEVEL = "player_level"          // 1, 2, 3 …
    const val LEAGUE = "league"               // bronze, silver, gold …
    const val LOGIN_METHOD = "login_method"   // guest, google …
    const val ADS_REMOVED = "ads_removed"     // yes / no
    const val COINS_BALANCE = "coins_balance" // 0, <1k, 1k-10k, 10k-50k, 50k+
}
