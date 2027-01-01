package com.adai.tv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.adai.tv.AdaiApp
import com.adai.tv.R
import com.adai.tv.data.SuggestItem
import com.adai.tv.data.VodPage
import com.adai.tv.net.PosterLoader
import com.adai.tv.net.TvBoxApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class SearchActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(UiScale.wrap(newBase))
    }

    companion object {
        private const val MAX_WINDOW_PAGES = 10
        private const val PREFETCH_THRESHOLD = 8
        private const val SUGGEST_DEBOUNCE_MS = 110L
        private const val DEBOUNCE_MS = 350L
        private const val DEFAULT_HINT =
            "按左侧拼音首字母即可快速搜索（支持联想经典老片）\n例如：HSH（黑社会）、GLGS（灌篮高手）、NZ（哪吒）"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private var suggestJob: Job? = null
    private var searchJob: Job? = null
    private var expandJob: Job? = null
    private var loadMoreJob: Job? = null
    private var suppressWatcher: Boolean = false

    private lateinit var etSearch: EditText
    private lateinit var rvKeypad: RecyclerView
    private lateinit var historySection: View
    private lateinit var rvHistory: RecyclerView
    private lateinit var rvHot: RecyclerView
    private lateinit var suggestSection: View
    private lateinit var rvSuggest: RecyclerView
    private lateinit var tvSummary: TextView
    private lateinit var rvResults: RecyclerView
    private lateinit var progress: ProgressBar
    private lateinit var tvEmpty: TextView
    private lateinit var pagerBar: View
    private lateinit var btnPrev: TextView
    private lateinit var btnNext: TextView
    private lateinit var tvPage: TextView

    private lateinit var historyAdapter: ChipAdapter
    private lateinit var hotAdapter: ChipAdapter
    private lateinit var suggestAdapter: SuggestAdapter
    private lateinit var resultAdapter: VodGridAdapter

    private var currentKeyword: String = ""
    private var windowStartPage: Int = 1
    private var currentPage: Int = 1
    private var totalPages: Int = 1
    private var totalItems: Int = 0
    private var isLoadingMore: Boolean = false
    private var loadMoreFailed: Boolean = false
    private var isExpanding: Boolean = false

    private val keypadChars = (
        ('A'..'Z').map { it.toString() } + ('0'..'9').map { it.toString() }
    )

    private val hotKeywords = listOf(
        "黑社会", "哪吒之魔童闹海", "流浪地球2", "庆余年", "狂飙",
        "灌篮高手", "地球脉动", "熊出没", "小猪佩奇", "甄嬛传"
    )

    private val debouncedSuggest = Runnable {
        val kw = etSearch.text.toString().trim()
        if (kw.isEmpty()) {
            suggestSection.visibility = View.GONE
        } else {
            loadSuggestions(kw)
        }
    }

    private val debouncedSearch = Runnable {
        val kw = etSearch.text.toString().trim()
        if (kw.isEmpty()) {
            resetSearchResults()
        } else if (kw.length == 1 && kw[0].code < 128) {
            // A single initial matches too many titles; wait for 2+ letters and
            // show live suggestions meanwhile.
            showTypingHint()
        } else if (kw != currentKeyword) {
            runSearch(kw, 1, recordHistory = false, focusResults = false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        setContentView(R.layout.activity_search)

        etSearch = findViewById(R.id.etSearch)
        rvKeypad = findViewById(R.id.rvKeypad)
        historySection = findViewById(R.id.historySection)
        rvHistory = findViewById(R.id.rvHistoryChips)
        rvHot = findViewById(R.id.rvHotChips)
        suggestSection = findViewById(R.id.suggestSection)
        rvSuggest = findViewById(R.id.rvSuggestChips)
        tvSummary = findViewById(R.id.tvSearchSummary)
        rvResults = findViewById(R.id.rvSearchResults)
        progress = findViewById(R.id.searchProgress)
        tvEmpty = findViewById(R.id.tvSearchEmpty)
        pagerBar = findViewById(R.id.searchPagerBar)
        btnPrev = findViewById(R.id.btnSearchPrev)
        btnNext = findViewById(R.id.btnSearchNext)
        tvPage = findViewById(R.id.tvSearchPage)

        findViewById<View>(R.id.btnKeyBackspace).setOnClickListener {
            val cur = etSearch.text.toString()
            if (cur.isNotEmpty()) {
                setInputText(cur.dropLast(1))
                scheduleLiveSearch()
            }
        }
        findViewById<View>(R.id.btnKeyClear).setOnClickListener {
            handler.removeCallbacks(debouncedSuggest)
            handler.removeCallbacks(debouncedSearch)
            setInputText("")
            resetSearchResults()
            Toast.makeText(this, "已清空搜索框", Toast.LENGTH_SHORT).show()
            rvKeypad.postDelayed({
                rvKeypad.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
            }, 80)
        }
        findViewById<View>(R.id.btnDoSearch).setOnClickListener {
            handler.removeCallbacks(debouncedSearch)
            val kw = etSearch.text.toString().trim()
            if (kw.isEmpty()) {
                Toast.makeText(this, "请先输入拼音首字母或片名", Toast.LENGTH_SHORT).show()
            } else {
                runSearch(kw, 1, recordHistory = true, focusResults = true)
            }
        }
        findViewById<View>(R.id.btnSearchBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnSearchClear).setOnClickListener {
            AdaiApp.instance.store.clearSearchHistory()
            refreshHistoryStrip()
            Toast.makeText(this, "已清空搜索历史", Toast.LENGTH_SHORT).show()
            rvKeypad.post {
                rvKeypad.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
            }
        }

        btnPrev.setOnClickListener {
            if (windowStartPage > 1) {
                runSearch(currentKeyword, 1, recordHistory = false, focusResults = true)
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
                runSearch(currentKeyword, currentPage + 1, recordHistory = false, focusResults = true)
            }
        }

        etSearch.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                handler.removeCallbacks(debouncedSearch)
                val kw = etSearch.text.toString().trim()
                if (kw.isNotEmpty()) {
                    runSearch(kw, 1, recordHistory = true, focusResults = true)
                }
                true
            } else {
                false
            }
        }
        etSearch.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) hideSoftKeyboard()
        }
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!suppressWatcher) scheduleLiveSearch()
            }
        })

        // Built-in 6x6 A-Z / 0-9 keypad for effortless TV remote Pinyin initials entry
        rvKeypad.layoutManager = GridLayoutManager(this, 6)
        rvKeypad.itemAnimator = null
        rvKeypad.adapter = KeypadAdapter(keypadChars) { ch ->
            val cur = etSearch.text.toString()
            if (cur.length < 24) {
                setInputText(cur + ch)
                scheduleLiveSearch()
            }
        }

        historyAdapter = ChipAdapter { _, kw ->
            handler.removeCallbacks(debouncedSearch)
            setInputText(kw)
            runSearch(kw, 1, recordHistory = true, focusResults = true)
        }
        rvHistory.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        rvHistory.itemAnimator = null
        rvHistory.adapter = historyAdapter

        hotAdapter = ChipAdapter { _, kw ->
            handler.removeCallbacks(debouncedSearch)
            setInputText(kw)
            runSearch(kw, 1, recordHistory = true, focusResults = true)
        }
        rvHot.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        rvHot.itemAnimator = null
        rvHot.adapter = hotAdapter
        hotAdapter.submit(hotKeywords)

        suggestAdapter = SuggestAdapter { _, item ->
            handler.removeCallbacks(debouncedSuggest)
            handler.removeCallbacks(debouncedSearch)
            setInputText(item.title)
            suggestSection.visibility = View.GONE
            runSearch(item.title, 1, recordHistory = true, focusResults = true)
        }
        rvSuggest.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        rvSuggest.itemAnimator = null
        rvSuggest.adapter = suggestAdapter

        resultAdapter = VodGridAdapter(
            onItemFocused = { pos, _ -> maybeLoadNextPage(pos) },
            onClick = { card ->
                val site = AdaiApp.instance.activeSite() ?: return@VodGridAdapter
                if (currentKeyword.isNotEmpty()) {
                    AdaiApp.instance.store.addSearchHistory(currentKeyword)
                    refreshHistoryStrip()
                }
                startActivity(
                    Intent(this, DetailActivity::class.java)
                        .putExtra("vod_id", card.vodId)
                        .putExtra("vod_name", card.title)
                        .putExtra("vod_pic", card.pic)
                        .putExtra("site_key", site.key)
                )
            }
        )
        rvResults.layoutManager = GridLayoutManager(this, 3)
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

        refreshHistoryStrip()
        // Focus keypad 'A' on open so the system IME never pops up uninvited on TV boxes.
        // Wait for layout so the first key holder definitely exists, and dismiss any IME.
        rvKeypad.postDelayed({
            rvKeypad.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
            hideSoftKeyboard()
        }, 160)
    }

    override fun onResume() {
        super.onResume()
        PosterLoader.setPaused(false)
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        scope.cancel()
    }

    private fun setInputText(text: String) {
        suppressWatcher = true
        etSearch.setText(text)
        etSearch.setSelection(text.length)
        suppressWatcher = false
    }

    private fun hideSoftKeyboard() {
        try {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(etSearch.windowToken, 0)
        } catch (_: Throwable) {
        }
    }

    private fun scheduleLiveSearch() {
        handler.removeCallbacks(debouncedSuggest)
        handler.removeCallbacks(debouncedSearch)
        val kw = etSearch.text.toString().trim()
        if (kw.isEmpty()) {
            resetSearchResults()
            return
        }
        handler.postDelayed(debouncedSuggest, SUGGEST_DEBOUNCE_MS)
        handler.postDelayed(debouncedSearch, DEBOUNCE_MS)
    }

    private fun loadSuggestions(kw: String) {
        val site = AdaiApp.instance.activeSite() ?: return
        suggestJob?.cancel()
        suggestJob = scope.launch {
            val list = TvBoxApi.fetchSuggestions(site, kw)
            if (etSearch.text.toString().trim() != kw) return@launch
            if (list.isEmpty()) {
                if (suggestSection.hasFocus()) {
                    rvKeypad.postDelayed({
                        rvKeypad.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                    }, 60)
                }
                suggestSection.visibility = View.GONE
            } else {
                suggestAdapter.submit(list)
                rvSuggest.scrollToPosition(0)
                suggestSection.visibility = View.VISIBLE
            }
        }
    }

    private fun showTypingHint() {
        searchJob?.cancel()
        expandJob?.cancel()
        loadMoreJob?.cancel()
        currentKeyword = ""
        isExpanding = false
        progress.visibility = View.GONE
        tvSummary.visibility = View.GONE
        pagerBar.visibility = View.GONE
        if (resultAdapter.itemCount > 0) {
            resultAdapter.submit(emptyList())
        }
        tvEmpty.text = "继续输入拼音首字母，右上方会实时联想片名"
        tvEmpty.visibility = View.VISIBLE
    }

    private fun resetSearchResults() {
        suggestJob?.cancel()
        searchJob?.cancel()
        expandJob?.cancel()
        loadMoreJob?.cancel()
        currentKeyword = ""
        windowStartPage = 1
        currentPage = 1
        totalPages = 1
        totalItems = 0
        isLoadingMore = false
        loadMoreFailed = false
        isExpanding = false
        progress.visibility = View.GONE
        resultAdapter.submit(emptyList())
        suggestSection.visibility = View.GONE
        tvSummary.visibility = View.GONE
        pagerBar.visibility = View.GONE
        tvEmpty.text = DEFAULT_HINT
        tvEmpty.visibility = View.VISIBLE
    }

    private fun refreshHistoryStrip() {
        val hist = AdaiApp.instance.store.listSearchHistory()
        if (hist.isEmpty()) {
            historySection.visibility = View.GONE
            historyAdapter.submit(emptyList())
        } else {
            historyAdapter.submit(hist)
            historySection.visibility = View.VISIBLE
        }
    }

    private fun runSearch(rawKw: String, page: Int, recordHistory: Boolean, focusResults: Boolean) {
        val kw = rawKw.trim()
        if (kw.isEmpty()) {
            resetSearchResults()
            return
        }
        val site = AdaiApp.instance.activeSite() ?: return

        currentKeyword = kw
        windowStartPage = page.coerceAtLeast(1)
        currentPage = windowStartPage
        isLoadingMore = false
        loadMoreFailed = false
        if (recordHistory) {
            AdaiApp.instance.store.addSearchHistory(kw)
            refreshHistoryStrip()
        }

        searchJob?.cancel()
        expandJob?.cancel()
        loadMoreJob?.cancel()
        isExpanding = false
        PosterLoader.setPaused(false)
        PosterLoader.clearMemory()
        progress.visibility = View.VISIBLE
        tvEmpty.visibility = View.GONE
        pagerBar.visibility = View.GONE

        if (currentPage == 1) {
            // Phase 1: instant local results. Phase 2: upstream fan-out fills in more without blocking.
            isExpanding = true
            searchJob = scope.launch {
                var needRemote = true
                try {
                    val localRes = TvBoxApi.search(site, kw, 1, remote = false)
                    if (kw != currentKeyword) return@launch
                    if (!localRes.partial) {
                        needRemote = false
                        isExpanding = false
                        renderSearchResult(localRes, kw, focusResults)
                    } else if (localRes.items.isNotEmpty()) {
                        totalPages = localRes.pageCount.coerceAtLeast(1)
                        totalItems = localRes.total
                        val cards = localRes.items.map { CardEntry(it.id, it.name, it.pic, it.remarks, sub = vodMeta(it)) }
                        resultAdapter.submit(cards)
                        rvResults.scrollToPosition(0)
                        progress.visibility = View.GONE
                        tvEmpty.visibility = View.GONE
                        updateFooterState()
                        if (focusResults) {
                            rvResults.post {
                                rvResults.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                            }
                        }
                    } else {
                        progress.visibility = View.GONE
                        tvEmpty.text = "正在全网搜索「$kw」…"
                        tvEmpty.visibility = View.VISIBLE
                    }
                } catch (_: Throwable) {
                    if (kw != currentKeyword) return@launch
                    // Local phase failed: still try the full upstream search below.
                }
                if (!needRemote || kw != currentKeyword) return@launch
                expandJob?.cancel()
                expandJob = scope.launch {
                    try {
                        val fullRes = TvBoxApi.search(site, kw, 1, remote = true)
                        if (kw != currentKeyword) return@launch
                        isExpanding = false
                        renderSearchResult(fullRes, kw, focusResults, preservePosition = resultAdapter.itemCount > 0)
                    } catch (e: Throwable) {
                        if (kw != currentKeyword) return@launch
                        isExpanding = false
                        progress.visibility = View.GONE
                        if (resultAdapter.itemCount > 0) {
                            updateFooterState()
                        } else {
                            tvEmpty.text = "搜索失败：${e.message ?: "请重试"}"
                            tvEmpty.visibility = View.VISIBLE
                        }
                    }
                }
            }
        } else {
            searchJob = scope.launch {
                try {
                    val res = TvBoxApi.search(site, kw, currentPage)
                    if (kw != currentKeyword) return@launch
                    renderSearchResult(res, kw, focusResults)
                } catch (e: Throwable) {
                    if (kw != currentKeyword) return@launch
                    progress.visibility = View.GONE
                    tvEmpty.text = "搜索失败：${e.message ?: "请重试"}"
                    tvEmpty.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun renderSearchResult(
        res: VodPage,
        kw: String,
        focusResults: Boolean,
        preservePosition: Boolean = false
    ) {
        progress.visibility = View.GONE
        totalPages = res.pageCount.coerceAtLeast(1)
        totalItems = res.total
        val lm = rvResults.layoutManager as? GridLayoutManager
        val firstVisible = lm?.findFirstVisibleItemPosition() ?: 0
        val focusedCard = if (rvResults.hasFocus()) {
            val child = rvResults.focusedChild
            if (child != null) resultAdapter.itemAt(rvResults.getChildAdapterPosition(child)) else null
        } else null
        val cards = res.items.map { CardEntry(it.id, it.name, it.pic, it.remarks, sub = vodMeta(it)) }
        resultAdapter.submit(cards)
        if (cards.isEmpty()) {
            tvSummary.visibility = View.GONE
            tvEmpty.text = "没有搜到「$kw」\n可尝试更短的拼音首字母或点击上方热搜词"
            tvEmpty.visibility = View.VISIBLE
            pagerBar.visibility = View.GONE
            return
        }
        tvEmpty.visibility = View.GONE
        if (preservePosition) {
            rvResults.scrollToPosition(firstVisible.coerceIn(0, cards.size - 1))
            if (focusedCard != null) {
                val newPos = resultAdapter.indexOfKey(focusedCard.siteKey, focusedCard.vodId)
                val targetPos = if (newPos >= 0) newPos else 0
                rvResults.postDelayed({
                    rvResults.findViewHolderForAdapterPosition(targetPos)?.itemView?.requestFocus()
                }, 60)
            }
        } else {
            rvResults.scrollToPosition(0)
            if (focusResults) {
                rvResults.postDelayed({
                    rvResults.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                }, 60)
            }
        }
        updateFooterState()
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
        expandJob?.cancel()
        isExpanding = false
        updateFooterState()

        loadMoreJob?.cancel()
        loadMoreJob = scope.launch {
            try {
                val res = TvBoxApi.search(site, kw, nextPage)
                if (kw != currentKeyword) return@launch
                totalPages = res.pageCount.coerceAtLeast(nextPage)
                if (res.total > 0) totalItems = res.total
                resultAdapter.append(res.items.map { CardEntry(it.id, it.name, it.pic, it.remarks, sub = vodMeta(it)) })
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

        tvSummary.visibility = if (currentKeyword.isNotEmpty() && loadedCount > 0) View.VISIBLE else View.GONE
        tvSummary.text = when {
            isExpanding -> "已找到 $loadedCount 部 · 全网搜索中…"
            isLoadingMore -> "已加载 $loadedCount 部 · 加载中..."
            totalItems > 0 -> "「$currentKeyword」共 $totalItems 部"
            else -> "「$currentKeyword」$loadedCount 部"
        }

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
                tvPage.text = "已加载 $loadedCount / ${totalItems.coerceAtLeast(loadedCount)} 部（省内存分段）"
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
            reachedEnd && (loadedCount > 16 || windowStartPage > 1) -> {
                pagerBar.visibility = View.VISIBLE
                tvPage.text = "已到底部 · 共 $loadedCount 部"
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

    private class KeypadAdapter(
        private val keys: List<String>,
        private val onKey: (String) -> Unit
    ) : RecyclerView.Adapter<KeypadAdapter.VH>() {

        override fun getItemCount(): Int = keys.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_key_button, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val ch = keys[position]
            holder.tv.text = ch
            holder.tv.setOnClickListener { onKey(ch) }
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tv: TextView = v.findViewById(R.id.tvKey)
        }
    }
}
