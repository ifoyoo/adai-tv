package com.adai.tv.ui

import android.os.Build
import android.content.Context
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.adai.tv.AdaiApp
import com.adai.tv.R
import com.adai.tv.data.LocalStore
import com.adai.tv.net.M3u8AdFilter
import com.adai.tv.net.PosterLoader

class SettingsActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(UiScale.wrap(newBase))
    }

    private lateinit var etUrl: EditText
    private lateinit var btnDecode: TextView
    private lateinit var btnAspect: TextView
    private lateinit var btnAdFilter: TextView
    private lateinit var btnCache: TextView
    private lateinit var btnSite: TextView
    private lateinit var btnUiScale: TextView
    private lateinit var tvSysInfo: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        setContentView(R.layout.activity_settings)

        etUrl = findViewById(R.id.etConfigUrl)
        btnDecode = findViewById(R.id.btnToggleDecode)
        btnAspect = findViewById(R.id.btnToggleAspect)
        btnAdFilter = findViewById(R.id.btnToggleAdFilter)
        btnCache = findViewById(R.id.btnClearCache)
        btnSite = findViewById(R.id.btnSwitchSite)
        btnUiScale = findViewById(R.id.btnUiScale)
        tvSysInfo = findViewById(R.id.tvSysInfo)

        etUrl.setText(AdaiApp.instance.store.configUrl)
        etUrl.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) hideSoftKeyboard()
        }

        findViewById<View>(R.id.btnSetBack).setOnClickListener { finish() }

        findViewById<View>(R.id.btnSaveUrl).setOnClickListener {
            val u = etUrl.text.toString().trim()
            if (!u.startsWith("http://") && !u.startsWith("https://")) {
                Toast.makeText(this, "订阅地址必须以 http:// 或 https:// 开头", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            AdaiApp.instance.store.configUrl = u
            AdaiApp.instance.store.activeSiteKey = ""
            Toast.makeText(this, "已保存订阅地址，返回主页后自动重载", Toast.LENGTH_SHORT).show()
            finish()
        }

        val btnResetUrl = findViewById<View>(R.id.btnResetUrl)
        if (LocalStore.DEFAULT_CONFIG_URL.isEmpty()) {
            btnResetUrl.visibility = View.GONE
        }
        btnResetUrl.setOnClickListener {
            etUrl.setText(LocalStore.DEFAULT_CONFIG_URL)
            AdaiApp.instance.store.configUrl = LocalStore.DEFAULT_CONFIG_URL
            AdaiApp.instance.store.activeSiteKey = ""
            Toast.makeText(this, "已恢复默认订阅地址", Toast.LENGTH_SHORT).show()
        }

        btnDecode.setOnClickListener {
            val store = AdaiApp.instance.store
            store.preferSoftwareDecode = !store.preferSoftwareDecode
            refreshLabels()
        }

        btnAspect.setOnClickListener {
            val store = AdaiApp.instance.store
            store.aspectMode = (store.aspectMode + 1) % 4
            refreshLabels()
        }

        btnAdFilter.setOnClickListener {
            val store = AdaiApp.instance.store
            val next = !store.adFilterEnabled
            store.adFilterEnabled = next
            M3u8AdFilter.enabled = next
            Toast.makeText(
                this,
                if (next) "已开启智能去广告（域名黑名单 + HLS插片过滤）" else "已关闭智能去广告",
                Toast.LENGTH_SHORT
            ).show()
            refreshLabels()
        }

        btnCache.setOnClickListener {
            PosterLoader.clearDiskAndMemory()
            Toast.makeText(this, "海报内存与磁盘缓存已清空", Toast.LENGTH_SHORT).show()
            refreshLabels()
        }

        btnUiScale.setOnClickListener {
            val store = AdaiApp.instance.store
            store.uiScale = (store.uiScale + 1) % 3
            Toast.makeText(this, "界面字号：" + UiScale.label(store.uiScale), Toast.LENGTH_SHORT).show()
            recreate()
        }

        btnSite.setOnClickListener {
            val cfg = AdaiApp.instance.currentConfig
            if (cfg == null || cfg.sites.size <= 1) {
                Toast.makeText(this, "当前订阅仅包含 1 个影视站", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val cur = AdaiApp.instance.activeSite()
            val idx = cfg.sites.indexOfFirst { it.key == cur?.key }.coerceAtLeast(0)
            val next = cfg.sites[(idx + 1) % cfg.sites.size]
            AdaiApp.instance.store.activeSiteKey = next.key
            Toast.makeText(this, "已切换默认站为：${next.name}", Toast.LENGTH_SHORT).show()
            refreshLabels()
        }

        refreshLabels()
        val firstButton = findViewById<View>(R.id.btnSaveUrl)
        firstButton.postDelayed({ firstButton.requestFocus() }, 100)
    }

    private fun hideSoftKeyboard() {
        try {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(etUrl.windowToken, 0)
        } catch (_: Throwable) {
        }
    }

    private fun refreshLabels() {
        val store = AdaiApp.instance.store
        btnDecode.text = if (store.preferSoftwareDecode) {
            "解码：纯软解兼容"
        } else {
            "解码：硬解优先"
        }
        btnDecode.isSelected = store.preferSoftwareDecode
        btnAspect.text = "画面：${UiFmt.aspectLabel(store.aspectMode)}"
        btnAspect.isSelected = store.aspectMode != 0
        btnAdFilter.text = if (store.adFilterEnabled) "智能去广告：已开启" else "智能去广告：已关闭"
        btnAdFilter.isSelected = store.adFilterEnabled
        val diskMb = PosterLoader.diskCacheSizeBytes() / (1024.0 * 1024.0)
        btnCache.text = "清理海报缓存（%.1f MB）".format(diskMb)

        val site = AdaiApp.instance.activeSite()
        val liveCnt = AdaiApp.instance.currentConfig?.lives?.size ?: 0
        btnSite.text = "当前影视站：${site?.name ?: "未加载"}"
        btnUiScale.text = "界面字号：${UiScale.label(store.uiScale)}"
        btnUiScale.isSelected = store.uiScale != 0

        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
        val maxMb = rt.maxMemory() / (1024 * 1024)
        val verName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0"
        } catch (_: Throwable) {
            "1.0"
        }
        tvSysInfo.text = buildString {
            append("阿呆 TV v${verName} · Android 5.1+ 极简低内存专版\n")
            append("系统版本：Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MODEL}\n")
            append("当前堆内存：${usedMb} MB / 上限 ${maxMb} MB（海报内存严格限额 8 MB · RGB_565）\n")
            append("已加载直播源：${liveCnt} 组 · 广告拦截规则：${M3u8AdFilter.adDomainCount()} 条（${if (store.adFilterEnabled) "已开启" else "已关闭"}）\n")
            append("遥控器提示：分类与搜索支持顺滑瀑布流（深滑按返回一键回顶），播放页按上下/菜单键调出选集换源倍速跳片头")
        }
    }
}
