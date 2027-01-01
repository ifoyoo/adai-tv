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

    companion object {
        private const val MAX_WINDOW_PAGES = 10
        private const val PREFETCH_THRESHOLD = 12
    }

    private data class PrimaryChannel(
        val label: String,
        val defaultCatId: Int,
        val subFilters: List<CategoryItem> = emptyList()
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var loadJob: Job? = null
    private var loadMoreJob: Job? = null

    private lateinit var tvAppTitle: TextView
    private lateinit var btnSite: TextView
    private lateinit var tvTopPageHint: TextView
    private lateinit var rvChannels: RecyclerView
    private lateinit var filterBar: View
    private lateinit var rvSubChannels: RecyclerView
    private lateinit var btnSortFilter: TextView
    private lateinit var btnYearFilter: TextView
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
    private var isAdaiCurated: Boolean = false
    private var currentPrimaryPos: Int = 0
    private var currentCatId: Int = 0 // 0 = Home recommendations
    private var sortIdx: Int = 0
    private var yearIdx: Int = 0
    private var windowStartPage: Int = 1

    private val sortOptions = listOf(
        "hot" to "⇅ 热门",
        "new" to "⇅ 最新",
        "classic" to "⇅ 经典"
    )
    private val yearOptions = listOf(
        "" to "全部年份",
        "2026" to "2026年",
        "2025" to "2025年",
        "2024" to "2024年",
        "2020-2023" to "2020-23",
        "classic" to "经典老片"
    )
    private var currentPage: Int = 1
    private var totalPages: Int = 1
    private var totalItems: Int = 0
    private var isLoadingMore: Boolean = false
    private var loadMoreFailed: Boolean = false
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
        filterBar = findViewById(R.id.filterBar)
        rvSubChannels = findViewById(R.id.rvSubChannels)
        btnSortFilter = findViewById(R.id.btnSortFilter)
        btnYearFilter = findViewById(R.id.btnYearFilter)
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
        btnSortFilter.setOnClickListener {
            if (currentCatId == 0) return@setOnClickListener
            sortIdx = (sortIdx + 1) % sortOptions.size
            refreshFilterPills()
            loadPage(currentCatId, 1, focusGridTop = false)
        }
        btnYearFilter.setOnClickListener {
            if (currentCatId == 0) return@setOnClickListener
            yearIdx = (yearIdx + 1) % yearOptions.size
            refreshFilterPills()
            loadPage(currentCatId, 1, focusGridTop = false)
        }

        btnPrevPage.setOnClickListener {
            if (currentCatId != 0 && windowStartPage > 1) {
                loadPage(currentCatId, 1, focusGridTop = true)
            } else {
                scrollToGridTop(focusTabs = false)
            }
        }
        btnNextPage.setOnClickListener {
            if (currentCatId == 0) return@setOnClickListener
            if (loadMoreFailed) {
                loadMoreFailed = false
                triggerLoadNextPage()
            } else if (currentPage < totalPages) {
                // Start next 10-page memory-safe waterfall window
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

        vodAdapter = VodGridAdapter(
            onItemFocused = { pos, _ -> maybeLoadNextPage(pos) },
            onClick = { card ->
                val site = AdaiApp.instance.activeSite() ?: return@VodGridAdapter
                startActivity(
                    Intent(this, DetailActivity::class.java)
                        .putExtra("vod_id", card.vodId)
                        .putExtra("vod_name", card.title)
                        .putExtra("vod_pic", card.pic)
                        .putExtra("site_key", site.key)
                )
            }
        )
        rvVods.layoutManager = GridLayoutManager(this, 6)
        rvVods.itemAnimator = null
        rvVods.setItemViewCacheSize(4)
        rvVods.addOnScrollListener(ScrollPauseListener())
        rvVods.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy > 0) {
                    val lm = recyclerView.layoutManager as? GridLayoutManager ?: return
                    maybeLoadNextPage(lm.findLastVisibleItemPosition())
                }
            }
        })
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
     * Organize curated Adai channels into a clutter-free 7-tab top bar + orthogonal genre / sort / year filters.
     * Falls back gracefully to flat tabs for any third-party tvbox.json subscription.
     */
    private fun buildPrimaryChannels(rawCats: List<CategoryItem>): List<PrimaryChannel> {
        val byId = rawCats.associateBy { it.id }
        isAdaiCurated = byId.containsKey(10) && byId.containsKey(21) && byId.containsKey(31)

        val result = ArrayList<PrimaryChannel>()
        result.add(PrimaryChannel("首页", 0))

        if (!isAdaiCurated) {
            for (c in rawCats) {
                result.add(PrimaryChannel(c.name, c.id))
            }
            return result
        }

        // 1. 电影 (pure genres; sort & year live orthogonally on the right)
        val movieSubs = listOfNotNull(
            byId[2]?.let { CategoryItem(2, "全部") },
            byId[21]?.let { CategoryItem(21, "动作") },
            byId[22]?.let { CategoryItem(22, "喜剧") },
            byId[23]?.let { CategoryItem(23, "科幻") },
            byId[24]?.let { CategoryItem(24, "剧情") },
            byId[25]?.let { CategoryItem(25, "爱情") },
            byId[26]?.let { CategoryItem(26, "悬疑恐怖") },
            byId[27]?.let { CategoryItem(27, "动画电影") }
        )
        result.add(PrimaryChannel("电影", 2, movieSubs))

        // 2. 电视剧 (pure region genres; sort & year live orthogonally on the right)
        val dramaSubs = listOfNotNull(
            byId[3]?.let { CategoryItem(3, "全部") },
            byId[31]?.let { CategoryItem(31, "国产剧") },
            byId[32]?.let { CategoryItem(32, "欧美剧") },
            byId[33]?.let { CategoryItem(33, "日韩剧") },
            byId[34]?.let { CategoryItem(34, "港台剧") }
        )
        result.add(PrimaryChannel("电视剧", 3, dramaSubs))

        // 3. 动画片 (kids)
        if (byId.containsKey(1)) {
            result.add(PrimaryChannel("动画片", 1))
        }

        // 4. 动漫
        if (byId.containsKey(4)) {
            val animeSubs = listOfNotNull(
                CategoryItem(4, "全部番剧"),
                byId[27]?.let { CategoryItem(27, "动画电影") }
            )
            result.add(PrimaryChannel("动漫", 4, if (animeSubs.size > 1) animeSubs else emptyList()))
        }

        // 5. 纪录片 & 6. 综艺
        if (byId.containsKey(5)) result.add(PrimaryChannel("纪录片", 5))
        if (byId.containsKey(6)) result.add(PrimaryChannel("综艺", 6))

        return result
    }

    private fun currentSortParam(): String = if (isAdaiCurated) sortOptions[sortIdx].first else ""
    private fun currentYearParam(): String = if (isAdaiCurated) yearOptions[yearIdx].first else ""

    private fun refreshFilterPills() {
        btnSortFilter.text = sortOptions[sortIdx].second
        btnSortFilter.isSelected = sortIdx != 0
        btnYearFilter.text = yearOptions[yearIdx].second
        btnYearFilter.isSelected = yearIdx != 0
    }

    private fun selectPrimaryChannel(pos: Int) {
        val ch = primaryChannels.getOrNull(pos) ?: return
        val changedPrimary = pos != currentPrimaryPos
        currentPrimaryPos = pos
        if (changedPrimary) {
            sortIdx = 0
            yearIdx = 0
        }
        refreshFilterPills()

        if (ch.defaultCatId == 0) {
            filterBar.visibility = View.GONE
            loadPage(0, 1, focusGridTop = false)
        } else {
            val hasSubs = ch.subFilters.isNotEmpty()
            val showSortYear = isAdaiCurated
            filterBar.visibility = if (hasSubs || showSortYear) View.VISIBLE else View.GONE
            rvSubChannels.visibility = if (hasSubs) View.VISIBLE else View.GONE
            btnSortFilter.visibility = if (showSortYear) View.VISIBLE else View.GONE
            btnYearFilter.visibility = if (showSortYear) View.VISIBLE else View.GONE

            if (hasSubs) {
                val savedSub = (lastSubPosByPrimary[pos] ?: 0).coerceIn(0, ch.subFilters.size - 1)
                subAdapter.submit(ch.subFilters, savedSub)
                rvSubChannels.scrollToPosition(savedSub)
                loadPage(ch.subFilters[savedSub].id, 1, focusGridTop = false)
            } else {
                loadPage(ch.defaultCatId, 1, focusGridTop = false)
            }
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
        loadMoreJob?.cancel()
        isLoadingMore = false
        loadMoreFailed = false
        showLoading(true)
        emptyBox.visibility = View.GONE
        lastSubPosByPrimary.clear()

        loadJob = scope.launch {
            try {
                val home = TvBoxApi.fetchHome(site)
                primaryChannels = buildPrimaryChannels(home.categories)
                currentPrimaryPos = 0
                currentCatId = 0
                sortIdx = 0
                yearIdx = 0
                windowStartPage = 1
                currentPage = 1
                totalPages = 1
                totalItems = home.items.size

                filterBar.visibility = View.GONE
                refreshFilterPills()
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
        loadMoreJob?.cancel()
        currentCatId = catId
        windowStartPage = page.coerceAtLeast(1)
        currentPage = windowStartPage
        isLoadingMore = false
        loadMoreFailed = false

        PosterLoader.setPaused(false)
        PosterLoader.clearMemory()
        refreshContinueStrip()
        showLoading(true)
        emptyBox.visibility = View.GONE
        pagerBar.visibility = View.GONE

        val reqSort = currentSortParam()
        val reqYear = currentYearParam()
        loadJob = scope.launch {
            try {
                val vodPage = if (catId == 0) {
                    TvBoxApi.fetchHome(site)
                } else {
                    TvBoxApi.fetchCategory(site, catId, currentPage, reqSort, reqYear)
                }
                totalPages = vodPage.pageCount.coerceAtLeast(1)
                totalItems = vodPage.total
                renderCards(vodPage.items.map {
                    CardEntry(it.id, it.name, it.pic, it.remarks)
                }, focusGridTop = focusGridTop)
                updatePagerBar()
                showLoading(false)
                if (vodPage.items.isEmpty()) {
                    showError(if (reqYear.isNotEmpty()) "当前年份筛选下暂无影片，可切换回「全部年份」" else "该分类暂无内容")
                }
            } catch (e: Throwable) {
                showLoading(false)
                showError("加载失败：${e.message ?: "网络超时"}")
            }
        }
    }

    private fun maybeLoadNextPage(anchorIndex: Int) {
        if (currentCatId == 0 || isLoadingMore || loadMoreFailed) return
        if (currentPage >= totalPages) return
        val pagesLoadedInWindow = currentPage - windowStartPage + 1
        if (pagesLoadedInWindow >= MAX_WINDOW_PAGES) return
        val count = vodAdapter.itemCount
        if (count == 0 || anchorIndex < count - PREFETCH_THRESHOLD) return
        triggerLoadNextPage()
    }

    private fun triggerLoadNextPage() {
        val site = AdaiApp.instance.activeSite() ?: return
        if (currentCatId == 0 || isLoadingMore || currentPage >= totalPages) return
        val catId = currentCatId
        val reqSort = currentSortParam()
        val reqYear = currentYearParam()
        val nextPage = currentPage + 1
        isLoadingMore = true
        loadMoreFailed = false
        updatePagerBar()

        loadMoreJob?.cancel()
        loadMoreJob = scope.launch {
            try {
                val vodPage = TvBoxApi.fetchCategory(site, catId, nextPage, reqSort, reqYear)
                if (catId != currentCatId || reqSort != currentSortParam() || reqYear != currentYearParam()) {
                    return@launch
                }
                totalPages = vodPage.pageCount.coerceAtLeast(nextPage)
                if (vodPage.total > 0) totalItems = vodPage.total
                vodAdapter.append(vodPage.items.map {
                    CardEntry(it.id, it.name, it.pic, it.remarks)
                })
                currentPage = nextPage
                isLoadingMore = false
                updatePagerBar()
            } catch (_: Throwable) {
                if (catId != currentCatId) return@launch
                isLoadingMore = false
                loadMoreFailed = true
                updatePagerBar()
            }
        }
    }

    private fun scrollToGridTop(focusTabs: Boolean) {
        rvVods.scrollToPosition(0)
        if (focusTabs) {
            val targetRv = if (filterBar.visibility == View.VISIBLE && rvSubChannels.visibility == View.VISIBLE) {
                rvSubChannels
            } else {
                rvChannels
            }
            val pos = if (targetRv === rvSubChannels) subAdapter.selectedPos else currentPrimaryPos
            targetRv.post {
                targetRv.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus()
                    ?: rvVods.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
            }
        } else {
            rvVods.post {
                rvVods.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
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

        val loadedCount = vodAdapter.itemCount
        val pagesInWindow = currentPage - windowStartPage + 1
        val reachedWindowCap = pagesInWindow >= MAX_WINDOW_PAGES && currentPage < totalPages
        val reachedEnd = currentPage >= totalPages

        tvTopPageHint.visibility = View.VISIBLE
        tvTopPageHint.text = when {
            isLoadingMore -> "已加载 $loadedCount 部 · 加载中..."
            totalItems > 0 -> "已加载 $loadedCount / $totalItems 部"
            else -> "已加载 $loadedCount 部"
        }

        when {
            loadMoreFailed -> {
                pagerBar.visibility = View.VISIBLE
                tvPageInfo.text = "第 ${currentPage + 1} 页加载中断"
                btnPrevPage.visibility = View.VISIBLE
                btnPrevPage.text = if (windowStartPage > 1) "⏮ 回到第 1 页" else "▲ 回到顶部"
                btnPrevPage.alpha = 1.0f
                btnPrevPage.isFocusable = true
                btnPrevPage.isClickable = true
                btnNextPage.visibility = View.VISIBLE
                btnNextPage.text = "↻ 重试加载"
                btnNextPage.alpha = 1.0f
                btnNextPage.isFocusable = true
                btnNextPage.isClickable = true
            }
            reachedWindowCap -> {
                pagerBar.visibility = View.VISIBLE
                tvPageInfo.text = "本轮已加载 $loadedCount 部（省内存分段）"
                btnPrevPage.visibility = View.VISIBLE
                btnPrevPage.text = if (windowStartPage > 1) "⏮ 回到第 1 页" else "▲ 回到顶部"
                btnPrevPage.alpha = 1.0f
                btnPrevPage.isFocusable = true
                btnPrevPage.isClickable = true
                btnNextPage.visibility = View.VISIBLE
                btnNextPage.text = "继续浏览（第 ${currentPage + 1} 页起）▶"
                btnNextPage.alpha = 1.0f
                btnNextPage.isFocusable = true
                btnNextPage.isClickable = true
            }
            reachedEnd && (loadedCount > 24 || windowStartPage > 1) -> {
                pagerBar.visibility = View.VISIBLE
                tvPageInfo.text = "已到底部 · 本轮共 $loadedCount 部"
                btnPrevPage.visibility = View.VISIBLE
                btnPrevPage.text = if (windowStartPage > 1) "⏮ 回到第 1 页" else "▲ 回到顶部"
                btnPrevPage.alpha = 1.0f
                btnPrevPage.isFocusable = true
                btnPrevPage.isClickable = true
                btnNextPage.visibility = View.GONE
            }
            else -> {
                // Keep bottom clean during seamless waterfall scrolling
                pagerBar.visibility = View.GONE
            }
        }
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
                val firstVis = (rvVods.layoutManager as? GridLayoutManager)?.findFirstVisibleItemPosition() ?: 0
                if (firstVis > 5) {
                    scrollToGridTop(focusTabs = true)
                    return true
                }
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
