package com.clipshare.app

import android.content.Context

class AccountsStore(context: Context) {
    private val prefs = context.getSharedPreferences("nashr_saree_accounts", Context.MODE_PRIVATE)

    var isAccessUnlocked: Boolean
        get() = prefs.getBoolean("access_unlocked_v1", false)
        set(v) = prefs.edit().putBoolean("access_unlocked_v1", v).apply()

    var autoPublishOnShare: Boolean
        get() = prefs.getBoolean("auto_publish_on_share", true)
        set(v) = prefs.edit().putBoolean("auto_publish_on_share", v).apply()

    var removeMusicBeforePublish: Boolean
        get() = prefs.getBoolean("remove_music_before_publish", true)
        set(v) = prefs.edit().putBoolean("remove_music_before_publish", v).apply()

    var targetYouTube: Boolean
        get() = prefs.getBoolean("target_youtube", true)
        set(v) = prefs.edit().putBoolean("target_youtube", v).apply()

    var targetInstagram: Boolean
        get() = prefs.getBoolean("target_instagram", true)
        set(v) = prefs.edit().putBoolean("target_instagram", v).apply()

    var targetTikTok: Boolean
        get() = prefs.getBoolean("target_tiktok", true)
        set(v) = prefs.edit().putBoolean("target_tiktok", v).apply()

    var defaultHashtags: String
        get() = prefs.getString("default_hashtags", "#shorts #reels #fyp").orEmpty()
        set(v) = prefs.edit().putString("default_hashtags", v.trim()).apply()

    // --- YouTube Data API v3 (OAuth2 Refresh Token) ---
    var ytClientId: String
        get() = prefs.getString("yt_client_id", "").orEmpty()
        set(v) = prefs.edit().putString("yt_client_id", v.trim()).apply()

    var ytClientSecret: String
        get() = prefs.getString("yt_client_secret", "").orEmpty()
        set(v) = prefs.edit().putString("yt_client_secret", v.trim()).apply()

    var ytRefreshToken: String
        get() = prefs.getString("yt_refresh_token", "").orEmpty()
        set(v) = prefs.edit().putString("yt_refresh_token", v.trim()).apply()

    var ytPrivacy: String
        get() = prefs.getString("yt_privacy", "public").orEmpty()
        set(v) = prefs.edit().putString("yt_privacy", v.trim()).apply()

    fun isYouTubeConfigured(): Boolean =
        ytClientId.isNotBlank() && ytClientSecret.isNotBlank() && ytRefreshToken.isNotBlank()

    // --- Instagram Graph API ---
    var igAccountId: String
        get() = prefs.getString("ig_account_id", "").orEmpty()
        set(v) = prefs.edit().putString("ig_account_id", v.trim()).apply()

    var igAccessToken: String
        get() = prefs.getString("ig_access_token", "").orEmpty()
        set(v) = prefs.edit().putString("ig_access_token", v.trim()).apply()

    fun isInstagramConfigured(): Boolean =
        igAccountId.isNotBlank() && igAccessToken.isNotBlank()

    // --- TikTok Content Posting API v2 ---
    var ttAccessToken: String
        get() = prefs.getString("tt_access_token", "").orEmpty()
        set(v) = prefs.edit().putString("tt_access_token", v.trim()).apply()

    var ttClientKey: String
        get() = prefs.getString("tt_client_key", "").orEmpty()
        set(v) = prefs.edit().putString("tt_client_key", v.trim()).apply()

    var ttClientSecret: String
        get() = prefs.getString("tt_client_secret", "").orEmpty()
        set(v) = prefs.edit().putString("tt_client_secret", v.trim()).apply()

    var ttRefreshToken: String
        get() = prefs.getString("tt_refresh_token", "").orEmpty()
        set(v) = prefs.edit().putString("tt_refresh_token", v.trim()).apply()

    var ttDirectPost: Boolean
        get() = prefs.getBoolean("tt_direct_post", false)
        set(v) = prefs.edit().putBoolean("tt_direct_post", v).apply()

    fun isTikTokConfigured(): Boolean =
        ttAccessToken.isNotBlank() || (ttClientKey.isNotBlank() && ttClientSecret.isNotBlank() && ttRefreshToken.isNotBlank())
}
