package com.adai.tv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.adai.tv.AdaiApp
import com.adai.tv.R
import com.adai.tv.data.FavoriteEntry
import com.adai.tv.data.HistoryEntry
import com.adai.tv.data.VodItem
import com.adai.tv.net.PosterLoader
import com.adai.tv.net.TvBoxApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class DetailActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(UiScale.wrap(newBase))
    }

    companion object {
        private const val EP_RANGE_SIZE = 30
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var ivPoster: ImageView
    private lateinit var tvTitle: TextView
    private lateinit var tvMeta: TextView
    private lateinit var tvCast: TextView
    private lateinit var tvDesc: TextView
    private lateinit var btnPlayNow: TextView
    private lateinit var btnFav: TextView
    private lateinit var detailContentArea: View
    private lateinit var tvEpHeader: TextView
    private lateinit var rvRoutes: RecyclerView
    private lateinit var rvEpRanges: RecyclerView
    private lateinit var rvEpisodes: RecyclerView
    private lateinit var progress: ProgressBar

    private lateinit var routeAdapter: ChipAdapter
    private lateinit var rangeAdapter: ChipAdapter
    private lateinit var epAdapter: ChipAdapter

    private var vodId: String = ""
    private var siteKey: String = ""
    private var currentVod: VodItem? = null
    private var selectedRouteIndex: Int = 0
    private var selectedRangeIndex: Int = 0
    private var history: HistoryEntry? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_detail)

        ivPoster = findViewById(R.id.ivDetailPoster)
        tvTitle = findViewById(R.id.tvDetailTitle)
        tvMeta = findViewById(R.id.tvDetailMeta)
        tvCast = findViewById(R.id.tvDetailCast)
        tvDesc = findViewById(R.id.tvDetailDesc)
        btnPlayNow = findViewById(R.id.btnPlayNow)
        btnFav = findViewById(R.id.btnFav)
        detailContentArea = findViewById(R.id.detailContentArea)
        tvEpHeader = findViewById(R.id.tvEpHeader)
        rvRoutes = findViewById(R.id.rvRoutes)
        rvEpRanges = findViewById(R.id.rvEpRanges)
        rvEpisodes = findViewById(R.id.rvEpisodes)
        progress = findViewById(R.id.detailProgress)

        vodId = intent.getStringExtra("vod_id").orEmpty()
        siteKey = intent.getStringExtra("site_key").orEmpty()
            .ifEmpty { AdaiApp.instance.activeSite()?.key.orEmpty() }
        tvTitle.text = intent.getStringExtra("vod_name").orEmpty()
        PosterLoader.load(ivPoster, intent.getStringExtra("vod_pic"))

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        btnPlayNow.setOnClickListener { launchDefaultPlay() }
        btnFav.setOnClickListener { toggleFavorite() }

        routeAdapter = ChipAdapter { idx, _ ->
            selectedRouteIndex = idx
            selectedRangeIndex = 0
            routeAdapter.setSelected(idx)
            renderEpisodes(autoJumpToHistory = false)
        }
        rvRoutes.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        rvRoutes.itemAnimator = null
        rvRoutes.adapter = routeAdapter

        rangeAdapter = ChipAdapter { rIdx, _ ->
            selectedRangeIndex = rIdx
            rangeAdapter.setSelected(rIdx)
            renderEpisodeSlice()
        }
        rvEpRanges.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        rvEpRanges.itemAnimator = null
        rvEpRanges.adapter = rangeAdapter

        epAdapter = ChipAdapter { localIdx, _ ->
            val realEpIdx = selectedRangeIndex * EP_RANGE_SIZE + localIdx
            val savedPos = if (history != null && history!!.epIndex == realEpIdx) history!!.positionMs else 0L
            launchPlayer(selectedRouteIndex, realEpIdx, savedPos)
        }
        rvEpisodes.layoutManager = GridLayoutManager(this, 6)
        rvEpisodes.itemAnimator = null
        rvEpisodes.adapter = epAdapter

        loadDetail()
    }

    override fun onResume() {
        super.onResume()
        refreshHistoryAndFavUi()
        if (currentVod != null) {
            renderEpisodeSlice()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private fun loadDetail() {
        val cfg = AdaiApp.instance.currentConfig
        val site = cfg?.sites?.firstOrNull { it.key == siteKey } ?: AdaiApp.instance.activeSite()
        if (site == null || vodId.isEmpty()) {
            Toast.makeText(this, "无法定位站点信息", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        progress.visibility = View.VISIBLE
        detailContentArea.visibility = View.INVISIBLE
        btnPlayNow.text = "加载中..."

        scope.launch {
            try {
                val item = TvBoxApi.fetchDetail(site, vodId)
                progress.visibility = View.GONE
                if (item == null) {
                    btnPlayNow.text = "↻ 重新加载"
                    tvDesc.text = "未找到该影片详情，点击「重新加载」重试或按返回键退出"
                    btnPlayNow.requestFocus()
                    Toast.makeText(this@DetailActivity, "未找到该影片详情", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                currentVod = item
                detailContentArea.visibility = View.VISIBLE
                bindVod(item)
            } catch (e: Throwable) {
                progress.visibility = View.GONE
                btnPlayNow.text = "↻ 重新加载"
                tvDesc.text = "详情加载失败：${e.message ?: "网络超时"}，点击「重新加载」重试"
                btnPlayNow.requestFocus()
                Toast.makeText(this@DetailActivity, "详情加载失败：${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun bindVod(v: VodItem) {
        tvTitle.text = v.name
        if (v.pic.isNotEmpty()) PosterLoader.load(ivPoster, v.pic)

        val metaParts = listOf(v.year, v.area, v.typeName, v.remarks).filter { it.isNotBlank() }
        tvMeta.text = metaParts.joinToString(" · ")

        val castParts = ArrayList<String>()
        if (v.director.isNotBlank()) castParts.add("导演：${v.director}")
        if (v.actor.isNotBlank()) castParts.add("主演：${v.actor}")
        tvCast.text = castParts.joinToString("  |  ")
        tvDesc.text = v.content.ifBlank { "暂无简介" }

        history = AdaiApp.instance.store.getHistory(siteKey, v.id)
        if (history != null && v.routes.isNotEmpty()) {
            val savedRouteIdx = v.routes.indexOfFirst { it.name == history!!.routeName }
            selectedRouteIndex = if (savedRouteIdx >= 0) savedRouteIdx else 0
        } else {
            selectedRouteIndex = 0
        }

        routeAdapter.submit(v.routes.map { it.name }, selectedRouteIndex)
        renderEpisodes(autoJumpToHistory = true)
        refreshHistoryAndFavUi()
        btnPlayNow.requestFocus()
    }

    private fun renderEpisodes(autoJumpToHistory: Boolean) {
        val v = currentVod ?: return
        val route = v.routes.getOrNull(selectedRouteIndex)
        if (route == null) {
            tvEpHeader.text = "选集（无可用线路）"
            rvEpRanges.visibility = View.GONE
            epAdapter.submit(emptyList())
            return
        }

        val total = route.episodes.size
        tvEpHeader.text = "选集（共 $total 集）"

        if (total > EP_RANGE_SIZE) {
            val rangeCount = (total + EP_RANGE_SIZE - 1) / EP_RANGE_SIZE
            if (autoJumpToHistory && history != null) {
                selectedRangeIndex = (history!!.epIndex / EP_RANGE_SIZE).coerceIn(0, rangeCount - 1)
            } else {
                selectedRangeIndex = selectedRangeIndex.coerceIn(0, rangeCount - 1)
            }
            val labels = (0 until rangeCount).map { r ->
                val start = r * EP_RANGE_SIZE + 1
                val end = minOf(total, (r + 1) * EP_RANGE_SIZE)
                "$start-$end"
            }
            rvEpRanges.visibility = View.VISIBLE
            rangeAdapter.submit(labels, selectedRangeIndex)
            rvEpRanges.scrollToPosition(selectedRangeIndex)
        } else {
            selectedRangeIndex = 0
            rvEpRanges.visibility = View.GONE
        }
        renderEpisodeSlice()
    }

    private fun renderEpisodeSlice() {
        val v = currentVod ?: return
        val route = v.routes.getOrNull(selectedRouteIndex) ?: return
        val start = selectedRangeIndex * EP_RANGE_SIZE
        val end = minOf(route.episodes.size, start + EP_RANGE_SIZE)
        if (start >= end) {
            epAdapter.submit(emptyList())
            return
        }
        val slice = route.episodes.subList(start, end)
        val watchedGlobal = history?.epIndex ?: -1
        val watchedLocal = if (watchedGlobal in start until end) watchedGlobal - start else -1
        val posMs = history?.positionMs ?: 0L
        val focusedPos = if (rvEpisodes.hasFocus()) {
            val child = rvEpisodes.focusedChild
            if (child != null) rvEpisodes.getChildAdapterPosition(child) else -1
        } else -1
        epAdapter.submit(slice.mapIndexed { idx, ep ->
            val global = start + idx
            when {
                global == watchedGlobal && posMs > 5000L -> "▶ ${ep.name}"
                watchedGlobal >= 0 && global <= watchedGlobal -> "✓ ${ep.name}"
                else -> ep.name
            }
        }, watchedLocal)
        if (focusedPos >= 0 && focusedPos < slice.size) {
            rvEpisodes.postDelayed({
                rvEpisodes.findViewHolderForAdapterPosition(focusedPos)?.itemView?.requestFocus()
            }, 60)
        }
    }

    private fun refreshHistoryAndFavUi() {
        val v = currentVod ?: return
        history = AdaiApp.instance.store.getHistory(siteKey, v.id)
        val h = history
        btnPlayNow.text = if (h != null && h.positionMs > 5000L) {
            "▶ 继续播放 ${h.epName} (${UiFmt.formatMs(h.positionMs)})"
        } else if (h != null && h.epName.isNotBlank()) {
            "▶ 继续播放 ${h.epName}"
        } else {
            "▶ 立即播放"
        }

        val fav = AdaiApp.instance.store.isFavorite(siteKey, v.id)
        btnFav.text = if (fav) "★ 已收藏" else "☆ 收藏"
        btnFav.isSelected = fav
    }

    private fun toggleFavorite() {
        val v = currentVod ?: return
        val nowFav = AdaiApp.instance.store.toggleFavorite(
            FavoriteEntry(
                siteKey = siteKey,
                vodId = v.id,
                vodName = v.name,
                vodPic = v.pic,
                vodRemarks = v.remarks,
                createdAt = System.currentTimeMillis()
            )
        )
        btnFav.text = if (nowFav) "★ 已收藏" else "☆ 收藏"
        btnFav.isSelected = nowFav
        Toast.makeText(this, if (nowFav) "已加入收藏" else "已取消收藏", Toast.LENGTH_SHORT).show()
    }

    private fun launchDefaultPlay() {
        val v = currentVod
        if (v == null) {
            loadDetail()
            return
        }
        if (v.routes.isEmpty()) {
            Toast.makeText(this, "该片暂无可播放线路", Toast.LENGTH_SHORT).show()
            return
        }
        val route = v.routes.getOrNull(selectedRouteIndex) ?: v.routes.first()
        val epIdx = (history?.epIndex ?: 0).coerceIn(0, (route.episodes.size - 1).coerceAtLeast(0))
        val pos = history?.positionMs ?: 0L
        launchPlayer(selectedRouteIndex, epIdx, pos)
    }

    private fun launchPlayer(routeIdx: Int, epIdx: Int, posMs: Long) {
        val v = currentVod ?: return
        if (v.routes.isEmpty()) return
        PlaybackSession.currentVod = v
        PlaybackSession.siteKey = siteKey
        PlaybackSession.routeIndex = routeIdx.coerceIn(0, v.routes.size - 1)
        PlaybackSession.epIndex = epIdx
        PlaybackSession.startPositionMs = posMs
        startActivity(Intent(this, PlayerActivity::class.java))
    }
}
