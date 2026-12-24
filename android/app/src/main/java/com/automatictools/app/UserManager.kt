package com.automatictools.app

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONObject
import java.util.UUID

object UserManager {
    private const val PREFS_NAME = "user_prefs"
    internal const val TOOL_CATALOG = "tool_catalog"
    private const val KEY_TOKEN = "auth_token"
    private const val KEY_USER_ID = "user_id"
    private const val KEY_USERNAME = "username"
    private const val KEY_EMAIL = "email"
    private const val KEY_DEVICE_ID = "device_id"

    internal fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isLoggedIn(context: Context): Boolean = getToken(context) != null

    // Use exp only to shorten a session, never as a source of grants. Existing
    // installations already have the server-issued token but no cached expiry.
    private data class Session(val token: String, val owner: Long, val expiresAt: Long)
    @Volatile private var session: Session? = null

    fun getToken(context: Context): String? {
        val token = prefs(context).getString(KEY_TOKEN, null) ?: return null
        val current = session?.takeIf { it.token == token } ?: runCatching {
            val payload = Base64.decode(token.split('.')[1], Base64.URL_SAFE or Base64.NO_WRAP)
            val claims = JSONObject(String(payload, Charsets.UTF_8))
            Session(token, claims.getLong("sub"), claims.getLong("exp")).also { session = it }
        }.getOrNull() ?: return null
        return token.takeIf {
            current.expiresAt > System.currentTimeMillis() / 1000 &&
                current.owner > 0 && current.owner == getUserId(context)
        }
    }

    fun getUsername(context: Context): String? =
        prefs(context).getString(KEY_USERNAME, null)

    fun getEmail(context: Context): String? =
        prefs(context).getString(KEY_EMAIL, null)

    fun getUserId(context: Context): Long =
        prefs(context).getLong(KEY_USER_ID, 0L)

    fun getDeviceId(context: Context): String {
        val p = prefs(context)
        val existing = p.getString(KEY_DEVICE_ID, null)
        if (existing != null) return existing
        val id = UUID.randomUUID().toString()
        p.edit().putString(KEY_DEVICE_ID, id).apply()
        return id
    }

    private fun saveAuth(context: Context, token: String, user: JSONObject) {
        prefs(context).edit().apply {
            Entitlements.clear(this)
            remove(TOOL_CATALOG)
            putString(KEY_TOKEN, token)
            putLong(KEY_USER_ID, user.optLong("id", 0))
            putString(KEY_USERNAME, user.optString("username", ""))
            putString(KEY_EMAIL, user.optString("email", ""))
            apply()
        }
    }

    private fun updateUserInfo(context: Context, user: JSONObject) {
        prefs(context).edit().apply {
            putLong(KEY_USER_ID, user.optLong("id", 0))
            putString(KEY_USERNAME, user.optString("username", ""))
            putString(KEY_EMAIL, user.optString("email", ""))
            apply()
        }
    }

    fun logout(context: Context) {
        prefs(context).edit().apply {
            Entitlements.clear(this)
            remove(KEY_TOKEN)
            remove(KEY_USER_ID)
            remove(KEY_USERNAME)
            remove(KEY_EMAIL)
            apply()
        }
        session = null
        context.stopService(Intent(context, OverlayService::class.java))
        ClickAccessibilityService.stopRecruitment()
    }

    // Only after a successful authenticated request. Never add test access to account entitlements.
    internal fun supportsLocalTrial(toolCode: String): Boolean =
        BuildConfig.DEBUG && toolCode == RECRUIT_CODE

    fun verifyEntitlement(
        context: Context,
        toolCode: String,
        callback: (Boolean, String) -> Unit,
    ) {
        Entitlements.load(context, toolCode) { codes, message ->
            when {
                codes == null -> callback(false, message)
                toolCode in codes || supportsLocalTrial(toolCode) -> callback(true, "授权验证成功")
                else -> callback(false, "尚未兑换此工具，请先兑换授权码")
            }
        }
    }

    // --- Async API operations (run on background thread, callback on main) ---

    private val mainHandler = Handler(Looper.getMainLooper())

    fun login(context: Context, account: String, password: String, callback: (Boolean, String) -> Unit) {
        Thread {
            try {
                val deviceId = getDeviceId(context)
                val result = ApiClient.login(account, password, deviceId)
                val token = result.getString("token")
                val user = result.getJSONObject("user")
                mainHandler.post {
                    saveAuth(context, token, user)
                    Entitlements.load(context) { _, _ -> }
                    callback(true, "登录成功")
                }
            } catch (e: ApiError) {
                mainHandler.post { callback(false, e.message ?: "登录失败") }
            } catch (e: Exception) {
                mainHandler.post { callback(false, "无法连接服务器，请检查网络。") }
            }
        }.start()
    }

    fun register(
        context: Context,
        email: String,
        emailCode: String,
        password: String,
        username: String,
        callback: (Boolean, String) -> Unit,
    ) {
        Thread {
            try {
                val deviceId = getDeviceId(context)
                val result = ApiClient.register(email, emailCode, password, username, deviceId)
                val token = result.getString("token")
                val user = result.getJSONObject("user")
                mainHandler.post {
                    saveAuth(context, token, user)
                    Entitlements.load(context) { _, _ -> }
                    callback(true, "注册成功")
                }
            } catch (e: ApiError) {
                mainHandler.post { callback(false, e.message ?: "注册失败") }
            } catch (e: Exception) {
                mainHandler.post { callback(false, "无法连接服务器，请检查网络。") }
            }
        }.start()
    }

    fun sendEmailCode(email: String, callback: (Boolean, String) -> Unit) {
        Thread {
            try {
                ApiClient.sendEmailCode(email)
                mainHandler.post { callback(true, "验证码已发送") }
            } catch (e: ApiError) {
                mainHandler.post { callback(false, e.message ?: "发送失败") }
            } catch (e: Exception) {
                mainHandler.post { callback(false, "无法连接服务器，请检查网络。") }
            }
        }.start()
    }

    fun syncAccount(context: Context, callback: (Boolean, String) -> Unit) {
        val token = getToken(context) ?: return callback(false, "请重新登录")
        Thread {
            val result = runCatching { ApiClient.me(token).getJSONObject("user") }
            mainHandler.post {
                if (getToken(context) != token) return@post
                val user = result.getOrNull()
                if (user == null || user.optLong("id") != getUserId(context)) {
                    if ((result.exceptionOrNull() as? ApiError)?.status == 401) logout(context)
                    callback(false, if (isLoggedIn(context)) "账号同步失败" else "登录已失效，请重新登录")
                    return@post
                }
                updateUserInfo(context, user)
                prefs(context).edit().remove(TOOL_CATALOG).apply()
                Entitlements.load(context, force = true) { codes, message ->
                    callback(codes != null, if (codes != null) "账号和工具授权已同步" else message)
                }
            }
        }.start()
    }

    fun redeemCode(context: Context, code: String, callback: (Boolean, String, JSONObject?) -> Unit) {
        val token = getToken(context) ?: return callback(false, "请先登录", null)
        Thread {
            val result = runCatching { ApiClient.redeemLicenseCode(token, code) }
            mainHandler.post {
                if (getToken(context) != token) return@post
                val redemption = result.getOrNull()
                if (redemption == null) {
                    val error = result.exceptionOrNull() as? ApiError
                    if (error?.status == 401) logout(context)
                    callback(false, error?.message ?: "无法连接服务器，请检查网络。", null)
                    return@post
                }
                // The redemption response has no expiry. Fetch the canonical list
                // instead of treating every redeemed tool as a lifetime grant.
                Entitlements.load(context, force = true) { codes, _ ->
                    val confirmed = redemption.optJSONObject("tool")?.optString("code").orEmpty() in codes.orEmpty()
                    callback(confirmed, if (confirmed) "兑换成功" else "已兑换，请在个人页同步云端数据", redemption)
                }
            }
        }.start()
    }
}
