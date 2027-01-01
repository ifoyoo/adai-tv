package com.adai.tv.net

import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.net.URI
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.roundToInt

/**
 * Lightweight, zero-overhead HLS M3U8 ad filter for OkHttp/Media3:
 * 1) Blocks ad domains configured in tvbox.json "ads" + common ad URL patterns
 * 2) Strips injected gambling/promo video blocks bounded by #EXT-X-DISCONTINUITY
 *    (unwraps /api.php/proxy/seg?u=<b64> relay URLs so both direct & relay routes work identically)
 * 3) Preserves active #EXT-X-KEY tags and ignores live IPTV playlists
 * 4) Safety fuse prevents stripping >25% of total duration on unusual streams
 */
object M3u8AdFilter {

    data class FilterResult(
        val playlist: String,
        val removedBlocks: Int,
        val removedSegments: Int,
        val removedSeconds: Int
    )

    @Volatile
    var enabled: Boolean = true

    @Volatile
    var onAdsFiltered: ((blocks: Int, seconds: Int) -> Unit)? = null

    private val adDomains = CopyOnWriteArraySet<String>()

    private val builtInAdPathHints = listOf(
        "/adjump/", "/ad_ts/", "/guanggao/", "ffzyad.", "bfzyad.", "lzyad.", "lzzyad."
    )

    fun updateAdDomains(domains: Collection<String>) {
        adDomains.clear()
        for (raw in domains) {
            val clean = raw.trim().lowercase()
                .removePrefix("http://")
                .removePrefix("https://")
                .substringBefore("/")
                .trim()
            if (clean.isNotEmpty() && '.' in clean) {
                adDomains.add(clean)
            }
        }
    }

    fun adDomainCount(): Int = adDomains.size

    fun isBlockedAdUrl(rawUrl: String): Boolean {
        val unwrapped = unwrapRelayUrl(rawUrl).lowercase()
        for (hint in builtInAdPathHints) {
            if (hint in unwrapped) return true
        }
        val host = extractHost(unwrapped)
        if (host.isNotEmpty()) {
            for (d in adDomains) {
                if (host == d || host.endsWith(".$d")) return true
            }
        }
        return false
    }

    /** OkHttp interceptor that filters M3U8 media playlists and blocks known ad segment domains. */
    val interceptor = Interceptor { chain ->
        val req = chain.request()
        val reqUrl = req.url.toString()

        if (enabled && isBlockedAdUrl(reqUrl)) {
            return@Interceptor Response.Builder()
                .request(req)
                .protocol(okhttp3.Protocol.HTTP_1_1)
                .code(403)
                .message("Blocked Ad")
                .body("".toResponseBody("text/plain".toMediaTypeOrNull()))
                .build()
        }

        val resp = chain.proceed(req)
        if (!enabled || !resp.isSuccessful) return@Interceptor resp

        val ct = (resp.header("Content-Type") ?: "").lowercase()
        val reqPath = req.url.encodedPath.lowercase()
        val finalPath = resp.request.url.encodedPath.lowercase()
        val looksLikeM3u8 = reqPath.endsWith(".m3u8") ||
            finalPath.endsWith(".m3u8") ||
            reqPath.endsWith("/proxy/m3u8") ||
            finalPath.endsWith("/proxy/m3u8") ||
            "mpegurl" in ct ||
            "m3u" in ct

        if (!looksLikeM3u8) return@Interceptor resp

        val body = resp.body ?: return@Interceptor resp
        val cl = body.contentLength()
        if (cl > 2 * 1024 * 1024) return@Interceptor resp

        val rawText = try {
            body.string()
        } catch (_: Throwable) {
            return@Interceptor resp
        }

        if (!rawText.contains("#EXTM3U") || rawText.contains("#EXT-X-STREAM-INF")) {
            return@Interceptor resp.newBuilder()
                .body(rawText.toResponseBody(body.contentType()))
                .build()
        }

        val res = filterPlaylist(rawText, resp.request.url.toString())
        if (res.removedBlocks > 0 || res.removedSegments > 0) {
            onAdsFiltered?.invoke(res.removedBlocks.coerceAtLeast(1), res.removedSeconds)
        }

        resp.newBuilder()
            .body(res.playlist.toResponseBody(body.contentType()))
            .removeHeader("Content-Length")
            .build()
    }

    private data class SegItem(
        val metaLines: List<String>,
        val urlLine: String,
        val unwrappedUrl: String,
        val durationSec: Double,
        val dirPrefix: String,
        val nameShape: String,
        val explicitAd: Boolean
    )

    private data class ContinuityBlock(
        val segments: MutableList<SegItem> = ArrayList(),
        val trailingLines: MutableList<String> = ArrayList(),
        var lastKeyLine: String? = null
    ) {
        val totalDuration: Double get() = segments.sumOf { it.durationSec }
        val dominantDir: String
            get() = segments.groupingBy { it.dirPrefix }.eachCount().maxByOrNull { it.value }?.key ?: ""
        val dominantShape: String
            get() = segments.groupingBy { it.nameShape }.eachCount().maxByOrNull { it.value }?.key ?: ""
        val hasExplicitAd: Boolean get() = segments.any { it.explicitAd }
    }

    /** Pure function for filtering an HLS VOD media playlist (easily unit-testable). */
    fun filterPlaylist(rawText: String, baseUrl: String): FilterResult {
        if (!enabled || !rawText.contains("#EXTM3U") || !rawText.contains("#EXTINF:")) {
            return FilterResult(rawText, 0, 0, 0)
        }
        if (rawText.contains("#EXT-X-STREAM-INF")) {
            return FilterResult(rawText, 0, 0, 0)
        }

        val lines = rawText.replace("\r\n", "\n").replace("\r", "\n").split("\n")
        val headerLines = ArrayList<String>()
        val blocks = ArrayList<ContinuityBlock>()
        var currentBlock: ContinuityBlock? = null
        val pendingMeta = ArrayList<String>()
        var pendingDur = 0.0
        var activeKey: String? = null
        var hasEndList = false
        var footerEndLine: String? = null

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            if (line.startsWith("#EXT-X-ENDLIST")) {
                hasEndList = true
                footerEndLine = line
                continue
            }

            if (line == "#EXT-X-DISCONTINUITY") {
                if (currentBlock != null && currentBlock.segments.isNotEmpty()) {
                    if (pendingMeta.isNotEmpty()) {
                        currentBlock.trailingLines.addAll(pendingMeta)
                        pendingMeta.clear()
                    }
                    blocks.add(currentBlock)
                    currentBlock = ContinuityBlock(lastKeyLine = activeKey)
                }
                continue
            }

            if (line.startsWith("#")) {
                if (line.startsWith("#EXT-X-KEY")) {
                    activeKey = line
                }
                if (currentBlock == null && !line.startsWith("#EXTINF") && !line.startsWith("#EXT-X-KEY") && !line.startsWith("#EXT-X-BYTERANGE")) {
                    headerLines.add(line)
                } else {
                    if (line.startsWith("#EXTINF:")) {
                        pendingDur = parseExtInfDuration(line)
                    }
                    pendingMeta.add(line)
                }
                continue
            }

            // Media segment URI line
            if (currentBlock == null) {
                currentBlock = ContinuityBlock(lastKeyLine = activeKey)
            }
            val absUrl = resolveUrl(baseUrl, line)
            val unwrapped = unwrapRelayUrl(absUrl)
            val seg = SegItem(
                metaLines = ArrayList(pendingMeta),
                urlLine = line,
                unwrappedUrl = unwrapped,
                durationSec = pendingDur,
                dirPrefix = extractDirPrefix(unwrapped),
                nameShape = extractNameShape(unwrapped),
                explicitAd = isBlockedAdUrl(unwrapped)
            )
            currentBlock.segments.add(seg)
            currentBlock.lastKeyLine = activeKey
            pendingMeta.clear()
            pendingDur = 0.0
        }

        if (currentBlock != null && currentBlock.segments.isNotEmpty()) {
            blocks.add(currentBlock)
        }

        val totalSegments = blocks.sumOf { it.segments.size }
        val totalDuration = blocks.sumOf { it.totalDuration }

        // Never touch live IPTV playlists (no ENDLIST and short rolling window)
        if (!hasEndList && totalSegments < 25 && totalDuration < 180.0) {
            return FilterResult(rawText, 0, 0, 0)
        }

        // Fast path: no discontinuity and no explicit ad URLs
        if (blocks.size <= 1 && blocks.none { it.hasExplicitAd }) {
            return FilterResult(rawText, 0, 0, 0)
        }

        // Determine main-movie directory & filename pattern weighted by duration
        val dirDurations = HashMap<String, Double>()
        val shapeDurations = HashMap<String, Double>()
        for (b in blocks) {
            for (s in b.segments) {
                dirDurations[s.dirPrefix] = (dirDurations[s.dirPrefix] ?: 0.0) + s.durationSec
                shapeDurations[s.nameShape] = (shapeDurations[s.nameShape] ?: 0.0) + s.durationSec
            }
        }
        val mainDirEntry = dirDurations.maxByOrNull { it.value }
        val mainShapeEntry = shapeDurations.maxByOrNull { it.value }
        val mainDir = if (mainDirEntry != null && totalDuration > 0 && mainDirEntry.value / totalDuration >= 0.60) {
            mainDirEntry.key
        } else ""
        val mainShape = if (mainShapeEntry != null && totalDuration > 0 && mainShapeEntry.value / totalDuration >= 0.70) {
            mainShapeEntry.key
        } else ""

        // Score each block
        val stripBlock = BooleanArray(blocks.size)
        if (blocks.size >= 2 && totalDuration >= 120.0) {
            for (i in blocks.indices) {
                val b = blocks[i]
                val dur = b.totalDuration
                val isMiddle = i > 0 && i < blocks.size - 1
                val prevLong = i > 0 && blocks[i - 1].totalDuration >= 35.0
                val nextLong = i + 1 < blocks.size && blocks[i + 1].totalDuration >= 35.0

                val reasonAd = when {
                    // Rule A: Explicit ad domain/path hit inside block
                    b.hasExplicitAd && dur <= 90.0 -> true
                    // Rule B: Different host/directory prefix on a short discontinuity block
                    mainDir.isNotEmpty() && b.dominantDir != mainDir && dur in 1.0..60.0 -> true
                    // Rule C: Different filename structure on a short discontinuity block
                    mainShape.isNotEmpty() && b.dominantShape != mainShape && dur in 1.0..45.0 -> true
                    // Rule D: Classic mid-roll gambling ad sandwiched between two long movie blocks
                    isMiddle && prevLong && nextLong && dur in 3.0..38.0 && b.segments.size <= 16 -> true
                    else -> false
                }
                stripBlock[i] = reasonAd
            }
        }

        // Safety fuse: never strip >25% of total duration (protects bizarre multi-part streams)
        var strippedDuration = 0.0
        for (i in blocks.indices) {
            if (stripBlock[i]) strippedDuration += blocks[i].totalDuration
        }
        if (totalDuration > 0 && strippedDuration / totalDuration > 0.25) {
            // Keep ONLY explicit ad-domain strips
            for (i in blocks.indices) {
                stripBlock[i] = blocks[i].hasExplicitAd
            }
        }

        // Reassemble clean playlist, preserving active #EXT-X-KEY across stripped blocks
        val out = StringBuilder(rawText.length)
        for (h in headerLines) {
            out.append(h).append('\n')
        }

        var removedBlocks = 0
        var removedSegs = 0
        var removedSecAcc = 0.0
        var emittedBlocks = 0
        var lastEmittedKey: String? = null
        var carryKey: String? = null

        for (i in blocks.indices) {
            val b = blocks[i]
            if (stripBlock[i]) {
                removedBlocks += 1
                removedSegs += b.segments.size
                removedSecAcc += b.totalDuration
                // Only carry a non-NONE key forward if a leading block was stripped before any movie key was emitted;
                // never let a mid-roll ad's METHOD=NONE or ad key clobber an already active movie key.
                val k = b.lastKeyLine
                if (emittedBlocks == 0 && k != null && !k.contains("METHOD=NONE", ignoreCase = true)) {
                    carryKey = k
                }
                continue
            }

            // Filter any explicit ad segment inside a kept block (single-block edge case)
            val keptSegs = ArrayList<SegItem>(b.segments.size)
            for (s in b.segments) {
                if (s.explicitAd) {
                    removedSegs += 1
                    removedSecAcc += s.durationSec
                } else {
                    keptSegs.add(s)
                }
            }
            if (keptSegs.isEmpty()) continue

            if (emittedBlocks > 0) {
                out.append("#EXT-X-DISCONTINUITY\n")
            }

            val firstSegHasKey = keptSegs.first().metaLines.any { it.startsWith("#EXT-X-KEY") }
            if (!firstSegHasKey && carryKey != null && carryKey != lastEmittedKey) {
                out.append(carryKey).append('\n')
                lastEmittedKey = carryKey
            }

            for (s in keptSegs) {
                for (m in s.metaLines) {
                    if (m.startsWith("#EXT-X-KEY")) lastEmittedKey = m
                    out.append(m).append('\n')
                }
                out.append(s.urlLine).append('\n')
            }
            if (b.lastKeyLine != null) carryKey = b.lastKeyLine
            emittedBlocks += 1
        }

        if (footerEndLine != null) {
            out.append(footerEndLine).append('\n')
        }

        if (removedBlocks == 0 && removedSegs == 0) {
            return FilterResult(rawText, 0, 0, 0)
        }
        return FilterResult(
            playlist = out.toString(),
            removedBlocks = removedBlocks,
            removedSegments = removedSegs,
            removedSeconds = removedSecAcc.roundToInt()
        )
    }

    internal fun unwrapRelayUrl(url: String): String {
        val marker = "/api.php/proxy/seg?"
        val idx = url.indexOf(marker)
        if (idx < 0) return url
        val query = url.substring(idx + marker.length)
        for (part in query.split('&')) {
            if (part.startsWith("u=")) {
                val b64 = part.substring(2)
                return decodeUrlSafeBase64(b64) ?: url
            }
        }
        return url
    }

    private fun decodeUrlSafeBase64(input: String): String? {
        return try {
            val out = java.io.ByteArrayOutputStream((input.length * 3) / 4)
            var buf = 0
            var bits = 0
            for (ch in input) {
                val v = when (ch) {
                    in 'A'..'Z' -> ch.code - 'A'.code
                    in 'a'..'z' -> ch.code - 'a'.code + 26
                    in '0'..'9' -> ch.code - '0'.code + 52
                    '-', '+' -> 62
                    '_', '/' -> 63
                    '=' -> break
                    else -> continue
                }
                buf = (buf shl 6) or v
                bits += 6
                if (bits >= 8) {
                    bits -= 8
                    out.write((buf ushr bits) and 0xFF)
                }
            }
            String(out.toByteArray(), Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseExtInfDuration(line: String): Double {
        val after = line.substringAfter("#EXTINF:", "")
        val num = after.substringBefore(',').trim()
        return num.toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0
    }

    private fun resolveUrl(baseUrl: String, ref: String): String {
        if (ref.startsWith("http://") || ref.startsWith("https://")) return ref
        return try {
            URI(baseUrl).resolve(ref).toString()
        } catch (_: Throwable) {
            ref
        }
    }

    private fun extractHost(url: String): String {
        return try {
            URI(url).host?.lowercase().orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun extractDirPrefix(url: String): String {
        return try {
            val u = URI(url)
            val host = u.host?.lowercase().orEmpty()
            val path = u.path.orEmpty()
            val dir = path.substringBeforeLast('/', "")
            "$host$dir"
        } catch (_: Throwable) {
            ""
        }
    }

    private fun extractNameShape(url: String): String {
        val clean = url.substringBefore('?').substringBefore('#')
        val file = clean.substringAfterLast('/')
        val stem = file.substringBeforeLast('.', file)
        val ext = file.substringAfterLast('.', "").lowercase()
        if (stem.isEmpty()) return ext
        return when {
            stem.all { it.isDigit() } -> "num:${stem.length}:$ext"
            stem.length >= 24 && stem.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } -> "hex:${stem.length}:$ext"
            else -> {
                val prefix = stem.takeWhile { !it.isDigit() }
                if (prefix.isNotEmpty() && prefix.length < stem.length) {
                    "pfx:$prefix:$ext"
                } else {
                    "len:${stem.length / 4}:$ext"
                }
            }
        }
    }
}
