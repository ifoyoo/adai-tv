package com.adai.tv.ui

import android.content.Context
import android.content.res.Configuration

/** Global font scale setting for different TV viewing distances. */
object UiScale {
    private const val PREFS = "adai_tv_prefs"
    private const val KEY = "ui_scale"
    private val FACTORS = floatArrayOf(1.0f, 1.12f, 1.25f)
    private val LABELS = arrayOf("标准", "大", "特大")

    fun factor(context: Context): Float {
        val idx = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY, 0).coerceIn(0, 2)
        return FACTORS[idx]
    }

    fun wrap(base: Context): Context {
        val idx = base.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY, 0).coerceIn(0, 2)
        if (idx == 0) return base
        val cfg = Configuration(base.resources.configuration)
        cfg.fontScale = (cfg.fontScale * FACTORS[idx]).coerceIn(0.8f, 2.0f)
        return base.createConfigurationContext(cfg)
    }

    fun label(idx: Int): String = LABELS[idx.coerceIn(0, 2)]
}
