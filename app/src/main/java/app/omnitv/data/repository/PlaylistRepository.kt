package app.omnitv.data.repository

import android.content.Context
import android.content.SharedPreferences
import app.omnitv.data.parser.M3uParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest

class PlaylistRepository(
    private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val prefs: SharedPreferences
) {
    companion object {
        private const val CACHE_DIR_NAME = "playlists_cache"
        private const val MAX_PLAYLIST_BYTES = 16L * 1024L * 1024L // 16 MB cap
        private const val MAX_DISK_CACHE_FILES = 5
    }

    @Volatile
    private var activeCall: Call? = null

    private val cacheDir: File by lazy {
        File(context.filesDir, CACHE_DIR_NAME).apply { mkdirs() }
    }

    fun keyFor(url: String): String =
        MessageDigest.getInstance("MD5")
            .digest(url.trim().toByteArray())
            .joinToString("") { "%02x".format(it) }

    fun cancelPending() {
        activeCall?.cancel()
        activeCall = null
    }

    suspend fun loadFromCache(url: String): M3uParser.Result? = withContext(Dispatchers.IO) {
        val key = keyFor(url)
        val file = File(cacheDir, "$key.m3u")
        if (!file.exists() || file.length() == 0L || file.length() > MAX_PLAYLIST_BYTES) {
            return@withContext null
        }
        try {
            file.inputStream().use { stream ->
                val result = M3uParser.parse(stream, 1L)
                if (result.channels.isEmpty()) null else result
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun fetchAndParse(
        url: String,
        forceRefresh: Boolean = false,
        retriedAfter304: Boolean = false
    ): M3uParser.Result =
        withContext(Dispatchers.IO) {
            cancelPending()
            val trimmedUrl = url.trim()
            val key = keyFor(trimmedUrl)
            val cacheFile = File(cacheDir, "$key.m3u")
            val hasValidCache = cacheFile.exists() && cacheFile.length() > 0L

            val etag = if (!forceRefresh && hasValidCache) prefs.getString("etag_$key", null) else null
            val lastMod = if (!forceRefresh && hasValidCache) prefs.getString("lastmod_$key", null) else null

            val reqBuilder = Request.Builder()
                .url(trimmedUrl)
                .header("User-Agent", "Mozilla/5.0 (OmniTV Universal)")
            if (!etag.isNullOrBlank()) reqBuilder.header("If-None-Match", etag)
            if (!lastMod.isNullOrBlank()) reqBuilder.header("If-Modified-Since", lastMod)

            val call = okHttpClient.newCall(reqBuilder.build())
            activeCall = call

            val response = try {
                call.execute()
            } catch (e: IOException) {
                if (call.isCanceled()) throw CancellationException("Playlist request cancelled")
                throw e
            }

            response.use { resp ->
                if (resp.code == 304) {
                    val cached = loadFromCache(trimmedUrl)
                    if (cached != null) {
                        return@withContext cached
                    }
                    if (retriedAfter304) {
                        throw IOException("HTTP 304 with missing cache")
                    }
                    // HTTP 304 but cache missing or corrupt: clear validators and do one unconditional refresh
                    prefs.edit().remove("etag_$key").remove("lastmod_$key").apply()
                    return@withContext fetchAndParse(trimmedUrl, forceRefresh = true, retriedAfter304 = true)
                }

                if (!resp.isSuccessful) {
                    throw IOException("HTTP ${resp.code}")
                }

                val body = resp.body ?: throw IOException("Empty response body")
                val tmpFile = File(cacheDir, "$key.m3u.tmp")
                var totalBytes = 0L

                try {
                    body.byteStream().use { input ->
                        tmpFile.outputStream().use { output ->
                            val buffer = ByteArray(16 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                totalBytes += read
                                if (totalBytes > MAX_PLAYLIST_BYTES) {
                                    throw IOException("Playlist exceeds ${MAX_PLAYLIST_BYTES / (1024 * 1024)}MB limit")
                                }
                                output.write(buffer, 0, read)
                            }
                        }
                    }

                    val parsed = tmpFile.inputStream().use { M3uParser.parse(it, 1L) }
                    if (parsed.channels.isEmpty()) {
                        throw IOException("No valid channels found in playlist")
                    }

                    // Atomic move after successful validation
                    if (cacheFile.exists()) cacheFile.delete()
                    if (!tmpFile.renameTo(cacheFile)) {
                        tmpFile.copyTo(cacheFile, overwrite = true)
                    }

                    val newEtag = resp.header("ETag")
                    val newLastMod = resp.header("Last-Modified")
                    prefs.edit().apply {
                        if (!newEtag.isNullOrBlank()) putString("etag_$key", newEtag) else remove("etag_$key")
                        if (!newLastMod.isNullOrBlank()) putString("lastmod_$key", newLastMod) else remove("lastmod_$key")
                        apply()
                    }

                    pruneOldCacheFiles(keepFile = cacheFile)
                    parsed
                } finally {
                    if (tmpFile.exists()) tmpFile.delete()
                }
            }
        }

    private fun pruneOldCacheFiles(keepFile: File) {
        val files = cacheDir.listFiles { f -> f.isFile && f.name.endsWith(".m3u") } ?: return
        if (files.size <= MAX_DISK_CACHE_FILES) return
        files.filter { it != keepFile }
            .sortedBy { it.lastModified() }
            .take(files.size - MAX_DISK_CACHE_FILES)
            .forEach { old ->
                val oldKey = old.name.removeSuffix(".m3u")
                old.delete()
                prefs.edit().remove("etag_$oldKey").remove("lastmod_$oldKey").apply()
            }
    }
}
