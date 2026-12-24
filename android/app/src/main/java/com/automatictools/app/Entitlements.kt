package com.automatictools.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject

/** Reads, writes and request completion are serialized on the main thread. */
internal object Entitlements {
    private const val KEY = "entitlements_v1"
    private val main = Handler(Looper.getMainLooper())
    private class Pending(val token: String, val owner: Long) {
        val callbacks = mutableListOf<(Set<String>?, String) -> Unit>()
    }
    private var pending: Pending? = null
    private data class Snapshot(val codes: Set<String>, val items: JSONArray, val hasExpired: Boolean)

    private fun parse(items: JSONArray): Snapshot {
        val now = System.currentTimeMillis() / 1000
        val codes = mutableSetOf<String>()
        val active = JSONArray()
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            val code = item.get("toolCode") as String
            require(code.isNotBlank() && item.has("expiresAt"))
            val expires = item.get("expiresAt")
            if (expires == JSONObject.NULL || (expires as Number).toLong() > now) {
                codes.add(code)
                active.put(item)
            }
        }
        return Snapshot(codes, active, active.length() != items.length())
    }

    private fun read(context: Context): Snapshot? {
        if (!UserManager.isLoggedIn(context)) return null
        return runCatching {
            val raw = UserManager.prefs(context).getString(KEY, null) ?: return null
            val entry = JSONObject(raw)
            require(entry.getLong("owner") == UserManager.getUserId(context))
            parse(entry.getJSONArray("items"))
        }.getOrNull()
    }

    fun cached(context: Context): Set<String> = read(context)?.codes.orEmpty()

    fun clear(editor: android.content.SharedPreferences.Editor) {
        pending = null
        editor.remove(KEY)
    }

    // A successful empty list is a valid snapshot. A request for a specific
    // missing tool still checks for grants made on another device.
    fun load(
        context: Context,
        toolCode: String? = null,
        force: Boolean = false,
        callback: (Set<String>?, String) -> Unit,
    ) {
        val token = UserManager.getToken(context) ?: return callback(null, "请先登录")
        val owner = UserManager.getUserId(context)
        val cache = read(context)
        if (!force && cache != null && (if (toolCode == null) !cache.hasExpired else toolCode in cache.codes)) {
            return callback(cache.codes, "已读取本地授权")
        }
        val previous = pending?.takeIf { it.token == token && it.owner == owner }
        if (previous != null && !force) {
            previous.callbacks.add(callback)
            return
        }
        val request = Pending(token, owner)
        // A new redemption can supersede a pre-redemption request still in flight.
        if (previous != null) request.callbacks.addAll(previous.callbacks)
        request.callbacks.add(callback)
        pending = request
        val app = context.applicationContext
        Thread {
            val result = runCatching {
                val items = ApiClient.myEntitlements(token).getJSONArray("entitlements")
                val snapshot = parse(items)
                val raw = JSONObject().put("owner", owner).put("items", snapshot.items).toString()
                snapshot.codes to raw
            }
            main.post {
                if (pending !== request) return@post
                pending = null
                if (UserManager.getToken(app) != token || UserManager.getUserId(app) != owner) {
                    request.callbacks.forEach { it(null, "登录状态已变化") }
                    return@post
                }
                val data = result.getOrNull()
                val error = result.exceptionOrNull()
                val message = when {
                    data != null -> {
                        UserManager.prefs(app).edit().putString(KEY, data.second).apply()
                        "工具授权已同步"
                    }
                    error is ApiError && error.status == 401 -> {
                        UserManager.logout(app)
                        "登录已失效，请重新登录"
                    }
                    else -> "授权同步失败，请检查网络后重试"
                }
                request.callbacks.forEach { it(data?.first, message) }
            }
        }.start()
    }
}
