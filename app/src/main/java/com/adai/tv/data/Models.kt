package com.adai.tv.data

data class SiteConfig(
    val key: String,
    val name: String,
    val type: Int,
    val api: String,
    val searchable: Boolean = true
)

data class LiveSource(
    val name: String,
    val url: String,
    val ua: String = ""
)

data class TvBoxConfig(
    val sites: List<SiteConfig>,
    val lives: List<LiveSource>,
    val ads: List<String> = emptyList()
)

data class CategoryItem(
    val id: Int,
    val name: String
)

data class PlayEpisode(
    val name: String,
    val url: String
)

data class PlayRoute(
    val name: String,
    val episodes: List<PlayEpisode>
)

data class VodVersion(
    val id: String,
    val name: String,
    val year: String = "",
    val remarks: String = "",
    val area: String = ""
)

data class VodItem(
    val id: String,
    val typeId: Int,
    val typeName: String,
    val name: String,
    val pic: String,
    val remarks: String,
    val year: String = "",
    val area: String = "",
    val actor: String = "",
    val director: String = "",
    val content: String = "",
    val time: String = "",
    val routes: List<PlayRoute> = emptyList(),
    val versions: List<VodVersion> = emptyList(),
    val routeKeys: List<String> = emptyList()
)

data class FilterFacets(
    val total: Int,
    val genres: Map<String, Int>,
    val areas: Map<String, Int>,
    val years: Map<String, Int>
)

data class HomeSection(
    val key: String,
    val title: String,
    val items: List<VodItem>
)

data class VodPage(
    val page: Int,
    val pageCount: Int,
    val total: Int,
    val categories: List<CategoryItem>,
    val items: List<VodItem>,
    val partial: Boolean = false,
    val sections: List<HomeSection> = emptyList()
)

data class HistoryEntry(
    val siteKey: String,
    val vodId: String,
    val vodName: String,
    val vodPic: String,
    val vodRemarks: String,
    val routeName: String,
    val epIndex: Int,
    val epName: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long
)

data class FavoriteEntry(
    val siteKey: String,
    val vodId: String,
    val vodName: String,
    val vodPic: String,
    val vodRemarks: String,
    val createdAt: Long
)

data class LiveChannel(
    val name: String,
    val group: String,
    val urls: MutableList<String>
)

data class LiveGroup(
    val name: String,
    val channels: List<LiveChannel>
)

data class SuggestItem(
    val title: String,
    val year: String = "",
    val area: String = "",
    val typeName: String = "",
    val pic: String = ""
)
