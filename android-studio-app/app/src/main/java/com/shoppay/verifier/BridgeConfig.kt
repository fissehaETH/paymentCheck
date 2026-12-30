package com.shoppay.verifier

import android.content.Context
import android.content.SharedPreferences

object BridgeConfig {
    const val DEFAULT_APP_URL = "https://shoppayverifier.ai.studio"
    const val CLIENT_HEADER_NAME = "X-ShopPay-Client"
    const val CLIENT_HEADER_VALUE = "android"
    const val TIMEZONE_HEADER_NAME = "X-Device-Timezone"

    private const val PREFS_NAME = "shoppay_sms_bridge"
    private const val KEY_AUTH_TOKEN = "auth_token"
    private const val KEY_USER_ID = "user_id"
    private const val KEY_USER_EMAIL = "user_email"
    private const val KEY_SHOP_NAME = "shop_name"
    private const val KEY_WEBHOOK_URL = "webhook_url"
    private const val KEY_API_KEY = "api_key"
    private const val KEY_ENABLED = "forwarding_enabled"
    private const val KEY_LAST_STATUS = "last_status"
    private const val KEY_LAST_AT = "last_at"
    private const val KEY_LAST_SUCCESS_AT = "last_success_at"
    private const val KEY_CONSECUTIVE_FAILURES = "consecutive_failures"
    private const val KEY_LAST_INBOX_SCAN_AT = "last_inbox_scan_at"
    private const val KEY_HIDE_NOTIF_PREVIEW = "hide_notif_preview"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getAppUrl(@Suppress("UNUSED_PARAMETER") context: Context): String = DEFAULT_APP_URL

    fun getAuthToken(context: Context): String =
        SecureDeviceStorage.getDecryptedString(prefs(context), KEY_AUTH_TOKEN)?.trim().orEmpty()

    fun getUserId(context: Context): String =
        SecureDeviceStorage.getDecryptedString(prefs(context), KEY_USER_ID)?.trim().orEmpty()

    fun getUserEmail(context: Context): String =
        SecureDeviceStorage.getDecryptedString(prefs(context), KEY_USER_EMAIL)?.trim().orEmpty()

    fun getShopName(context: Context): String =
        SecureDeviceStorage.getDecryptedString(prefs(context), KEY_SHOP_NAME)?.trim().orEmpty()

    private const val KEY_LAST_OWNER_HASH = "last_owner_hash"

    private fun hashOwner(ownerId: String): String {
        val clean = ownerId.trim()
        if (clean.isEmpty()) return ""
        return try {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(clean.toByteArray(Charsets.UTF_8))
            digest.copyOfRange(0, 12).joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            clean.hashCode().toString()
        }
    }

    fun saveSession(context: Context, token: String, userId: String, email: String, shopName: String) {
        val sp = prefs(context)
        val nextHash = hashOwner(userId.ifEmpty { email })
        val prevHash = sp.getString(KEY_LAST_OWNER_HASH, "") ?: ""
        val editor = sp.edit()
            .putString(KEY_AUTH_TOKEN, SecureDeviceStorage.encrypt(token))
            .putString(KEY_USER_ID, SecureDeviceStorage.encrypt(userId))
            .putString(KEY_USER_EMAIL, SecureDeviceStorage.encrypt(email))
            .putString(KEY_SHOP_NAME, SecureDeviceStorage.encrypt(shopName))
        if (nextHash.isNotEmpty() && prevHash.isNotEmpty() && nextHash != prevHash) {
            // Different business owner signing in on this phone: never forward the previous owner's old inbox SMS
            editor.putLong(KEY_LAST_INBOX_SCAN_AT, System.currentTimeMillis())
                .remove(KEY_LAST_STATUS)
                .remove(KEY_LAST_AT)
                .remove(KEY_LAST_SUCCESS_AT)
                .putInt(KEY_CONSECUTIVE_FAILURES, 0)
        }
        if (nextHash.isNotEmpty()) {
            editor.putString(KEY_LAST_OWNER_HASH, nextHash)
        }
        editor.apply()
    }

    fun clearSession(context: Context) {
        prefs(context).edit()
            .remove(KEY_AUTH_TOKEN)
            .remove(KEY_USER_ID)
            .remove(KEY_USER_EMAIL)
            .remove(KEY_SHOP_NAME)
            .remove(KEY_WEBHOOK_URL)
            .remove(KEY_API_KEY)
            .remove(KEY_LAST_STATUS)
            .remove(KEY_LAST_AT)
            .remove(KEY_LAST_SUCCESS_AT)
            .putInt(KEY_CONSECUTIVE_FAILURES, 0)
            .apply()
    }

    fun getWebhookUrl(context: Context): String {
        val saved = SecureDeviceStorage.getDecryptedString(prefs(context), KEY_WEBHOOK_URL)?.trim().orEmpty()
        return if (saved.startsWith("https://")) saved else "$DEFAULT_APP_URL/api/webhook/sms"
    }

    fun getApiKey(context: Context): String =
        SecureDeviceStorage.getDecryptedString(prefs(context), KEY_API_KEY)?.trim().orEmpty()

    fun isForwardingEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    fun setForwardingEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun saveWebhookConfig(context: Context, webhookUrl: String, apiKey: String) {
        val cleanUrl = webhookUrl.trim()
        val cleanKey = apiKey.trim()
        prefs(context).edit()
            .putString(KEY_WEBHOOK_URL, SecureDeviceStorage.encrypt(cleanUrl))
            .putString(KEY_API_KEY, SecureDeviceStorage.encrypt(cleanKey))
            .apply()
    }

    fun isConfigured(context: Context): Boolean =
        getWebhookUrl(context).startsWith("https://") && getApiKey(context).isNotEmpty()

    fun recordForwardResult(
        context: Context,
        summary: String,
        timestamp: String,
        succeeded: Boolean? = null
    ) {
        val editor = prefs(context).edit()
            .putString(KEY_LAST_STATUS, SecureDeviceStorage.encrypt(summary))
            .putString(KEY_LAST_AT, timestamp)
        if (succeeded == true) {
            editor.putString(KEY_LAST_SUCCESS_AT, timestamp)
            editor.putInt(KEY_CONSECUTIVE_FAILURES, 0)
        } else if (succeeded == false) {
            val prev = prefs(context).getInt(KEY_CONSECUTIVE_FAILURES, 0)
            editor.putInt(KEY_CONSECUTIVE_FAILURES, prev + 1)
        }
        editor.apply()
    }

    fun getLastStatus(context: Context): String =
        SecureDeviceStorage.getDecryptedString(prefs(context), KEY_LAST_STATUS)
            ?: context.getString(R.string.alerts_no_activity)

    fun getLastAt(context: Context): String =
        prefs(context).getString(KEY_LAST_AT, "") ?: ""

    fun getLastSuccessAt(context: Context): String =
        prefs(context).getString(KEY_LAST_SUCCESS_AT, "") ?: ""

    fun getConsecutiveFailures(context: Context): Int =
        prefs(context).getInt(KEY_CONSECUTIVE_FAILURES, 0)

    fun getLastInboxScanAt(context: Context): Long =
        prefs(context).getLong(KEY_LAST_INBOX_SCAN_AT, 0L)

    fun setLastInboxScanAt(context: Context, millis: Long) {
        prefs(context).edit().putLong(KEY_LAST_INBOX_SCAN_AT, millis).apply()
    }

    fun isHideNotificationPreview(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HIDE_NOTIF_PREVIEW, true)

    fun setHideNotificationPreview(context: Context, hidden: Boolean) {
        prefs(context).edit().putBoolean(KEY_HIDE_NOTIF_PREVIEW, hidden).apply()
    }
}
