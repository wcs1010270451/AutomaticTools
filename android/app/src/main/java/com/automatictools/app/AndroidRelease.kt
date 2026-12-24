package com.automatictools.app

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

private const val DOWNLOADS = "${ApiClient.BASE_URL}/downloads"
private const val MAX_METADATA = 16 * 1024
private const val MAX_APK = 100L * 1024 * 1024

private fun <T> fetch(name: String, read: (InputStream) -> T): T {
    val connection = URL("$DOWNLOADS/$name").openConnection() as HttpURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 10_000
        connection.readTimeout = 20_000
        connection.setRequestProperty("Cache-Control", "no-cache")
        if (connection.responseCode != HttpURLConnection.HTTP_OK) throw IOException()
        return connection.inputStream.use(read)
    } finally {
        connection.disconnect()
    }
}

internal class AndroidRelease(val metadata: String) {
    private val json = JSONObject(metadata)
    val code = json.getInt("versionCode")
    val name = json.getString("versionName")
    val notes = json.optString("notes").trim()
    val size = json.getLong("size")
    private val hash = json.getString("sha256")

    init {
        require(code > 0 && name.matches(Regex("[a-zA-Z0-9._+-]{1,64}")))
        require(size in 1..MAX_APK && hash.matches(Regex("[a-f0-9]{64}")))
    }

    companion object {
        fun latest(): AndroidRelease = fetch("android-update.json") { input ->
            val bytes = ByteArray(MAX_METADATA + 1)
            var length = 0
            while (length <= MAX_METADATA) {
                val n = input.read(bytes, length, bytes.size - length)
                if (n < 0) break
                length += n
            }
            require(length <= MAX_METADATA)
            AndroidRelease(String(bytes, 0, length, Charsets.UTF_8))
        }
    }

    // Only expose a fully verified APK to the installer. Never follow a URL from the manifest.
    fun download(context: Context, progress: (Int) -> Unit): File {
        require(code > BuildConfig.VERSION_CODE)
        val folder = File(context.cacheDir, "updates").apply { mkdirs() }
        val temp = File.createTempFile("download-", ".part", context.cacheDir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var received = 0L
            fetch("AutomaticTools-Android.apk?v=$hash") { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(32 * 1024)
                    var last = -1
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        received += n
                        require(received <= size)
                        digest.update(buffer, 0, n)
                        output.write(buffer, 0, n)
                        val percent = (received * 100 / size).toInt()
                        if (percent != last) progress(percent)
                        last = percent
                    }
                }
            }
            require(received == size && digest.digest().joinToString("") { "%02x".format(it) } == hash)
            val apk = File(folder, "AutomaticTools-$code.apk")
            if (!temp.renameTo(apk)) throw IOException()
            try {
                verifyPackage(context, apk)
            } catch (error: Exception) {
                apk.delete()
                throw error
            }
            return apk
        } finally {
            temp.delete()
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyPackage(context: Context, apk: File) {
        val pm = context.packageManager
        val modern = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        val flags = if (modern) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val update = requireNotNull(pm.getPackageArchiveInfo(apk.path, flags))
        val installed = pm.getPackageInfo(context.packageName, flags)
        val version = if (Build.VERSION.SDK_INT >= 28) update.longVersionCode else update.versionCode.toLong()
        require(update.packageName == installed.packageName && version == code.toLong() && update.versionName == name)
        fun signers(info: PackageInfo) = if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.apkContentsSigners
        } else {
            info.signatures
        }?.toSet().orEmpty()
        val trusted = signers(installed)
        require(trusted.isNotEmpty() && signers(update) == trusted)
    }
}
