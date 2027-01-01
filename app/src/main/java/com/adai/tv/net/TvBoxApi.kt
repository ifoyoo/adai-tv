package com.adai.tv.net

import android.net.Uri
import com.adai.tv.data.CategoryItem
import com.adai.tv.data.FilterFacets
import com.adai.tv.data.HomeSection
import com.adai.tv.data.LiveChannel
import com.adai.tv.data.LiveGroup
import com.adai.tv.data.LiveSource
import com.adai.tv.data.PlayEpisode
import com.adai.tv.data.PlayRoute
import com.adai.tv.data.SiteConfig
import com.adai.tv.data.SuggestItem
import com.adai.tv.data.TvBoxConfig
import com.adai.tv.data.VodItem
import com.adai.tv.data.VodPage
import com.adai.tv.data.VodVersion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object TvBoxApi {

    private suspend fun fetchString(url: String, ua: String = ""): String {
        val reqBuilder = Request.Builder().url(url)
        if (ua.isNotBlank()) reqBuilder.header("User-Agent", ua)
        val request = reqBuilder.build()
        val client = HttpClients.apiClient
        return suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation {
                try { call.cancel() } catch (_: Throwable) {}
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { resp ->
                            if (!resp.isSuccessful) {
                                if (cont.isActive) cont.resumeWithException(IllegalStateException("HTTP ${resp.code}"))
                                return
                            }
                            val text = resp.body?.string().orEmpty().trimStart('\uFEFF').trim()
                            if (cont.isActive) cont.resume(text)
                        }
                    } catch (t: Throwable) {
                        if (cont.isActive) cont.resumeWithException(t)
                    }
                }
            })
        }
    }

    private fun extractJsonObject(raw: String): JSONObject {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) {
            throw IllegalStateException("无效的 JSON 响应")
        }
        return JSONObject(raw.substring(start, end + 1))
    }

    suspend fun loadConfig(configUrl: String): TvBoxConfig = withContext(Dispatchers.IO) {
        val text = fetchString(configUrl)
        val obj = extractJsonObject(text)

        val sites = ArrayList<SiteConfig>()
        val sitesArr = obj.optJSONArray("sites") ?: JSONArray()
        for (i in 0 until sitesArr.length()) {
            val s = sitesArr.optJSONObject(i) ?: continue
            val type = s.optInt("type", -1)
            val api = s.optString("api", "").trim()
            if ((type == 1 || type == 0) && api.startsWith("http")) {
                sites.add(
                    SiteConfig(
                        key = s.optString("key", "site_$i"),
                        name = s.optString("name", "影视站${i + 1}"),
                        type = type,
                        api = api,
                        searchable = s.optInt("searchable", 1) != 0
                    )
                )
            }
        }

        val lives = ArrayList<LiveSource>()
        val livesArr = obj.optJSONArray("lives") ?: JSONArray()
        for (i in 0 until livesArr.length()) {
            val lv = livesArr.optJSONObject(i) ?: continue
            val url = lv.optString("url", "").trim()
            if (url.startsWith("http://") || url.startsWith("https://")) {
                lives.add(
                    LiveSource(
                        name = lv.optString("name", "直播源${i + 1}"),
                        url = url,
                        ua = lv.optString("ua", "").trim()
                    )
                )
            }
        }

        val ads = ArrayList<String>()
        val adsArr = obj.optJSONArray("ads")
        if (adsArr != null) {
            for (i in 0 until adsArr.length()) {
                val item = adsArr.optString(i, "").trim()
                if (item.isNotEmpty()) ads.add(item)
            }
        }
        M3u8AdFilter.updateAdDomains(ads)

        TvBoxConfig(sites = sites, lives = lives, ads = ads)
    }

    private fun buildApiUrl(baseApi: String, params: Map<String, String>): String {
        val b = Uri.parse(baseApi).buildUpon()
        for ((k, v) in params) {
            b.appendQueryParameter(k, v)
        }
        return b.build().toString()
    }

    suspend fun fetchHome(site: SiteConfig): VodPage = withContext(Dispatchers.IO) {
        val url = buildApiUrl(site.api, mapOf("ac" to "list"))
        parseVodPage(extractJsonObject(fetchString(url)))
    }

    suspend fun fetchCategory(
        site: SiteConfig,
        typeId: Int,
        page: Int,
        sort: String = "",
        year: String = "",
        area: String = "",
        genre: String = ""
    ): VodPage = withContext(Dispatchers.IO) {
        val params = LinkedHashMap<String, String>()
        params["ac"] = "detail"
        params["t"] = typeId.toString()
        params["pg"] = page.toString()
        if (sort.isNotEmpty()) params["sort"] = sort
        if (year.isNotEmpty()) params["year"] = year
        if (area.isNotEmpty()) params["area"] = area
        if (genre.isNotEmpty()) params["genre"] = genre
        val url = buildApiUrl(site.api, params)
        parseVodPage(extractJsonObject(fetchString(url)))
    }

    suspend fun fetchSuggestions(site: SiteConfig, keyword: String): List<SuggestItem> = withContext(Dispatchers.IO) {
        try {
            val url = buildApiUrl(site.api, mapOf("ac" to "suggest", "wd" to keyword, "rich" to "1"))
            val obj = extractJsonObject(fetchString(url))
            val arr = obj.optJSONArray("list") ?: return@withContext emptyList()
            val out = ArrayList<SuggestItem>(arr.length())
            for (i in 0 until arr.length()) {
                val raw = arr.opt(i)
                if (raw is JSONObject) {
                    val title = raw.optString("title", "").trim()
                    if (title.isNotEmpty()) {
                        out.add(
                            SuggestItem(
                                title = title,
                                year = raw.optString("year", "").trim(),
                                area = raw.optString("area", "").trim(),
                                typeName = raw.optString("type", "").trim(),
                                pic = raw.optString("vod_pic", "").trim()
                            )
                        )
                    }
                } else {
                    val s = raw?.toString()?.trim().orEmpty()
                    if (s.isNotEmpty()) out.add(SuggestItem(s))
                }
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    suspend fun search(site: SiteConfig, keyword: String, page: Int, remote: Boolean = true): VodPage = withContext(Dispatchers.IO) {
        val params = LinkedHashMap<String, String>()
        params["ac"] = "detail"
        params["wd"] = keyword
        params["pg"] = page.toString()
        if (!remote) params["remote"] = "0"
        val url = buildApiUrl(site.api, params)
        parseVodPage(extractJsonObject(fetchString(url)))
    }

    suspend fun fetchFacets(
        site: SiteConfig,
        typeId: Int,
        area: String = "",
        year: String = "",
        genre: String = ""
    ): FilterFacets? = withContext(Dispatchers.IO) {
        try {
            val params = LinkedHashMap<String, String>()
            params["ac"] = "facets"
            params["t"] = typeId.toString()
            if (area.isNotEmpty()) params["area"] = area
            if (year.isNotEmpty()) params["year"] = year
            if (genre.isNotEmpty()) params["genre"] = genre
            val obj = extractJsonObject(fetchString(buildApiUrl(site.api, params)))
            val f = obj.optJSONObject("facets") ?: return@withContext null

            fun readMap(name: String): Map<String, Int> {
                val out = HashMap<String, Int>()
                val m = f.optJSONObject(name) ?: return out
                val keys = m.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    out[k] = m.optInt(k, 0)
                }
                return out
            }
            FilterFacets(
                total = f.optInt("total", 0),
                genres = readMap("genre"),
                areas = readMap("area"),
                years = readMap("year")
            )
        } catch (_: Throwable) {
            null
        }
    }

    /** Report technical playback outcome of a specific route (never used for content popularity). */
    suspend fun reportLine(
        site: SiteConfig,
        vodId: String,
        routeKey: String,
        ok: Boolean,
        startupMs: Long,
        width: Int = 0,
        height: Int = 0
    ) {
        try {
            val params = mapOf(
                "ac" to "line_report",
                "id" to vodId,
                "key" to routeKey,
                "ok" to if (ok) "1" else "0",
                "ms" to startupMs.coerceAtLeast(0L).toString(),
                "w" to width.coerceAtLeast(0).toString(),
                "h" to height.coerceAtLeast(0).toString()
            )
            extractJsonObject(fetchString(buildApiUrl(site.api, params)))
        } catch (_: Throwable) {
        }
    }

    suspend fun fetchDetail(site: SiteConfig, vodId: String): VodItem? = withContext(Dispatchers.IO) {
        val url = buildApiUrl(site.api, mapOf("ac" to "detail", "ids" to vodId))
        val page = parseVodPage(extractJsonObject(fetchString(url)))
        page.items.firstOrNull()
    }

    private fun parseVodPage(obj: JSONObject): VodPage {
        val cats = ArrayList<CategoryItem>()
        val classArr = obj.optJSONArray("class")
        if (classArr != null) {
            for (i in 0 until classArr.length()) {
                val c = classArr.optJSONObject(i) ?: continue
                val tid = c.optInt("type_id", -1)
                val tname = c.optString("type_name", "").trim()
                if (tid >= 0 && tname.isNotEmpty()) {
                    cats.add(CategoryItem(tid, tname))
                }
            }
        }

        val items = ArrayList<VodItem>()
        val listArr = obj.optJSONArray("list")
        if (listArr != null) {
            for (i in 0 until listArr.length()) {
                val v = listArr.optJSONObject(i) ?: continue
                parseVodItem(v)?.let { items.add(it) }
            }
        }

        val sections = ArrayList<HomeSection>()
        val sectionsArr = obj.optJSONArray("sections")
        if (sectionsArr != null) {
            for (i in 0 until sectionsArr.length()) {
                val s = sectionsArr.optJSONObject(i) ?: continue
                val arr = s.optJSONArray("items") ?: continue
                val secItems = ArrayList<VodItem>()
                for (j in 0 until arr.length()) {
                    val v = arr.optJSONObject(j) ?: continue
                    parseVodItem(v)?.let { secItems.add(it) }
                }
                if (secItems.isNotEmpty()) {
                    sections.add(
                        HomeSection(
                            key = s.optString("key", ""),
                            title = s.optString("title", "").trim(),
                            items = secItems
                        )
                    )
                }
            }
        }

        val page = obj.optString("page", "1").toIntOrNull() ?: obj.optInt("page", 1)
        val pageCount = obj.optInt("pagecount", 1).coerceAtLeast(1)
        val total = obj.optInt("total", items.size)
        return VodPage(page, pageCount, total, cats, items, obj.optBoolean("partial", false), sections)
    }

    private fun parseVodItem(v: JSONObject): VodItem? {
        val id = v.optString("vod_id", "").trim()
        val name = v.optString("vod_name", "").trim()
        if (id.isEmpty() || name.isEmpty()) return null
        val versions = ArrayList<VodVersion>()
        val verArr = v.optJSONArray("versions")
        if (verArr != null) {
            for (j in 0 until verArr.length()) {
                val vv = verArr.optJSONObject(j) ?: continue
                val vid = vv.optString("vod_id", "").trim()
                if (vid.isEmpty()) continue
                versions.add(
                    VodVersion(
                        id = vid,
                        name = vv.optString("vod_name", "").trim(),
                        year = vv.optString("vod_year", "").trim(),
                        remarks = vv.optString("vod_remarks", "").trim(),
                        area = vv.optString("vod_area", "").trim()
                    )
                )
            }
        }
        val routeKeys = ArrayList<String>()
        val keyArr = v.optJSONArray("vod_route_keys")
        if (keyArr != null) {
            for (j in 0 until keyArr.length()) {
                routeKeys.add(keyArr.optString(j, "").trim())
            }
        }
        return VodItem(
            id = id,
            typeId = v.optInt("type_id", 0),
            typeName = v.optString("type_name", ""),
            name = name,
            pic = v.optString("vod_pic", "").trim(),
            remarks = v.optString("vod_remarks", "").trim(),
            year = v.optString("vod_year", "").trim(),
            area = v.optString("vod_area", "").trim(),
            actor = v.optString("vod_actor", "").trim(),
            director = v.optString("vod_director", "").trim(),
            content = cleanHtml(v.optString("vod_content", "")),
            time = v.optString("vod_time", "").trim(),
            routes = parseRoutes(
                v.optString("vod_play_from", ""),
                v.optString("vod_play_url", "")
            ),
            versions = versions,
            routeKeys = routeKeys
        )
    }

    private fun parseRoutes(playFrom: String, playUrl: String): List<PlayRoute> {
        if (playUrl.isBlank()) return emptyList()
        val froms = playFrom.split("$$$")
        val urlBlocks = playUrl.split("$$$")
        val routes = ArrayList<PlayRoute>()
        for (i in urlBlocks.indices) {
            val block = urlBlocks[i].trim()
            if (block.isEmpty()) continue
            val routeName = froms.getOrNull(i)?.trim().orEmpty().ifEmpty { "线路${i + 1}" }
            val eps = ArrayList<PlayEpisode>()
            for (rawEp in block.split("#")) {
                val ep = rawEp.trim()
                if (ep.isEmpty()) continue
                val dollar = ep.indexOf('$')
                if (dollar > 0) {
                    val epName = ep.substring(0, dollar).trim().ifEmpty { "正片" }
                    val epUrl = ep.substring(dollar + 1).trim()
                    if (epUrl.startsWith("http://") || epUrl.startsWith("https://")) {
                        eps.add(PlayEpisode(epName, epUrl))
                    }
                } else if (ep.startsWith("http://") || ep.startsWith("https://")) {
                    eps.add(PlayEpisode("正片", ep))
                }
            }
            if (eps.isNotEmpty()) {
                routes.add(PlayRoute(routeName, eps))
            }
        }
        return routes
    }

    private fun cleanHtml(raw: String): String {
        if (raw.isBlank()) return ""
        return raw.replace(Regex("<[^>]+>"), "")
            .replace("&nbsp;", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    suspend fun fetchLiveGroups(source: LiveSource): List<LiveGroup> = withContext(Dispatchers.IO) {
        val text = fetchString(source.url, source.ua)
        if (text.contains("#EXTM3U", ignoreCase = true) || text.contains("#EXTINF", ignoreCase = true)) {
            parseM3u(text)
        } else {
            parseGenreTxt(text)
        }
    }

    private fun parseM3u(text: String): List<LiveGroup> {
        val groupMap = LinkedHashMap<String, LinkedHashMap<String, LiveChannel>>()
        var curGroup = "默认频道"
        var curName = ""
        val groupRe = Regex("""group-title="([^"]*)"""")

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXTINF", ignoreCase = true)) {
                curGroup = groupRe.find(line)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                    .ifEmpty { "默认频道" }
                val comma = line.lastIndexOf(',')
                curName = if (comma >= 0) line.substring(comma + 1).trim() else ""
            } else if (!line.startsWith("#") && (line.startsWith("http://") || line.startsWith("https://"))) {
                val name = curName.ifEmpty { "频道" }
                addLiveEntry(groupMap, curGroup, name, line)
                curName = ""
            }
        }
        return groupMap.map { (g, chMap) -> LiveGroup(g, chMap.values.toList()) }
    }

    private fun parseGenreTxt(text: String): List<LiveGroup> {
        val groupMap = LinkedHashMap<String, LinkedHashMap<String, LiveChannel>>()
        var curGroup = "电视直播"
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (line.contains(",#genre#", ignoreCase = true)) {
                curGroup = line.substringBefore(",#genre#").trim().ifEmpty { "电视直播" }
                continue
            }
            val comma = line.indexOf(',')
            if (comma <= 0) continue
            val name = line.substring(0, comma).trim()
            val urlsPart = line.substring(comma + 1).trim()
            for (u in urlsPart.split("#")) {
                val cleanU = u.trim()
                if (cleanU.startsWith("http://") || cleanU.startsWith("https://")) {
                    addLiveEntry(groupMap, curGroup, name, cleanU)
                }
            }
        }
        return groupMap.map { (g, chMap) -> LiveGroup(g, chMap.values.toList()) }
    }

    private fun addLiveEntry(
        groupMap: LinkedHashMap<String, LinkedHashMap<String, LiveChannel>>,
        group: String,
        name: String,
        url: String
    ) {
        val chMap = groupMap.getOrPut(group) { LinkedHashMap() }
        val ch = chMap.getOrPut(name) { LiveChannel(name, group, ArrayList()) }
        if (url !in ch.urls) ch.urls.add(url)
    }
}
