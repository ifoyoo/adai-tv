package com.adai.tv.ui

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.adai.tv.AdaiApp
import com.adai.tv.R
import com.adai.tv.data.CategoryItem
import com.adai.tv.data.FilterFacets
import com.adai.tv.data.HomeSection
import com.adai.tv.data.SiteConfig
import com.adai.tv.net.PosterLoader
import com.adai.tv.net.TvBoxApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Calendar

class MainActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(UiScale.wrap(newBase))
    }

    companion object {
        private const val MAX_WINDOW_PAGES = 10
        private const val PREFETCH_THRESHOLD = 10
    }

    private data class FilterOption(val key: String, val label: String)

    private data class PrimaryChannel(
        val label: String,
        val defaultCatId: Int,
        val genres: List<FilterOption> = emptyList()
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var loadJob: Job? = null
    private var loadMoreJob: Job? = null
    private var facetsJob: Job? = null

    private lateinit var mainContent: ViewGroup
    private lateinit var tvAppTitle: TextView
    private lateinit var btnSite: TextView
    private lateinit var tvTopPageHint: TextView
    private lateinit var rvChannels: RecyclerView
    private lateinit var filterBar: View
    private lateinit var btnFilterGenre: TextView
    private lateinit var btnFilterArea: TextView
    private lateinit var btnFilterYear: TextView
    private lateinit var btnFilterSort: TextView
    private lateinit var filterOverlay: View
    private lateinit var btnFilterDone: TextView
    private lateinit var rvFilterGenre: RecyclerView
    private lateinit var rvFilterArea: RecyclerView
    private lateinit var rvFilterYear: RecyclerView
    private lateinit var rvFilterSort: RecyclerView
    private lateinit var continueSection: View
    private lateinit var rvContinue: RecyclerView
    private lateinit var homeScroll: ScrollView
    private lateinit var homeSections: LinearLayout
    private lateinit var rvVods: RecyclerView
    private lateinit var progressBar: ProgressBar
    private lateinit var emptyBox: View
    private lateinit var tvStatus: TextView
    private lateinit var pagerBar: View
    private lateinit var btnPrevPage: TextView
    private lateinit var btnNextPage: TextView
    private lateinit var tvPageInfo: TextView

    private lateinit var primaryAdapter: ChannelTabAdapter
    private lateinit var genreAdapter: ChipAdapter
    private lateinit var areaAdapter: ChipAdapter
    private lateinit var yearAdapter: ChipAdapter
    private lateinit var sortAdapter: ChipAdapter
    private lateinit var continueAdapter: ContinueAdapter
    private lateinit var vodAdapter: VodGridAdapter

    private var primaryChannels: List<PrimaryChannel> = emptyList()
    private var isAdaiCurated: Boolean = false
    private var currentPrimaryPos: Int = 0
    private var currentCatId: Int = 0 // 0 = Home recommendations
    private var currentGenre: String = ""
    private var currentArea: String = ""
    private var currentYear: String = ""
    private var currentSort: String = "hot"

    private var activeGenreOptions: List<FilterOption> = emptyList()
    private var activeAreaOptions: List<FilterOption> = emptyList()
    private var activeYearOptions: List<FilterOption> = emptyList()
    private var activeSortOptions: List<FilterOption> = emptyList()
    private var shownGenreOptions: List<FilterOption> = emptyList()
    private var shownAreaOptions: List<FilterOption> = emptyList()
    private var shownYearOptions: List<FilterOption> = emptyList()
    private var shownSortOptions: List<FilterOption> = emptyList()
    private var currentFacets: FilterFacets? = null
    private var facetsKey: String = ""
    private var lastFilterButton: View? = null

    private var currentPage: Int = 1
    private var totalPages: Int = 1
    private var totalItems: Int = 0
    private var windowStartPage: Int = 1
    private var isLoadingMore: Boolean = false
    private var loadMoreFailed: Boolean = false
    private var lastLoadedConfigUrl: String = ""
    private var lastLoadedSiteKey: String = ""
    private var lastBackPressMs: Long = 0L
    private var lastUiScale: Int = 0

    // ---- Mainstream-style per-channel filter vocabularies ----
    private val areaOptions = listOf(
        FilterOption("", "全部"),
        FilterOption("cn", "大陆"),
        FilterOption("hk", "香港"),
        FilterOption("tw", "台湾"),
        FilterOption("jp", "日本"),
        FilterOption("kr", "韩国"),
        FilterOption("west", "欧美"),
        FilterOption("other", "其他")
    )

    private val sortOptions = listOf(
        FilterOption("hot", "热门"),
        FilterOption("new", "最新"),
        FilterOption("classic", "经典")
    )

    private val yearOptions: List<FilterOption> by lazy {
        val cy = Calendar.getInstance().get(Calendar.YEAR)
        val out = ArrayList<FilterOption>()
        out.add(FilterOption("", "全部"))
        for (y in cy downTo 2020) out.add(FilterOption(y.toString(), y.toString()))
        out.add(FilterOption("2015-2019", "2015-2019"))
        out.add(FilterOption("classic", "经典老片"))
        out
    }

    private val movieGenres = listOf(
        FilterOption("", "全部"), FilterOption("action", "动作"), FilterOption("comedy", "喜剧"),
        FilterOption("romance", "爱情"), FilterOption("scifi", "科幻"), FilterOption("fantasy", "奇幻"),
        FilterOption("mystery", "悬疑"), FilterOption("crime", "犯罪"), FilterOption("horror", "恐怖"),
        FilterOption("war", "战争"), FilterOption("drama", "剧情"), FilterOption("adventure", "冒险")
    )

    private val dramaGenres = listOf(
        FilterOption("", "全部"), FilterOption("historical", "古装"), FilterOption("urban", "都市"),
        FilterOption("romance", "爱情"), FilterOption("mystery", "悬疑"), FilterOption("crime", "犯罪"),
        FilterOption("family", "家庭"), FilterOption("comedy", "喜剧"), FilterOption("war", "战争"),
        FilterOption("wuxia", "武侠"), FilterOption("fantasy", "奇幻"), FilterOption("scifi", "科幻"),
        FilterOption("youth", "青春"), FilterOption("history", "历史"), FilterOption("spy", "谍战"),
        FilterOption("military", "军旅"), FilterOption("period", "年代"), FilterOption("rural", "农村"),
        FilterOption("idol", "偶像"), FilterOption("drama", "剧情")
    )

    private val animeGenres = listOf(
        FilterOption("", "全部"), FilterOption("hotblood", "热血"), FilterOption("adventure", "冒险"),
        FilterOption("fantasy", "奇幻"), FilterOption("comedy", "搞笑"), FilterOption("romance", "恋爱"),
        FilterOption("scifi", "科幻"), FilterOption("mystery", "悬疑"), FilterOption("healing", "治愈"),
        FilterOption("school", "校园"), FilterOption("sports", "运动"), FilterOption("mecha", "机甲"),
        FilterOption("xianxia", "修仙"), FilterOption("daily", "日常"), FilterOption("movie", "动画电影")
    )

    private val varietyGenres = listOf(
        FilterOption("", "全部"), FilterOption("reality", "真人秀"), FilterOption("music", "音乐"),
        FilterOption("comedy", "喜剧"), FilterOption("romance", "恋爱"), FilterOption("travel", "旅行"),
        FilterOption("food", "美食"), FilterOption("talk", "脱口秀"), FilterOption("talent", "选秀"),
        FilterOption("parenting", "亲子"), FilterOption("culture", "文化"), FilterOption("mystery", "推理"),
        FilterOption("game", "游戏"), FilterOption("life", "生活"), FilterOption("gala", "晚会"),
        FilterOption("interview", "访谈"), FilterOption("competition", "竞技")
    )

    private val docGenres = listOf(
        FilterOption("", "全部"), FilterOption("nature", "自然"), FilterOption("animal", "动物"),
        FilterOption("history", "历史"), FilterOption("humanities", "人文"), FilterOption("tech", "科技"),
        FilterOption("food", "美食"), FilterOption("society", "社会"), FilterOption("military", "军事"),
        FilterOption("universe", "宇宙"), FilterOption("geography", "地理"), FilterOption("art", "艺术"),
        FilterOption("sports", "体育"), FilterOption("medicine", "医学")
    )

    private val kidsGenres = listOf(
        FilterOption("", "全部"), FilterOption("movie", "动画电影"), FilterOption("series", "动画剧集"),
        FilterOption("kidsong", "儿歌"), FilterOption("edu", "益智早教"), FilterOption("science", "科普"),
        FilterOption("adventure", "冒险"), FilterOption("family", "亲子")
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        mainContent = findViewById(R.id.mainContent)
        tvAppTitle = findViewById(R.id.tvAppTitle)
        btnSite = findViewById(R.id.btnSite)
        tvTopPageHint = findViewById(R.id.tvTopPageHint)
        rvChannels = findViewById(R.id.rvChannels)
        filterBar = findViewById(R.id.filterBar)
        btnFilterGenre = findViewById(R.id.btnFilterGenre)
        btnFilterArea = findViewById(R.id.btnFilterArea)
        btnFilterYear = findViewById(R.id.btnFilterYear)
        btnFilterSort = findViewById(R.id.btnFilterSort)
        filterOverlay = findViewById(R.id.filterOverlay)
        btnFilterDone = findViewById(R.id.btnFilterDone)
        rvFilterGenre = findViewById(R.id.rvFilterGenre)
        rvFilterArea = findViewById(R.id.rvFilterArea)
        rvFilterYear = findViewById(R.id.rvFilterYear)
        rvFilterSort = findViewById(R.id.rvFilterSort)
        continueSection = findViewById(R.id.continueSection)
        rvContinue = findViewById(R.id.rvContinue)
        homeScroll = findViewById(R.id.homeScroll)
        homeSections = findViewById(R.id.homeSections)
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

        btnFilterGenre.setOnClickListener { openFilterSheet(0) }
        btnFilterArea.setOnClickListener { openFilterSheet(1) }
        btnFilterYear.setOnClickListener { openFilterSheet(2) }
        btnFilterSort.setOnClickListener { openFilterSheet(3) }
        btnFilterDone.setOnClickListener { closeFilterSheet() }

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
                loadPage(currentCatId, currentPage + 1, focusGridTop = true)
            }
        }

        primaryAdapter = ChannelTabAdapter(R.layout.item_channel_tab) { pos, _ ->
            selectPrimaryChannel(pos)
        }
        rvChannels.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        rvChannels.itemAnimator = null
        rvChannels.adapter = primaryAdapter

        // Filter sheet rows use chip adapters
        genreAdapter = ChipAdapter { pos, _ ->
            genreAdapter.setSelected(pos)
            shownGenreOptions.getOrNull(pos)?.let { opt ->
                if (currentGenre != opt.key) {
                    currentGenre = opt.key
                    refreshFilterButtons()
                    onFilterChanged()
                }
            }
        }
        areaAdapter = ChipAdapter { pos, _ ->
            areaAdapter.setSelected(pos)
            shownAreaOptions.getOrNull(pos)?.let { opt ->
                if (currentArea != opt.key) {
                    currentArea = opt.key
                    refreshFilterButtons()
                    onFilterChanged()
                }
            }
        }
        yearAdapter = ChipAdapter { pos, _ ->
            yearAdapter.setSelected(pos)
            shownYearOptions.getOrNull(pos)?.let { opt ->
                if (currentYear != opt.key) {
                    currentYear = opt.key
                    refreshFilterButtons()
                    onFilterChanged()
                }
            }
        }
        sortAdapter = ChipAdapter { pos, _ ->
            sortAdapter.setSelected(pos)
            shownSortOptions.getOrNull(pos)?.let { opt ->
                if (currentSort != opt.key) {
                    currentSort = opt.key
                    refreshFilterButtons()
                    loadPage(currentCatId, 1, focusGridTop = false)
                }
            }
        }
        setupFilterRow(rvFilterGenre, genreAdapter)
        setupFilterRow(rvFilterArea, areaAdapter)
        setupFilterRow(rvFilterYear, yearAdapter)
        setupFilterRow(rvFilterSort, sortAdapter)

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
                openDetail(card)
            }
        )
        rvVods.layoutManager = GridLayoutManager(this, 5)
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

        lastUiScale = AdaiApp.instance.store.uiScale
        bootstrapConfig()
    }

    private fun setupFilterRow(rv: RecyclerView, adapter: ChipAdapter) {
        rv.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        rv.itemAnimator = null
        rv.adapter = adapter
    }

    override fun onResume() {
        super.onResume()
        PosterLoader.setPaused(false)
        val store = AdaiApp.instance.store
        if (store.uiScale != lastUiScale) {
            lastUiScale = store.uiScale
            recreate()
            return
        }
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
     * Mainstream TV channel structure: 首页 / 电影 / 电视剧 / 动漫 / 少儿 / 纪录片 / 综艺,
     * with a unified filter sheet (类型 / 地区 / 年份 / 排序) for every channel.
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

        result.add(PrimaryChannel("电影", 2, movieGenres))
        result.add(PrimaryChannel("电视剧", 3, dramaGenres))
        if (byId.containsKey(4)) result.add(PrimaryChannel("动漫", 4, animeGenres))
        if (byId.containsKey(1)) result.add(PrimaryChannel("少儿", 1, kidsGenres))
        if (byId.containsKey(5)) result.add(PrimaryChannel("纪录片", 5, docGenres))
        if (byId.containsKey(6)) result.add(PrimaryChannel("综艺", 6, varietyGenres))
        return result
    }

    private fun labelFor(options: List<FilterOption>, key: String): String =
        options.firstOrNull { it.key == key }?.label ?: options.firstOrNull()?.label.orEmpty()

    private fun refreshFilterButtons() {
        btnFilterGenre.text = "类型 · ${labelFor(activeGenreOptions, currentGenre)}"
        btnFilterArea.text = "地区 · ${labelFor(activeAreaOptions, currentArea)}"
        btnFilterYear.text = "年份 · ${labelFor(activeYearOptions, currentYear)}"
        btnFilterSort.text = "排序 · ${labelFor(activeSortOptions, currentSort)}"
        btnFilterGenre.isSelected = currentGenre.isNotEmpty()
        btnFilterArea.isSelected = currentArea.isNotEmpty()
        btnFilterYear.isSelected = currentYear.isNotEmpty()
        btnFilterSort.isSelected = currentSort != "hot"
    }

    private fun facetsKeyFor(catId: Int, area: String, year: String, genre: String): String =
        "$catId|$area|$year|$genre"

    private fun onFilterChanged() {
        currentFacets = null
        facetsKey = ""
        renderFilterSheetOptions(preserveFocus = true)
        loadPage(currentCatId, 1, focusGridTop = false)
        refreshFacets()
    }

    private fun openFilterSheet(focusRow: Int) {
        if (currentCatId == 0 || !isAdaiCurated) return
        lastFilterButton = when (focusRow) {
            0 -> btnFilterGenre
            1 -> btnFilterArea
            2 -> btnFilterYear
            else -> btnFilterSort
        }
        activeAreaOptions = areaOptions
        activeYearOptions = yearOptions
        activeSortOptions = sortOptions
        refreshFilterButtons()
        val key = facetsKeyFor(currentCatId, currentArea, currentYear, currentGenre)
        if (facetsKey != key) {
            currentFacets = null
        }
        renderFilterSheetOptions(preserveFocus = false)
        mainContent.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        filterOverlay.visibility = View.VISIBLE
        refreshFacets()
        val targetRv = when (focusRow) {
            0 -> rvFilterGenre
            1 -> rvFilterArea
            2 -> rvFilterYear
            else -> rvFilterSort
        }
        val targetAdapter = when (focusRow) {
            0 -> genreAdapter
            1 -> areaAdapter
            2 -> yearAdapter
            else -> sortAdapter
        }
        targetRv.postDelayed({
            targetRv.findViewHolderForAdapterPosition(targetAdapter.selectedPos)?.itemView?.requestFocus()
                ?: btnFilterDone.requestFocus()
        }, 80)
    }

    private fun facetCountForYear(key: String, years: Map<String, Int>): Int {
        if (key.isEmpty()) return years["__all__"] ?: 0
        if (key.matches(Regex("(19|20)\\d{2}"))) return years[key] ?: 0
        if (key == "classic") {
            return years.entries.filter { (it.key.toIntOrNull() ?: 0) in 1950..2019 }.sumOf { it.value }
        }
        val range = Regex("(19|20)\\d{2}-(19|20)\\d{2}").matchEntire(key)
        if (range != null) {
            val (lo, hi) = key.split("-").map { it.toInt() }.let { if (it[0] > it[1]) it[1] to it[0] else it[0] to it[1] }
            return years.entries.filter { (it.key.toIntOrNull() ?: 0) in lo..hi }.sumOf { it.value }
        }
        return 0
    }

    private fun buildShownOptions(
        options: List<FilterOption>,
        selectedKey: String,
        countFor: (String) -> Int
    ): List<FilterOption> {
        val out = ArrayList<FilterOption>()
        for (opt in options) {
            val count = countFor(opt.key)
            // Hide empty options; keep "全部" and the current selection visible.
            if (opt.key.isEmpty() || count > 0 || opt.key == selectedKey) {
                out.add(FilterOption(opt.key, "${opt.label} $count"))
            }
        }
        return out
    }

    private fun renderFilterSheetOptions(preserveFocus: Boolean = false) {
        var focusRow = -1
        var focusKey: String? = null
        if (preserveFocus && filterOverlay.visibility == View.VISIBLE) {
            when {
                rvFilterGenre.hasFocus() -> {
                    focusRow = 0
                    focusKey = shownGenreOptions.getOrNull(genreAdapter.focusedPos)?.key
                }
                rvFilterArea.hasFocus() -> {
                    focusRow = 1
                    focusKey = shownAreaOptions.getOrNull(areaAdapter.focusedPos)?.key
                }
                rvFilterYear.hasFocus() -> {
                    focusRow = 2
                    focusKey = shownYearOptions.getOrNull(yearAdapter.focusedPos)?.key
                }
                rvFilterSort.hasFocus() -> {
                    focusRow = 3
                    focusKey = shownSortOptions.getOrNull(sortAdapter.focusedPos)?.key
                }
            }
        }
        val facets = currentFacets
        if (facets == null) {
            shownGenreOptions = activeGenreOptions
            shownAreaOptions = activeAreaOptions
            shownYearOptions = activeYearOptions
            shownSortOptions = activeSortOptions
        } else {
            shownGenreOptions = buildShownOptions(activeGenreOptions, currentGenre) { key ->
                if (key.isEmpty()) facets.genres["__all__"] ?: 0 else facets.genres[key] ?: 0
            }
            shownAreaOptions = buildShownOptions(activeAreaOptions, currentArea) { key ->
                if (key.isEmpty()) facets.areas["__all__"] ?: 0 else facets.areas[key] ?: 0
            }
            shownYearOptions = buildShownOptions(activeYearOptions, currentYear) { key ->
                facetCountForYear(key, facets.years)
            }
            shownSortOptions = activeSortOptions
        }
        fun submit(adapter: ChipAdapter, options: List<FilterOption>, selectedKey: String) {
            val idx = options.indexOfFirst { it.key == selectedKey }.coerceAtLeast(0)
            adapter.submit(options.map { it.label }, idx)
        }
        submit(genreAdapter, shownGenreOptions, currentGenre)
        submit(areaAdapter, shownAreaOptions, currentArea)
        submit(yearAdapter, shownYearOptions, currentYear)
        submit(sortAdapter, shownSortOptions, currentSort)
        if (preserveFocus && focusRow >= 0 && focusKey != null) {
            val rv = when (focusRow) {
                0 -> rvFilterGenre
                1 -> rvFilterArea
                2 -> rvFilterYear
                else -> rvFilterSort
            }
            val adapter = when (focusRow) {
                0 -> genreAdapter
                1 -> areaAdapter
                2 -> yearAdapter
                else -> sortAdapter
            }
            val opts = when (focusRow) {
                0 -> shownGenreOptions
                1 -> shownAreaOptions
                2 -> shownYearOptions
                else -> shownSortOptions
            }
            val pos = opts.indexOfFirst { it.key == focusKey }.let { if (it >= 0) it else adapter.selectedPos }
            rv.postDelayed({
                rv.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus()
                    ?: btnFilterDone.requestFocus()
            }, 60)
        }
    }

    private fun refreshFacets() {
        facetsJob?.cancel()
        if (currentCatId == 0 || !isAdaiCurated) {
            currentFacets = null
            facetsKey = ""
            return
        }
        val site = AdaiApp.instance.activeSite() ?: return
        val catId = currentCatId
        val area = currentArea
        val year = currentYear
        val genre = currentGenre
        val key = facetsKeyFor(catId, area, year, genre)
        facetsJob = scope.launch {
            val facets = TvBoxApi.fetchFacets(site, catId, area, year, genre)
            if (catId != currentCatId || area != currentArea || year != currentYear || genre != currentGenre) {
                return@launch
            }
            currentFacets = facets
            facetsKey = key
            if (filterOverlay.visibility == View.VISIBLE) {
                renderFilterSheetOptions(preserveFocus = true)
            }
        }
    }

    private fun closeFilterSheet() {
        if (filterOverlay.visibility != View.VISIBLE) return
        filterOverlay.visibility = View.GONE
        mainContent.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        if (emptyBox.visibility == View.VISIBLE) {
            findViewById<View>(R.id.btnRetry).requestFocus()
        } else {
            lastFilterButton?.requestFocus()
        }
    }

    private fun selectPrimaryChannel(pos: Int) {
        val ch = primaryChannels.getOrNull(pos) ?: return
        if (pos == currentPrimaryPos && currentCatId == ch.defaultCatId && pos != 0) return
        currentPrimaryPos = pos
        // Mainstream behavior: switching a main channel resets all filters.
        currentGenre = ""
        currentArea = ""
        currentYear = ""
        currentSort = "hot"
        activeGenreOptions = ch.genres
        activeAreaOptions = areaOptions
        activeYearOptions = yearOptions
        activeSortOptions = sortOptions
        currentFacets = null
        facetsKey = ""
        facetsJob?.cancel()
        filterOverlay.visibility = View.GONE
        mainContent.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS

        if (ch.defaultCatId == 0) {
            filterBar.visibility = View.GONE
            loadPage(0, 1, focusGridTop = false)
        } else {
            filterBar.visibility = if (isAdaiCurated) View.VISIBLE else View.GONE
            refreshFilterButtons()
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
        loadMoreJob?.cancel()
        facetsJob?.cancel()
        isLoadingMore = false
        loadMoreFailed = false
        showLoading(true)
        emptyBox.visibility = View.GONE

        loadJob = scope.launch {
            try {
                val home = TvBoxApi.fetchHome(site)
                primaryChannels = buildPrimaryChannels(home.categories)
                currentPrimaryPos = 0
                currentCatId = 0
                currentGenre = ""
                currentArea = ""
                currentYear = ""
                currentSort = "hot"
                activeGenreOptions = emptyList()
                activeAreaOptions = areaOptions
                activeYearOptions = yearOptions
                activeSortOptions = sortOptions
                currentFacets = null
                facetsKey = ""
                windowStartPage = 1
                currentPage = 1
                totalPages = 1
                totalItems = home.items.size

                filterBar.visibility = View.GONE
                filterOverlay.visibility = View.GONE
                mainContent.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
                refreshFilterButtons()
                primaryAdapter.submit(
                    primaryChannels.mapIndexed { idx, p -> CategoryItem(idx, p.label) },
                    0
                )
                refreshContinueStrip()
                if (home.sections.isNotEmpty()) {
                    renderHome(home.sections)
                } else {
                    renderCards(home.items.map {
                        CardEntry(it.id, it.name, it.pic, it.remarks, sub = vodMeta(it))
                    }, focusGridTop = false)
                }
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

    private fun reqSort(): String = if (isAdaiCurated) currentSort else ""
    private fun reqYear(): String = if (isAdaiCurated) currentYear else ""
    private fun reqArea(): String = if (isAdaiCurated) currentArea else ""
    private fun reqGenre(): String = if (isAdaiCurated) currentGenre else ""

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

        val s = reqSort()
        val y = reqYear()
        val a = reqArea()
        val g = reqGenre()
        loadJob = scope.launch {
            try {
                val vodPage = if (catId == 0) {
                    TvBoxApi.fetchHome(site)
                } else {
                    TvBoxApi.fetchCategory(site, catId, currentPage, s, y, a, g)
                }
                totalPages = vodPage.pageCount.coerceAtLeast(1)
                totalItems = vodPage.total
                if (catId == 0 && vodPage.sections.isNotEmpty()) {
                    renderHome(vodPage.sections)
                } else {
                    renderCards(vodPage.items.map {
                        CardEntry(it.id, it.name, it.pic, it.remarks, sub = vodMeta(it))
                    }, focusGridTop = focusGridTop)
                }
                updatePagerBar()
                showLoading(false)
                if (vodPage.items.isEmpty()) {
                    showError("当前筛选条件下暂无影片，可切换其他类型 / 地区 / 年份")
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
        val s = reqSort()
        val y = reqYear()
        val a = reqArea()
        val g = reqGenre()
        val nextPage = currentPage + 1
        isLoadingMore = true
        loadMoreFailed = false
        updatePagerBar()

        loadMoreJob?.cancel()
        loadMoreJob = scope.launch {
            try {
                val vodPage = TvBoxApi.fetchCategory(site, catId, nextPage, s, y, a, g)
                if (catId != currentCatId || s != reqSort() || y != reqYear() || a != reqArea() || g != reqGenre()) {
                    return@launch
                }
                totalPages = vodPage.pageCount.coerceAtLeast(nextPage)
                if (vodPage.total > 0) totalItems = vodPage.total
                vodAdapter.append(vodPage.items.map {
                    CardEntry(it.id, it.name, it.pic, it.remarks, sub = vodMeta(it))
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
            val targetRv = rvChannels
            val pos = currentPrimaryPos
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
        homeScroll.visibility = View.GONE
        rvVods.visibility = View.VISIBLE
        vodAdapter.submit(cards)
        rvVods.scrollToPosition(0)
        if (focusGridTop && cards.isNotEmpty()) {
            rvVods.post {
                rvVods.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun openDetail(card: CardEntry) {
        val site = AdaiApp.instance.activeSite() ?: return
        val key = card.siteKey.ifEmpty { site.key }
        startActivity(
            Intent(this, DetailActivity::class.java)
                .putExtra("vod_id", card.vodId)
                .putExtra("vod_name", card.title)
                .putExtra("vod_pic", card.pic)
                .putExtra("site_key", key)
        )
    }

    /** Mainstream TV home: 热门推荐 + per-category horizontal rows, lazily rendered in one ScrollView. */
    private fun renderHome(sections: List<HomeSection>) {
        homeSections.removeAllViews()
        if (sections.isEmpty()) {
            homeScroll.visibility = View.GONE
            rvVods.visibility = View.VISIBLE
            return
        }
        val site = AdaiApp.instance.activeSite()
        val siteKey = site?.key.orEmpty()
        homeScroll.visibility = View.VISIBLE
        rvVods.visibility = View.GONE
        for (sec in sections) {
            val title = TextView(this)
            title.text = sec.title
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            title.typeface = Typeface.DEFAULT_BOLD
            title.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            title.setPadding(dp(6), dp(12), 0, dp(6))
            homeSections.addView(title)

            val rv = RecyclerView(this)
            rv.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
            rv.itemAnimator = null
            rv.overScrollMode = View.OVER_SCROLL_NEVER
            rv.clipToPadding = false
            rv.setItemViewCacheSize(4)
            val adapter = VodRowAdapter { card -> openDetail(card) }
            adapter.submit(sec.items.map {
                CardEntry(it.id, it.name, it.pic, it.remarks, sub = vodMeta(it), siteKey = siteKey)
            })
            rv.adapter = adapter
            homeSections.addView(
                rv,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
        homeScroll.scrollTo(0, 0)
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
            totalItems > 0 -> "共 $totalItems 部 · 已加载 $loadedCount"
            else -> "已加载 $loadedCount 部"
        }

        when {
            loadMoreFailed -> {
                pagerBar.visibility = View.VISIBLE
                tvPageInfo.text = "第 ${currentPage + 1} 页加载中断"
                btnPrevPage.visibility = View.VISIBLE
                btnPrevPage.text = if (windowStartPage > 1) "⏮ 回到第 1 页" else "▲ 回到顶部"
                btnNextPage.visibility = View.VISIBLE
                btnNextPage.text = "↻ 重试加载"
            }
            reachedWindowCap -> {
                pagerBar.visibility = View.VISIBLE
                tvPageInfo.text = "本轮已加载 $loadedCount 部"
                btnPrevPage.visibility = View.VISIBLE
                btnPrevPage.text = if (windowStartPage > 1) "⏮ 回到第 1 页" else "▲ 回到顶部"
                btnNextPage.visibility = View.VISIBLE
                btnNextPage.text = "继续浏览 ▶"
            }
            reachedEnd && (loadedCount > 24 || windowStartPage > 1) -> {
                pagerBar.visibility = View.VISIBLE
                tvPageInfo.text = "已到底部 · 本轮共 $loadedCount 部"
                btnPrevPage.visibility = View.VISIBLE
                btnPrevPage.text = if (windowStartPage > 1) "⏮ 回到第 1 页" else "▲ 回到顶部"
                btnNextPage.visibility = View.GONE
            }
            else -> {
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
        if (filterOverlay.visibility != View.VISIBLE) {
            val retry = findViewById<View>(R.id.btnRetry)
            retry.post { retry.requestFocus() }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && filterOverlay.visibility == View.VISIBLE) {
            closeFilterSheet()
            return true
        }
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
