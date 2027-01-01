package com.adai.tv.net

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import com.adai.tv.R
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Extreme low-RAM poster loader tuned for Android 5.1 TV boxes:
 * - Decodes strictly to RGB_565 (half memory of ARGB_8888)
 * - Hard-caps memory LruCache at 8 MB and disk cache at 20 MB
 * - Low-priority 2-thread pool so decoding never starves D-pad UI responsiveness
 * - Supports pause-on-fast-scroll so rapid navigation skips intermediate fetches
 */
object PosterLoader {

    private const val MAX_MEM_BYTES = 8 * 1024 * 1024
    private const val MAX_DISK_BYTES = 20L * 1024 * 1024
    private const val MAX_DECODE_W = 260
    private const val MAX_DECODE_H = 390

    private val mainHandler = Handler(Looper.getMainLooper())
    private val paused = AtomicBoolean(false)

    private val executor = Executors.newFixedThreadPool(2, ThreadFactory { r ->
        Thread(r, "adai-poster").apply {
            priority = Thread.MIN_PRIORITY + 1
            isDaemon = true
        }
    })

    private lateinit var cacheDir: File

    private val memCache = object : LruCache<String, Bitmap>(MAX_MEM_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun init(context: Context) {
        cacheDir = File(context.cacheDir, "posters").apply { mkdirs() }
    }

    fun setPaused(isPaused: Boolean) {
        paused.set(isPaused)
    }

    /** Resume loading only for views that were skipped while fast-scrolling, without flickering loaded posters. */
    fun resumeLoad(imageView: ImageView, url: String) {
        if (imageView.getTag(R.id.tag_poster_url) != url) return
        val cached = memCache.get(url)
        if (cached != null && !cached.isRecycled) {
            val cur = (imageView.drawable as? BitmapDrawable)?.bitmap
            if (cur !== cached) {
                imageView.setImageBitmap(cached)
            }
            return
        }
        if (imageView.drawable is BitmapDrawable) return
        load(imageView, url)
    }

    fun load(imageView: ImageView, url: String?) {
        val cleanUrl = url?.trim().orEmpty()
        imageView.setTag(R.id.tag_poster_url, cleanUrl)

        if (cleanUrl.isEmpty()) {
            imageView.setImageResource(R.drawable.bg_poster_placeholder)
            return
        }

        val cached = memCache.get(cleanUrl)
        if (cached != null && !cached.isRecycled) {
            imageView.setImageBitmap(cached)
            return
        }

        imageView.setImageResource(R.drawable.bg_poster_placeholder)
        if (paused.get()) return

        executor.execute {
            if (imageView.getTag(R.id.tag_poster_url) != cleanUrl) return@execute
            val bmp = fetchAndDecode(cleanUrl) ?: return@execute
            memCache.put(cleanUrl, bmp)
            mainHandler.post {
                if (imageView.getTag(R.id.tag_poster_url) == cleanUrl && !bmp.isRecycled) {
                    imageView.setImageBitmap(bmp)
                }
            }
        }
    }

    fun clearMemory() {
        memCache.evictAll()
    }

    fun clearDiskAndMemory() {
        memCache.evictAll()
        if (::cacheDir.isInitialized) {
            cacheDir.listFiles()?.forEach { it.delete() }
        }
    }

    fun diskCacheSizeBytes(): Long {
        if (!::cacheDir.isInitialized) return 0L
        return cacheDir.listFiles()?.sumOf { it.length() } ?: 0L
    }

    private fun fetchAndDecode(url: String): Bitmap? {
        val key = sha1(url)
        val file = File(cacheDir, key)
        if (file.isFile && file.length() > 100) {
            file.setLastModified(System.currentTimeMillis())
            val bmp = decodeRgb565(file)
            if (bmp != null) return bmp
            file.delete()
        }

        return try {
            val req = Request.Builder().url(url).build()
            HttpClients.apiClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body?.bytes() ?: return null
                if (bytes.size < 100 || bytes.size > 4 * 1024 * 1024) return null
                val tmp = File(cacheDir, "$key.${Thread.currentThread().id}.tmp")
                tmp.writeBytes(bytes)
                tmp.renameTo(file)
                pruneDiskIfNeeded()
                decodeRgb565(file)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun decodeRgb565(file: File): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sample = 1
            while (bounds.outWidth / sample > MAX_DECODE_W * 2 || bounds.outHeight / sample > MAX_DECODE_H * 2) {
                sample *= 2
            }

            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeFile(file.absolutePath, opts)
        } catch (_: OutOfMemoryError) {
            memCache.evictAll()
            null
        } catch (_: Throwable) {
            null
        }
    }

    @Synchronized
    private fun pruneDiskIfNeeded() {
        val files = cacheDir.listFiles() ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_DISK_BYTES) return
        val sorted = files.sortedBy { it.lastModified() }
        val target = (MAX_DISK_BYTES * 0.75).toLong()
        for (f in sorted) {
            if (total <= target) break
            val sz = f.length()
            if (f.delete()) total -= sz
        }
    }

    private fun sha1(s: String): String {
        val md = MessageDigest.getInstance("SHA-1")
        return md.digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
