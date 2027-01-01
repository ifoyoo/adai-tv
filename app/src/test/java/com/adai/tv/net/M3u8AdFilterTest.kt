package com.adai.tv.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64

class M3u8AdFilterTest {

    @Before
    fun setup() {
        M3u8AdFilter.enabled = true
        M3u8AdFilter.updateAdDomains(listOf("vip.ffzyad.com", "ad.example.com"))
    }

    private fun buildMovieSegments(prefix: String, count: Int, startIdx: Int = 1, dur: String = "5.000"): String {
        val sb = StringBuilder()
        for (i in startIdx until startIdx + count) {
            sb.append("#EXTINF:$dur,\n")
            sb.append(prefix).append("%05d.ts\n".format(i))
        }
        return sb.toString()
    }

    @Test
    fun stripsMidRollDifferentDirAdAndPreservesKey() {
        val m3u8 = buildString {
            append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n")
            append("#EXT-X-KEY:METHOD=AES-128,URI=\"enc.key\"\n")
            append(buildMovieSegments("https://cdn.example.com/movie/seg_", 30, 1))
            append("#EXT-X-DISCONTINUITY\n")
            append("#EXTINF:6.000,\nhttps://other.cdn.net/adjump/gamble1.ts\n")
            append("#EXTINF:6.000,\nhttps://other.cdn.net/adjump/gamble2.ts\n")
            append("#EXTINF:6.000,\nhttps://other.cdn.net/adjump/gamble3.ts\n")
            append("#EXT-X-DISCONTINUITY\n")
            append(buildMovieSegments("https://cdn.example.com/movie/seg_", 30, 31))
            append("#EXT-X-ENDLIST\n")
        }

        val res = M3u8AdFilter.filterPlaylist(m3u8, "https://cdn.example.com/movie/index.m3u8")
        assertEquals(1, res.removedBlocks)
        assertEquals(3, res.removedSegments)
        assertEquals(18, res.removedSeconds)
        assertFalse(res.playlist.contains("gamble1.ts"))
        assertTrue(res.playlist.contains("seg_00001.ts"))
        assertTrue(res.playlist.contains("seg_00060.ts"))
        assertTrue(res.playlist.contains("#EXT-X-KEY:METHOD=AES-128,URI=\"enc.key\""))
    }

    @Test
    fun stripsMidRollSameDirShortDiscontinuitySandwich() {
        val m3u8 = buildString {
            append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n")
            append(buildMovieSegments("https://v.test.com/hls/part_", 40, 1))
            append("#EXT-X-DISCONTINUITY\n")
            append("#EXTINF:5.000,\nhttps://v.test.com/hls/part_99901.ts\n")
            append("#EXTINF:5.000,\nhttps://v.test.com/hls/part_99902.ts\n")
            append("#EXTINF:5.000,\nhttps://v.test.com/hls/part_99903.ts\n")
            append("#EXT-X-DISCONTINUITY\n")
            append(buildMovieSegments("https://v.test.com/hls/part_", 40, 41))
            append("#EXT-X-ENDLIST\n")
        }

        val res = M3u8AdFilter.filterPlaylist(m3u8, "https://v.test.com/hls/index.m3u8")
        assertEquals(1, res.removedBlocks)
        assertEquals(15, res.removedSeconds)
        assertFalse(res.playlist.contains("part_99901.ts"))
        assertTrue(res.playlist.contains("part_00040.ts"))
        assertTrue(res.playlist.contains("part_00041.ts"))
    }

    @Test
    fun unwrapsProxyRelayUrlsAndStripsAdBlock() {
        fun relay(u: String): String {
            val b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(u.toByteArray())
            return "http://proxy.example.com/api.php/proxy/seg?u=$b64&s=0123456789abcdef"
        }

        val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n")
        for (i in 1..25) {
            sb.append("#EXTINF:5.0,\n").append(relay("https://cdn.example.com/hls/100/plist$i.ts")).append('\n')
        }
        sb.append("#EXT-X-DISCONTINUITY\n")
        for (j in 1..4) {
            sb.append("#EXTINF:4.5,\n").append(relay("https://ad.example.com/promo/ad$j.ts")).append('\n')
        }
        sb.append("#EXT-X-DISCONTINUITY\n")
        for (i in 26..50) {
            sb.append("#EXTINF:5.0,\n").append(relay("https://cdn.example.com/hls/100/plist$i.ts")).append('\n')
        }
        sb.append("#EXT-X-ENDLIST\n")

        val res = M3u8AdFilter.filterPlaylist(sb.toString(), "http://proxy.example.com/api.php/proxy/m3u8?u=x&s=y")
        assertEquals(1, res.removedBlocks)
        assertEquals(4, res.removedSegments)
        assertEquals(18, res.removedSeconds)
        assertFalse(res.playlist.contains(Base64.getUrlEncoder().withoutPadding().encodeToString("https://ad.example.com/promo/ad1.ts".toByteArray())))
    }

    @Test
    fun stripsConfiguredAdDomainEvenInSingleBlock() {
        val m3u8 = buildString {
            append("#EXTM3U\n#EXT-X-VERSION:3\n")
            append(buildMovieSegments("https://cdn.good.com/v/seg_", 30, 1))
            append("#EXTINF:5.0,\nhttps://vip.ffzyad.com/ad/01.ts\n")
            append("#EXT-X-ENDLIST\n")
        }
        val res = M3u8AdFilter.filterPlaylist(m3u8, "https://cdn.good.com/v/index.m3u8")
        assertEquals(1, res.removedSegments)
        assertFalse(res.playlist.contains("vip.ffzyad.com"))
    }

    @Test
    fun safetyFusePreventsOverStrippingUnusualStreams() {
        // Weird stream with discontinuity between every single 10s segment
        val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n")
        for (i in 1..25) {
            if (i > 1) sb.append("#EXT-X-DISCONTINUITY\n")
            sb.append("#EXTINF:10.0,\nhttps://cdn.odd.com/p$i/seg.ts\n")
        }
        sb.append("#EXT-X-ENDLIST\n")
        val res = M3u8AdFilter.filterPlaylist(sb.toString(), "https://cdn.odd.com/index.m3u8")
        assertEquals(0, res.removedBlocks)
        assertEquals(0, res.removedSegments)
    }

    @Test
    fun leavesLiveIptvStreamUntouched() {
        val live = buildString {
            append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-MEDIA-SEQUENCE:9910\n")
            append("#EXTINF:4.0,\nseg9910.ts\n")
            append("#EXT-X-DISCONTINUITY\n")
            append("#EXTINF:4.0,\nseg9911.ts\n")
            append("#EXTINF:4.0,\nseg9912.ts\n")
        }
        val res = M3u8AdFilter.filterPlaylist(live, "http://iptv.local/cctv1/live.m3u8")
        assertEquals(0, res.removedBlocks)
        assertEquals(live, res.playlist)
    }

    @Test
    fun midRollUnencryptedAdDoesNotClobberMovieAesKey() {
        val m3u8 = buildString {
            append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n")
            append("#EXT-X-KEY:METHOD=AES-128,URI=\"movie.key\"\n")
            append(buildMovieSegments("https://cdn.example.com/film/seg_", 30, 1))
            append("#EXT-X-DISCONTINUITY\n")
            append("#EXT-X-KEY:METHOD=NONE\n")
            append("#EXTINF:5.000,\nhttps://vip.ffzyad.com/promo/ad1.ts\n")
            append("#EXTINF:5.000,\nhttps://vip.ffzyad.com/promo/ad2.ts\n")
            append("#EXT-X-DISCONTINUITY\n")
            append(buildMovieSegments("https://cdn.example.com/film/seg_", 30, 31))
            append("#EXT-X-ENDLIST\n")
        }

        val res = M3u8AdFilter.filterPlaylist(m3u8, "https://cdn.example.com/film/index.m3u8")
        assertEquals(1, res.removedBlocks)
        assertFalse(res.playlist.contains("METHOD=NONE"))
        assertFalse(res.playlist.contains("vip.ffzyad.com"))
        assertTrue(res.playlist.contains("#EXT-X-KEY:METHOD=AES-128,URI=\"movie.key\""))
    }

    @Test
    fun respectsDisabledSwitch() {
        M3u8AdFilter.enabled = false
        val m3u8 = buildString {
            append("#EXTM3U\n")
            append(buildMovieSegments("https://cdn.good.com/v/seg_", 30, 1))
            append("#EXTINF:5.0,\nhttps://vip.ffzyad.com/ad/01.ts\n")
            append("#EXT-X-ENDLIST\n")
        }
        val res = M3u8AdFilter.filterPlaylist(m3u8, "https://cdn.good.com/v/index.m3u8")
        assertEquals(0, res.removedSegments)
        assertEquals(m3u8, res.playlist)
    }
}
