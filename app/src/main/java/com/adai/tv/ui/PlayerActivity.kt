package com.adai.tv.ui

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.adai.tv.AdaiApp
import com.adai.tv.R
import com.adai.tv.data.HistoryEntry
import com.adai.tv.data.VodItem
import com.adai.tv.net.M3u8AdFilter
import com.adai.tv.net.PosterLoader
import com.adai.tv.net.TvBoxApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class PlayerActivity : AppCompatActivity() {

    companion object {
        private const val STARTUP_TIMEOUT_MS = 8_000L
        private const val REBUFFER_TIMEOUT_MS = 6_000L
    }

    private val reportScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(UiScale.wrap(newBase))
    }


    private lateinit var playerView: PlayerView
    private lateinit var centerStatusBox: View
    private lateinit var playerLoading: ProgressBar
    private lateinit var tvCenterMsg: TextView
    private lateinit var hudOverlay: View
    private lateinit var tvHudTitle: TextView
    private lateinit var tvHudMeta: TextView
    private lateinit var tvCurTime: TextView
    private lateinit var tvDurTime: TextView
    private lateinit var seekProgress: ProgressBar
    private lateinit var btnPlayPause: TextView
    private lateinit var btnNextEp: TextView
    private lateinit var btnSpeed: TextView
    private lateinit var btnSkipIntro: TextView
    private lateinit var btnAspect: TextView
    private lateinit var btnDecode: TextView
    private lateinit var sideDrawer: View
    private lateinit var tvSideTitle: TextView
    private lateinit var rvSideList: RecyclerView

    private var player: ExoPlayer? = null
    private var vod: VodItem? = null
    private var siteKey: String = ""
    private var routeIdx: Int = 0
    private var epIdx: Int = 0
    private var pendingSeekMs: Long = 0L
    private var videoResLabel: String = ""

    private var preferSwDecode: Boolean = false
    private var aspectMode: Int = 0
    private var speedIndex: Int = 1
    private val speeds = floatArrayOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
    private val skipIntroOptions = intArrayOf(0, 60, 90, 120)
    private var skipIntroIdx: Int = 0
    private val triedRoutes = HashSet<Int>()

    // Smart seek acceleration when holding or rapidly pressing Left / Right
    private var lastSeekKeyMs: Long = 0L
    private var seekStreak: Int = 0
    private var autoNextRunnable: Runnable? = null
    private var autoNextLeft: Int = 0
    private var watchdog: Runnable? = null
    private var firstFrameRendered: Boolean = false
    private var routeStartedAt: Long = 0L
    private var routeOutcomeReported: Boolean = false
    private var currentVideoWidth: Int = 0
    private var currentVideoHeight: Int = 0

    private val handler = Handler(Looper.getMainLooper())
    private val clockFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private var lastSaveMs = 0L

    private val hideHudRunnable = Runnable { hudOverlay.visibility = View.GONE }
    private val hideCenterRunnable = Runnable { centerStatusBox.visibility = View.GONE }

    private val tickRunnable = object : Runnable {
        override fun run() {
            updateProgressUi()
            val now = System.currentTimeMillis()
            if (now - lastSaveMs >= 5000L) {
                saveProgress()
                lastSaveMs = now
            }
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PosterLoader.clearMemory()
        setContentView(R.layout.activity_player)

        playerView = findViewById(R.id.playerView)
        centerStatusBox = findViewById(R.id.centerStatusBox)
        playerLoading = findViewById(R.id.playerLoading)
        tvCenterMsg = findViewById(R.id.tvCenterMsg)
        hudOverlay = findViewById(R.id.hudOverlay)
        tvHudTitle = findViewById(R.id.tvHudTitle)
        tvHudMeta = findViewById(R.id.tvHudMeta)
        tvCurTime = findViewById(R.id.tvCurTime)
        tvDurTime = findViewById(R.id.tvDurTime)
        seekProgress = findViewById(R.id.seekProgress)
        btnPlayPause = findViewById(R.id.btnHudPlayPause)
        btnNextEp = findViewById(R.id.btnHudNextEp)
        btnSpeed = findViewById(R.id.btnHudSpeed)
        btnSkipIntro = findViewById(R.id.btnHudSkipIntro)
        btnAspect = findViewById(R.id.btnHudAspect)
        btnDecode = findViewById(R.id.btnHudDecode)
        sideDrawer = findViewById(R.id.sideDrawer)
        tvSideTitle = findViewById(R.id.tvSideTitle)
        rvSideList = findViewById(R.id.rvSideList)
        rvSideList.itemAnimator = null

        vod = PlaybackSession.currentVod
        siteKey = PlaybackSession.siteKey
        routeIdx = PlaybackSession.routeIndex
        epIdx = PlaybackSession.epIndex
        pendingSeekMs = PlaybackSession.startPositionMs

        if (vod == null || vod!!.routes.isEmpty()) {
            Toast.makeText(this, "播放信息不完整，请返回重试", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val store = AdaiApp.instance.store
        preferSwDecode = store.preferSoftwareDecode
        aspectMode = store.aspectMode
        speedIndex = speeds.indexOfFirst { kotlin.math.abs(it - store.playSpeed) < 0.05f }.let { if (it >= 0) it else 1 }
        skipIntroIdx = skipIntroOptions.indexOfFirst { it == store.skipIntroSec }.let { if (it >= 0) it else 0 }

        btnPlayPause.setOnClickListener { togglePlayPause(); scheduleHudHide() }
        btnNextEp.setOnClickListener { hudOverlay.visibility = View.GONE; playNextEpisode() }
        findViewById<View>(R.id.btnHudEpisodes).setOnClickListener { openSideDrawer(episodes = true) }
        findViewById<View>(R.id.btnHudRoutes).setOnClickListener { openSideDrawer(episodes = false) }
        btnSpeed.setOnClickListener { cycleSpeed(); scheduleHudHide() }
        btnSkipIntro.setOnClickListener { cycleSkipIntro(); scheduleHudHide() }
        btnAspect.setOnClickListener { cycleAspect(); scheduleHudHide() }
        btnDecode.setOnClickListener { toggleDecodeMode(); scheduleHudHide() }

        refreshHudButtons()
        M3u8AdFilter.onAdsFiltered = { blocks, secs ->
            handler.post {
                val secPart = if (secs > 0) "（约 ${secs} 秒）" else ""
                Toast.makeText(
                    this@PlayerActivity,
                    "已自动过滤 $blocks 段插片广告$secPart",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        initPlayerAndPlay(resetTried = true)
    }

    override fun onResume() {
        super.onResume()
        handler.post(tickRunnable)
    }

    override fun onPause() {
        super.onPause()
        cancelAutoNext()
        cancelWatchdog()
        handler.removeCallbacks(tickRunnable)
        saveProgress()
        player?.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        cancelAutoNext()
        cancelWatchdog()
        reportScope.cancel()
        M3u8AdFilter.onAdsFiltered = null
        handler.removeCallbacksAndMessages(null)
        saveProgress()
        releasePlayer()
    }

    private fun releasePlayer() {
        cancelWatchdog()
        playerView.player = null
        player?.release()
        player = null
    }

    private fun initPlayerAndPlay(resetTried: Boolean) {
        val v = vod ?: return
        if (routeIdx !in v.routes.indices) routeIdx = 0
        val route = v.routes[routeIdx]
        if (epIdx !in route.episodes.indices) {
            epIdx = epIdx.coerceIn(0, (route.episodes.size - 1).coerceAtLeast(0))
        }
        val ep = route.episodes[epIdx]

        cancelAutoNext()
        cancelWatchdog()
        firstFrameRendered = false
        routeOutcomeReported = false
        routeStartedAt = SystemClock.elapsedRealtime()
        currentVideoWidth = 0
        currentVideoHeight = 0
        if (resetTried) triedRoutes.clear()
        triedRoutes.add(routeIdx)
        videoResLabel = ""

        releasePlayer()
        val exo = PlayerFactory.build(this, preferSwDecode)
        player = exo
        playerView.player = exo
        PlayerFactory.applyAspectMode(playerView, aspectMode)
        exo.playbackParameters = PlaybackParameters(speeds[speedIndex])

        val skipSec = skipIntroOptions[skipIntroIdx]
        val shouldApplyIntroSkip = pendingSeekMs <= 0L && skipSec > 0 && route.episodes.size > 1

        exo.addListener(object : Player.Listener {
            private var appliedStartSeek = false

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                currentVideoWidth = videoSize.width
                currentVideoHeight = videoSize.height
                val label = UiFmt.resolutionLabel(videoSize.height)
                if (label.isNotEmpty() && label != videoResLabel) {
                    videoResLabel = label
                    refreshHudButtons()
                }
                if (firstFrameRendered && routeOutcomeReported) {
                    reportRouteOutcome(true)
                }
            }

            override fun onRenderedFirstFrame() {
                firstFrameRendered = true
                cancelWatchdog()
                if (!routeOutcomeReported) {
                    routeOutcomeReported = true
                    reportRouteOutcome(true)
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        showCenter("正在缓冲 · ${route.name}", loading = true, autoHide = false)
                        if (firstFrameRendered && watchdog == null) {
                            armWatchdog(REBUFFER_TIMEOUT_MS)
                        }
                    }
                    Player.STATE_READY -> {
                        if (firstFrameRendered) cancelWatchdog()
                        centerStatusBox.visibility = View.GONE
                        if (!appliedStartSeek) {
                            appliedStartSeek = true
                            val dur = exo.duration
                            if (pendingSeekMs > 5000L) {
                                if (dur <= 0L || pendingSeekMs < dur - 10_000L) {
                                    exo.seekTo(pendingSeekMs)
                                    showCenter("已续播至 ${UiFmt.formatMs(pendingSeekMs)}", loading = false, autoHide = true)
                                }
                                pendingSeekMs = 0L
                            } else if (shouldApplyIntroSkip) {
                                val skipMs = skipSec * 1000L
                                if (dur <= 0L || dur > skipMs + 60_000L) {
                                    exo.seekTo(skipMs)
                                    showCenter("已自动跳过片头 ${skipSec} 秒", loading = false, autoHide = true)
                                }
                            }
                        }
                        updatePlayPauseLabel()
                    }
                    Player.STATE_ENDED -> {
                        cancelWatchdog()
                        scheduleAutoNext()
                    }
                    else -> {}
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                updatePlayPauseLabel()
            }

            override fun onPlayerError(error: PlaybackException) {
                cancelWatchdog()
                if (!routeOutcomeReported) {
                    routeOutcomeReported = true
                    reportRouteOutcome(false)
                }
                val curPos = exo.currentPosition.coerceAtLeast(pendingSeekMs)
                if (tryAutoNextRoute(curPos)) return
                showCenter("播放失败，按上/下键打开控制栏切换线路或软解", loading = false, autoHide = false)
            }
        })

        tvHudTitle.text = "${v.name} · ${ep.name}"
        btnNextEp.visibility = if (epIdx + 1 < route.episodes.size) View.VISIBLE else View.GONE
        refreshHudButtons()
        showCenter("正在连接 · ${route.name} (${ep.name})", loading = true, autoHide = false)

        exo.setMediaItem(MediaItem.fromUri(ep.url))
        exo.prepare()
        exo.playWhenReady = true
        armWatchdog(STARTUP_TIMEOUT_MS)
    }

    private fun armWatchdog(timeoutMs: Long) {
        cancelWatchdog()
        val r = object : Runnable {
            override fun run() {
                watchdog = null
                val exo = player ?: return
                if (!exo.playWhenReady || exo.playbackState == Player.STATE_ENDED) return
                if (!routeOutcomeReported) {
                    routeOutcomeReported = true
                    reportRouteOutcome(false)
                }
                val curPos = exo.currentPosition.coerceAtLeast(pendingSeekMs)
                if (tryAutoNextRoute(curPos)) {
                    Toast.makeText(this@PlayerActivity, "线路响应较慢，已自动切换线路", Toast.LENGTH_SHORT).show()
                } else {
                    showCenter("当前线路加载缓慢，可按上/下键打开控制栏切换其他线路", loading = false, autoHide = false)
                }
            }
        }
        watchdog = r
        handler.postDelayed(r, timeoutMs)
    }

    private fun cancelWatchdog() {
        watchdog?.let { handler.removeCallbacks(it) }
        watchdog = null
    }

    private fun reportRouteOutcome(ok: Boolean) {
        val v = vod ?: return
        val key = v.routeKeys.getOrNull(routeIdx) ?: return
        val site = AdaiApp.instance.currentConfig?.sites?.firstOrNull { it.key == siteKey }
            ?: AdaiApp.instance.activeSite() ?: return
        val elapsed = (SystemClock.elapsedRealtime() - routeStartedAt).coerceAtLeast(0L)
        reportScope.launch {
            TvBoxApi.reportLine(site, v.id, key, ok, elapsed, currentVideoWidth, currentVideoHeight)
        }
    }

    private fun tryAutoNextRoute(preservePosMs: Long): Boolean {
        val v = vod ?: return false
        val untried = v.routes.indices.filter { it !in triedRoutes }
        if (untried.isEmpty()) return false

        // Server routes are already ordered by availability > quality > speed; try the next one in that order.
        val nextRoute = untried.firstOrNull { it > routeIdx } ?: untried.first()
        routeIdx = nextRoute
        pendingSeekMs = preservePosMs
        Toast.makeText(this, "已自动切换到：${v.routes[routeIdx].name}", Toast.LENGTH_SHORT).show()
        initPlayerAndPlay(resetTried = false)
        return true
    }

    private fun cancelAutoNext() {
        autoNextRunnable?.let { handler.removeCallbacks(it) }
        autoNextRunnable = null
    }

    private fun scheduleAutoNext() {
        val v = vod ?: return
        val route = v.routes.getOrNull(routeIdx) ?: return
        if (epIdx + 1 >= route.episodes.size) {
            playNextEpisode()
            return
        }
        cancelAutoNext()
        autoNextLeft = 5
        val r = object : Runnable {
            override fun run() {
                if (autoNextLeft <= 0) {
                    autoNextRunnable = null
                    playNextEpisode()
                    return
                }
                showCenter("${autoNextLeft} 秒后自动播放下一集（按确认/返回取消）", loading = false, autoHide = false)
                autoNextLeft--
                handler.postDelayed(this, 1000L)
            }
        }
        autoNextRunnable = r
        handler.post(r)
    }

    private fun playNextEpisode() {
        cancelAutoNext()
        val v = vod ?: return
        val route = v.routes.getOrNull(routeIdx) ?: return
        if (epIdx + 1 < route.episodes.size) {
            epIdx += 1
            pendingSeekMs = 0L
            Toast.makeText(this, "即将播放下一集：${route.episodes[epIdx].name}", Toast.LENGTH_SHORT).show()
            initPlayerAndPlay(resetTried = true)
        } else {
            Toast.makeText(this, "已播放至最后一集", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun saveProgress() {
        val v = vod ?: return
        val exo = player ?: return
        val route = v.routes.getOrNull(routeIdx) ?: return
        val ep = route.episodes.getOrNull(epIdx) ?: return
        val pos = exo.currentPosition.coerceAtLeast(0L)
        val dur = exo.duration.coerceAtLeast(0L)
        val ready = exo.playbackState == Player.STATE_READY || exo.playbackState == Player.STATE_ENDED
        // Do not overwrite an existing watch bookmark with 0 while still buffering or before pending seek applies
        if ((!ready && pos <= 0L) || (pendingSeekMs > 5000L && pos < 5000L)) {
            return
        }
        AdaiApp.instance.store.saveHistory(
            HistoryEntry(
                siteKey = siteKey,
                vodId = v.id,
                vodName = v.name,
                vodPic = v.pic,
                vodRemarks = v.remarks,
                routeName = route.name,
                epIndex = epIdx,
                epName = ep.name,
                positionMs = pos,
                durationMs = dur,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    private fun togglePlayPause() {
        val exo = player ?: return
        if (exo.isPlaying) {
            exo.pause()
            cancelWatchdog()
            showCenter("已暂停", loading = false, autoHide = true)
        } else {
            exo.play()
            showCenter("继续播放", loading = false, autoHide = true)
            if (firstFrameRendered) armWatchdog(REBUFFER_TIMEOUT_MS) else armWatchdog(STARTUP_TIMEOUT_MS)
        }
        updatePlayPauseLabel()
    }

    private fun seekWithAcceleration(direction: Int) {
        val now = System.currentTimeMillis()
        if (now - lastSeekKeyMs < 650L) {
            seekStreak += 1
        } else {
            seekStreak = 0
        }
        lastSeekKeyMs = now

        val stepSec = when {
            seekStreak >= 8 -> 60L
            seekStreak >= 4 -> 30L
            else -> 15L
        }
        val deltaMs = direction * stepSec * 1000L
        val exo = player ?: return
        val dur = exo.duration.coerceAtLeast(0L)
        val target = (exo.currentPosition + deltaMs).coerceIn(0L, if (dur > 0) dur else Long.MAX_VALUE)
        exo.seekTo(target)

        val sign = if (direction > 0) "+${stepSec}秒" else "-${stepSec}秒"
        val durText = if (dur > 0) " / ${UiFmt.formatMs(dur)}" else ""
        showCenter("$sign  ${UiFmt.formatMs(target)}$durText", loading = false, autoHide = true)
        updateProgressUi()
    }

    private fun cycleSpeed() {
        speedIndex = (speedIndex + 1) % speeds.size
        val spd = speeds[speedIndex]
        AdaiApp.instance.store.playSpeed = spd
        player?.playbackParameters = PlaybackParameters(spd)
        refreshHudButtons()
        showCenter("播放倍速 ${spd}×", loading = false, autoHide = true)
    }

    private fun cycleSkipIntro() {
        skipIntroIdx = (skipIntroIdx + 1) % skipIntroOptions.size
        val sec = skipIntroOptions[skipIntroIdx]
        AdaiApp.instance.store.skipIntroSec = sec
        refreshHudButtons()
        val msg = if (sec == 0) "已关闭自动跳过片头" else "新剧集自动跳过片头 ${sec} 秒"
        showCenter(msg, loading = false, autoHide = true)
    }

    private fun cycleAspect() {
        aspectMode = (aspectMode + 1) % 4
        AdaiApp.instance.store.aspectMode = aspectMode
        PlayerFactory.applyAspectMode(playerView, aspectMode)
        refreshHudButtons()
        showCenter("画面比例：${UiFmt.aspectLabel(aspectMode)}", loading = false, autoHide = true)
    }

    private fun toggleDecodeMode() {
        preferSwDecode = !preferSwDecode
        AdaiApp.instance.store.preferSoftwareDecode = preferSwDecode
        pendingSeekMs = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
        refreshHudButtons()
        Toast.makeText(
            this,
            if (preferSwDecode) "已切换为软解模式" else "已切换为硬解优先",
            Toast.LENGTH_SHORT
        ).show()
        initPlayerAndPlay(resetTried = false)
    }

    private fun openSideDrawer(episodes: Boolean) {
        val v = vod ?: return
        hudOverlay.visibility = View.GONE
        sideDrawer.visibility = View.VISIBLE

        if (episodes) {
            val route = v.routes.getOrNull(routeIdx) ?: return
            tvSideTitle.text = "选集 · ${route.name}（${route.episodes.size}集）"
            rvSideList.layoutManager = GridLayoutManager(this, 2)
            val adp = ChipAdapter { idx, _ ->
                sideDrawer.visibility = View.GONE
                epIdx = idx
                pendingSeekMs = 0L
                initPlayerAndPlay(resetTried = true)
            }
            adp.submit(route.episodes.map { it.name }, epIdx)
            rvSideList.adapter = adp
            rvSideList.scrollToPosition(epIdx)
            rvSideList.postDelayed({
                rvSideList.findViewHolderForAdapterPosition(epIdx)?.itemView?.requestFocus()
            }, 80)
        } else {
            tvSideTitle.text = "切换线路（共 ${v.routes.size} 条）"
            rvSideList.layoutManager = LinearLayoutManager(this)
            val adp = ChipAdapter { idx, _ ->
                sideDrawer.visibility = View.GONE
                if (idx != routeIdx) {
                    pendingSeekMs = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
                    routeIdx = idx
                    initPlayerAndPlay(resetTried = true)
                }
            }
            adp.submit(v.routes.map { "${it.name}（${it.episodes.size}集）" }, routeIdx)
            rvSideList.adapter = adp
            rvSideList.scrollToPosition(routeIdx)
            rvSideList.postDelayed({
                rvSideList.findViewHolderForAdapterPosition(routeIdx)?.itemView?.requestFocus()
            }, 80)
        }
    }

    private fun showHud() {
        hudOverlay.visibility = View.VISIBLE
        updateProgressUi()
        refreshHudButtons()
        btnPlayPause.requestFocus()
        scheduleHudHide()
    }

    private fun scheduleHudHide() {
        handler.removeCallbacks(hideHudRunnable)
        handler.postDelayed(hideHudRunnable, 6000L)
    }

    private fun showCenter(msg: String, loading: Boolean, autoHide: Boolean) {
        handler.removeCallbacks(hideCenterRunnable)
        playerLoading.visibility = if (loading) View.VISIBLE else View.GONE
        tvCenterMsg.text = msg
        centerStatusBox.visibility = View.VISIBLE
        if (autoHide) {
            handler.postDelayed(hideCenterRunnable, 1800L)
        }
    }

    private fun updatePlayPauseLabel() {
        val playing = player?.isPlaying == true
        btnPlayPause.text = if (playing) "暂停" else "播放"
    }

    private fun refreshHudButtons() {
        val routeName = vod?.routes?.getOrNull(routeIdx)?.name.orEmpty()
        val dec = if (preferSwDecode) "软解" else "硬解"
        val parts = listOf(videoResLabel, routeName, dec, clockFmt.format(Date())).filter { it.isNotBlank() }
        tvHudMeta.text = parts.joinToString(" · ")

        btnSpeed.text = "倍速 ${speeds[speedIndex]}×"
        val skipSec = skipIntroOptions[skipIntroIdx]
        btnSkipIntro.text = if (skipSec == 0) "跳过片头 关" else "跳过片头 ${skipSec} 秒"
        btnAspect.text = UiFmt.aspectLabel(aspectMode)
        btnDecode.text = if (preferSwDecode) "软解" else "硬解"
        updatePlayPauseLabel()
    }

    private fun updateProgressUi() {
        val exo = player ?: return
        val pos = exo.currentPosition.coerceAtLeast(0L)
        val dur = exo.duration.coerceAtLeast(0L)
        tvCurTime.text = UiFmt.formatMs(pos)
        tvDurTime.text = if (dur > 0) UiFmt.formatMs(dur) else "--:--"
        seekProgress.progress = if (dur > 0) ((pos * 1000L) / dur).toInt().coerceIn(0, 1000) else 0
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (autoNextRunnable != null) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
                cancelAutoNext()
                showCenter("已取消自动播放下一集", loading = false, autoHide = true)
                return true
            }
        }
        if (sideDrawer.visibility == View.VISIBLE) {
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                sideDrawer.visibility = View.GONE
                return true
            }
            return super.onKeyDown(keyCode, event)
        }

        if (hudOverlay.visibility == View.VISIBLE) {
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                hudOverlay.visibility = View.GONE
                return true
            }
            scheduleHudHide()
            return super.onKeyDown(keyCode, event)
        }

        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                togglePlayPause()
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                seekWithAcceleration(1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                seekWithAcceleration(-1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU -> {
                showHud()
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                finish()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }
}
