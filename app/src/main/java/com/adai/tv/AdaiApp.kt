package com.adai.tv

import android.app.Application
import android.content.ComponentCallbacks2
import com.adai.tv.data.LocalStore
import com.adai.tv.data.SiteConfig
import com.adai.tv.data.TvBoxConfig
import com.adai.tv.net.M3u8AdFilter
import com.adai.tv.net.PosterLoader

class AdaiApp : Application() {

    lateinit var store: LocalStore
        private set

    @Volatile
    var currentConfig: TvBoxConfig? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        store = LocalStore(this)
        M3u8AdFilter.enabled = store.adFilterEnabled
        PosterLoader.init(this)
    }

    fun activeSite(): SiteConfig? {
        val cfg = currentConfig ?: return null
        if (cfg.sites.isEmpty()) return null
        val savedKey = store.activeSiteKey
        return cfg.sites.firstOrNull { it.key == savedKey } ?: cfg.sites.first()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
            PosterLoader.clearMemory()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        PosterLoader.clearMemory()
    }

    companion object {
        lateinit var instance: AdaiApp
            private set
    }
}
