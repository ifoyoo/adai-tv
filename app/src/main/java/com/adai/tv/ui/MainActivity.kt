package com.adai.tv.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.adai.tv.AdaiApp
import com.adai.tv.R
import com.adai.tv.data.CategoryItem
import com.adai.tv.data.SiteConfig
import com.adai.tv.net.PosterLoader
import com.adai.tv.net.TvBoxApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private data class PrimaryChannel(
        val label: String,
        val defaultCatId: Int,
        val subFilters: List<CategoryItem> = emptyList()
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var loadJob: Job? = null

    private lateinit var tvAppTitle: TextView
    private lateinit var btnSite: TextView
    private lateinit var tvTopPageHint: TextView
    private lateinit var rvChannels: RecyclerView
    private lateinit var rvSubChannels: RecyclerView
    private lateinit var continueSection: View
    private lateinit var rvContinue: RecyclerView
    private lateinit var rvVods: RecyclerView
    private lateinit var progressBar: ProgressBar
    private lateinit var emptyBox: View
    private lateinit var tvStatus: TextView
    private lateinit var pagerBar: View
    private lateinit var btnPrevPage: TextView
    private lateinit var btnNextPage: TextView
    private lateinit var tvPageInfo: TextView

    private lateinit var primaryAdapter: ChannelTabAdapter
    private lateinit var subAdapter: ChannelTabAdapter
    private lateinit var continueAdapter: ContinueAdapter
    private lateinit var vodAdapter: VodGridAdapter

    private var primaryChannels: List<PrimaryChannel> = emptyList()
    private val lastSubPosByPrimary = HashMap<Int, Int>()
    private var currentPrimaryPos: Int = 0
    private var currentCatId: Int = 0 // 0 = Home recommendations
    private var currentPage: Int = 1
    private var totalPages: Int = 1
    private var totalItems: Int = 0
    private var lastLoadedConfigUrl: String = ""
    private var lastLoadedSiteKey: String = ""
    private var lastBackPressMs: Long = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvAppTitle = findViewById(R.id.tvAppTitle)
        btnSite = findViewById(R.id.btnSite)
        tvTopPageHint = findViewById(R.id.tvTopPageHint)
        rvChannels = findViewById(R.id.rvChannels)
        rvSubChannels = findViewById(R.id.rvSubChannels)
        continueSection = findViewById(R.id.continueSection)
        rvContinue = findViewById(R.id.rvContinue)
        rvVods = findViewById(R.id.rvVods)
        progressBar = findViewById(R.id.progressBar)
        emptyBox = findViewById(R.id.emptyBox)
        tvStatus = findViewById(R.id.tvStatus)
        pagerBar = findViewById(R.id.pagerBar)
        btnPrevPage = findViewById(R.id.btnPrevPage)
        btnNextPage = findViewById(R.id.btnNextPage)
        tvPageInfo = findViewById(R.id.tvPageInfo)

        findViewById<View>(R.id.btnSearch).setOnClickListener {
            startActivity(Intent(this, SearchActivity::class.java))
        }
        findViewById<View>(R.id.btnLive).setOnClickListener {
            val lives = AdaiApp.instance.currentConfig?.lives.orEmpty()
            if (lives.isEmpty()) {
                Toast.makeText(this, "当前订阅里没有可用的直播源", Toast.LENGTH_SHORT).show()
            } else {
                startActivity(Intent(this, LiveActivity::class.java))
            }
        }
        findViewById<View>(R.id.btnHistory).setOnClickListener {
            startActivity(Intent(this, LibraryActivity::class.java).putExtra("mode", "history"))
        }
        findViewById<View>(R.id.btnFavorites).setOnClickListener {
            startActivity(Intent(this, LibraryActivity::class.java).putExtra("mode", "favorites"))
        }
        findViewById<View>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<View>(R.id.btnRetry).setOnClickListener {
            if (AdaiApp.instance.currentConfig == null) bootstrapConfig() else loadPage(currentCatId, currentPage)
        }
        btnSite.setOnClickListener { cycleSite() }

        btnPrevPage.setOnClickListener {
            if (currentCatId != 0 && currentPage > 1) {
                loadPage(currentCatId, currentPage - 1, focusGridTop = true)
            }
        }
        btnNextPage.setOnClickListener {
            if (currentCatId != 0 && currentPage < totalPages) {
                loadPage(currentCatId, currentPage + 1, focusGridTop = true)
            }
        }

        primaryAdapter = ChannelTabAdapter(R.layout.item_channel_tab) { pos, _ ->
            selectPrimaryChannel(pos)
        }
        rvChannels.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        rvChannels.itemAnimator = null
        rvChannels.adapter = primaryAdapter

        subAdapter = ChannelTabAdapter(R.layout.item_sub_tab) { subPos, cat ->
            lastSubPosByPrimary[currentPrimaryPos] = subPos
            if (cat.id != currentCatId || currentPage != 1) {
                loadPage(cat.id, 1, focusGridTop = false)
            }
        }
        rvSubChannels.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        rvSubChannels.itemAnimator = null
        rvSubChannels.adapter = subAdapter

        continueAdapter = ContinueAdapter { hist ->
            startActivity(
                Intent(this, DetailActivity::class.java)
                    .putExtra("vod_id", hist.vodId)
                    .putExtra("vod_name", hist.vodName)
                    .putExtra("vod_pic", hist.vodPic)
                    .putExtra("site_key", hist.siteKey)
            )
        }
        rvContinue.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        rvContinue.itemAnimator = null
        rvContinue.adapter = continueAdapter

        vodAdapter = VodGridAdapter { card ->
            val site = AdaiApp.instance.activeSite() ?: return@VodGridAdapter
            startActivity(
                Intent(this, DetailActivity::class.java)
                    .putExtra("vod_id", card.vodId)
                    .putExtra("vod_name", card.title)
                    .putExtra("vod_pic", card.pic)
                    .putExtra("site_key", site.key)
            )
        }
        rvVods.layoutManager = GridLayoutManager(this, 6)
        rvVods.itemAnimator = null
        rvVods.setItemViewCacheSize(4)
        rvVods.addOnScrollListener(ScrollPauseListener())
        rvVods.adapter = vodAdapter

        bootstrapConfig()
    }

    override fun onResume() {
        super.onResume()
        PosterLoader.setPaused(false)
        val store = AdaiApp.instance.store
        if (lastLoadedConfigUrl.isNotEmpty() && store.configUrl != lastLoadedConfigUrl) {
            bootstrapConfig()
        } else if (lastLoadedSiteKey.isNotEmpty() && store.activeSiteKey != lastLoadedSiteKey && AdaiApp.instance.currentConfig != null) {
            updateSiteBadge()
            loadHomeAndChannels()
        } else {
            refreshContinueStrip()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private fun bootstrapConfig() {
        loadJob?.cancel()
        val url = AdaiApp.instance.store.configUrl
        lastLoadedConfigUrl = url
        if (url.isEmpty()) {
            showLoading(false)
            showError("尚未配置订阅地址，请点击右上角「设置」填写 tvbox.json 地址")
            return
        }
        showLoading(true)
        emptyBox.visibility = View.GONE

        loadJob = scope.launch {
            try {
                val cfg = TvBoxApi.loadConfig(url)
                if (cfg.sites.isEmpty()) {
                    throw IllegalStateException("订阅配置中没有可用的影视站点")
                }
                AdaiApp.instance.currentConfig = cfg
                if (AdaiApp.instance.store.activeSiteKey.isEmpty()) {
                    AdaiApp.instance.store.activeSiteKey = cfg.sites.first().key
                }
                updateSiteBadge()
                loadHomeAndChannels()
            } catch (e: Throwable) {
                showLoading(false)
                showError("加载订阅失败：${e.message ?: "请检查网络或设置里的订阅地址"}")
            }
        }
    }

    private fun updateSiteBadge() {
        val cfg = AdaiApp.instance.currentConfig
        val site = AdaiApp.instance.activeSite()
        tvAppTitle.text = site?.name ?: "阿呆 TV"
        lastLoadedSiteKey = site?.key ?: ""
        if (cfg != null && cfg.sites.size > 1 && site != null) {
            btnSite.visibility = View.VISIBLE
            btnSite.text = "换站(${cfg.sites.size})"
        } else {
            btnSite.visibility = View.GONE
        }
    }

    private fun cycleSite() {
        val cfg = AdaiApp.instance.currentConfig ?: return
        if (cfg.sites.size <= 1) return
        val cur = AdaiApp.instance.activeSite()
        val idx = cfg.sites.indexOfFirst { it.key == cur?.key }.coerceAtLeast(0)
        val next: SiteConfig = cfg.sites[(idx + 1) % cfg.sites.size]
        AdaiApp.instance.store.activeSiteKey = next.key
        updateSiteBadge()
        Toast.makeText(this, "已切换至：${next.name}", Toast.LENGTH_SHORT).show()
        loadHomeAndChannels()
    }

    /**
     * Organize our 19 curated Adai channels into a clutter-free 7-tab top bar + contextual sub-filters.
     * Falls back gracefully to flat tabs for any third-party tvbox.json subscription.
     */
    private fun buildPrimaryChannels(rawCats: List<CategoryItem>): List<PrimaryChannel> {
        val byId = rawCats.associateBy { it.id }
        val isAdaiCurated = byId.containsKey(10) && byId.containsKey(21) && byId.containsKey(31)

        val result = ArrayList<PrimaryChannel>()
        result.add(PrimaryChannel("首页", 0))

        if (!isAdaiCurated) {
            for (c in rawCats) {
                result.add(PrimaryChannel(c.name, c.id))
            }
            return result
        }

        // 1. 电影 (with clean sub-filter strip)
        val movieSubs = listOfNotNull(
            byId[10]?.let { CategoryItem(10, "热门") },
            byId[2]?.let { CategoryItem(2, "最新") },
            byId[21]?.let { CategoryItem(21, "动作") },
            byId[22]?.let { CategoryItem(22, "喜剧") },
            byId[23]?.let { CategoryItem(23, "科幻") },
            byId[24]?.let { CategoryItem(24, "剧情") },
            byId[25]?.let { CategoryItem(25, "爱情") },
            byId[26]?.let { CategoryItem(26, "恐怖悬疑") },
            byId[27]?.let { CategoryItem(27, "动画电影") }
        )
        result.add(PrimaryChannel("电影", movieSubs.firstOrNull()?.id ?: 2, movieSubs))

        // 2. 电视剧 (with clean sub-filter strip)
        val dramaSubs = listOfNotNull(
            byId[11]?.let { CategoryItem(11, "热播") },
            byId[3]?.let { CategoryItem(3, "最新") },
            byId[31]?.let { CategoryItem(31, "国产剧") },
            byId[32]?.let { CategoryItem(32, "欧美剧") },
            byId[33]?.let { CategoryItem(33, "日韩剧") },
            byId[34]?.let { CategoryItem(34, "港台剧") }
        )
        result.add(PrimaryChannel("电视剧", dramaSubs.firstOrNull()?.id ?: 3, dramaSubs))

        // 3. 动画片 (kids)
        if (byId.containsKey(1)) {
            result.add(PrimaryChannel("动画片", 1))
        }

        // 4. 动漫 (with 动画电影 shortcut)
        if (byId.containsKey(4)) {
            val animeSubs = listOfNotNull(
                CategoryItem(4, "最新番剧"),
                byId[27]?.let { CategoryItem(27, "动画电影") }
            )
            result.add(PrimaryChannel("动漫", 4, if (animeSubs.size > 1) animeSubs else emptyList()))
        }

        // 5. 纪录片 & 6. 综艺
        if (byId.containsKey(5)) result.add(PrimaryChannel("纪录片", 5))
        if (byId.containsKey(6)) result.add(PrimaryChannel("综艺", 6))

        return result
    }

    private fun selectPrimaryChannel(pos: Int) {
        val ch = primaryChannels.getOrNull(pos) ?: return
        currentPrimaryPos = pos
        if (ch.subFilters.isNotEmpty()) {
            val savedSub = (lastSubPosByPrimary[pos] ?: 0).coerceIn(0, ch.subFilters.size - 1)
            rvSubChannels.visibility = View.VISIBLE
            subAdapter.submit(ch.subFilters, savedSub)
            rvSubChannels.scrollToPosition(savedSub)
            val targetCatId = ch.subFilters[savedSub].id
            loadPage(targetCatId, 1, focusGridTop = false)
        } else {
            rvSubChannels.visibility = View.GONE
            loadPage(ch.defaultCatId, 1, focusGridTop = false)
        }
        refreshContinueStrip()
    }

    private fun refreshContinueStrip() {
        if (currentCatId != 0) {
            continueSection.visibility = View.GONE
            return
        }
        val hist = AdaiApp.instance.store.listHistory(limit = 6)
        if (hist.isEmpty()) {
            continueSection.visibility = View.GONE
        } else {
            continueAdapter.submit(hist)
            continueSection.visibility = View.VISIBLE
        }
    }

    private fun loadHomeAndChannels() {
        val site = AdaiApp.instance.activeSite() ?: return
        loadJob?.cancel()
        showLoading(true)
        emptyBox.visibility = View.GONE
        lastSubPosByPrimary.clear()

        loadJob = scope.launch {
            try {
                val home = TvBoxApi.fetchHome(site)
                primaryChannels = buildPrimaryChannels(home.categories)
                currentPrimaryPos = 0
                currentCatId = 0
                currentPage = 1
                totalPages = 1
                totalItems = home.items.size

                rvSubChannels.visibility = View.GONE
                primaryAdapter.submit(
                    primaryChannels.mapIndexed { idx, p -> CategoryItem(idx, p.label) },
                    0
                )
                refreshContinueStrip()
                renderCards(home.items.map {
                    CardEntry(it.id, it.name, it.pic, it.remarks)
                }, focusGridTop = false)
                updatePagerBar()
                showLoading(false)
                rvChannels.post {
                    rvChannels.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                }
            } catch (e: Throwable) {
                showLoading(false)
                showError("加载首页失败：${e.message ?: "网络异常"}")
            }
        }
    }

    private fun loadPage(catId: Int, page: Int, focusGridTop: Boolean = false) {
        val site = AdaiApp.instance.activeSite() ?: return
        loadJob?.cancel()
        currentCatId = catId
        currentPage = page.coerceAtLeast(1)

        PosterLoader.setPaused(false)
        PosterLoader.clearMemory()
        refreshContinueStrip()
        showLoading(true)
        emptyBox.visibility = View.GONE

        loadJob = scope.launch {
            try {
                val vodPage = if (catId == 0) {
                    TvBoxApi.fetchHome(site)
                } else {
                    TvBoxApi.fetchCategory(site, catId, currentPage)
                }
                totalPages = vodPage.pageCount.coerceAtLeast(1)
                totalItems = vodPage.total
                renderCards(vodPage.items.map {
                    CardEntry(it.id, it.name, it.pic, it.remarks)
                }, focusGridTop = focusGridTop)
                updatePagerBar()
                showLoading(false)
                if (vodPage.items.isEmpty()) {
                    showError("该分类暂无内容")
                }
            } catch (e: Throwable) {
                showLoading(false)
                showError("加载失败：${e.message ?: "网络超时"}")
            }
        }
    }

    private fun renderCards(cards: List<CardEntry>, focusGridTop: Boolean) {
        vodAdapter.submit(cards)
        rvVods.scrollToPosition(0)
        if (focusGridTop && cards.isNotEmpty()) {
            rvVods.post {
                rvVods.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
            }
        }
    }

    private fun updatePagerBar() {
        if (currentCatId == 0) {
            pagerBar.visibility = View.GONE
            tvTopPageHint.visibility = View.GONE
            return
        }
        pagerBar.visibility = View.VISIBLE
        tvTopPageHint.visibility = View.VISIBLE
        tvTopPageHint.text = "$currentPage / $totalPages 页"
        tvPageInfo.text = "第 $currentPage / $totalPages 页 · 共 $totalItems 部"
        val hasPrev = currentPage > 1
        val hasNext = currentPage < totalPages
        btnPrevPage.alpha = if (hasPrev) 1.0f else 0.35f
        btnPrevPage.isFocusable = hasPrev
        btnPrevPage.isClickable = hasPrev
        btnNextPage.alpha = if (hasNext) 1.0f else 0.35f
        btnNextPage.isFocusable = hasNext
        btnNextPage.isClickable = hasNext
    }

    private fun showLoading(loading: Boolean) {
        progressBar.visibility = if (loading) View.VISIBLE else View.GONE
    }

    private fun showError(msg: String) {
        tvStatus.text = msg
        emptyBox.visibility = View.VISIBLE
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                if (currentCatId != 0 && currentPage < totalPages) {
                    loadPage(currentCatId, currentPage + 1, focusGridTop = true)
                    return true
                }
            }
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                if (currentCatId != 0 && currentPage > 1) {
                    loadPage(currentCatId, currentPage - 1, focusGridTop = true)
                    return true
                }
            }
            KeyEvent.KEYCODE_BACK -> {
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs < 2000L) {
                    finish()
                } else {
                    lastBackPressMs = now
                    Toast.makeText(this, "再按一次返回键退出阿呆 TV", Toast.LENGTH_SHORT).show()
                }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }
}
