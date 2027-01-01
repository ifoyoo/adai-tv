# Changelog

## v1.11.0

- Search metadata backfill: `sync.py --enrich-meta` refreshes `vod_sub` aliases / `vod_en` / real `vod_class` for existing vods from upstream via batched `ids=` requests; internal `sync.py --search-report` prints zero/low-hit searches (CLI only, no public endpoint).
- Line health reporting now also carries client `width/height` from the player; server stores it in `line_reports` and uses client-reported resolution as quality fallback when VPS probe has no resolution (e.g. media playlists without master playlist metadata).
- Nightly warm probe limit raised from 30 to 60 hot titles (`tvbox-probe.service`).

## v1.10.0

- P1/P2 resource optimization: Player now has 8s startup and 6s rebuffer watchdogs that auto-switch to the next best route preserving position; buffer tuning keeps the 12MB cap while lowering startup waits (8s min / 20s max / 1s playback buffer / 2s after rebuffer); failover follows server route order instead of hardcoding relay routes.
- Client technical line health reporting: detail responses include `vod_route_keys`; Player reports startup success / timeout / error per route via `ac=line_report` (technical health only, no content popularity scoring); recent client failures demote routes and recent successes give a small tie-break.
- Source pool curation now probes real playback streams per candidate (sample 5 lines): playable ratio, TTFB, first-segment speed and best quality feed the curator score, with new stream metrics printed for selected sources.
- Nightly warm line-probe job: `sync.py --warm-probes` (default 30 hot titles) and `tvbox-probe.timer` (daily 03:15) pre-populate `line_probes` for instant detail ranking.

## v1.9.0

- Resource quality & speed optimization (P0): server now probes playback lines (HLS master `RESOLUTION`/`BANDWIDTH`, TTFB, first-segment speed) into cached `line_probes`; route ordering prefers verified-playable > higher quality (1080P > 4K-on-old-box > 720P) > faster TTFB/speed; failed direct lines promote their relay route; detail routes show quality/speed labels (e.g. `魔都·720P·偏慢`, `红牛·快速`, `中转-聚量`); `TVBOX_MAX_ROUTES` raised from 6 to 10.
- Add 3 line-probe/quality regression tests (server suite now 16 tests).

## v1.8.3

- Unified core copywriting across the app: consistent terms for 播放线路 / 选集 / 跳过片头 / 站点 / 订阅地址 / 界面字号, friendlier empty/error/loading states, no raw exception messages on TV, cleaner pagination labels and filter facet counts with `(数量)`.

## v1.8.2

- UI interaction polish: filter sheet now traps D-pad focus, preserves focus while facet counts refresh, avoids flicker on reopen and restores focus to the filter button/retry button on close.
- Search: phase-2 upstream results preserve scroll position and focused card; single-char/empty states no longer overlap spinner and text; clearing input returns focus to keypad; IME hides when leaving the input.
- Settings: no longer auto-opens the system IME; initial focus lands on a button; selected states shown for decode/aspect/font scale.
- Library: correct clear button label for favorites, initial focus on first card, focus preserved after returning from detail.
- Detail/Player/Live: preserve episode focus when watched markers refresh; more reliable drawer focus timing; live channel selection state updated.
- Adapters skip redundant notifyDataSetChanged to avoid D-pad focus jumps.

## v1.8.1

- Keep the project lean for old TV boxes: remove the non-core monitoring dashboard, public `search_stats` endpoint and anonymous open/play scoring (`ac=hit` / `feedback_score`); hot ranking uses content signals only again.
- Keep core improvements: mainstream home rows, region normalization, real `vod_class` tags + manual overrides, region-diverse "全部" ordering, UI font scale, player auto-next countdown, watched episode markers, internal `search_log` and weekly title-index refresh timer.

## v1.8.0

- Redesign Home into mainstream TV layout: "热门推荐" hero row plus horizontal rows for 电影热榜 / 热播剧 / 动漫精选 / 少儿动画 / 纪录片 / 综艺; server `ac=list` now returns `sections`.
- Region normalization: new `area_codes` column with fallback from source category hints (国漫/日漫 etc.), used by area filters and facet counts.
- Type tags now consume real upstream `vod_class`; add manual override file `server/tag_overrides.json` to fix mis-tagged titles.
- "全部" hot lists diversify regions within each page so anime/movies are not dominated by a single region.
- Add weekly full title-index refresh timer and systemd unit files under `server/systemd/`.
- Settings adds UI font scale 标准 / 大 / 特大; Player adds 5-second auto-next countdown with cancel; Detail marks watched episodes (✓ / ▶).
- Server regression tests expanded to 13 cases.

## v1.7.0

- Search accuracy: store upstream aliases (`vod_sub`), English titles (`vod_en`), `vod_class` and normalize traditional Chinese; search matches aliases/English/pinyin aliases (e.g. `龙城岁月`, `Election`, `lcsy` → 《黑社会》).
- Group dub/edition variants (粤语版/国语版/普通话版...) into one search result; detail page merges variant routes and shows version labels (e.g. 粤语版·线路).
- Instant two-phase search: local SQLite results render immediately while upstream fan-out fills in asynchronously; cancel stale OkHttp calls on new input.
- Filter sheet now shows counts per 类型/地区/年份 and hides empty options (`ac=facets`); search misses/latency are logged internally (`search_log`).
- Add 10 server search/filter regression tests and run them in CI; add `server/requirements.txt`.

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
