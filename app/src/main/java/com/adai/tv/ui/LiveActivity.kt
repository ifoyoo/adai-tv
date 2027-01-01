package com.adai.tv.ui

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.adai.tv.AdaiApp
import com.adai.tv.R
import com.adai.tv.data.LiveChannel
import com.adai.tv.data.LiveGroup
import com.adai.tv.data.LiveSource
import com.adai.tv.net.PosterLoader
import com.adai.tv.net.TvBoxApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class LiveActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(UiScale.wrap(newBase))
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var fetchJob: Job? = null
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var playerView: PlayerView
    private lateinit var liveOsd: View
    private lateinit var tvChName: TextView
    private lateinit var tvChMeta: TextView
    private lateinit var liveStatusBox: View
    private lateinit var tvLiveStatus: TextView
    private lateinit var liveDrawer: View
    private lateinit var btnDecode: TextView
    private lateinit var btnAspect: TextView
    private lateinit var rvSources: RecyclerView
    private lateinit var rvGroups: RecyclerView
    private lateinit var rvChannels: RecyclerView

    private lateinit var srcAdapter: ChipAdapter
    private lateinit var grpAdapter: ChipAdapter
    private lateinit var chAdapter: ChipAdapter

    private var player: ExoPlayer? = null
    private var liveSources: List<LiveSource> = emptyList()
    private var groups: List<LiveGroup> = emptyList()
    private var flatChannels: List<LiveChannel> = emptyList()

    private var sourceIdx: Int = 0
    private var groupIdx: Int = 0
    private var channelFlatIdx: Int = 0
    private var urlSubIdx: Int = 0
    private var preferSwDecode: Boolean = false
    private var aspectMode: Int = 0
    private var wasPlayingBeforePause: Boolean = false

    private val hideOsdRunnable = Runnable { liveOsd.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PosterLoader.clearMemory()
        setContentView(R.layout.activity_live)

        playerView = findViewById(R.id.livePlayerView)
        liveOsd = findViewById(R.id.liveOsd)
        tvChName = findViewById(R.id.tvLiveChName)
        tvChMeta = findViewById(R.id.tvLiveChMeta)
        liveStatusBox = findViewById(R.id.liveStatusBox)
        tvLiveStatus = findViewById(R.id.tvLiveStatus)
        liveDrawer = findViewById(R.id.liveDrawer)
        btnDecode = findViewById(R.id.btnLiveDecode)
        btnAspect = findViewById(R.id.btnLiveAspect)
        rvSources = findViewById(R.id.rvLiveSources)
        rvGroups = findViewById(R.id.rvLiveGroups)
        rvChannels = findViewById(R.id.rvLiveChannels)

        liveSources = AdaiApp.instance.currentConfig?.lives.orEmpty()
        if (liveSources.isEmpty()) {
            Toast.makeText(this, "当前订阅里没有直播源", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val store = AdaiApp.instance.store
        sourceIdx = store.lastLiveSourceIndex.coerceIn(0, liveSources.size - 1)
        preferSwDecode = store.preferSoftwareDecode
        aspectMode = store.aspectMode

        btnDecode.setOnClickListener {
            preferSwDecode = !preferSwDecode
            AdaiApp.instance.store.preferSoftwareDecode = preferSwDecode
            refreshButtons()
            playCurrentChannel(resetSub = false)
        }
        btnAspect.setOnClickListener {
            aspectMode = (aspectMode + 1) % 4
            AdaiApp.instance.store.aspectMode = aspectMode
            player?.let { PlayerFactory.applyAspectMode(playerView, aspectMode) }
            refreshButtons()
        }

        srcAdapter = ChipAdapter { idx, _ ->
            if (idx != sourceIdx) {
                sourceIdx = idx
                AdaiApp.instance.store.lastLiveSourceIndex = idx
                srcAdapter.setSelected(idx)
                loadLiveSource(idx)
            }
        }
        rvSources.layoutManager = LinearLayoutManager(this)
        rvSources.itemAnimator = null
        rvSources.adapter = srcAdapter
        srcAdapter.submit(liveSources.map { it.name }, sourceIdx)

        grpAdapter = ChipAdapter { idx, _ ->
            groupIdx = idx
            grpAdapter.setSelected(idx)
            renderGroupChannels()
        }
        rvGroups.layoutManager = LinearLayoutManager(this)
        rvGroups.itemAnimator = null
        rvGroups.adapter = grpAdapter

        chAdapter = ChipAdapter { idx, _ ->
            val grp = groups.getOrNull(groupIdx) ?: return@ChipAdapter
            val ch = grp.channels.getOrNull(idx) ?: return@ChipAdapter
            val flatPos = flatChannels.indexOf(ch)
            if (flatPos >= 0) {
                channelFlatIdx = flatPos
                chAdapter.setSelected(idx)
                liveDrawer.visibility = View.GONE
                playCurrentChannel(resetSub = true)
            }
        }
        rvChannels.layoutManager = LinearLayoutManager(this)
        rvChannels.itemAnimator = null
        rvChannels.adapter = chAdapter

        refreshButtons()
        loadLiveSource(sourceIdx)
    }

    override fun onResume() {
        super.onResume()
        if (wasPlayingBeforePause) {
            wasPlayingBeforePause = false
            player?.play()
        }
    }

    override fun onPause() {
        super.onPause()
        val exo = player
        wasPlayingBeforePause = exo != null && exo.playWhenReady
        exo?.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        scope.cancel()
        releasePlayer()
    }

    private fun releasePlayer() {
        playerView.player = null
        player?.release()
        player = null
    }

    private fun refreshButtons() {
        btnDecode.text = if (preferSwDecode) "软解" else "硬解"
        btnAspect.text = UiFmt.aspectLabel(aspectMode)
    }

    private fun loadLiveSource(idx: Int) {
        val src = liveSources.getOrNull(idx) ?: return
        fetchJob?.cancel()
        showLoading("正在加载直播源：${src.name}")

        fetchJob = scope.launch {
            try {
                val loaded = TvBoxApi.fetchLiveGroups(src)
                if (loaded.isEmpty()) {
                    throw IllegalStateException("该直播源为空")
                }
                groups = loaded
                flatChannels = loaded.flatMap { it.channels }

                val lastName = AdaiApp.instance.store.lastLiveChannelName
                val foundIdx = flatChannels.indexOfFirst { it.name == lastName }
                channelFlatIdx = if (foundIdx >= 0) foundIdx else 0
                val curCh = flatChannels[channelFlatIdx]
                groupIdx = groups.indexOfFirst { it.name == curCh.group }.coerceAtLeast(0)

                grpAdapter.submit(groups.map { "${it.name}(${it.channels.size})" }, groupIdx)
                renderGroupChannels()
                playCurrentChannel(resetSub = true)
            } catch (e: Throwable) {
                showLoading("加载「${src.name}」失败：${e.message}，按确认键切换其它直播源")
                liveDrawer.visibility = View.VISIBLE
                rvSources.postDelayed({ rvSources.findViewHolderForAdapterPosition(sourceIdx)?.itemView?.requestFocus() }, 80)
            }
        }
    }

    private fun renderGroupChannels() {
        val grp = groups.getOrNull(groupIdx) ?: return
        val curCh = flatChannels.getOrNull(channelFlatIdx)
        val sel = grp.channels.indexOf(curCh)
        chAdapter.submit(grp.channels.map { it.name }, sel)
    }

    private fun playCurrentChannel(resetSub: Boolean) {
        val ch = flatChannels.getOrNull(channelFlatIdx) ?: return
        val src = liveSources.getOrNull(sourceIdx) ?: return
        if (resetSub) urlSubIdx = 0
        if (urlSubIdx !in ch.urls.indices) urlSubIdx = 0
        val url = ch.urls[urlSubIdx]

        AdaiApp.instance.store.lastLiveChannelName = ch.name
        showOsd(ch, src)
        showLoading("正在切台：${ch.name}")

        releasePlayer()
        val exo = PlayerFactory.build(this, preferSwDecode, src.ua)
        player = exo
        playerView.player = exo
        PlayerFactory.applyAspectMode(playerView, aspectMode)

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    liveStatusBox.visibility = View.GONE
                } else if (playbackState == Player.STATE_BUFFERING) {
                    showLoading("缓冲中：${ch.name}")
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (urlSubIdx + 1 < ch.urls.size) {
                    urlSubIdx += 1
                    Toast.makeText(
                        this@LiveActivity,
                        "${ch.name} 线路失效，切换备用源 ${urlSubIdx + 1}/${ch.urls.size}",
                        Toast.LENGTH_SHORT
                    ).show()
                    playCurrentChannel(resetSub = false)
                } else {
                    showLoading("${ch.name} 播放失败，按上下键换台或按确认键换直播源")
                }
            }
        })

        exo.setMediaItem(MediaItem.fromUri(url))
        exo.prepare()
        exo.playWhenReady = true
    }

    private fun showOsd(ch: LiveChannel, src: LiveSource) {
        handler.removeCallbacks(hideOsdRunnable)
        tvChName.text = ch.name
        tvChMeta.text = "${ch.group} · 线路 ${urlSubIdx + 1}/${ch.urls.size} · ${src.name}"
        liveOsd.visibility = View.VISIBLE
        handler.postDelayed(hideOsdRunnable, 3500L)
    }

    private fun showLoading(msg: String) {
        tvLiveStatus.text = msg
        liveStatusBox.visibility = View.VISIBLE
    }

    private fun switchChannel(delta: Int) {
        if (flatChannels.isEmpty()) return
        channelFlatIdx = (channelFlatIdx + delta + flatChannels.size) % flatChannels.size
        val curCh = flatChannels[channelFlatIdx]
        groupIdx = groups.indexOfFirst { it.name == curCh.group }.coerceAtLeast(0)
        grpAdapter.setSelected(groupIdx)
        renderGroupChannels()
        playCurrentChannel(resetSub = true)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (liveDrawer.visibility == View.VISIBLE) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_MENU) {
                liveDrawer.visibility = View.GONE
                return true
            }
            return super.onKeyDown(keyCode, event)
        }

        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                switchChannel(-1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                switchChannel(1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val ch = flatChannels.getOrNull(channelFlatIdx)
                if (ch != null && ch.urls.size > 1) {
                    urlSubIdx = (urlSubIdx + 1) % ch.urls.size
                    playCurrentChannel(resetSub = false)
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MENU -> {
                liveDrawer.visibility = View.VISIBLE
                renderGroupChannels()
                rvChannels.postDelayed({
                    val grp = groups.getOrNull(groupIdx)
                    val curCh = flatChannels.getOrNull(channelFlatIdx)
                    val idx = grp?.channels?.indexOf(curCh)?.coerceAtLeast(0) ?: 0
                    rvChannels.scrollToPosition(idx)
                    rvChannels.findViewHolderForAdapterPosition(idx)?.itemView?.requestFocus()
                        ?: rvSources.findViewHolderForAdapterPosition(sourceIdx)?.itemView?.requestFocus()
                }, 80)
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
