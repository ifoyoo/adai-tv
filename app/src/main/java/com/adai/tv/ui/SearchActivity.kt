package com.adai.tv.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.adai.tv.AdaiApp
import com.adai.tv.R
import com.adai.tv.net.PosterLoader
import com.adai.tv.net.TvBoxApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class SearchActivity : AppCompatActivity() {

    companion object {
        private const val MAX_WINDOW_PAGES = 10
        private const val PREFETCH_THRESHOLD = 12
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var searchJob: Job? = null
    private var loadMoreJob: Job? = null

    private lateinit var etSearch: EditText
    private lateinit var rvQuick: RecyclerView
    private lateinit var rvResults: RecyclerView
    private lateinit var progress: ProgressBar
    private lateinit var tvEmpty: TextView
    private lateinit var pagerBar: View
    private lateinit var btnPrev: TextView
    private lateinit var btnNext: TextView
    private lateinit var tvPage: TextView

    private lateinit var quickAdapter: ChipAdapter
    private lateinit var resultAdapter: VodGridAdapter

    private var currentKeyword: String = ""
    private var windowStartPage: Int = 1
    private var currentPage: Int = 1
    private var totalPages: Int = 1
    private var totalItems: Int = 0
    private var isLoadingMore: Boolean = false
    private var loadMoreFailed: Boolean = false

    private val hotKeywords = listOf(
        "哪吒", "流浪地球", "汪汪队", "熊出没", "小猪佩奇",
        "奥特曼", "复仇者联盟", "蜘蛛侠", "哆啦A梦", "猫和老鼠"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_search)

        etSearch = findViewById(R.id.etSearch)
        rvQuick = findViewById(R.id.rvQuickKeywords)
        rvResults = findViewById(R.id.rvSearchResults)
        progress = findViewById(R.id.searchProgress)
        tvEmpty = findViewById(R.id.tvSearchEmpty)
        pagerBar = findViewById(R.id.searchPagerBar)
        btnPrev = findViewById(R.id.btnSearchPrev)
        btnNext = findViewById(R.id.btnSearchNext)
        tvPage = findViewById(R.id.tvSearchPage)

        findViewById<View>(R.id.btnDoSearch).setOnClickListener { runSearch(etSearch.text.toString(), 1) }
        findViewById<View>(R.id.btnSearchBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnSearchClear).setOnClickListener {
            AdaiApp.instance.store.clearSearchHistory()
            refreshQuickChips()
        }
        btnPrev.setOnClickListener {
            if (windowStartPage > 1) {
                runSearch(currentKeyword, 1)
            } else {
                rvResults.scrollToPosition(0)
                rvResults.post {
                    rvResults.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                }
            }
        }
        btnNext.setOnClickListener {
            if (loadMoreFailed) {
                loadMoreFailed = false
                triggerLoadNextPage()
            } else if (currentPage < totalPages) {
                runSearch(currentKeyword, currentPage + 1)
            }
        }

        etSearch.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                runSearch(etSearch.text.toString(), 1)
                true
            } else {
                false
            }
        }

        quickAdapter = ChipAdapter { _, kw ->
            etSearch.setText(kw)
            runSearch(kw, 1)
        }
        rvQuick.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        rvQuick.itemAnimator = null
        rvQuick.adapter = quickAdapter

        resultAdapter = VodGridAdapter(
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
        rvResults.layoutManager = GridLayoutManager(this, 6)
        rvResults.itemAnimator = null
        rvResults.setItemViewCacheSize(4)
        rvResults.addOnScrollListener(ScrollPauseListener())
        rvResults.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy > 0) {
                    val lm = recyclerView.layoutManager as? GridLayoutManager ?: return
                    maybeLoadNextPage(lm.findLastVisibleItemPosition())
                }
            }
        })
        rvResults.adapter = resultAdapter

        refreshQuickChips()
    }

    override fun onResume() {
        super.onResume()
        PosterLoader.setPaused(false)
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private fun refreshQuickChips() {
        val hist = AdaiApp.instance.store.listSearchHistory()
        val combined = LinkedHashSet<String>()
        combined.addAll(hist)
        combined.addAll(hotKeywords)
        quickAdapter.submit(combined.toList())
    }

    private fun runSearch(rawKw: String, page: Int) {
        val kw = rawKw.trim()
        if (kw.isEmpty()) return
        val site = AdaiApp.instance.activeSite() ?: return

        currentKeyword = kw
        windowStartPage = page.coerceAtLeast(1)
        currentPage = windowStartPage
        isLoadingMore = false
        loadMoreFailed = false
        AdaiApp.instance.store.addSearchHistory(kw)
        refreshQuickChips()

        searchJob?.cancel()
        loadMoreJob?.cancel()
        PosterLoader.setPaused(false)
        PosterLoader.clearMemory()
        progress.visibility = View.VISIBLE
        tvEmpty.visibility = View.GONE
        pagerBar.visibility = View.GONE

        searchJob = scope.launch {
            try {
                val res = TvBoxApi.search(site, kw, currentPage)
                progress.visibility = View.GONE
                totalPages = res.pageCount.coerceAtLeast(1)
                totalItems = res.total
                val cards = res.items.map { CardEntry(it.id, it.name, it.pic, it.remarks) }
                resultAdapter.submit(cards)
                rvResults.scrollToPosition(0)
                if (cards.isEmpty()) {
                    tvEmpty.text = "没有搜到「$kw」相关结果"
                    tvEmpty.visibility = View.VISIBLE
                    pagerBar.visibility = View.GONE
                } else {
                    updateFooterState()
                    rvResults.post {
                        rvResults.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                    }
                }
            } catch (e: Throwable) {
                progress.visibility = View.GONE
                tvEmpty.text = "搜索失败：${e.message ?: "请重试"}"
                tvEmpty.visibility = View.VISIBLE
            }
        }
    }

    private fun maybeLoadNextPage(anchorIndex: Int) {
        if (currentKeyword.isEmpty() || isLoadingMore || loadMoreFailed) return
        if (currentPage >= totalPages) return
        val pagesInWindow = currentPage - windowStartPage + 1
        if (pagesInWindow >= MAX_WINDOW_PAGES) return
        val count = resultAdapter.itemCount
        if (count == 0 || anchorIndex < count - PREFETCH_THRESHOLD) return
        triggerLoadNextPage()
    }

    private fun triggerLoadNextPage() {
        val site = AdaiApp.instance.activeSite() ?: return
        if (currentKeyword.isEmpty() || isLoadingMore || currentPage >= totalPages) return
        val kw = currentKeyword
        val nextPage = currentPage + 1
        isLoadingMore = true
        loadMoreFailed = false

        loadMoreJob?.cancel()
        loadMoreJob = scope.launch {
            try {
                val res = TvBoxApi.search(site, kw, nextPage)
                if (kw != currentKeyword) return@launch
                totalPages = res.pageCount.coerceAtLeast(nextPage)
                if (res.total > 0) totalItems = res.total
                resultAdapter.append(res.items.map { CardEntry(it.id, it.name, it.pic, it.remarks) })
                currentPage = nextPage
                isLoadingMore = false
                updateFooterState()
            } catch (_: Throwable) {
                if (kw != currentKeyword) return@launch
                isLoadingMore = false
                loadMoreFailed = true
                updateFooterState()
            }
        }
    }

    private fun updateFooterState() {
        val loadedCount = resultAdapter.itemCount
        val pagesInWindow = currentPage - windowStartPage + 1
        val reachedWindowCap = pagesInWindow >= MAX_WINDOW_PAGES && currentPage < totalPages
        val reachedEnd = currentPage >= totalPages

        when {
            loadMoreFailed -> {
                pagerBar.visibility = View.VISIBLE
                tvPage.text = "第 ${currentPage + 1} 页加载失败"
                btnPrev.visibility = View.VISIBLE
                btnPrev.text = if (windowStartPage > 1) "⏮ 回到第 1 页" else "▲ 回到顶部"
                btnPrev.alpha = 1.0f
                btnPrev.isFocusable = true
                btnPrev.isClickable = true
                btnNext.visibility = View.VISIBLE
                btnNext.text = "↻ 重试加载"
                btnNext.alpha = 1.0f
                btnNext.isFocusable = true
                btnNext.isClickable = true
            }
            reachedWindowCap -> {
                pagerBar.visibility = View.VISIBLE
                tvPage.text = "已加载 $loadedCount / ${totalItems.coerceAtLeast(loadedCount)} 条（省内存分段）"
                btnPrev.visibility = View.VISIBLE
                btnPrev.text = if (windowStartPage > 1) "⏮ 回到第 1 页" else "▲ 回到顶部"
                btnPrev.alpha = 1.0f
                btnPrev.isFocusable = true
                btnPrev.isClickable = true
                btnNext.visibility = View.VISIBLE
                btnNext.text = "继续看后面（第 ${currentPage + 1} 页起）▶"
                btnNext.alpha = 1.0f
                btnNext.isFocusable = true
                btnNext.isClickable = true
            }
            reachedEnd && (loadedCount > 24 || windowStartPage > 1) -> {
                pagerBar.visibility = View.VISIBLE
                tvPage.text = "共 $loadedCount 条结果"
                btnPrev.visibility = View.VISIBLE
                btnPrev.text = if (windowStartPage > 1) "⏮ 回到第 1 页" else "▲ 回到顶部"
                btnPrev.alpha = 1.0f
                btnPrev.isFocusable = true
                btnPrev.isClickable = true
                btnNext.visibility = View.GONE
            }
            else -> {
                pagerBar.visibility = View.GONE
            }
        }
    }
}
