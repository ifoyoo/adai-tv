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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var searchJob: Job? = null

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
    private var currentPage: Int = 1
    private var totalPages: Int = 1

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
            if (currentPage > 1) runSearch(currentKeyword, currentPage - 1)
        }
        btnNext.setOnClickListener {
            if (currentPage < totalPages) runSearch(currentKeyword, currentPage + 1)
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

        resultAdapter = VodGridAdapter { card ->
            val site = AdaiApp.instance.activeSite() ?: return@VodGridAdapter
            startActivity(
                Intent(this, DetailActivity::class.java)
                    .putExtra("vod_id", card.vodId)
                    .putExtra("vod_name", card.title)
                    .putExtra("vod_pic", card.pic)
                    .putExtra("site_key", site.key)
            )
        }
        rvResults.layoutManager = GridLayoutManager(this, 6)
        rvResults.itemAnimator = null
        rvResults.setItemViewCacheSize(4)
        rvResults.addOnScrollListener(ScrollPauseListener())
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
        currentPage = page
        AdaiApp.instance.store.addSearchHistory(kw)
        refreshQuickChips()

        searchJob?.cancel()
        PosterLoader.setPaused(false)
        PosterLoader.clearMemory()
        progress.visibility = View.VISIBLE
        tvEmpty.visibility = View.GONE

        searchJob = scope.launch {
            try {
                val res = TvBoxApi.search(site, kw, page)
                progress.visibility = View.GONE
                totalPages = res.pageCount.coerceAtLeast(1)
                val cards = res.items.map { CardEntry(it.id, it.name, it.pic, it.remarks) }
                resultAdapter.submit(cards)
                rvResults.scrollToPosition(0)
                if (cards.isEmpty()) {
                    tvEmpty.text = "没有搜到「$kw」相关结果"
                    tvEmpty.visibility = View.VISIBLE
                    pagerBar.visibility = View.GONE
                } else {
                    pagerBar.visibility = if (totalPages > 1) View.VISIBLE else View.GONE
                    tvPage.text = "第 $currentPage / $totalPages 页 · 共 ${res.total} 条"
                    val hasPrev = currentPage > 1
                    val hasNext = currentPage < totalPages
                    btnPrev.alpha = if (hasPrev) 1.0f else 0.35f
                    btnPrev.isFocusable = hasPrev
                    btnPrev.isClickable = hasPrev
                    btnNext.alpha = if (hasNext) 1.0f else 0.35f
                    btnNext.isFocusable = hasNext
                    btnNext.isClickable = hasNext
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
}
