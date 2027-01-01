# Changelog

## v1.6.0

- Overhaul search relevance: strict Pinyin prefix matching for initials/full Pinyin (fixes `HSH` returning unrelated titles such as 《交换生活的我们2》), exact/prefix/contains ladder ranking, curated classics + live title-index sync so 《黑社会》《黑社会2：以和为贵》 are searchable by `HSH`/`heishehui`, and stale/empty-result cache invalidation.
- Richer autocomplete: `ac=suggest&rich=1` returns title + year/region/type/poster metadata; TV search shows large rich suggestion chips and 3-column poster results.
- Full category filter architecture across 电影 / 电视剧 / 动漫 / 少儿 / 纪录片 / 综艺: 类型 / 地区 / 年份 / 排序 in a mainstream TV-style filter sheet, with editorial tag indexing (`vod_tags`) and hot/new/classic sorts.
- Design refresh for 55-inch TVs: larger typography, bigger buttons/chips/keypad, 5-column home grid, redesigned search layout with spacious keypad, and scaled detail/player/live/library/settings screens.

## v1.5.0

- Redesign category navigation into clean orthogonal filters: pure genres on the left (`全部` + subgenres) paired with compact **Sort (`热门 / 最新 / 经典`)** and **Year (`全部 / 2026 / 2025 / 2024 / 2020-23 / 经典老片`)** cycle pills on the right.
- Add lightweight `title_index` Pinyin catalog (tens of thousands of titles), `ac=suggest` instant Chinese autocomplete strip in `SearchActivity`, automatic Pinyin-to-Chinese upstream search fallback, and curated classic movies/dramas/anime/documentary seeding (`server/classic_seeds.json`).

## v1.4.0

- Rebuild TV Search with a built-in 6×6 A–Z / 0–9 Pinyin initials keypad, 260ms debounced live search (no slow system IME needed), instant clear-input feedback, and separated Recent History (with one-click clear) vs Hot Search rows.
- Add `pinyin_abbr` / `pinyin_full` indexed columns in the companion SQLite aggregator (`server/db.py` & `server/agg.py`) with multi-signal relevance ranking (initials exact/prefix → full Pinyin → title → cast) and fast-path bypass of slow upstream fan-out for millisecond TV search.

## v1.3.0

- Upgrade category and search browsing to **controlled waterfall scrolling**: automatic background prefetch 2 rows ahead with incremental `notifyItemRangeInserted` (zero D-pad focus jump), capped at 10-page (~240-item) memory-safe windows with one-click continue / back-to-top actions.
- Press `BACK` once while scrolled down in the poster grid to jump smoothly back to top and channel tabs.

## v1.2.1

- Unify branding to **阿呆 TV** and externalize personal subscription/deploy defaults via `signing.properties` (`BuildConfig.DEFAULT_CONFIG_URL`).
- Prevent `PlayerActivity` from overwriting existing bookmarks with `0` while still connecting or before resume seek completes.
- Add `onPause`/`onResume` lifecycle handling in `LiveActivity` and tighten drawer/HUD/settings layouts for 720p TV screens.
- Check post-redirect paths in `M3u8AdFilter` and prevent stripped mid-roll `METHOD=NONE` blocks from clobbering active movie AES keys.
- Replace scroll-idle `notifyDataSetChanged()` with `PosterLoader.resumeLoad()` to eliminate D-pad focus jumps on Android 5.1.
- Add boundary focusability on pager buttons and one-click retry on `DetailActivity` load errors.

## v1.2.0

- Add smart `M3u8AdFilter` (enabled by default): `tvbox.json` `ads` domain blocklist + HLS `#EXT-X-DISCONTINUITY` ad-block stripping with proxy URL unwrapping, key preservation, live-stream bypass, and 25% safety fuse.
- Add Settings toggle and JUnit test suite.

## v1.1.0

- Redesign home navigation into 7 primary channels + contextual sub-filter strip for Movie / Drama / Anime.
- Add Home "Continue Watching" strip, poster scrim & compact badges, 30-episode range tabs, and upgraded player HUD (next episode, skip intro, accelerated seek, resolution badge).
- Pause low-priority poster decoding while scrolling.

## v1.0.0

- Initial release for Android 5.1+ (API 21) TV boxes: Kotlin + Media3 1.4.1 (12MB buffer cap, HW/SW decode fallback, auto-failover), custom `RGB_565` 8MB-capped `PosterLoader`, TLS 1.2 compatibility, SQLite history/favorites/search, IPTV Live, and optional Python aggregator/proxy server.
