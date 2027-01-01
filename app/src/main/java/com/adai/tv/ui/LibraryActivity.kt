package com.adai.tv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.adai.tv.AdaiApp
import com.adai.tv.R
import com.adai.tv.net.PosterLoader

class LibraryActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(UiScale.wrap(newBase))
    }

    private lateinit var rv: RecyclerView
    private lateinit var tvEmpty: TextView
    private lateinit var btnClear: TextView
    private lateinit var btnBack: TextView
    private lateinit var adapter: VodGridAdapter
    private var isFavorites: Boolean = false
    private var firstLoad: Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_library)

        isFavorites = intent.getStringExtra("mode") == "favorites"
        findViewById<TextView>(R.id.tvLibTitle).text = if (isFavorites) "我的收藏" else "观看历史"
        rv = findViewById(R.id.rvLibrary)
        tvEmpty = findViewById(R.id.tvLibEmpty)
        btnClear = findViewById(R.id.btnLibClear)
        btnBack = findViewById(R.id.btnLibBack)
        btnClear.text = if (isFavorites) "清空收藏" else "清空历史"
        tvEmpty.text = if (isFavorites) "还没有收藏影片，在详情页点“收藏”即可添加" else "还没有观看记录，去首页挑一部吧"

        btnBack.setOnClickListener { finish() }
        btnClear.setOnClickListener {
            if (isFavorites) AdaiApp.instance.store.clearFavorites()
            else AdaiApp.instance.store.clearHistory()
            Toast.makeText(this, if (isFavorites) "已清空收藏" else "已清空观看历史", Toast.LENGTH_SHORT).show()
            reload()
        }

        adapter = VodGridAdapter { card ->
            startActivity(
                Intent(this, DetailActivity::class.java)
                    .putExtra("vod_id", card.vodId)
                    .putExtra("vod_name", card.title)
                    .putExtra("vod_pic", card.pic)
                    .putExtra("site_key", card.siteKey)
            )
        }
        rv.layoutManager = GridLayoutManager(this, 5)
        rv.itemAnimator = null
        rv.setItemViewCacheSize(4)
        rv.addOnScrollListener(ScrollPauseListener())
        rv.adapter = adapter
    }

    override fun onResume() {
        super.onResume()
        PosterLoader.setPaused(false)
        reload()
    }

    private fun reload() {
        val store = AdaiApp.instance.store
        val cards = if (isFavorites) {
            store.listFavorites().map {
                CardEntry(it.vodId, it.vodName, it.vodPic, it.vodRemarks, "", it.siteKey)
            }
        } else {
            store.listHistory().map {
                val sub = if (it.positionMs > 5000L) {
                    "${it.epName} · ${UiFmt.formatMs(it.positionMs)}"
                } else {
                    it.epName
                }
                CardEntry(it.vodId, it.vodName, it.vodPic, it.vodRemarks, sub, it.siteKey)
            }
        }
        val focusedCard = if (rv.hasFocus()) {
            val child = rv.focusedChild
            if (child != null) adapter.itemAt(rv.getChildAdapterPosition(child)) else null
        } else null
        adapter.submit(cards)
        tvEmpty.visibility = if (cards.isEmpty()) View.VISIBLE else View.GONE
        if (cards.isEmpty()) {
            if (firstLoad || rv.hasFocus()) btnBack.requestFocus()
            firstLoad = false
            return
        }
        val target = focusedCard ?: if (firstLoad) cards.first() else null
        if (target != null) {
            val pos = adapter.indexOfKey(target.siteKey, target.vodId).let { if (it >= 0) it else 0 }
            rv.postDelayed({
                rv.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus()
            }, 80)
        }
        firstLoad = false
    }
}
