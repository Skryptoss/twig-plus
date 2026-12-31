package com.twig.app.ui

import android.content.Context
import com.twig.app.secure.Secrets
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

internal class AiEnhance(private val context: Context) {
    private val prefs = context.getSharedPreferences("twig_ai", Context.MODE_PRIVATE)
    fun configured() = Secrets.dec(context, prefs.getString("key", "") ?: "").matches(Regex("[a-f0-9]{64}"))
    fun configure(key: String) {
        require(key.matches(Regex("[a-f0-9]{64}")))
        val encrypted = Secrets.enc(context, key)
        require(encrypted.startsWith(Secrets.PREFIX))
        prefs.edit().putString("key", encrypted).apply()
    }
    private fun connection(path: String): HttpURLConnection {
        val blob = prefs.getString("key", "") ?: ""
        val key = Secrets.dec(context, blob)
        require(key.matches(Regex("[a-f0-9]{64}"))) { "Clé IA indisponible" }
        return (URL("http://100.127.245.57:8091" + path).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 10000
            readTimeout = 30000
            setRequestProperty("Authorization", "Bearer " + key)
        }
    }
    fun request(path: String, body: JSONObject? = null): JSONObject {
        val c = connection(path)
        try {
            if (body != null) {
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            check(c.responseCode in 200..299) { "Serveur IA : HTTP " + c.responseCode }
            return JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        } finally { c.disconnect() }
    }
    fun start(path: String, mode: String) = request("/api/jobs", JSONObject().put("path", path).put("mode", mode))
    fun status(id: String) = request("/api/jobs/" + id)
    fun cancel(id: String) = request("/api/jobs/" + id + "/cancel", JSONObject())
    fun discard(id: String) {
        require(id.matches(Regex("[a-f0-9]{32}")))
        request("/api/jobs/" + id + "/discard", JSONObject())
        java.io.File(context.cacheDir, "ai_video/" + id + ".mp4").delete()
    }
    fun cached(source: String, mode: String): java.io.File? = destination(source, mode).takeIf { it.isFile && it.length() > 0 }
    private fun destination(source: String, mode: String): java.io.File {
        require(mode == "x2" || mode == "x4")
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
        return java.io.File(context.noBackupFilesDir, "ai_video/$hash-$mode.mp4")
    }
    fun download(id: String, source: String, mode: String): java.io.File {
        require(id.matches(Regex("[a-f0-9]{32}")))
        val dst = destination(source, mode)
        val dir = dst.parentFile!!.apply { mkdirs() }
        val tmp = java.io.File(dir, id + ".tmp")
        val c = connection("/api/jobs/" + id + "/video")
        try {
            check(c.responseCode == 200)
            c.inputStream.use { input -> tmp.outputStream().use { output ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    check(dir.usableSpace > 1024L * 1024 * 1024) { "Stockage insuffisant" }
                    output.write(buf, 0, n)
                }
            } }
            check(tmp.renameTo(dst))
            return dst
        } finally { c.disconnect(); tmp.delete() }
    }
}
