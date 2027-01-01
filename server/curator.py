#!/usr/bin/env python3
"""Weekly source health check, mirror deduplication, relay probing, and safe curation."""

import argparse
import concurrent.futures
import datetime
import json
import os
import sys
import time
import urllib.parse
from typing import Dict, List, Optional

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import db

POOL_PATH = os.environ.get("TVBOX_POOL_PATH", os.path.join(db.APP_DIR, "sources_pool.json"))
KEEP_MAX = int(os.environ.get("TVBOX_CURATE_KEEP", "12"))
MIN_PASS = 5
MIN_RELAY = 2
MAX_STALE_DAYS = 14


def log(msg: str) -> None:
    ts = time.strftime("%Y-%m-%d %H:%M:%S")
    print(f"[{ts}] {msg}", flush=True)


def parse_vod_date(s: str) -> Optional[datetime.date]:
    s = str(s or "").strip()
    if len(s) >= 10:
        try:
            return datetime.date.fromisoformat(s[:10])
        except ValueError:
            pass
    return None


def probe_relay_playable(session, m3u8_url: str) -> bool:
    """Verify VPS can fetch BOTH the m3u8 playlist AND at least 16KB of its first media segment."""
    try:
        try:
            r1 = session.get(m3u8_url, timeout=(3.5, 7.0), allow_redirects=True)
        except Exception:
            r1 = session.get(m3u8_url, timeout=(3.5, 7.0), allow_redirects=True, verify=False)
        if r1.status_code != 200 or b"#EXTM3U" not in r1.content[:1024]:
            return False
        text = r1.content.decode("utf-8", errors="ignore")
        final_u = r1.url

        refs = [l.strip() for l in text.splitlines() if l.strip() and not l.startswith("#")]
        if not refs:
            return False
        first = urllib.parse.urljoin(final_u, refs[0])
        if ".m3u8" in urllib.parse.urlsplit(first).path.lower():
            try:
                r2 = session.get(first, timeout=(3.5, 7.0), allow_redirects=True)
            except Exception:
                r2 = session.get(first, timeout=(3.5, 7.0), allow_redirects=True, verify=False)
            if r2.status_code != 200 or b"#EXTM3U" not in r2.content[:1024]:
                return False
            final_u = r2.url
            refs = [
                l.strip()
                for l in r2.content.decode("utf-8", errors="ignore").splitlines()
                if l.strip() and not l.startswith("#")
            ]
            if not refs:
                return False
            first = urllib.parse.urljoin(final_u, refs[0])

        try:
            rs = session.get(first, timeout=(3.5, 8.0), stream=True, allow_redirects=True)
        except Exception:
            rs = session.get(first, timeout=(3.5, 8.0), stream=True, allow_redirects=True, verify=False)
        try:
            if rs.status_code != 200:
                return False
            got = 0
            for ch in rs.iter_content(chunk_size=8192):
                got += len(ch)
                if got >= 16384:
                    return True
            return got >= 4096
        finally:
            rs.close()
    except Exception:
        return False


def evaluate_candidate(session, cand: Dict) -> Dict:
    key = cand["key"]
    name = cand.get("name") or key
    api = db.clean_api_url(cand["api"])
    res = {
        "key": key, "name": name, "api": api, "ok": False, "reason": "",
        "latency_ms": 9999, "total": 0, "playable_ratio": 0.0, "clean_ratio": 0.0,
        "relay_ok": False, "top_titles": [], "extra_tids": {}, "score": 0.0,
    }

    j_list, _ = db.fetch_source_json(session, api, {"ac": "list"}, timeout=(3.5, 7.0))
    j_det, ms2 = db.fetch_source_json(session, api, {"ac": "detail", "pg": 1}, timeout=(3.5, 8.0))
    if not j_det or not isinstance(j_det.get("list"), list) or len(j_det["list"]) < 5:
        res["reason"] = "detail_fail_or_empty"
        return res

    res["latency_ms"] = ms2
    lst = j_det["list"]
    try:
        res["total"] = int(j_det.get("total") or 0)
    except Exception:
        res["total"] = 0

    type_map: Dict[str, str] = {}
    extra_tids: Dict[str, List[int]] = {"kids": [], "doc": [], "movie": []}
    if j_list and isinstance(j_list.get("class"), list):
        for c in j_list["class"]:
            tid = c.get("type_id")
            tn = str(c.get("type_name") or "").strip()
            if tid is not None and tn:
                type_map[str(tid)] = tn
                if isinstance(tid, int) or str(tid).isdigit():
                    tid_i = int(tid)
                    if any(k in tn for k in ("少儿", "儿童", "动画片", "动画电影")):
                        extra_tids["kids"].append(tid_i)
                    elif any(k in tn for k in ("纪录", "记录")):
                        extra_tids["doc"].append(tid_i)
                    elif "4K" in tn.upper() and "电影" in tn:
                        extra_tids["movie"].append(tid_i)
    res["extra_tids"] = {k: v[:3] for k, v in extra_tids.items() if v}

    playable = 0
    nsfw = 0
    non_junk = 0
    latest_date: Optional[datetime.date] = None
    sample_m3u8s: List[str] = []
    top_titles: List[str] = []

    for x in lst:
        vn = db.clean_text(x.get("vod_name"), 80)
        tn = str(x.get("type_name") or type_map.get(str(x.get("type_id", "")), "")).strip()
        vc = str(x.get("vod_class") or "").strip()
        if vn and len(top_titles) < 8:
            nt = db.normalize_title(vn)
            if nt:
                top_titles.append(nt)
        if any(k in tn or k in vc for k in db.NSFW_KEYWORDS):
            nsfw += 1
        elif not any(k in tn for k in db.JUNK_TYPE_KEYWORDS):
            non_junk += 1

        dt = parse_vod_date(x.get("vod_time", ""))
        if dt and (latest_date is None or dt > latest_date):
            latest_date = dt

        cleaned = db.clean_play_routes(x.get("vod_play_from", ""), x.get("vod_play_url", ""), name)
        if cleaned:
            playable += 1
            if len(sample_m3u8s) < 5:
                first_u = cleaned[1].split("#", 1)[0].split("$", 1)[1]
                sample_m3u8s.append(first_u)

    n = len(lst)
    res["playable_ratio"] = playable / n
    res["clean_ratio"] = non_junk / n
    res["top_titles"] = top_titles

    if nsfw / n >= 0.35:
        res["reason"] = f"nsfw_ratio={nsfw/n:.2f}"
        return res
    if res["playable_ratio"] < 0.45:
        res["reason"] = f"low_playable={res['playable_ratio']:.2f}"
        return res
    if latest_date is not None:
        age_days = (datetime.date.today() - latest_date).days
        if age_days > MAX_STALE_DAYS:
            res["reason"] = f"stale_{age_days}d"
            return res

    relay_hits = sum(1 for u in sample_m3u8s if probe_relay_playable(session, u))
    relay_ok = relay_hits >= min(2, len(sample_m3u8s)) and relay_hits >= 1
    res["relay_ok"] = relay_ok

    # Real stream playback probe (resolution / start TTFB / first-segment speed) through the same probe
    # engine used by the detail API. This makes source curation reflect actual playback, not just API latency.
    streams = []
    quality_label = ""
    try:
        import agg as _agg
        for u in sample_m3u8s:
            try:
                streams.append(_agg._probe_route(0, key, u))
            except Exception:
                continue
        ok_probes = [x for x in streams if x.get("playable")]
        stream_ratio = (len(ok_probes) / len(streams)) if streams else 0.0
        avg_ttfb = int(sum(int(x.get("ttfb_ms") or 0) for x in ok_probes) / len(ok_probes)) if ok_probes else 9999
        avg_speed = int(sum(int(x.get("speed_kb_s") or 0) for x in ok_probes) / len(ok_probes)) if ok_probes else 0
        best_h = max((int(x.get("height") or 0) for x in ok_probes), default=0)
        quality_label = _agg._quality_label_from_height(best_h) if best_h else ""
        if not quality_label:
            quality_label = next((x.get("quality") or "" for x in ok_probes if x.get("quality")), "")
    except Exception:
        stream_ratio = 0.0
        avg_ttfb = 9999
        avg_speed = 0
    res["stream_ok_ratio"] = round(stream_ratio, 2)
    res["stream_ttfb_ms"] = avg_ttfb
    res["stream_speed_kb_s"] = avg_speed
    res["stream_quality"] = quality_label

    speed_score = max(0.0, 50.0 - res["latency_ms"] / 80.0)
    catalog_score = min(25.0, res["total"] / 8000.0) if res["total"] > 0 else 10.0
    clean_score = res["clean_ratio"] * 15.0
    play_score = res["playable_ratio"] * 15.0
    relay_bonus = 18.0 if relay_ok else 0.0
    stream_score = stream_ratio * 30.0
    if stream_ratio > 0:
        stream_score += max(0.0, (3500 - avg_ttfb) / 3500.0) * 12.0
        stream_score += min(1.0, avg_speed / 500.0) * 8.0
    res["score"] = round(speed_score + catalog_score + clean_score + play_score + relay_bonus + stream_score, 1)
    res["ok"] = True
    return res


def deduplicate_mirrors(passed: List[Dict]) -> List[Dict]:
    passed.sort(key=lambda r: (-r["score"], r["latency_ms"]))
    kept: List[Dict] = []
    for cand in passed:
        cset = set(cand["top_titles"])
        is_dup = False
        for k in kept:
            kset = set(k["top_titles"])
            overlap = len(cset & kset)
            tot_close = (
                cand["total"] > 0
                and k["total"] > 0
                and abs(cand["total"] - k["total"]) <= max(500, int(k["total"] * 0.02))
            )
            if (overlap >= 4 and tot_close) or (overlap >= 6 and len(cset) >= 6):
                cand["dup_of"] = k["key"]
                is_dup = True
                break
        if not is_dup:
            kept.append(cand)
    return kept


def load_candidates() -> List[Dict]:
    by_api: Dict[str, Dict] = {}
    for path in (POOL_PATH, db.SOURCES_PATH):
        if not os.path.isfile(path):
            continue
        try:
            items = json.load(open(path, encoding="utf-8"))
        except Exception:
            continue
        for it in items:
            if isinstance(it, str):
                api = db.clean_api_url(it)
                if api not in by_api:
                    host = urllib.parse.urlsplit(api).netloc.split(":")[0]
                    by_api[api] = {"key": host.replace(".", "_"), "name": host, "api": api}
            elif isinstance(it, dict) and it.get("api"):
                api = db.clean_api_url(it["api"])
                if api not in by_api:
                    by_api[api] = {"key": it["key"], "name": it.get("name") or it["key"], "api": api}
    return list(by_api.values())


def main() -> None:
    parser = argparse.ArgumentParser(description="Curate and health-check TVBox sources")
    parser.add_argument("--dry-run", action="store_true", help="Report only, do not write sources.json")
    parser.add_argument("--apply", action="store_true", help="Write curated list to sources.json")
    parser.add_argument("--keep", type=int, default=KEEP_MAX, help="Max sources to keep")
    args = parser.parse_args()

    candidates = load_candidates()
    log(f"Evaluating {len(candidates)} candidate sources...")
    session = db.make_http_session(pool_size=24)
    results = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as ex:
        for r in ex.map(lambda c: evaluate_candidate(session, c), candidates):
            results.append(r)
    session.close()

    passed = [r for r in results if r["ok"]]
    failed = [r for r in results if not r["ok"]]
    unique = deduplicate_mirrors(passed)

    relay_list = [r for r in unique if r["relay_ok"]]
    selected = relay_list[: max(MIN_RELAY, min(4, len(relay_list)))]
    rem = [r for r in unique if r not in selected]
    selected.extend(rem[: max(0, args.keep - len(selected))])
    selected.sort(key=lambda r: (-r["score"], r["latency_ms"]))

    log(f"Results: total={len(candidates)} passed={len(passed)} unique={len(unique)} relay_ok={len(relay_list)} failed={len(failed)}")
    print("\n--- SELECTED SOURCES ---")
    for idx, r in enumerate(selected, 1):
        print(
            f"[{idx:02d}] {r['key']:10s} ({r['name']:4s}) score={r['score']:5.1f} "
            f"ms={r['latency_ms']:4d} tot={r['total']:7d} play={r['playable_ratio']:.2f} "
            f"clean={r['clean_ratio']:.2f} relay_ok={str(r['relay_ok']):5s} "
            f"stream={r.get('stream_ok_ratio', 0):.2f} ttfb={r.get('stream_ttfb_ms', 9999)}ms "
            f"speed={r.get('stream_speed_kb_s', 0)}KB/s q={r.get('stream_quality', '') or '-'} | {r['api']}"
        )

    dups = [r for r in passed if r.get("dup_of")]
    if dups:
        print("\n--- DROPPED MIRROR DUPLICATES ---")
        for r in dups:
            print(f"  {r['key']:10s} dup_of={r['dup_of']} | {r['api']}")

    if failed:
        print("\n--- FAILED / REJECTED ---")
        for r in failed:
            print(f"  {r['key']:10s} ({r['name']:4s}) reason={r['reason']} | {r['api']}")

    if args.apply and not args.dry_run:
        if len(selected) < MIN_PASS:
            log(f"ABORT: only {len(selected)} sources passed (< {MIN_PASS}); keeping existing sources.json!")
            sys.exit(1)

        out = []
        for idx, r in enumerate(selected):
            entry = {
                "key": r["key"],
                "name": r["name"],
                "api": r["api"],
                "priority": (idx + 1) * 10,
                "enabled": True,
                "relay_ok": r["relay_ok"],
            }
            if r["extra_tids"]:
                entry["extra_tids"] = r["extra_tids"]
            out.append(entry)

        if os.path.isfile(db.SOURCES_PATH):
            prev_path = os.path.join(db.DATA_DIR, "sources.json.prev")
            try:
                with open(db.SOURCES_PATH, "rb") as sf, open(prev_path, "wb") as pf:
                    pf.write(sf.read())
            except OSError:
                pass

        tmp = db.SOURCES_PATH + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(out, f, ensure_ascii=False, indent=2)
            f.write("\n")
        os.replace(tmp, db.SOURCES_PATH)
        log(f"Applied {len(out)} curated sources to {db.SOURCES_PATH} (agg.py will hot-reload automatically).")


if __name__ == "__main__":
    main()
