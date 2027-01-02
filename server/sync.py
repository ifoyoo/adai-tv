#!/usr/bin/env python3
"""Background incremental sync, targeted category backfill, kids harvester, and DB reconciler."""

import argparse
import concurrent.futures
import gc
import fcntl
import os
import sys
import time
from typing import Dict, List, Optional, Tuple

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import db

LOCK_PATH = os.path.join(db.DATA_DIR, "sync.lock")
MAX_IMG_CACHE_BYTES = 250 * 1024 * 1024


def log(msg: str) -> None:
    ts = time.strftime("%Y-%m-%d %H:%M:%S")
    print(f"[{ts}] {msg}", flush=True)


def fetch_source_class_info(session, source: Dict) -> Tuple[Dict[str, str], Dict[str, List[int]]]:
    """Fetch ac=list once to build type_id -> type_name map and targeted category IDs."""
    data, _ = db.fetch_source_json(session, source["api"], {"ac": "list"}, timeout=(3.0, 6.0))
    type_map: Dict[str, str] = {}
    tids: Dict[str, List[int]] = {"movie": [], "drama": [], "doc": [], "kids": [], "variety": [], "anime": []}
    if not data:
        return type_map, tids
    for c in data.get("class", []):
        tn = str(c.get("type_name") or "").strip()
        tid = c.get("type_id")
        if tid is None or not tn:
            continue
        type_map[str(tid)] = tn
        if not (isinstance(tid, int) or str(tid).isdigit()):
            continue
        tid_i = int(tid)
        if any(k in tn for k in db.JUNK_TYPE_KEYWORDS):
            continue
        if any(k in tn for k in ("纪录", "记录", "纪实")):
            tids["doc"].append(tid_i)
        elif any(k in tn for k in ("少儿", "儿童", "动画片", "动画电影")):
            tids["kids"].append(tid_i)
        elif any(k in tn for k in ("动作片", "喜剧片", "科幻片", "悬疑片", "剧情片", "爱情片", "恐怖片", "战争片", "4K电影")):
            tids["movie"].append(tid_i)
        elif any(k in tn for k in ("国产剧", "大陆剧", "内地剧", "欧美剧", "韩剧", "韩国剧", "香港剧", "港澳剧", "日剧", "日本剧")):
            tids["drama"].append(tid_i)
        elif any(k in tn for k in ("大陆综艺", "日韩综艺", "港台综艺", "欧美综艺")):
            tids["variety"].append(tid_i)
        elif any(k in tn for k in ("中国动漫", "国产动漫", "日本动漫", "日韩动漫", "欧美动漫")):
            tids["anime"].append(tid_i)
    return type_map, tids


def fetch_pages_for_source(
    session,
    source: Dict,
    extra_params: Dict,
    max_pages: int,
    force_kids: bool = False,
    type_map: Optional[Dict[str, str]] = None,
) -> Tuple[str, int, int, int]:
    conn = db.connect_db()
    ok_pages = 0
    total_saved = 0
    total_raw = 0
    try:
        for pg in range(1, max_pages + 1):
            params = {"ac": "detail", "pg": pg}
            params.update(extra_params)
            data, latency_ms = db.fetch_source_json(session, source["api"], params, timeout=(3.0, 8.0))
            if not data or not isinstance(data.get("list"), list):
                with conn:
                    db.record_source_fail(conn, source["key"])
                break
            with conn:
                db.record_source_ok(conn, source["key"], latency_ms)
            lst = data["list"]
            if not lst:
                break
            ok_pages += 1
            total_raw += len(lst)
            ids = db.upsert_items(
                conn, source, lst, force_kids=force_kids, allow_unclassified=False, type_map=type_map
            )
            total_saved += len(ids)

            try:
                pc = int(data.get("pagecount") or 0)
            except Exception:
                pc = 0
            if pc and pg >= pc:
                break
            time.sleep(0.06)
    finally:
        conn.close()
    return source["key"], ok_pages, total_raw, total_saved


def run_reconcile() -> None:
    conn = db.connect_db()
    try:
        merged, total = db.reconcile_db(conn)
        db.sync_vods_to_title_index(conn)
        db.backfill_vod_tags(conn)
        db.backfill_core_titles(conn)
        db.backfill_area_codes(conn)
        log(f"Reconcile done: merged_rogues={merged}, scored_vods={total}")
    finally:
        conn.close()


def run_incremental(max_pages: int = 4, hours: int = 24) -> None:
    t0 = time.monotonic()
    sources = db.load_sources()
    conn = db.connect_db()
    health = db.get_source_health_map(conn)
    conn.close()
    now = int(time.time())

    active = [s for s in sources if health.get(s["key"], {}).get("cooldown_until", 0) <= now]
    if not active:
        active = sources

    session = db.make_http_session(pool_size=24)
    log(f"Incremental sync starting: {len(active)} active sources, h={hours}, max_pages={max_pages}")

    with concurrent.futures.ThreadPoolExecutor(max_workers=6) as ex:
        futs = [
            ex.submit(fetch_pages_for_source, session, s, {"h": hours}, max_pages, False)
            for s in active
        ]
        for s in active[:4]:
            extra = s.get("extra_tids") or {}
            for tid in extra.get("kids", [])[:1]:
                futs.append(ex.submit(fetch_pages_for_source, session, s, {"t": tid, "h": 72}, 2, False))
            for tid in extra.get("doc", [])[:1]:
                futs.append(ex.submit(fetch_pages_for_source, session, s, {"t": tid, "h": 72}, 2, False))

        total_saved = 0
        for f in concurrent.futures.as_completed(futs):
            try:
                key, ok_pg, raw_n, saved_n = f.result()
                total_saved += saved_n
            except Exception as e:
                log(f"  worker error: {e}")

    session.close()
    run_reconcile()
    log(f"Incremental sync done in {time.monotonic() - t0:.1f}s, saved={total_saved}")


def run_kids_harvest(pages_per_kw: int = 1) -> None:
    t0 = time.monotonic()
    sources = db.load_sources()
    keywords = db.load_kids_keywords()
    session = db.make_http_session(pool_size=24)

    # 1. Dedicated 少儿动漫 category on juliang (and similar)
    log("Kids harvest phase 1: dedicated kids categories")
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex:
        futs = []
        for s in sources:
            if s["key"] == "juliang":
                # 305=少儿动漫 (pure kids), 116=动画片, 306=动画电影 (classified cleanly by db.classify_item!)
                futs.append(ex.submit(fetch_pages_for_source, session, s, {"t": 305}, 12, True))
                futs.append(ex.submit(fetch_pages_for_source, session, s, {"t": 116}, 10, False))
                futs.append(ex.submit(fetch_pages_for_source, session, s, {"t": 306}, 8, False))
        for f in concurrent.futures.as_completed(futs):
            try:
                key, ok_pg, raw_n, saved_n = f.result()
                log(f"  kids-cat [{key}] pages={ok_pg} raw={raw_n} saved={saved_n}")
            except Exception as e:
                log(f"  kids-cat error: {e}")

    # 2. Keyword harvest across top 6 fastest sources (only truly animated/kids items pass!)
    top_sources = sources[:6]
    log(f"Kids harvest phase 2: {len(keywords)} keywords x {len(top_sources)} sources")

    def harvest_source(src: Dict) -> Tuple[str, int]:
        conn = db.connect_db()
        saved = 0
        try:
            for kw in keywords:
                for pg in range(1, pages_per_kw + 1):
                    data, latency_ms = db.fetch_source_json(
                        session, src["api"], {"ac": "detail", "wd": kw, "pg": pg}, timeout=(3.0, 7.0)
                    )
                    if not data or not isinstance(data.get("list"), list):
                        break
                    with conn:
                        db.record_source_ok(conn, src["key"], latency_ms)
                    lst = data["list"]
                    if not lst:
                        break
                    ids = db.upsert_items(conn, src, lst, force_kids=True, allow_unclassified=False)
                    saved += len(ids)
                time.sleep(0.04)
        finally:
            conn.close()
        return src["key"], saved

    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex:
        for key, saved in ex.map(harvest_source, top_sources):
            log(f"  kids-kw [{key}] saved={saved}")

    session.close()
    run_reconcile()
    log(f"Kids harvest done in {time.monotonic() - t0:.1f}s")


def run_classics_harvest() -> None:
    """Harvest curated classic movies, dramas, anime, kids & documentaries across top sources."""
    t0 = time.monotonic()
    sources = db.load_sources()[:6]
    seeds = db.load_classic_seeds()
    session = db.make_http_session(pool_size=24)
    log(f"Classics harvest starting: {len(seeds)} seeds x {len(sources)} sources")

    def harvest_source(src: Dict) -> Tuple[str, int]:
        conn = db.connect_db()
        saved = 0
        try:
            for kw in seeds:
                norm_kw = db.normalize_title(kw)
                data, latency_ms = db.fetch_source_json(
                    session, src["api"], {"ac": "detail", "wd": kw, "pg": 1}, timeout=(2.5, 6.0)
                )
                if not data or not isinstance(data.get("list"), list):
                    continue
                with conn:
                    db.record_source_ok(conn, src["key"], latency_ms)
                # Filter out unrelated items returned by sources that ignore wd
                matched = []
                for item in data["list"]:
                    vn = str(item.get("vod_name") or "")
                    if kw in vn or (norm_kw and norm_kw in db.normalize_title(vn)):
                        matched.append(item)
                if matched:
                    ids = db.upsert_items(conn, src, matched[:8], force_kids=False, allow_unclassified=False)
                    saved += len(ids)
                time.sleep(0.03)
        finally:
            conn.close()
        return src["key"], saved

    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex:
        for key, saved in ex.map(harvest_source, sources):
            log(f"  classics [{key}] saved={saved}")

    session.close()
    run_reconcile()
    log(f"Classics harvest done in {time.monotonic() - t0:.1f}s")


def run_index_titles(max_pages_per_source: int = 1200) -> None:
    """Fast metadata-only (ac=list) crawl to populate 50k-100k clean titles into title_index."""
    t0 = time.monotonic()
    sources = db.load_sources()
    # Pick the 4 fastest broad sources (lowest avg latency or top priority).
    # Two was too narrow: hot classics like 《黑社会》 were missing from autocomplete.
    conn = db.connect_db()
    health = db.get_source_health_map(conn)
    db.seed_title_index(conn)
    db.sync_vods_to_title_index(conn)
    conn.close()

    ranked_sources = sorted(
        sources,
        key=lambda s: (health.get(s["key"], {}).get("avg_latency_ms", 999), s["priority"]),
    )[:4]
    session = db.make_http_session(pool_size=24)
    log(f"Title index sweep starting: {[s['key'] for s in ranked_sources]}, max_pages={max_pages_per_source}")

    def sweep_source(src: Dict) -> Tuple[str, int, int]:
        pages_ok = 0
        total_indexed = 0
        batch: List[Tuple[str, str, int]] = []
        conn_w = db.connect_db()

        def fetch_one(pg: int):
            data, _ = db.fetch_source_json(
                session, src["api"], {"ac": "list", "pg": pg}, timeout=(2.5, 6.0)
            )
            return pg, data

        try:
            # First page to check actual pagecount
            _, d1 = fetch_one(1)
            if not d1 or not isinstance(d1.get("list"), list):
                return src["key"], 0, 0
            try:
                pc = int(d1.get("pagecount") or max_pages_per_source)
            except Exception:
                pc = max_pages_per_source
            limit_pg = min(pc, max_pages_per_source)
            for item in d1["list"]:
                batch.append((str(item.get("vod_name") or ""), str(item.get("type_name") or ""), 1))
            pages_ok += 1

            # Concurrent chunked fetch to stay polite yet finish ~1200 pages in ~40s
            chunk = 40
            with concurrent.futures.ThreadPoolExecutor(max_workers=6) as ex:
                for start_pg in range(2, limit_pg + 1, chunk):
                    end_pg = min(limit_pg, start_pg + chunk - 1)
                    for _, d in ex.map(fetch_one, range(start_pg, end_pg + 1)):
                        if not d or not isinstance(d.get("list"), list):
                            continue
                        pages_ok += 1
                        for item in d["list"]:
                            batch.append((str(item.get("vod_name") or ""), str(item.get("type_name") or ""), 1))
                    if len(batch) >= 800:
                        total_indexed += db.upsert_title_index(conn_w, batch)
                        batch.clear()
                    if pages_ok % 400 < chunk:
                        log(f"  index [{src['key']}] progress={pages_ok}/{limit_pg} indexed={total_indexed}")
            if batch:
                total_indexed += db.upsert_title_index(conn_w, batch)
        finally:
            conn_w.close()
        return src["key"], pages_ok, total_indexed

    for src in ranked_sources:
        k, pgs, n = sweep_source(src)
        log(f"  index [{k}] finished pages={pgs} indexed={n}")

    conn = db.connect_db()
    try:
        db.sync_vods_to_title_index(conn)
        tot = conn.execute("SELECT COUNT(*) FROM title_index").fetchone()[0]
    finally:
        conn.close()
    session.close()
    log(f"Title index sweep done in {time.monotonic() - t0:.1f}s, title_index total={tot}")


def run_init(general_pages: int = 12) -> None:
    t0 = time.monotonic()
    sources = db.load_sources()
    session = db.make_http_session(pool_size=24)

    # Fetch class maps once for all 12 sources
    log(f"Init backfill phase 0: loading class maps for {len(sources)} sources")
    class_info: Dict[str, Tuple[Dict[str, str], Dict[str, List[int]]]] = {}
    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as ex:
        fmap = {ex.submit(fetch_source_class_info, session, s): s["key"] for s in sources}
        for f in concurrent.futures.as_completed(fmap):
            k = fmap[f]
            try:
                class_info[k] = f.result()
            except Exception:
                class_info[k] = ({}, {})

    log(f"Init backfill phase 1: {len(sources)} sources x {general_pages} recent pages")
    with concurrent.futures.ThreadPoolExecutor(max_workers=6) as ex:
        futs = [
            ex.submit(fetch_pages_for_source, session, s, {}, general_pages, False, class_info[s["key"]][0])
            for s in sources
        ]
        for f in concurrent.futures.as_completed(futs):
            try:
                key, ok_pg, raw_n, saved_n = f.result()
                log(f"  general [{key}] pages={ok_pg} raw={raw_n} saved={saved_n}")
            except Exception as e:
                log(f"  general error: {e}")

    log("Init backfill phase 2: targeted real-movie, drama, doc, anime & variety enrichment")
    with concurrent.futures.ThreadPoolExecutor(max_workers=6) as ex:
        futs = []
        for s in sources[:8]:
            tmap, tids = class_info.get(s["key"], ({}, {}))
            # Real live-action movie subgenres (动作/喜剧/科幻/悬疑/剧情/爱情/恐怖/战争/4K)
            for tid in tids.get("movie", [])[:6]:
                futs.append(ex.submit(fetch_pages_for_source, session, s, {"t": tid}, 4, False, tmap))
            # Real TV drama subgenres
            for tid in tids.get("drama", [])[:4]:
                futs.append(ex.submit(fetch_pages_for_source, session, s, {"t": tid}, 3, False, tmap))
            # Documentaries
            for tid in tids.get("doc", [])[:2]:
                futs.append(ex.submit(fetch_pages_for_source, session, s, {"t": tid}, 4, False, tmap))
            # Variety
            for tid in tids.get("variety", [])[:2]:
                futs.append(ex.submit(fetch_pages_for_source, session, s, {"t": tid}, 3, False, tmap))
            # Anime
            for tid in tids.get("anime", [])[:2]:
                futs.append(ex.submit(fetch_pages_for_source, session, s, {"t": tid}, 3, False, tmap))

        done_tasks = 0
        total_saved = 0
        for f in concurrent.futures.as_completed(futs):
            try:
                _, _, _, saved_n = f.result()
                total_saved += saved_n
                done_tasks += 1
            except Exception as e:
                log(f"  enrich error: {e}")
        log(f"  enrich completed: tasks={done_tasks}, total_upserts={total_saved}")

    session.close()
    run_kids_harvest(pages_per_kw=1)
    print_stats()
    log(f"Init backfill completed in {time.monotonic() - t0:.1f}s")


def prune_img_cache(max_bytes: int = MAX_IMG_CACHE_BYTES) -> None:
    if not os.path.isdir(db.IMG_CACHE_DIR):
        return
    entries = []
    total = 0
    for root, _, files in os.walk(db.IMG_CACHE_DIR):
        for fn in files:
            path = os.path.join(root, fn)
            try:
                st = os.stat(path)
                total += st.st_size
                entries.append((st.st_mtime, st.st_size, path))
            except OSError:
                pass
    if total <= max_bytes:
        return
    entries.sort()
    removed = 0
    target = int(max_bytes * 0.8)
    for _, sz, path in entries:
        if total <= target:
            break
        try:
            os.remove(path)
            total -= sz
            removed += 1
        except OSError:
            pass
    log(f"Image cache pruned {removed} files, remaining {total / 1048576:.1f}MB")


def print_stats() -> None:
    conn = db.connect_db()
    try:
        tot = conn.execute("SELECT COUNT(*) FROM vods").fetchone()[0]
        src_tot = conn.execute("SELECT COUNT(*) FROM vod_sources").fetchone()[0]
        kids = conn.execute("SELECT COUNT(*) FROM vods WHERE is_kids = 1").fetchone()[0]
        tidx = conn.execute("SELECT COUNT(*) FROM title_index").fetchone()[0]
        cats = conn.execute("SELECT cat_id, COUNT(*) FROM vods GROUP BY cat_id ORDER BY cat_id").fetchall()
        cat_str = ", ".join(f"{db.CAT_NAME_MAP.get(r[0], r[0])}={r[1]}" for r in cats)
        log(f"DB Stats: total_vods={tot}, total_routes={src_tot}, title_index={tidx}, kids(t=1)={kids} | {cat_str}")
    finally:
        conn.close()


def _merge_match(target_norm: str, target_year: str, item: Dict) -> bool:
    """Strict title / alias matching for cross-source backfill; never merge unrelated titles."""
    name = str(item.get("vod_name") or "").strip()
    if not name:
        return False
    rd = item.get("vod_year")
    ry = str(rd or "").strip()[:4]
    ty = str(target_year or "").strip()[:4]
    if ty.isdigit() and ry.isdigit() and abs(int(ty) - int(ry)) > 1:
        return False
    if db.normalize_title(name) == target_norm:
        return True
    for alias, norm, _, _ in db.split_aliases(
        str(item.get("vod_sub") or ""), str(item.get("vod_en") or ""), name
    ):
        if norm == target_norm:
            return True
    return False


def run_merge_sources(limit: int = 300, workers: int = 4, wanted_sources: int = 2) -> None:
    """Resumable multi-source backfill: find alternate playable sources for single-source vods."""
    t0 = time.monotonic()
    all_sources = db.load_sources()
    env_only = os.environ.get("TVBOX_MERGE_SOURCES", "").strip()
    if env_only:
        allow = [k.strip() for k in env_only.split(",") if k.strip()]
        src_map = {s["key"]: s for s in all_sources if s["key"] in allow}
        search_sources = [src_map[k] for k in allow if k in src_map]
    else:
        # Verified search-capable sources first; others are fallback candidates only if configured.
        allow = ["juliang", "hongniu", "jinying", "baofeng", "jisu", "youzhi", "guangsu"]
        search_sources = [s for s in all_sources if s["key"] in allow]
    if not search_sources:
        log("Merge sources: no search sources configured")
        return

    conn = db.connect_db()
    try:
        rows = conn.execute(
            """
            SELECT v.id, v.vod_name, v.norm_title, v.core_title, v.cat_id, v.vod_year,
                   v.source_count, vs.source_key AS cur_source
            FROM vods v
            JOIN vod_sources vs ON vs.vod_id = v.id
            LEFT JOIN merge_state ms ON ms.vod_id = v.id
            WHERE v.source_count = 1 AND ms.vod_id IS NULL AND v.vod_name != ''
            ORDER BY
                CASE WHEN v.vod_year BETWEEN '2016' AND '2025' THEN 0 ELSE 1 END,
                v.hot_score DESC, v.source_count DESC, v.id
            LIMIT ?
            """,
            (max(1, limit),),
        ).fetchall()
    finally:
        conn.close()
    if not rows:
        log("Merge sources: no unchecked single-source vods left")
        return
    log(f"Merge sources start: targets={len(rows)} limit={limit} workers={workers} sources={[s['key'] for s in search_sources]}")

    def process(row):
        target_id = row["id"]
        target_norm = row["norm_title"] or db.normalize_title(row["vod_name"])
        target_year = row["vod_year"] or ""
        cur_source = row["cur_source"]
        matched = 0
        tried = 0
        for src in search_sources:
            if src["key"] == cur_source:
                continue
            tried += 1
            session = db.make_http_session(pool_size=2)
            try:
                data, latency = db.fetch_source_json(
                    session, src["api"], {"ac": "detail", "wd": row["vod_name"], "pg": 1}, timeout=(2.0, 4.0)
                )
            except Exception:
                data = None
            finally:
                try:
                    session.close()
                except Exception:
                    pass
            if not data or not isinstance(data.get("list"), list):
                continue
            matched_items = []
            for item in data["list"]:
                if not isinstance(item, dict):
                    continue
                if not _merge_match(target_norm, target_year, item):
                    continue
                try:
                    cls = db.classify_item(
                        type_name=str(item.get("type_name") or ""),
                        vod_name=str(item.get("vod_name") or ""),
                        vod_class=str(item.get("vod_class") or ""),
                        vod_remarks=str(item.get("vod_remarks") or ""),
                        episode_count=1, force_kids=False, allow_unclassified=False,
                    )
                except Exception:
                    cls = None
                if not cls:
                    continue
                if db._media_group(cls[0]) != db._media_group(row["cat_id"]):
                    continue
                matched_items.append(item)
            if not matched_items:
                continue
            # Only add strict matches; upsert merges them into the target by normalize_title + media group.
            conn2 = db.connect_db()
            try:
                sess2 = db.make_http_session(pool_size=2)
                try:
                    tmap, _ = fetch_source_class_info(sess2, src)
                except Exception:
                    tmap = {}
                finally:
                    try:
                        sess2.close()
                    except Exception:
                        pass
                try:
                    db.upsert_items(conn2, src, matched_items[:3], force_kids=False, allow_unclassified=False, type_map=tmap)
                    matched += 1
                except Exception:
                    pass
            finally:
                conn2.close()
            if matched >= wanted_sources:
                break

        conn2 = db.connect_db()
        try:
            with conn2:
                conn2.execute(
                    "INSERT INTO merge_state(vod_id, matched, status, updated_at) VALUES(?, ?, ?, ?) "
                    "ON CONFLICT(vod_id) DO UPDATE SET matched=excluded.matched, status=excluded.status, updated_at=excluded.updated_at",
                    (target_id, matched, f"tried={tried}", int(time.time())),
                )
        finally:
            conn2.close()
        return target_id, matched

    done = 0
    matched_total = 0
    with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, workers)) as ex:
        futs = [ex.submit(process, r) for r in rows]
        for f in concurrent.futures.as_completed(futs):
            done += 1
            try:
                _, m = f.result()
                matched_total += int(m or 0)
            except Exception:
                pass
            if done % 30 == 0:
                log(f"  merge progress {done}/{len(rows)} matched_sources={matched_total}")
            if done % 10 == 0:
                gc.collect()
    log(f"Merge sources done: targets={len(rows)} matched_sources={matched_total} elapsed={time.monotonic() - t0:.1f}s")
    run_reconcile()


def run_grow(target: int = 15000, max_pages: int = 80, sleep_sec: float = 0.2, skip_pages: int = 40) -> None:
    """Controlled, resumable, low-concurrency historical page crawl until the local vod count reaches target."""
    t0 = time.monotonic()
    sources = db.load_sources()
    only = os.environ.get("TVBOX_GROW_SOURCES", "").strip()
    if only:
        allowed = {k.strip() for k in only.split(",") if k.strip()}
        sources = [s for s in sources if s.get("key") in allowed]
    if not sources:
        log("Grow: no sources configured")
        return
    conn = db.connect_db()
    session = db.make_http_session(pool_size=4)
    type_cache = {}
    try:
        current = conn.execute("SELECT COUNT(*) FROM vods").fetchone()[0]
        log(f"Grow start: current_vods={current} target={target} max_pages={max_pages} sleep={sleep_sec}")
        if current >= target:
            log("Grow: target already reached, nothing to do")
            return
        states = {}
        zero_streak = {}
        for s in sources:
            row = conn.execute(
                "SELECT next_page FROM backfill_state WHERE source_key = ? AND scope = 'general'",
                (s["key"],),
            ).fetchone()
            states[s["key"]] = int(row["next_page"]) if row else 1

        pages_done = 0
        saved_total = 0
        while pages_done < max_pages and current < target:
            progressed = False
            for src in sources:
                if pages_done >= max_pages or current >= target:
                    break
                key = src["key"]
                pg = states.get(key, 1)
                if pg <= 0:
                    continue
                if key not in type_cache:
                    try:
                        tmap, _ = fetch_source_class_info(session, src)
                    except Exception:
                        tmap = {}
                    type_cache[key] = tmap
                data, latency_ms = db.fetch_source_json(
                    session, src["api"], {"ac": "detail", "pg": pg}, timeout=(3.0, 8.0)
                )
                if not data or not isinstance(data.get("list"), list):
                    with conn:
                        db.record_source_fail(conn, key)
                    log(f"  grow [{key}] pg={pg} fetch_failed, skip")
                    continue
                lst = data["list"]
                with conn:
                    db.record_source_ok(conn, key, latency_ms)
                try:
                    pc = int(data.get("pagecount") or 0)
                except Exception:
                    pc = 0
                if not lst:
                    states[key] = 0
                    with conn:
                        conn.execute(
                            "INSERT INTO backfill_state(source_key, scope, next_page, updated_at) VALUES(?, 'general', 0, ?) "
                            "ON CONFLICT(source_key, scope) DO UPDATE SET next_page=0, updated_at=excluded.updated_at",
                            (key, int(time.time())),
                        )
                    log(f"  grow [{key}] exhausted at pg={pg}")
                    continue
                next_pg = pg + 1
                if pc and pg >= pc:
                    next_pg = 0
                with conn:
                    saved_ids = db.upsert_items(
                        conn, src, lst, force_kids=False, allow_unclassified=False, type_map=type_cache[key]
                    )
                    conn.execute(
                        "INSERT INTO backfill_state(source_key, scope, next_page, updated_at) VALUES(?, 'general', ?, ?) "
                        "ON CONFLICT(source_key, scope) DO UPDATE SET next_page=excluded.next_page, updated_at=excluded.updated_at",
                        (key, next_pg, int(time.time())),
                    )
                pages_done += 1
                progressed = True
                saved_total += len(saved_ids)
                prev_count = current
                current = conn.execute("SELECT COUNT(*) FROM vods").fetchone()[0]
                new_added = current - prev_count
                states[key] = next_pg
                if next_pg > 0 and new_added <= 0:
                    zero_streak[key] = zero_streak.get(key, 0) + 1
                else:
                    zero_streak[key] = 0
                log(f"  grow page {pages_done}/{max_pages} vods={current} [{key}] pg={pg} raw={len(lst)} saved={len(saved_ids)} new={new_added} next={next_pg}")
                if next_pg > 0 and zero_streak.get(key, 0) >= 5 and skip_pages > 0:
                    skip_to = next_pg + skip_pages
                    zero_streak[key] = 0
                    with conn:
                        conn.execute(
                            "UPDATE backfill_state SET next_page = ?, updated_at = ? WHERE source_key = ? AND scope = 'general'",
                            (skip_to, int(time.time()), key),
                        )
                    states[key] = skip_to
                    log(f"  grow [{key}] 连续 5 页无新增，跳过无新区间 {next_pg}->{skip_to}")
                if pages_done % 10 == 0:
                    gc.collect()
                if sleep_sec > 0:
                    time.sleep(sleep_sec)
                if current >= target:
                    break
            if not progressed:
                if all(v <= 0 for v in states.values()):
                    log("Grow: all sources exhausted")
                else:
                    log("Grow: no source succeeded this round, stopping for now")
                break
        current = conn.execute("SELECT COUNT(*) FROM vods").fetchone()[0]
        log(f"Grow done: vods={current} target={target} pages={pages_done} saved_total={saved_total} elapsed={time.monotonic() - t0:.1f}s")
    finally:
        conn.close()
        try:
            session.close()
        except Exception:
            pass
    run_reconcile()


def run_enrich_meta(limit: int = 0, batch_size: int = 20, workers: int = 4) -> None:
    """Backfill aliases / English title / real vod_class for existing vods from their upstream sources."""
    t0 = time.monotonic()
    sources = {s["key"]: s for s in db.load_sources()}
    conn = db.connect_db()
    try:
        rows = conn.execute(
            """
            SELECT v.id, vs.source_key, vs.remote_vod_id
            FROM vods v JOIN vod_sources vs ON vs.vod_id = v.id
            WHERE (COALESCE(v.vod_sub,'') = '' OR COALESCE(v.vod_class,'') = '' OR COALESCE(v.vod_en,'') = '')
              AND vs.remote_vod_id != ''
            ORDER BY v.hot_score DESC, v.id, vs.source_priority
            """
        ).fetchall()
    finally:
        conn.close()
    per_src = {}
    seen_vids = set()
    for r in rows:
        vid = r["id"]
        if limit and len(seen_vids) >= limit and vid not in seen_vids:
            continue
        seen_vids.add(vid)
        src = sources.get(r["source_key"])
        remote = str(r["remote_vod_id"] or "").strip()
        if not src or not remote:
            continue
        m = per_src.setdefault(r["source_key"], {})
        if remote not in m:
            m[remote] = vid
    tasks = []
    for key, mapping in per_src.items():
        src = sources.get(key)
        if not src:
            continue
        ids = list(mapping.keys())
        for i in range(0, len(ids), batch_size):
            tasks.append((src, ids[i:i + batch_size]))
    log(f"Enrich meta: vods={len(seen_vids)} sources={len(per_src)} batches={len(tasks)}")

    def process(task):
        src, ids = task
        session = db.make_http_session(pool_size=2)
        try:
            data, _ = db.fetch_source_json(
                session, src["api"], {"ac": "detail", "ids": ",".join(ids)}, timeout=(2.5, 6.0)
            )
        except Exception:
            data = None
        finally:
            try:
                session.close()
            except Exception:
                pass
        if not data or not isinstance(data.get("list"), list) or not data["list"]:
            return 0
        items = [x for x in data["list"] if isinstance(x, dict) and x.get("vod_name")]
        if not items:
            return 0
        conn2 = db.connect_db()
        try:
            return len(db.upsert_items(conn2, src, items, force_kids=False, allow_unclassified=True))
        except Exception:
            return 0
        finally:
            conn2.close()

    done = 0
    updated = 0
    with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, workers)) as ex:
        futs = [ex.submit(process, t) for t in tasks]
        for f in concurrent.futures.as_completed(futs):
            done += 1
            try:
                updated += int(f.result() or 0)
            except Exception:
                pass
            if done % 50 == 0:
                log(f"  enrich progress {done}/{len(tasks)} updated={updated}")
    log(f"Enrich meta done: batches={done} updated_rows={updated} elapsed={time.monotonic() - t0:.1f}s")
    run_reconcile()


def print_search_report(limit: int = 30) -> None:
    """Internal-only CLI report for zero/low hit searches (no web dashboard)."""
    conn = db.connect_db()
    try:
        zero = conn.execute(
            "SELECT keyword, COUNT(*) AS n, MAX(ts) AS t FROM search_log WHERE total_hits = 0 "
            "GROUP BY keyword ORDER BY n DESC, t DESC LIMIT ?", (limit,)
        ).fetchall()
        low = conn.execute(
            "SELECT keyword, COUNT(*) AS n, MIN(total_hits) AS m, MAX(ts) AS t FROM search_log "
            "WHERE total_hits BETWEEN 1 AND 3 GROUP BY keyword ORDER BY n DESC, t DESC LIMIT ?", (limit,)
        ).fetchall()
        total = conn.execute("SELECT COUNT(*) FROM search_log").fetchone()[0]
    finally:
        conn.close()
    print(f"search_log total={total}")
    print("--- zero-hit searches ---")
    for r in zero:
        print(f"  {r['keyword']}  x{r['n']}  last={time.strftime('%m-%d %H:%M', time.localtime(r['t']))}")
    print("--- low-hit searches (1-3) ---")
    for r in low:
        print(f"  {r['keyword']}  x{r['n']}  min={r['m']}  last={time.strftime('%m-%d %H:%M', time.localtime(r['t']))}")


def run_warm_probes(limit: int = 30) -> None:
    """Nightly pre-warm of cached line probes for the hottest titles."""
    import agg
    conn = db.connect_db()
    try:
        rows = conn.execute(
            "SELECT id FROM vods WHERE vod_pic != '' AND source_count >= 3 "
            "ORDER BY hot_score DESC, source_count DESC, vod_time DESC LIMIT ?",
            (limit,),
        ).fetchall()
    finally:
        conn.close()
    futs = []
    t0 = time.monotonic()
    for r in rows:
        conn = db.connect_db()
        try:
            srs = conn.execute(
                "SELECT source_key, vod_play_url FROM vod_sources WHERE vod_id = ?", (r["id"],)
            ).fetchall()
        finally:
            conn.close()
        for sr in srs:
            fu = agg.first_episode_url(sr["vod_play_url"])
            if fu and fu.startswith("http"):
                fut = agg._schedule_line_probe(r["id"], sr["source_key"], fu)
                if fut is not None:
                    futs.append(fut)
    if futs:
        done, not_done = concurrent.futures.wait(futs, timeout=600)
        log(f"Warm line probes: titles={len(rows)} submitted={len(futs)} done={len(done)} pending={len(not_done)} in {time.monotonic() - t0:.1f}s")
    else:
        log("Warm line probes: nothing scheduled")


def main() -> None:
    parser = argparse.ArgumentParser(description="TVBox SQLite background sync")
    parser.add_argument("--init", action="store_true", help="Initial multi-page backfill + kids harvest")
    parser.add_argument("--rebuild", action="store_true", help="Wipe & rebuild DB from scratch with latest rules")
    parser.add_argument("--incremental", action="store_true", help="Incremental recent updates sync")
    parser.add_argument("--kids", action="store_true", help="Harvest kids cartoons into t=1")
    parser.add_argument("--classics", action="store_true", help="Harvest curated classic titles across all categories")
    parser.add_argument("--index-titles", action="store_true", help="Sweep ac=list metadata into lightweight title_index")
    parser.add_argument("--index-pages", type=int, default=1200, help="Max ac=list pages per source for --index-titles")
    parser.add_argument("--reconcile", action="store_true", help="Run majority-consensus DB reconciler only")
    parser.add_argument("--prune-cache", action="store_true", help="Prune image cache directory")
    parser.add_argument("--warm-probes", action="store_true", help="Pre-warm playback line probes for hot titles")
    parser.add_argument("--warm-limit", type=int, default=30, help="Number of hot titles for --warm-probes")
    parser.add_argument("--enrich-meta", action="store_true", help="Backfill aliases / vod_class from upstream sources")
    parser.add_argument("--enrich-limit", type=int, default=0, help="Max vods for --enrich-meta (0 = all missing)")
    parser.add_argument("--enrich-batch", type=int, default=20, help="Batch size of upstream ids for --enrich-meta")
    parser.add_argument("--enrich-workers", type=int, default=4, help="Workers for --enrich-meta")
    parser.add_argument("--search-report", action="store_true", help="Print internal zero/low-hit search report")
    parser.add_argument("--grow", action="store_true", help="Controlled resumable historical page crawl")
    parser.add_argument("--grow-target", type=int, default=15000, help="Target local vod count for --grow")
    parser.add_argument("--grow-pages", type=int, default=80, help="Max pages per --grow run")
    parser.add_argument("--grow-sleep", type=float, default=0.2, help="Sleep seconds between pages for --grow")
    parser.add_argument("--grow-skip", type=int, default=40, help="Skip pages after 5 consecutive zero-new pages for --grow")
    parser.add_argument("--merge-sources", action="store_true", help="Backfill alternate sources for single-source vods")
    parser.add_argument("--merge-limit", type=int, default=300, help="Max single-source vods per --merge-sources run")
    parser.add_argument("--merge-workers", type=int, default=4, help="Workers for --merge-sources")
    parser.add_argument("--stats", action="store_true", help="Print DB stats")
    parser.add_argument("--pages", type=int, default=12, help="Pages per source for --init")
    args = parser.parse_args()

    os.makedirs(db.DATA_DIR, exist_ok=True)
    if args.rebuild:
        for ext in ("", "-wal", "-shm"):
            p = db.DB_PATH + ext
            if os.path.exists(p):
                os.remove(p)
        log("Old DB removed for clean rebuild.")

    db.init_db()

    if args.stats and not (
        args.init or args.rebuild or args.incremental or args.kids
        or args.classics or args.index_titles or args.reconcile or args.prune_cache or args.warm_probes
        or args.enrich_meta or args.search_report or args.grow or args.merge_sources
    ):
        print_stats()
        return

    lock_fd = open(LOCK_PATH, "w")
    try:
        fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        log("Another sync.py instance is already running, exiting.")
        return

    try:
        if args.init or args.rebuild:
            run_init(general_pages=args.pages)
        if args.incremental:
            run_incremental()
            print_stats()
        if args.kids and not (args.init or args.rebuild):
            run_kids_harvest()
            print_stats()
        if args.classics:
            run_classics_harvest()
            print_stats()
        if args.index_titles:
            run_index_titles(max_pages_per_source=args.index_pages)
            print_stats()
        if args.reconcile:
            run_reconcile()
            print_stats()
        if args.prune_cache:
            prune_img_cache()
        if args.warm_probes:
            run_warm_probes(limit=args.warm_limit)
        if args.enrich_meta:
            run_enrich_meta(limit=args.enrich_limit, batch_size=args.enrich_batch, workers=args.enrich_workers)
        if args.search_report:
            print_search_report()
        if args.grow:
            run_grow(target=args.grow_target, max_pages=args.grow_pages, sleep_sec=args.grow_sleep,
                     skip_pages=args.grow_skip)
        if args.merge_sources:
            run_merge_sources(limit=args.merge_limit, workers=args.merge_workers)
    finally:
        fcntl.flock(lock_fd, fcntl.LOCK_UN)
        lock_fd.close()


if __name__ == "__main__":
    main()
