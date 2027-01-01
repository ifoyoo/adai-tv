#!/usr/bin/env python3
"""TVBox MacCMS v10 (type:1) aggregator API + Android 5.1 HTTP image/HLS proxy."""

import base64
import ctypes
import concurrent.futures
import hashlib
import hmac
import io
import ipaddress
import json
import math
import os
import re
import requests
import signal
import socket
import sys
import threading
import time
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Dict, List, Optional, Tuple

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import db
from PIL import Image, ImageOps
Image.MAX_IMAGE_PIXELS = 25_000_000

LISTEN_HOST = os.environ.get("TVBOX_HOST", "0.0.0.0")
LISTEN_PORT = int(os.environ.get("TVBOX_PORT", "8080"))
PUBLIC_BASE_ENV = os.environ.get("TVBOX_PUBLIC_BASE", "").rstrip("/")
PAGE_SIZE = max(12, min(60, int(os.environ.get("TVBOX_PAGE_SIZE", "36"))))
HOME_LIMIT = max(12, min(36, int(os.environ.get("TVBOX_HOME_LIMIT", "24"))))
PROXY_IMG = os.environ.get("PROXY_IMG", "1") == "1"
# off | fallback | proxy_first | all
PROXY_PLAY_MODE = os.environ.get("PROXY_PLAY_MODE", "fallback").strip().lower()
MAX_DETAIL_ROUTES = max(2, min(12, int(os.environ.get("TVBOX_MAX_ROUTES", "10"))))
LINE_PROBE_TTL_OK = int(os.environ.get("TVBOX_LINE_PROBE_TTL", str(6 * 3600)))
LINE_PROBE_TTL_FAIL = int(os.environ.get("TVBOX_LINE_PROBE_TTL_FAIL", str(30 * 60)))
LINE_PROBE_WAIT_SEC = float(os.environ.get("TVBOX_LINE_PROBE_WAIT", "0.9"))
PROBE_ENABLED = os.environ.get("TVBOX_LINE_PROBE", "1") != "0"
PROBE_POOL = concurrent.futures.ThreadPoolExecutor(max_workers=4)
_PROBE_LOCK = threading.Lock()
_PROBE_INFLIGHT = set()
MAX_IMG_BYTES = 8 * 1024 * 1024
POSTER_MAX_W = int(os.environ.get("TVBOX_POSTER_MAX_W", "260"))
POSTER_MAX_H = int(os.environ.get("TVBOX_POSTER_MAX_H", "390"))
POSTER_QUALITY = int(os.environ.get("TVBOX_POSTER_QUALITY", "78"))
MAX_M3U8_BYTES = 2 * 1024 * 1024
SEARCH_TTL_SEC = 300
SEARCH_DEADLINE_SEC = 3.5

START_TIME = int(time.time())
SECRET_KEY = db.load_secret_key()
_SOURCES_LOCK = threading.Lock()
_SOURCES_MTIME = 0.0
SOURCES = db.load_sources()
ACTIVE_SOURCE_KEYS = {s["key"] for s in SOURCES}
RELAY_OK_KEYS = {s["key"] for s in SOURCES if s.get("relay_ok")}


def get_sources_snapshot():
    global _SOURCES_MTIME, SOURCES, ACTIVE_SOURCE_KEYS, RELAY_OK_KEYS
    try:
        mt = os.path.getmtime(db.SOURCES_PATH)
    except OSError:
        return SOURCES, ACTIVE_SOURCE_KEYS, RELAY_OK_KEYS
    if mt != _SOURCES_MTIME:
        with _SOURCES_LOCK:
            try:
                mt2 = os.path.getmtime(db.SOURCES_PATH)
                if mt2 != _SOURCES_MTIME:
                    new_s = db.load_sources()
                    if new_s:
                        SOURCES = new_s
                        ACTIVE_SOURCE_KEYS = {s["key"] for s in new_s}
                        RELAY_OK_KEYS = {s["key"] for s in new_s if s.get("relay_ok")}
                        _SOURCES_MTIME = mt2
            except Exception:
                pass
    return SOURCES, ACTIVE_SOURCE_KEYS, RELAY_OK_KEYS


def normalize_request_url(url: str) -> str:
    p = urllib.parse.urlsplit(url.strip())
    path = urllib.parse.quote(urllib.parse.unquote(p.path), safe="/:@!$&()*+,;=-._~")
    query = urllib.parse.quote(urllib.parse.unquote(p.query), safe="=&/:@!$,;+-._~%?")
    return urllib.parse.urlunsplit((p.scheme, p.netloc, path, query, ""))
HTTP_SESSION = db.make_http_session(pool_size=32)
SEARCH_POOL = concurrent.futures.ThreadPoolExecutor(max_workers=12)
PROXY_SEM = threading.BoundedSemaphore(24)
IMG_DECODE_SEM = threading.BoundedSemaphore(2)
try:
    _LIBC = ctypes.CDLL("libc.so.6")
except Exception:
    _LIBC = None

_SEARCH_CACHE_LOCK = threading.Lock()
_SEARCH_CACHE: Dict[str, Tuple[float, List[Tuple[int, List[int]]], int, float]] = {}
_SEARCH_CACHE_EPOCH = 0
_DNS_SAFE_CACHE_LOCK = threading.Lock()
_DNS_SAFE_CACHE: Dict[str, Tuple[float, bool]] = {}

_RE_HLS_URI = re.compile(r'URI="([^"]+)"')


# ---------------- Proxy Signing & SSRF Guard ----------------

def sign_url(url: str) -> str:
    return hmac.new(SECRET_KEY, url.encode("utf-8"), hashlib.sha256).hexdigest()[:16]


def encode_proxy_url(base_url: str, endpoint: str, target_url: str) -> str:
    b64 = base64.urlsafe_b64encode(target_url.encode("utf-8")).decode("ascii").rstrip("=")
    sig = sign_url(target_url)
    return f"{base_url}/api.php/proxy/{endpoint}?u={b64}&s={sig}"


def decode_and_verify_url(u_param: str, s_param: str) -> Optional[str]:
    if not u_param or not s_param:
        return None
    try:
        pad = "=" * ((4 - len(u_param) % 4) % 4)
        url = base64.urlsafe_b64decode((u_param + pad).encode("ascii")).decode("utf-8")
    except Exception:
        return None
    expected = sign_url(url)
    if not hmac.compare_digest(s_param, expected):
        return None
    return url


def is_safe_public_url(url: str) -> bool:
    try:
        p = urllib.parse.urlsplit(url)
    except Exception:
        return False
    if p.scheme not in ("http", "https") or not p.hostname:
        return False
    host = p.hostname.lower()
    if host in ("localhost", "localhost.localdomain") or host.endswith(".local"):
        return False

    now = time.monotonic()
    with _DNS_SAFE_CACHE_LOCK:
        cached = _DNS_SAFE_CACHE.get(host)
        if cached and now - cached[0] < 300:
            return cached[1]

    safe = False
    try:
        infos = socket.getaddrinfo(host, p.port or (443 if p.scheme == "https" else 80), socket.AF_INET, socket.SOCK_STREAM)
        ips = {info[4][0] for info in infos}
        if ips:
            safe = all(ipaddress.ip_address(ip).is_global for ip in ips)
    except Exception:
        safe = False

    with _DNS_SAFE_CACHE_LOCK:
        if len(_DNS_SAFE_CACHE) > 2000:
            _DNS_SAFE_CACHE.clear()
        _DNS_SAFE_CACHE[host] = (now, safe)
    return safe


def safe_get(
    url: str,
    headers: Optional[Dict[str, str]] = None,
    timeout: Tuple[float, float] = (4.0, 12.0),
    stream: bool = False,
    max_redirects: int = 5,
):
    """Fetch URL with manual redirect following + SSRF validation on every hop."""
    cur = normalize_request_url(url)
    req_headers = dict(headers or {})
    for _ in range(max_redirects + 1):
        if not is_safe_public_url(cur):
            return None, cur
        hop_headers = dict(req_headers)
        hop_headers.setdefault("User-Agent", db.USER_AGENT)
        try:
            resp = HTTP_SESSION.get(cur, headers=hop_headers, timeout=timeout, stream=stream, allow_redirects=False)
        except Exception:
            resp = HTTP_SESSION.get(cur, headers=hop_headers, timeout=timeout, stream=stream, allow_redirects=False, verify=False)
        if resp.status_code in (301, 302, 303, 307, 308) and resp.headers.get("Location"):
            nxt = normalize_request_url(urllib.parse.urljoin(cur, resp.headers["Location"]))
            resp.close()
            cur = nxt
            continue
        return resp, cur
    return None, cur


# ---------------- Play URL & VOD Assembly ----------------

def rewrite_pic(pic: str, base_url: str) -> str:
    if not pic:
        return ""
    if PROXY_IMG and pic.startswith(("http://", "https://")):
        return encode_proxy_url(base_url, "img", pic)
    return pic


def rewrite_play_block_to_proxy(play_url: str, base_url: str) -> str:
    out_eps = []
    for ep in play_url.split("#"):
        if "$" in ep:
            name, u = ep.split("$", 1)
            if u.startswith("https://"):
                ep_kind = "m3u8" if (".m3u8" in u.lower() or "m3u8" in u.lower()) else "seg"
                u = encode_proxy_url(base_url, ep_kind, u)
            out_eps.append(f"{name}${u}")
        elif ep.startswith("https://"):
            ep_kind = "m3u8" if ".m3u8" in ep.lower() else "seg"
            out_eps.append(f"正片${encode_proxy_url(base_url, ep_kind, ep)}")
    return "#".join(out_eps)


def first_episode_url(play_url: str) -> str:
    first = play_url.split("#", 1)[0]
    if "$" in first:
        return first.split("$", 1)[1].strip()
    return first.strip()


def _url_hash(url: str) -> str:
    return hashlib.sha1(str(url or "").encode("utf-8")).hexdigest()[:16]


def _quality_label_from_height(h: int):
    if not h or h <= 0:
        return ""
    if h >= 2000:
        return "4K"
    if h >= 1000:
        return "1080P"
    if h >= 700:
        return "720P"
    if h >= 480:
        return "480P"
    return "标清"


def _quality_rank_from_label(label: str) -> int:
    q = (label or "").upper()
    if q in ("1080P", "1080"):
        return 5
    if q in ("4K", "2160P", "2160"):
        return 4  # 4K/HEVC is risky on old Android 5.1 boxes; below 1080P
    if q in ("720P", "720", "HD", "高清"):
        return 3
    if q in ("480P", "480", "标清", "SD"):
        return 2
    return 1 if q else 0


def _quality_hint_from_url(url: str):
    path = urllib.parse.urlsplit(str(url or "")).path.lower()
    for key, label, h in (
        ("2160", "4K", 2160), ("4k", "4K", 2160),
        ("1080", "1080P", 1080), ("超清", "1080P", 1080),
        ("720", "720P", 720), ("高清", "720P", 720), ("/hd/", "720P", 720),
        ("480", "480P", 480), ("标清", "标清", 480),
    ):
        if key in path:
            return label, h
    return "", 0


def _parse_hls_master(text: str, base_url: str):
    """Return ((w,h,bandwidth), variant_url) for highest-quality variant in a master playlist."""
    variants = []
    pending = None
    for raw in (text or "").splitlines():
        line = raw.strip()
        if not line:
            continue
        if line.startswith("#EXT-X-STREAM-INF"):
            m = re.search(r"RESOLUTION=(\d+)x(\d+)", line)
            w = int(m.group(1)) if m else 0
            h = int(m.group(2)) if m else 0
            mb = re.search(r"BANDWIDTH=(\d+)", line)
            bw = int(mb.group(1)) if mb else 0
            pending = (w, h, bw)
            continue
        if pending is not None and not line.startswith("#"):
            variants.append((pending, urllib.parse.urljoin(base_url, line)))
            pending = None
    if not variants:
        return None
    best = max(variants, key=lambda x: (x[0][1], x[0][2]))
    return best[0], best[1]


def _quality_rank_from_probe(probe) -> int:
    if not probe:
        return 0
    q = probe["quality"] if "quality" in probe.keys() else ""
    h = probe["height"] if "height" in probe.keys() else 0
    if h:
        return _quality_rank_from_label(_quality_label_from_height(h))
    return _quality_rank_from_label(q or "")


def _probe_fresh(row, url_hash: str, now: int) -> bool:
    if not row or row["url_hash"] != url_hash:
        return False
    ttl = LINE_PROBE_TTL_OK if row["playable"] else LINE_PROBE_TTL_FAIL
    return now - int(row["probed_at"] or 0) < ttl


def _load_line_probes(conn, vod_id: int):
    try:
        return {
            r["source_key"]: r
            for r in conn.execute("SELECT * FROM line_probes WHERE vod_id = ?", (vod_id,)).fetchall()
        }
    except Exception:
        return {}


def _probe_route(vod_id: int, source_key: str, url: str) -> Dict:
    """Probe HLS/media line: parse resolution + bandwidth, measure TTFB and first-segment speed."""
    t0 = time.monotonic()
    result = {
        "vod_id": vod_id, "source_key": source_key, "url_hash": _url_hash(url),
        "status": "error", "playable": 0, "width": 0, "height": 0, "bandwidth": 0,
        "quality": "", "ttfb_ms": 0, "speed_kb_s": 0, "is_master": 0,
        "probed_at": int(time.time()),
    }
    session = None
    try:
        session = db.make_http_session(pool_size=2)
        parsed = urllib.parse.urlsplit(url)
        headers = {
            "User-Agent": db.USER_AGENT,
            "Accept": "*/*",
            "Referer": f"{parsed.scheme}://{parsed.netloc}/",
        }
        is_hls = ".m3u8" in parsed.path.lower() or "m3u8" in url.lower()
        if is_hls:
            r = session.get(url, headers=headers, timeout=(2.5, 4.0), allow_redirects=True, verify=False)
            if r.status_code != 200:
                result["status"] = f"http_{r.status_code}"
            else:
                text = r.text[:300000]
                final_url = r.url
                if "#EXTM3U" not in text[:200]:
                    result["status"] = "bad_playlist"
                else:
                    best = _parse_hls_master(text, final_url)
                    playlist_text = text
                    playlist_url = final_url
                    if best:
                        result["is_master"] = 1
                        (w, h, bw), variant_url = best
                        result["width"], result["height"], result["bandwidth"] = w, h, bw
                        rv = session.get(variant_url, headers=headers, timeout=(2.5, 4.0), allow_redirects=True, verify=False)
                        if rv.status_code != 200:
                            result["status"] = f"variant_http_{rv.status_code}"
                            playlist_text = ""
                        else:
                            playlist_text = rv.text[:500000]
                            playlist_url = rv.url
                    seg_url = None
                    for line in playlist_text.splitlines():
                        line = line.strip()
                        if not line or line.startswith("#"):
                            continue
                        seg_url = urllib.parse.urljoin(playlist_url, line)
                        break
                    if result["status"] == "error":
                        if not seg_url:
                            result["status"] = "no_segment"
                        else:
                            seg_start = time.monotonic()
                            sg = session.get(seg_url, headers=headers, timeout=(2.5, 4.0), allow_redirects=True, verify=False, stream=True)
                            if sg.status_code not in (200, 206):
                                result["status"] = f"seg_http_{sg.status_code}"
                                sg.close()
                            else:
                                first_t = None
                                got = 0
                                try:
                                    for chunk in sg.iter_content(16384):
                                        if not chunk:
                                            continue
                                        if first_t is None:
                                            first_t = time.monotonic()
                                            result["ttfb_ms"] = int((first_t - t0) * 1000)
                                        got += len(chunk)
                                        if got >= 262144 or (time.monotonic() - first_t) > 1.5:
                                            break
                                finally:
                                    sg.close()
                                if got < 2048 or first_t is None:
                                    result["status"] = "empty_segment"
                                else:
                                    elapsed = max(time.monotonic() - seg_start, 0.05)
                                    result["speed_kb_s"] = int((got / 1024.0) / elapsed)
                                    result["playable"] = 1
                                    result["status"] = "ok"
        else:
            r = session.get(url, headers={**headers, "Range": "bytes=0-262143"}, timeout=(2.5, 4.0),
                            allow_redirects=True, verify=False, stream=True)
            if r.status_code not in (200, 206):
                result["status"] = f"http_{r.status_code}"
                r.close()
            else:
                first_t = None
                got = 0
                seg_start = time.monotonic()
                try:
                    for chunk in r.iter_content(16384):
                        if not chunk:
                            continue
                        if first_t is None:
                            first_t = time.monotonic()
                            result["ttfb_ms"] = int((first_t - t0) * 1000)
                        got += len(chunk)
                        if got >= 262144 or (time.monotonic() - first_t) > 1.5:
                            break
                finally:
                    r.close()
                if got < 2048 or first_t is None:
                    result["status"] = "empty_stream"
                else:
                    result["speed_kb_s"] = int((got / 1024.0) / max(time.monotonic() - seg_start, 0.05))
                    result["playable"] = 1
                    result["status"] = "ok"
    except requests.exceptions.Timeout:
        result["status"] = "timeout"
    except requests.exceptions.RequestException:
        result["status"] = "connect_error"
    except Exception:
        result["status"] = "error"
    finally:
        if session is not None:
            try:
                session.close()
            except Exception:
                pass
    if result["height"]:
        result["quality"] = _quality_label_from_height(result["height"])
    if not result["quality"]:
        q, h = _quality_hint_from_url(url)
        result["quality"] = q
        if h:
            result["height"] = h
    result["probed_at"] = int(time.time())
    return result


def _save_line_probe(probe: Dict) -> None:
    try:
        conn = db.connect_db()
        try:
            with conn:
                conn.execute(
                    """
                    INSERT INTO line_probes
                        (vod_id, source_key, url_hash, status, playable, width, height, bandwidth,
                         quality, ttfb_ms, speed_kb_s, is_master, probed_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(vod_id, source_key) DO UPDATE SET
                        url_hash = excluded.url_hash, status = excluded.status, playable = excluded.playable,
                        width = excluded.width, height = excluded.height, bandwidth = excluded.bandwidth,
                        quality = excluded.quality, ttfb_ms = excluded.ttfb_ms, speed_kb_s = excluded.speed_kb_s,
                        is_master = excluded.is_master, probed_at = excluded.probed_at
                    """,
                    (
                        probe["vod_id"], probe["source_key"], probe["url_hash"], probe["status"],
                        probe["playable"], probe["width"], probe["height"], probe["bandwidth"],
                        probe["quality"], probe["ttfb_ms"], probe["speed_kb_s"], probe["is_master"], probe["probed_at"],
                    ),
                )
        finally:
            conn.close()
    except Exception:
        pass


def _schedule_line_probe(vod_id: int, source_key: str, url: str):
    if not PROBE_ENABLED:
        return None
    key = (vod_id, source_key, _url_hash(url))
    with _PROBE_LOCK:
        if key in _PROBE_INFLIGHT:
            return None
        _PROBE_INFLIGHT.add(key)

    def run():
        try:
            probe = _probe_route(vod_id, source_key, url)
            _save_line_probe(probe)
        except Exception:
            pass
        finally:
            with _PROBE_LOCK:
                _PROBE_INFLIGHT.discard(key)

    return PROBE_POOL.submit(run)


def _route_display_name(base_name: str, probe) -> str:
    parts = [base_name]
    if probe:
        q = probe["quality"] if "quality" in probe.keys() else ""
        if q:
            parts.append(q)
        if probe["playable"]:
            ttfb = int(probe["ttfb_ms"] or 0)
            spd = int(probe["speed_kb_s"] or 0)
            if ttfb and ttfb <= 2200 and spd >= 180:
                parts.append("快速")
            elif (ttfb and ttfb >= 3000) or (spd and spd < 120):
                parts.append("偏慢")
        else:
            parts.append("异常")
    return "·".join(parts)


def _route_entry_sort_key(entry, health_map, now: int, max_ep: int, reports=None):
    sr = entry["sr"]
    probe = entry["probe"]
    h = health_map.get(sr["source_key"], {})
    cooled = 1 if h.get("cooldown_until", 0) > now else 0
    state = entry["state"]  # 1 ok, 0 unknown, -1 failed
    if entry["kind"] == "proxy":
        status = 0 if state == -1 else (3 if state == 0 else 6)
    else:
        status = 0 if state == 1 else (2 if state == 0 else 4)
    client = reports.get(entry.get("route_key", "")) if reports else None
    recent_fail = bool(client and client["ok"] == 0 and now - int(client["ts"] or 0) < 12 * 3600)
    recent_ok = bool(client and client["ok"] == 1 and now - int(client["ts"] or 0) < 24 * 3600)
    if recent_fail:
        status += 5
    client_bonus = -1 if recent_ok else 0
    qrank = _quality_rank_from_probe(probe)
    if qrank == 0 and not probe:
        qhint = _quality_hint_from_url(sr["vod_play_url"])
        qrank = _quality_rank_from_label(qhint[0])
    if client and client["ok"] == 1 and recent_ok:
        try:
            ch = int(client["height"] or 0) if "height" in client.keys() else 0
        except Exception:
            ch = 0
        if ch > 0:
            qrank = max(qrank, _quality_rank_from_label(_quality_label_from_height(ch)))
    ttfb = int(probe["ttfb_ms"] or 0) if (probe and probe["playable"]) else 9999
    speed = int(probe["speed_kb_s"] or 0) if (probe and probe["playable"]) else 0
    ep = sr["episode_count"] or 1
    ep_bucket = 0 if ep >= max_ep * 0.8 else 1
    return (
        cooled, status, client_bonus, -qrank, ttfb, -speed, ep_bucket, -ep,
        sr["source_priority"], h.get("avg_latency_ms", 1000),
    )


def assemble_vods(
    conn,
    vod_rows: List,
    base_url: str,
    full_routes: bool = True,
    override_type_id: Optional[int] = None,
    probe_wait_sec: float = 0.0,
) -> List[Dict]:
    if not vod_rows:
        return []

    vod_ids = [r["id"] for r in vod_rows]
    placeholders = ",".join("?" for _ in vod_ids)
    if full_routes:
        src_rows = conn.execute(
            f"SELECT * FROM vod_sources WHERE vod_id IN ({placeholders})",
            vod_ids,
        ).fetchall()
    else:
        src_rows = conn.execute(
            f"SELECT vod_id, source_key, source_name, source_priority, vod_play_from, episode_count, vod_remarks FROM vod_sources WHERE vod_id IN ({placeholders})",
            vod_ids,
        ).fetchall()
    health_map = db.get_source_health_map(conn)
    now = int(time.time())

    _, active_keys, relay_ok_keys = get_sources_snapshot()
    by_vod: Dict[int, List] = {}
    by_vod_all: Dict[int, List] = {}
    for sr in src_rows:
        by_vod_all.setdefault(sr["vod_id"], []).append(sr)
        if sr["source_key"] in active_keys:
            by_vod.setdefault(sr["vod_id"], []).append(sr)

    items = []
    for r in vod_rows:
        vid = r["id"]
        routes = by_vod.get(vid) or by_vod_all.get(vid, [])
        if not routes:
            continue

        max_ep = max((sr["episode_count"] or 1) for sr in routes)
        play_froms: List[str] = []
        play_urls: List[str] = []
        route_keys: List[str] = []

        if not full_routes:
            def list_sort_key(sr):
                h = health_map.get(sr["source_key"], {})
                cooled = 1 if h.get("cooldown_until", 0) > now else 0
                ep = sr["episode_count"] or 1
                ep_bucket = 0 if ep >= max_ep * 0.8 else 1
                return (cooled, ep_bucket, -ep, sr["source_priority"], h.get("avg_latency_ms", 1000))
            routes.sort(key=list_sort_key)
            chosen_sr = routes[0]
            play_froms.append(chosen_sr["vod_play_from"])
            dedup_routes = [chosen_sr]
        else:
            # 1. Load cached probes and schedule background refresh for stale/missing routes.
            existing = _load_line_probes(conn, vid)
            probe_map = {}
            pending_futs = []
            now_ts = int(time.time())
            for sr in routes:
                fu = first_episode_url(sr["vod_play_url"])
                if not fu or not fu.startswith("http"):
                    continue
                uh = _url_hash(fu)
                row = existing.get(sr["source_key"])
                if row and row["url_hash"] == uh:
                    probe_map[sr["source_key"]] = row
                if not row or not _probe_fresh(row, uh, now_ts):
                    fut = _schedule_line_probe(vid, sr["source_key"], fu)
                    if fut is not None:
                        pending_futs.append(fut)
            if pending_futs and probe_wait_sec > 0:
                concurrent.futures.wait(pending_futs, timeout=probe_wait_sec)
                fresh = _load_line_probes(conn, vid)
                for sr in routes:
                    fu = first_episode_url(sr["vod_play_url"])
                    row = fresh.get(sr["source_key"])
                    if row and row["url_hash"] == _url_hash(fu):
                        probe_map[sr["source_key"]] = row

            # 2. Build direct + relay candidates and rank by availability > quality > speed.
            entries = []
            for sr in routes:
                fu = first_episode_url(sr["vod_play_url"])
                if not fu or not fu.startswith("http"):
                    continue
                uh = _url_hash(fu)
                probe = probe_map.get(sr["source_key"])
                if probe and probe["url_hash"] != uh:
                    probe = None
                state = 0 if probe is None else (1 if probe["playable"] else -1)
                relay_possible = ("https://" in sr["vod_play_url"]) and (sr["source_key"] in relay_ok_keys)
                if PROXY_PLAY_MODE == "off":
                    entries.append({"kind": "direct", "sr": sr, "probe": probe, "state": state, "url": fu})
                elif PROXY_PLAY_MODE == "all":
                    if relay_possible:
                        entries.append({"kind": "proxy", "sr": sr, "probe": probe, "state": state, "url": fu})
                    else:
                        entries.append({"kind": "direct", "sr": sr, "probe": probe, "state": state, "url": fu})
                else:
                    entries.append({"kind": "direct", "sr": sr, "probe": probe, "state": state, "url": fu})
                    if relay_possible and state != 1:
                        entries.append({"kind": "proxy", "sr": sr, "probe": probe, "state": state, "url": fu})
            # Add a small relay fallback even when direct probes are OK.
            if PROXY_PLAY_MODE in ("fallback", "proxy_first"):
                relay_ok_fallback = 0
                for sr in routes:
                    if relay_ok_fallback >= 2:
                        break
                    if "https://" not in sr["vod_play_url"] or sr["source_key"] not in relay_ok_keys:
                        continue
                    fu = first_episode_url(sr["vod_play_url"])
                    probe = probe_map.get(sr["source_key"])
                    if probe and probe["url_hash"] != _url_hash(fu):
                        probe = None
                    if probe and probe["playable"]:
                        entries.append({"kind": "proxy", "sr": sr, "probe": probe, "state": 1, "url": fu})
                        relay_ok_fallback += 1

            try:
                reports = {
                    r["route_key"]: r
                    for r in conn.execute("SELECT * FROM line_reports WHERE vod_id = ?", (vid,)).fetchall()
                }
            except Exception:
                reports = {}
            for e in entries:
                e["route_key"] = f"{e['sr']['source_key']}|{e['kind']}"
            entries.sort(key=lambda e: _route_entry_sort_key(e, health_map, now, max_ep, reports))
            chosen_entries = []
            seen_direct_urls = set()
            for e in entries:
                if e["kind"] == "direct":
                    if e["url"] in seen_direct_urls:
                        continue
                    seen_direct_urls.add(e["url"])
                chosen_entries.append(e)
                if len(chosen_entries) >= MAX_DETAIL_ROUTES:
                    break

            route_keys = [e["route_key"] for e in chosen_entries]
            for e in chosen_entries:
                sr = e["sr"]
                base_name = sr["vod_play_from"] or sr["source_name"]
                if e["kind"] == "proxy":
                    disp = e["probe"] if (e["probe"] and e["probe"]["playable"]) else None
                    play_froms.append(_route_display_name("中转-" + base_name, disp))
                    play_urls.append(rewrite_play_block_to_proxy(sr["vod_play_url"], base_url))
                else:
                    play_froms.append(_route_display_name(base_name, e["probe"]))
                    play_urls.append(sr["vod_play_url"])
            dedup_routes = [e["sr"] for e in chosen_entries] or routes

        remarks = r["vod_remarks"] or (dedup_routes[0]["vod_remarks"] if dedup_routes else "")
        tid = override_type_id if override_type_id else r["cat_id"]
        if full_routes:
            items.append({
                "vod_id": int(vid),
                "type_id": int(tid),
                "type_name": db.CAT_NAME_MAP.get(tid, "影视"),
                "vod_name": r["vod_name"],
                "vod_pic": rewrite_pic(r["vod_pic"], base_url),
                "vod_remarks": remarks,
                "vod_year": r["vod_year"],
                "vod_area": r["vod_area"],
                "vod_actor": r["vod_actor"],
                "vod_director": r["vod_director"],
                "vod_content": r["vod_content"],
                "vod_time": r["vod_time"],
                "vod_play_from": "$$$".join(play_froms),
                "vod_play_url": "$$$".join(play_urls),
                "vod_route_keys": route_keys,
            })
        else:
            items.append({
                "vod_id": int(vid),
                "type_id": int(tid),
                "type_name": db.CAT_NAME_MAP.get(tid, "影视"),
                "vod_name": r["vod_name"],
                "vod_pic": rewrite_pic(r["vod_pic"], base_url),
                "vod_remarks": remarks,
                "vod_year": r["vod_year"],
                "vod_area": r["vod_area"],
                "vod_time": r["vod_time"],
                "vod_play_from": "$$$".join(play_froms),
            })

    return items


# ---------------- Live Search + Pinyin Index + SQLite Write-Through ----------------

_RE_ASCII_SEARCH = re.compile(r"^[a-z0-9\s\-_:：.'\"&+]+$")


def _local_search_ids(conn, wd: str, wd_alnum: str, is_ascii: bool) -> Tuple[List[int], List[int], int]:
    """SQLite candidate selection with strict prefix matching + alias/English/繁体 support.

    Returns (strong_ids, weak_ids, strong_hits). Final ordering is done in Python
    by _rank_search_candidates so aliases participate in the same relevance ladder.
    """
    if is_ascii and wd_alnum:
        pfx = f"{wd_alnum}%"
        rows = conn.execute(
            """
            SELECT id FROM vods
            WHERE pinyin_abbr LIKE ? OR pinyin_full LIKE ?
               OR norm_title LIKE ? OR lower(vod_name) LIKE ?
            ORDER BY (pinyin_abbr = ? OR pinyin_full = ? OR norm_title = ? OR lower(vod_name) = ?) DESC,
                     length(vod_name) ASC, source_count DESC, hot_score DESC, vod_time DESC, id DESC
            LIMIT 250
            """,
            (pfx, pfx, pfx, pfx, wd_alnum, wd_alnum, wd_alnum, wd_alnum),
        ).fetchall()
        strong = [r["id"] for r in rows]
        rows_a = conn.execute(
            """
            SELECT v.id FROM vod_aliases va JOIN vods v ON v.id = va.vod_id
            WHERE va.pinyin_abbr LIKE ? OR va.pinyin_full LIKE ? OR va.norm_alias LIKE ?
            ORDER BY (va.pinyin_abbr = ? OR va.pinyin_full = ? OR va.norm_alias = ?) DESC,
                     length(v.vod_name) ASC, v.source_count DESC, v.hot_score DESC, v.id DESC
            LIMIT 150
            """,
            (pfx, pfx, pfx, wd_alnum, wd_alnum, wd_alnum),
        ).fetchall()
        strong.extend(r["id"] for r in rows_a)
        strong = list(dict.fromkeys(strong))
        strong_set = set(strong)
        weak: List[int] = []
        if len(wd_alnum) >= 4:
            any_q = f"%{wd_alnum}%"
            rows2 = conn.execute(
                """
                SELECT id FROM vods
                WHERE pinyin_full LIKE ? OR norm_title LIKE ? OR lower(vod_name) LIKE ?
                ORDER BY source_count DESC, hot_score DESC, vod_time DESC, id DESC
                LIMIT 120
                """,
                (any_q, any_q, any_q),
            ).fetchall()
            rows3 = conn.execute(
                """
                SELECT v.id FROM vod_aliases va JOIN vods v ON v.id = va.vod_id
                WHERE va.pinyin_full LIKE ? OR va.pinyin_abbr LIKE ? OR va.norm_alias LIKE ?
                ORDER BY v.source_count DESC, v.hot_score DESC, v.id DESC
                LIMIT 100
                """,
                (any_q, any_q, any_q),
            ).fetchall()
            weak = [r["id"] for r in list(rows2) + list(rows3) if r["id"] not in strong_set][:80]
        return strong, weak, len(strong)

    like_any = f"%{wd}%"
    like_prefix = f"{wd}%"
    norm_wd = db.normalize_title(wd) or wd
    norm_any = f"%{norm_wd}%"
    norm_prefix = f"{norm_wd}%"
    if len(wd) >= 2:
        rows = conn.execute(
            """
            SELECT id FROM vods
            WHERE vod_name LIKE ? OR norm_title LIKE ?
               OR vod_actor LIKE ? OR vod_director LIKE ?
            ORDER BY (vod_name = ? OR norm_title = ?) DESC,
                     (vod_name LIKE ? OR norm_title LIKE ?) DESC,
                     (vod_name LIKE ? OR norm_title LIKE ?) DESC,
                     length(vod_name) ASC, source_count DESC, hot_score DESC, vod_time DESC, id DESC
            LIMIT 250
            """,
            (like_any, norm_any, like_any, like_any, wd, norm_wd, like_prefix, norm_prefix, like_any, norm_any),
        ).fetchall()
    else:
        rows = conn.execute(
            """
            SELECT id FROM vods
            WHERE vod_name LIKE ? OR norm_title LIKE ?
            ORDER BY (vod_name = ? OR norm_title = ?) DESC,
                     (vod_name LIKE ? OR norm_title LIKE ?) DESC,
                     length(vod_name) ASC, source_count DESC, hot_score DESC, vod_time DESC, id DESC
            LIMIT 150
            """,
            (like_any, norm_any, wd, norm_wd, like_prefix, norm_prefix),
        ).fetchall()
    strong = [r["id"] for r in rows]
    rows_a = conn.execute(
        """
        SELECT v.id FROM vod_aliases va JOIN vods v ON v.id = va.vod_id
        WHERE va.norm_alias LIKE ?
        ORDER BY (va.norm_alias = ?) DESC, (va.norm_alias LIKE ?) DESC,
                 length(v.vod_name) ASC, v.source_count DESC, v.hot_score DESC, v.id DESC
        LIMIT 150
        """,
        (norm_any, norm_wd, norm_prefix),
    ).fetchall()
    strong.extend(r["id"] for r in rows_a)
    strong = list(dict.fromkeys(strong))
    return strong, [], len(strong)


_CLASSIC_NORM_CACHE: Optional[set] = None


def _classic_norm_set():
    global _CLASSIC_NORM_CACHE
    if _CLASSIC_NORM_CACHE is None:
        try:
            _CLASSIC_NORM_CACHE = {db.normalize_title(s) for s in db.load_classic_seeds()}
        except Exception:
            _CLASSIC_NORM_CACHE = set()
    return _CLASSIC_NORM_CACHE


def _ascii_contains_match(q: str, name: str, norm: str, full: str) -> bool:
    """Allow mid-string Pinyin matching (hei-shehui) without matching inside an English word (Selection)."""
    if len(q) < 4:
        return False
    name_l = (name or "").lower()
    if re.search(r"(?<![a-z0-9])" + re.escape(q), name_l):
        return True
    if norm and re.search(r"(?<![a-z0-9])" + re.escape(q), norm):
        return True
    # Pure-Chinese titles have concatenated Pinyin; mixed/English titles must match at a word start above.
    if not re.search(r"[a-z]", name_l) and q in full:
        return True
    return False


def _text_contains_query(q: str, text: str) -> bool:
    """Boundary-aware contains for ASCII words (Election must not match Selection)."""
    if not q or not text:
        return False
    ql = q.lower()
    tl = text.lower()
    if re.fullmatch(r"[a-z0-9]+", ql):
        return re.search(r"(?<![a-z0-9])" + re.escape(ql), tl) is not None
    return ql in tl


def _rank_search_candidates(
    conn,
    ids: List[int],
    wd: str,
    wd_alnum: str,
    is_ascii: bool,
    remote_queries: List[str],
) -> List[int]:
    """Python-side final ranking across local + freshly-fetched upstream candidates."""
    if not ids:
        return []
    ph = ",".join("?" for _ in ids)
    rows = conn.execute(
        f"""
        SELECT id, vod_name, norm_title, pinyin_abbr, pinyin_full,
               vod_actor, vod_director, source_count, hot_score, vod_time
        FROM vods WHERE id IN ({ph})
        """,
        ids,
    ).fetchall()
    alias_map: Dict[int, List[Tuple[str, str, str]]] = {}
    for ar in conn.execute(
        f"SELECT vod_id, norm_alias, pinyin_abbr, pinyin_full FROM vod_aliases WHERE vod_id IN ({ph})",
        ids,
    ).fetchall():
        alias_map.setdefault(ar["vod_id"], []).append(
            (ar["norm_alias"] or "", ar["pinyin_abbr"] or "", ar["pinyin_full"] or "")
        )
    remote_norm = [db.normalize_title(q) or q for q in remote_queries]
    scored = []
    for r in rows:
        name = r["vod_name"] or ""
        name_l = name.lower()
        norm = r["norm_title"] or ""
        abbr = r["pinyin_abbr"] or ""
        full = r["pinyin_full"] or ""
        act = (r["vod_actor"] or "") + " " + (r["vod_director"] or "")
        aliases = alias_map.get(r["id"], [])
        alias_text = " ".join(a[0] for a in aliases)

        if is_ascii:
            q = wd_alnum
            tier: Optional[int] = None
            if (
                abbr == q or full == q or norm == q or name_l == q
                or any(an == q or aa == q or af == q for an, aa, af in aliases)
            ):
                tier = 0
            elif abbr.startswith(q):
                tier = 1
            elif full.startswith(q):
                tier = 2
            elif norm.startswith(q) or name_l.startswith(q):
                tier = 3
            elif any(aa.startswith(q) or af.startswith(q) or an.startswith(q) for an, aa, af in aliases):
                tier = 4
            elif len(q) >= 4 and _ascii_contains_match(q, name, norm, full):
                tier = 5
            elif len(q) >= 4 and any(
                _ascii_contains_match(q, an, an, af) for an, aa, af in aliases
            ):
                tier = 6
            else:
                best: Optional[int] = None
                for ri, rq in enumerate(remote_queries):
                    nrq = remote_norm[ri] if ri < len(remote_norm) else rq
                    rq_l = rq.lower()
                    nrq_l = nrq.lower()
                    alias_hit = any(
                        _text_contains_query(rq, an) or _text_contains_query(nrq, an)
                        for an, _, _ in aliases
                    )
                    if name == rq or norm == nrq or name_l == rq_l:
                        sub = 0
                    elif name_l.startswith(rq_l) or (nrq_l and norm.startswith(nrq_l)):
                        sub = 1
                    elif (
                        _text_contains_query(rq, name)
                        or _text_contains_query(nrq, norm)
                        or alias_hit
                    ):
                        sub = 2
                    elif len(rq) >= 2 and (_text_contains_query(rq, act) or alias_hit):
                        sub = 3
                    else:
                        continue
                    cand = 7 + sub if ri == 0 else 11 + ri * 4 + sub
                    if best is None or cand < best:
                        best = cand
                if best is None:
                    continue
                tier = best
        else:
            q = wd
            nq = db.normalize_title(wd) or wd
            alias_norms = [a[0] for a in aliases]
            if name == q or norm == nq or any(an == nq for an in alias_norms):
                tier = 0
            elif name.startswith(q) or norm.startswith(nq):
                tier = 1
            elif any(an.startswith(nq) for an in alias_norms):
                tier = 2
            elif q in name or (nq and nq in norm):
                tier = 3
            elif any(nq and nq in an for an in alias_norms):
                tier = 4
            elif len(q) >= 2 and q in act:
                tier = 5
            else:
                continue

        scored.append((
            tier,
            -int(r["source_count"] or 0),
            0 if norm in _classic_norm_set() else 1,
            -float(r["hot_score"] or 0),
            len(name),
            r["vod_time"] or "",
            -int(r["id"]),
            int(r["id"]),
        ))
    scored.sort()
    return [x[-1] for x in scored]


def _group_search_ids(conn, ids: List[int], max_versions: int = 8) -> List[Tuple[int, List[int]]]:
    """Collapse dub/edition variants (粤语版/国语版/普通话版...) into one result group."""
    if not ids:
        return []
    ph = ",".join("?" for _ in ids)
    rows = conn.execute(
        f"SELECT id, cat_id, core_title, vod_name FROM vods WHERE id IN ({ph})",
        ids,
    ).fetchall()
    by_id = {r["id"]: r for r in rows}
    groups: Dict[str, List[int]] = {}
    order: List[str] = []
    for vid in ids:
        r = by_id.get(vid)
        if r is None:
            continue
        core = r["core_title"] or db.core_title(r["vod_name"])
        key = f"{db._media_group(r['cat_id'])}:{core or r['vod_name']}"
        if key not in groups:
            groups[key] = []
            order.append(key)
        if len(groups[key]) < max_versions:
            groups[key].append(vid)
    out: List[Tuple[int, List[int]]] = []
    for k in order:
        members = groups[k]
        # Prefer the clean base title (without 粤语版/国语版 suffix) as the representative.
        rep = members[0]
        for vid in members:
            r = by_id.get(vid)
            if r is not None and not db.extract_version_label(r["vod_name"]):
                rep = vid
                break
        ordered_members = [rep] + [v for v in members if v != rep]
        out.append((rep, ordered_members))
    return out


_SEARCH_LOG_COUNTER = 0


def _log_search(conn, keyword: str, local_hits: int, remote_hits: int, total_hits: int,
                elapsed_ms: int, partial: int = 0, cached: int = 0) -> None:
    global _SEARCH_LOG_COUNTER
    try:
        with conn:
            conn.execute(
                """
                INSERT INTO search_log
                    (keyword, norm_key, ts, local_hits, remote_hits, total_hits, elapsed_ms, partial, cached)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    keyword[:80], keyword.lower()[:80], int(time.time()), int(local_hits),
                    int(remote_hits), int(total_hits), int(elapsed_ms), int(partial), int(cached),
                ),
            )
            _SEARCH_LOG_COUNTER += 1
            if _SEARCH_LOG_COUNTER % 100 == 0:
                conn.execute(
                    "DELETE FROM search_log WHERE id <= (SELECT COALESCE(MAX(id), 0) FROM search_log) - 5000"
                )
    except Exception:
        pass


def perform_search(wd: str, pg: int, base_url: str, allow_remote: bool = True) -> Dict:
    global _SEARCH_CACHE_EPOCH
    start_mono = time.monotonic()
    wd = db.to_simplified(wd.strip())
    key = wd.lower()
    wd_alnum = re.sub(r"[^a-z0-9]+", "", key)
    is_ascii = bool(wd_alnum) and bool(_RE_ASCII_SEARCH.match(key))

    cached_groups: Optional[List[Tuple[int, List[int]]]] = None
    cached_hit = False
    with _SEARCH_CACHE_LOCK:
        entry = _SEARCH_CACHE.get(key)
        if entry and entry[2] == _SEARCH_CACHE_EPOCH and start_mono - entry[0] < entry[3]:
            cached_groups = entry[1]
            cached_hit = True

    conn = db.connect_db()
    try:
        if cached_groups is None:
            # 1. Local SQLite candidates (strict prefix ladder + aliases).
            strong_ids, weak_ids, strong_hits = _local_search_ids(conn, wd, wd_alnum, is_ascii)

            # 2. Sparse local record? Translate Pinyin -> Chinese via title_index and fan out upstream.
            remote_queries: List[str] = []
            if allow_remote:
                if is_ascii and len(wd_alnum) >= 2 and strong_hits < 6:
                    for sg in db.query_suggestions(conn, wd_alnum, limit=6):
                        if not any(prev in sg for prev in remote_queries):
                            remote_queries.append(sg)
                        if len(remote_queries) >= 3:
                            break
                    if not remote_queries and len(wd_alnum) >= 4:
                        remote_queries.append(wd_alnum)
                elif not is_ascii and len(wd) >= 2 and strong_hits < 10:
                    remote_queries.append(wd)

            remote_ids: List[int] = []
            remote_attempted = bool(remote_queries)
            if remote_queries:
                health = db.get_source_health_map(conn)
                now_ts = int(time.time())
                cur_sources, _, _ = get_sources_snapshot()
                active = [s for s in cur_sources if health.get(s["key"], {}).get("cooldown_until", 0) <= now_ts]
                if not active:
                    active = cur_sources

                def query_one(src: Dict, qword: str):
                    data, latency_ms = db.fetch_source_json(
                        HTTP_SESSION, src["api"], {"ac": "detail", "wd": qword, "pg": 1}, timeout=(1.5, 3.0)
                    )
                    return src, qword, data, latency_ms

                futs = []
                target_sources = active[:6] if len(remote_queries) > 1 else active
                for qword in remote_queries:
                    for s in target_sources:
                        futs.append(SEARCH_POOL.submit(query_one, s, qword))
                done, _ = concurrent.futures.wait(futs, timeout=SEARCH_DEADLINE_SEC)

                for f in done:
                    try:
                        src, qword, data, latency_ms = f.result()
                    except Exception:
                        continue
                    if not data or not isinstance(data.get("list"), list):
                        with conn:
                            db.record_source_fail(conn, src["key"])
                        continue
                    with conn:
                        db.record_source_ok(conn, src["key"], latency_ms)
                    if data["list"]:
                        upserted = db.upsert_items(conn, src, data["list"], force_kids=False, allow_unclassified=True)
                        remote_ids.extend(upserted)

            if remote_ids:
                with _SEARCH_CACHE_LOCK:
                    _SEARCH_CACHE_EPOCH += 1
            candidates = list(dict.fromkeys(strong_ids + remote_ids + weak_ids))
            ranked = _rank_search_candidates(
                conn, candidates, wd, wd_alnum, is_ascii, remote_queries if allow_remote else []
            )
            cached_groups = _group_search_ids(conn, ranked)

            if allow_remote and (remote_attempted or strong_hits >= (6 if is_ascii else 10)):
                if remote_attempted:
                    ttl = SEARCH_TTL_SEC if (remote_ids or strong_hits >= (6 if is_ascii else 10)) else 15.0
                else:
                    ttl = 60.0
                with _SEARCH_CACHE_LOCK:
                    if len(_SEARCH_CACHE) > 300:
                        oldest = sorted(_SEARCH_CACHE.items(), key=lambda kv: kv[1][0])[:150]
                        for k, _ in oldest:
                            _SEARCH_CACHE.pop(k, None)
                    _SEARCH_CACHE[key] = (start_mono, cached_groups, _SEARCH_CACHE_EPOCH, ttl)

        total = len(cached_groups)
        if allow_remote:
            _log_search(
                conn, wd,
                len(cached_groups) if cached_hit else strong_hits,
                len(remote_ids) if not cached_hit else 0,
                total,
                int((time.monotonic() - start_mono) * 1000),
                0,
                1 if cached_hit else 0,
            )

        pagecount = max(1, math.ceil(total / PAGE_SIZE)) if total else 1
        start = (pg - 1) * PAGE_SIZE
        page_groups = cached_groups[start : start + PAGE_SIZE]
        page_ids = [g[0] for g in page_groups]

        if page_ids:
            ph = ",".join("?" for _ in page_ids)
            rows_map = {
                r["id"]: r
                for r in conn.execute(f"SELECT * FROM vods WHERE id IN ({ph})", page_ids).fetchall()
            }
            ordered_rows = [rows_map[i] for i in page_ids if i in rows_map]
            items = assemble_vods(conn, ordered_rows, base_url, full_routes=False)

            member_ids = [mid for _, members in page_groups for mid in members]
            phm = ",".join("?" for _ in member_ids)
            mem_rows = {
                r["id"]: r
                for r in conn.execute(
                    f"SELECT id, vod_name, vod_year, vod_remarks, vod_area FROM vods WHERE id IN ({phm})",
                    member_ids,
                ).fetchall()
            }
            versions_by_rep: Dict[int, List[Dict]] = {}
            for rep_id, members in page_groups:
                if len(members) > 1:
                    versions_by_rep[rep_id] = [
                        {
                            "vod_id": mid,
                            "vod_name": mem_rows[mid]["vod_name"],
                            "vod_year": mem_rows[mid]["vod_year"] or "",
                            "vod_remarks": mem_rows[mid]["vod_remarks"] or "",
                            "vod_area": mem_rows[mid]["vod_area"] or "",
                        }
                        for mid in members if mid in mem_rows
                    ]
            for item in items:
                vs = versions_by_rep.get(item["vod_id"])
                if vs:
                    item["versions"] = vs
        else:
            items = []

        return {
            "code": 1,
            "msg": "数据列表",
            "page": pg,
            "pagecount": pagecount,
            "limit": str(PAGE_SIZE),
            "total": total,
            "partial": bool(allow_remote is False and not cached_hit),
            "list": items,
        }
    finally:
        conn.close()


HOT_EXPR = "hot_score"

CHANNEL_QUERIES = {
    10: ("cat_id = 2 AND vod_pic != ''", f"{HOT_EXPR} DESC, vod_time DESC, id DESC"),
    11: ("cat_id = 3 AND vod_pic != ''", f"{HOT_EXPR} DESC, vod_time DESC, id DESC"),
    1:  ("is_kids = 1", f"{HOT_EXPR} DESC, rank_score DESC, id DESC"),
    2:  ("cat_id = 2", f"{HOT_EXPR} DESC, source_count DESC, vod_time DESC, id DESC"),
    3:  ("cat_id = 3", f"{HOT_EXPR} DESC, source_count DESC, vod_time DESC, id DESC"),
    4:  ("cat_id = 4", f"{HOT_EXPR} DESC, source_count DESC, vod_time DESC, id DESC"),
    5:  ("cat_id = 5", f"{HOT_EXPR} DESC, source_count DESC, vod_time DESC, id DESC"),
    6:  ("cat_id = 6", f"{HOT_EXPR} DESC, source_count DESC, vod_time DESC, id DESC"),
    21: ("cat_id = 2 AND sub_type IN ('动作片','战争片')", f"{HOT_EXPR} DESC, vod_time DESC, id DESC"),
    22: ("cat_id = 2 AND sub_type = '喜剧片'", f"{HOT_EXPR} DESC, vod_time DESC, id DESC"),
    23: ("cat_id = 2 AND sub_type IN ('科幻片','奇幻片','冒险片','灾难片')", f"{HOT_EXPR} DESC, vod_time DESC, id DESC"),
    24: ("cat_id = 2 AND sub_type IN ('剧情片','历史片','家庭片')", f"{HOT_EXPR} DESC, vod_time DESC, id DESC"),
    25: ("cat_id = 2 AND sub_type = '爱情片'", f"{HOT_EXPR} DESC, vod_time DESC, id DESC"),
    26: ("cat_id = 2 AND sub_type IN ('恐怖片','惊悚片','悬疑片','犯罪片')", f"{HOT_EXPR} DESC, vod_time DESC, id DESC"),
    27: ("(sub_type = '动画电影' OR (is_kids = 1 AND max_ep <= 2))", f"{HOT_EXPR} DESC, vod_time DESC, id DESC"),
    31: ("cat_id = 3 AND sub_type = '国产剧'", f"{HOT_EXPR} DESC, vod_time DESC, id DESC"),
    32: ("cat_id = 3 AND sub_type = '欧美剧'", f"{HOT_EXPR} DESC, vod_time DESC, id DESC"),
    33: ("cat_id = 3 AND sub_type IN ('韩剧','日剧')", f"{HOT_EXPR} DESC, vod_time DESC, id DESC"),
    34: ("cat_id = 3 AND sub_type = '港台剧'", f"{HOT_EXPR} DESC, vod_time DESC, id DESC"),
}

SORT_SQL = {
    "hot": f"{HOT_EXPR} DESC, source_count DESC, vod_time DESC, id DESC",
    "new": f"vod_time DESC, {HOT_EXPR} DESC, source_count DESC, id DESC",
    "classic": (
        "(CASE WHEN CAST(substr(vod_year, 1, 4) AS INTEGER) BETWEEN 1950 AND 2020 THEN 0 ELSE 1 END) ASC, "
        "source_count DESC, "
        "(CASE WHEN vod_remarks NOT LIKE '%TC%' AND vod_remarks NOT LIKE '%枪%' "
        "AND vod_remarks NOT LIKE '%尝鲜%' THEN 1 ELSE 0 END) DESC, "
        f"{HOT_EXPR} DESC, id DESC"
    ),
}

WEST_COUNTRIES = (
    "美国", "英国", "法国", "德国", "西班牙", "意大利", "加拿大", "澳大利亚",
    "欧美", "俄罗斯", "瑞典", "丹麦", "挪威", "荷兰", "比利时", "波兰",
    "爱尔兰", "土耳其", "新西兰", "巴西", "墨西哥", "阿根廷",
)
AREA_KEYS = ("cn", "hk", "tw", "jp", "kr", "west", "other")


def _area_filter_sql(area_filter: str):
    if not area_filter:
        return "", []
    key = "west" if area_filter in ("us", "eu") else area_filter
    if key not in AREA_KEYS:
        return "", []
    return "area_codes LIKE ?", [f"%,{key},%"]


def _year_filter_sql(year_filter: str):
    if not year_filter:
        return "", []
    if re.fullmatch(r"(19|20)\d{2}", year_filter):
        return "vod_year LIKE ?", [f"{year_filter}%"]
    if re.fullmatch(r"(19|20)\d{2}-(19|20)\d{2}", year_filter):
        y1, y2 = year_filter.split("-")
        lo, hi = int(y1), int(y2)
        if lo > hi:
            lo, hi = hi, lo
        return "CAST(substr(vod_year, 1, 4) AS INTEGER) BETWEEN ? AND ?", [lo, hi]
    if year_filter == "classic":
        return "CAST(substr(vod_year, 1, 4) AS INTEGER) BETWEEN 1950 AND 2019", []
    return "", []


def _build_where(base_where, area_filter="", year_filter="", genre_filter="",
                 use_area=True, use_year=True, use_genre=True):
    parts = [base_where]
    params = []
    if use_area and area_filter:
        sql, ps = _area_filter_sql(area_filter)
        if sql:
            parts.append(sql)
            params.extend(ps)
    if use_genre and genre_filter and re.fullmatch(r"[a-z0-9_]+", genre_filter):
        parts.append("EXISTS (SELECT 1 FROM vod_tags vt WHERE vt.vod_id = vods.id AND vt.tag = ?)")
        params.append(genre_filter)
    if use_year and year_filter:
        sql, ps = _year_filter_sql(year_filter)
        if sql:
            parts.append(sql)
            params.extend(ps)
    where_sql = " AND ".join(f"({w})" for w in parts)
    return where_sql, params


def _area_key_match(area: str, key: str) -> bool:
    a = area or ""
    if key == "cn":
        return ("中国大陆" in a or "大陆" in a or "国产" in a or "内地" in a or a == "中国")
    if key == "hk":
        return ("香港" in a or "港台" in a)
    if key == "tw":
        return "台湾" in a
    if key == "jp":
        return "日本" in a
    if key == "kr":
        return ("韩国" in a or "韩" in a)
    if key == "west":
        return any(c in a for c in WEST_COUNTRIES)
    if key == "other":
        if not a:
            return False
        return not any(_area_key_match(a, k) for k in ("cn", "hk", "tw", "jp", "kr", "west"))
    return False


def compute_facets(conn, t: int, area_filter: str, year_filter: str, genre_filter: str):
    if t not in CHANNEL_QUERIES:
        return None
    base_where, _ = CHANNEL_QUERIES[t]
    out = {"genre": {}, "area": {}, "year": {}}

    # total under all current filters
    where_all, params_all = _build_where(base_where, area_filter, year_filter, genre_filter)
    out["total"] = conn.execute(f"SELECT COUNT(*) FROM vods WHERE {where_all}", params_all).fetchone()[0]

    # genre counts: keep area + year, ignore current genre
    where_g, params_g = _build_where(base_where, area_filter, year_filter, "", use_genre=False)
    out["genre"]["__all__"] = conn.execute(f"SELECT COUNT(*) FROM vods WHERE {where_g}", params_g).fetchone()[0]
    for r in conn.execute(
        f"SELECT vt.tag AS tag, COUNT(*) AS n FROM vods JOIN vod_tags vt ON vt.vod_id = vods.id "
        f"WHERE {where_g} GROUP BY vt.tag",
        params_g,
    ).fetchall():
        out["genre"][r["tag"]] = r["n"]

    # area counts: keep genre + year, ignore current area
    where_a, params_a = _build_where(base_where, "", year_filter, genre_filter, use_area=False)
    out["area"]["__all__"] = conn.execute(f"SELECT COUNT(*) FROM vods WHERE {where_a}", params_a).fetchone()[0]
    counts = {k: 0 for k in AREA_KEYS}
    for r in conn.execute(
        f"SELECT area_codes, COUNT(*) AS n FROM vods WHERE {where_a} GROUP BY area_codes",
        params_a,
    ).fetchall():
        for c in (r["area_codes"] or "").strip(",").split(","):
            if c in counts:
                counts[c] += r["n"]
    out["area"].update(counts)

    # year counts: keep genre + area, ignore current year
    where_y, params_y = _build_where(base_where, area_filter, "", genre_filter, use_year=False)
    out["year"]["__all__"] = conn.execute(f"SELECT COUNT(*) FROM vods WHERE {where_y}", params_y).fetchone()[0]
    for r in conn.execute(
        f"SELECT substr(vod_year, 1, 4) AS y, COUNT(*) AS n FROM vods WHERE {where_y} GROUP BY y",
        params_y,
    ).fetchall():
        y = r["y"] or ""
        if y.isdigit() and len(y) == 4:
            out["year"][y] = r["n"]
    return out


def _diversify_rows(rows):
    """Round-robin regions within a page so the "全部" list does not become one-region-only."""
    if len(rows) <= 2:
        return list(rows)
    buckets = {}
    order = []
    for r in rows:
        keys = r.keys()
        codes = (r["area_codes"] or "").strip(",").split(",") if "area_codes" in keys else []
        code = codes[0] if codes and codes[0] else "unknown"
        if code not in buckets:
            buckets[code] = []
            order.append(code)
        buckets[code].append(r)
    if len(buckets) <= 1:
        return list(rows)
    out = []
    idx = 0
    while len(out) < len(rows):
        progressed = False
        for k in order:
            if idx < len(buckets[k]):
                out.append(buckets[k][idx])
                progressed = True
        idx += 1
        if not progressed:
            break
    return out


HOME_SECTION_SPECS = [
    ("hot", "热门推荐", "vod_pic != ''", False),
    ("movie", "电影热榜", "cat_id = 2 AND vod_pic != ''", True),
    ("drama", "热播剧", "cat_id = 3 AND vod_pic != ''", True),
    ("anime", "动漫精选", "cat_id = 4 AND vod_pic != ''", True),
    ("kids", "少儿动画", "is_kids = 1 AND vod_pic != ''", True),
    ("doc", "纪录片", "cat_id = 5 AND vod_pic != ''", True),
    ("variety", "综艺", "cat_id = 6 AND vod_pic != ''", True),
]


def assemble_home_sections(conn, base_url: str, limit_per_section: int = 8):
    sections = []
    for key, title, where, diversify in HOME_SECTION_SPECS:
        rows = conn.execute(
            f"SELECT * FROM vods WHERE ({where}) ORDER BY {HOT_EXPR} DESC, source_count DESC, "
            f"vod_time DESC, id DESC LIMIT ?",
            (limit_per_section * 2 if diversify else limit_per_section,),
        ).fetchall()
        if diversify:
            rows = _diversify_rows(rows)[:limit_per_section]
        items = assemble_vods(conn, rows, base_url, full_routes=False)
        if items:
            sections.append({"key": key, "title": title, "items": items})
    return sections


def assemble_detail_with_variants(conn, req_ids: List[int], base_url: str) -> List[Dict]:
    """Return detail items, merging same-core-title dub/edition variants as extra routes."""
    results: List[Dict] = []
    for rid in req_ids:
        base_row = conn.execute("SELECT * FROM vods WHERE id = ?", (rid,)).fetchone()
        if base_row is None:
            continue
        core = base_row["core_title"] or db.core_title(base_row["vod_name"])
        rows = [base_row]
        if core:
            variants = conn.execute(
                """
                SELECT * FROM vods
                WHERE core_title = ? AND cat_id = ? AND id != ?
                ORDER BY hot_score DESC, source_count DESC, id ASC LIMIT 7
                """,
                (core, base_row["cat_id"], rid),
            ).fetchall()
            rows.extend(variants)
        pairs = []
        for idx, row in enumerate(rows):
            wait = LINE_PROBE_WAIT_SEC if idx == 0 else 0.0
            its = assemble_vods(conn, [row], base_url, full_routes=True, probe_wait_sec=wait)
            if its:
                pairs.append((row, its[0]))
        if not pairs:
            continue
        base_item = pairs[0][1]
        if len(pairs) > 1:
            froms: List[str] = []
            urls: List[str] = []
            merged_keys: List[str] = []
            for idx, (row, item) in enumerate(pairs):
                label = db.extract_version_label(row["vod_name"])
                if not label:
                    label = "原版" if idx == 0 else f"版本{idx + 1}"
                fs = (item.get("vod_play_from") or "").split("$$$")
                us = (item.get("vod_play_url") or "").split("$$$")
                ks = item.get("vod_route_keys") or []
                for fi, (f, u) in enumerate(zip(fs, us)):
                    if not f or not u:
                        continue
                    froms.append(f"{label}·{f}")
                    urls.append(u)
                    merged_keys.append(ks[fi] if fi < len(ks) else "")
            base_item["vod_play_from"] = "$$$".join(froms[:12])
            base_item["vod_play_url"] = "$$$".join(urls[:12])
            base_item["vod_route_keys"] = merged_keys[:12]
        base_item["versions"] = [
            {
                "vod_id": row["id"],
                "vod_name": row["vod_name"],
                "vod_year": row["vod_year"] or "",
                "vod_remarks": row["vod_remarks"] or "",
                "vod_area": row["vod_area"] or "",
            }
            for row, _ in pairs
        ]
        results.append(base_item)
    return results


# ---------------- HTTP Handler ----------------

def optimize_poster_bytes(raw: bytes) -> Optional[Tuple[bytes, str]]:
    """Resize and transcode any poster (PNG/WEBP/huge JPEG) into a lightweight Baseline RGB JPEG for Android 5.1."""
    with IMG_DECODE_SEM:
        try:
            with Image.open(io.BytesIO(raw)) as im:
                im = ImageOps.exif_transpose(im)
                if im.mode in ("RGBA", "LA") or (im.mode == "P" and "transparency" in im.info):
                    rgba = im.convert("RGBA")
                    bg = Image.new("RGB", rgba.size, (20, 20, 20))
                    bg.paste(rgba, mask=rgba.split()[-1])
                    im = bg
                elif im.mode != "RGB":
                    im = im.convert("RGB")
                im.thumbnail((POSTER_MAX_W, POSTER_MAX_H), Image.Resampling.LANCZOS)
                buf = io.BytesIO()
                im.save(buf, format="JPEG", quality=POSTER_QUALITY, optimize=True, progressive=False)
                return buf.getvalue(), "image/jpeg"
        except Exception:
            return None
        finally:
            if _LIBC is not None:
                try:
                    _LIBC.malloc_trim(0)
                except Exception:
                    pass


class TVBoxHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def _public_base(self) -> str:
        if PUBLIC_BASE_ENV:
            return PUBLIC_BASE_ENV
        host = (self.headers.get("Host") or "127.0.0.1:8080").strip()
        return f"http://{host}"

    def _send_json(self, obj: Dict, status: int = 200) -> None:
        data = json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(data)

    def _send_error_text(self, status: int, msg: str) -> None:
        data = msg.encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(data)

    def do_HEAD(self):
        parsed = urllib.parse.urlsplit(self.path)
        if parsed.path.startswith("/api.php/proxy/img"):
            q = urllib.parse.parse_qs(parsed.query)
            target = decode_and_verify_url(q.get("u", [""])[0], q.get("s", [""])[0])
            if not target or not is_safe_public_url(target):
                self.send_response(403)
                self.send_header("Content-Length", "0")
                self.send_header("Connection", "close")
                self.end_headers()
                return
            self.send_response(200)
            self.send_header("Content-Type", "image/jpeg")
            self.send_header("Content-Length", "0")
            self.send_header("Connection", "close")
            self.end_headers()
            return
        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", "0")
        self.send_header("Connection", "close")
        self.end_headers()

    def do_GET(self):
        try:
            parsed = urllib.parse.urlsplit(self.path)
            path = parsed.path
            q = urllib.parse.parse_qs(parsed.query, keep_blank_values=True)

            if path == "/api.php/health":
                self._handle_health()
            elif path == "/api.php/proxy/img":
                self._handle_proxy_img(q)
            elif path == "/api.php/proxy/m3u8":
                self._handle_proxy_m3u8(q)
            elif path == "/api.php/proxy/seg":
                self._handle_proxy_seg(q)
            elif path in ("/dashboard", "/api.php/dashboard"):
                self._send_error_text(404, "Not Found")
            elif path.startswith("/api.php"):
                self._handle_vod_api(q)
            else:
                self._send_error_text(404, "Not Found")
        except (BrokenPipeError, ConnectionResetError):
            pass
        except Exception as e:
            try:
                self._send_json({"code": 0, "msg": str(e)[:120], "list": []}, status=500)
            except Exception:
                pass

    def _handle_health(self) -> None:
        conn = db.connect_db()
        try:
            tot = conn.execute("SELECT COUNT(*) FROM vods").fetchone()[0]
            routes = conn.execute("SELECT COUNT(*) FROM vod_sources").fetchone()[0]
            kids = conn.execute("SELECT COUNT(*) FROM vods WHERE is_kids = 1").fetchone()[0]
            tidx = conn.execute("SELECT COUNT(*) FROM title_index").fetchone()[0]
            cats = {
                db.CAT_NAME_MAP.get(r[0], str(r[0])): r[1]
                for r in conn.execute("SELECT cat_id, COUNT(*) FROM vods GROUP BY cat_id").fetchall()
            }
            health = db.get_source_health_map(conn)
        finally:
            conn.close()
        self._send_json({
            "ok": True,
            "uptime_sec": int(time.time()) - START_TIME,
            "proxy_img": PROXY_IMG,
            "proxy_play_mode": PROXY_PLAY_MODE,
            "page_size": PAGE_SIZE,
            "total_vods": tot,
            "total_routes": routes,
            "title_index_count": tidx,
            "kids_count": kids,
            "categories": cats,
            "sources_configured": len(get_sources_snapshot()[0]),
            "source_health": health,
        })

    def _handle_vod_api(self, q: Dict[str, List[str]]) -> None:
        ac = (q.get("ac", [""])[0] or "").strip().lower()
        ids_raw = (q.get("ids", [""])[0] or "").strip()
        wd = (q.get("wd", [""])[0] or "").strip()
        t_raw = (q.get("t", [""])[0] or "").strip()
        pg_raw = (q.get("pg", ["1"])[0] or "1").strip()
        sort_mode = (q.get("sort", [""])[0] or "").strip().lower()
        year_filter = (q.get("year", [""])[0] or "").strip().lower()
        area_filter = (q.get("area", [""])[0] or "").strip().lower()
        genre_filter = (q.get("genre", [""])[0] or "").strip().lower()
        allow_remote = (q.get("remote", ["1"])[0] or "1").strip() != "0"

        t = int(t_raw) if t_raw.isdigit() else 0
        pg = max(1, int(pg_raw)) if pg_raw.isdigit() else 1
        base_url = self._public_base()

        # 0. Instant Pinyin/Chinese autocomplete suggestions from 100k title_index
        if ac == "suggest":
            rich = (q.get("rich", ["0"])[0] or "0").strip() == "1"
            conn = db.connect_db()
            try:
                if rich:
                    suggs = db.query_suggestions_rich(conn, wd, limit=8) if wd else []
                    for sg in suggs:
                        if sg.get("vod_pic"):
                            sg["vod_pic"] = rewrite_pic(sg["vod_pic"], base_url)
                else:
                    suggs = db.query_suggestions(conn, wd, limit=8) if wd else []
            finally:
                conn.close()
            self._send_json({"code": 1, "list": suggs})
            return

        # 0.5 Facet counts for the TV filter sheet (类型 / 地区 / 年份)
        if ac == "facets":
            conn = db.connect_db()
            try:
                facets = compute_facets(conn, t, area_filter, year_filter, genre_filter)
            finally:
                conn.close()
            if facets is None:
                self._send_json({"code": 0, "msg": "unsupported", "total": 0})
            else:
                self._send_json({"code": 1, "facets": facets})
            return

        # 0.7 Client technical line health report (startup success / timeout / error), no user score involved.
        if ac == "line_report":
            vid_raw = (q.get("id", [""])[0] or "").strip()
            route_key = (q.get("key", [""])[0] or "").strip()
            ok = 1 if (q.get("ok", ["0"])[0] or "").strip() in ("1", "true", "True") else 0
            ms_raw = (q.get("ms", ["0"])[0] or "0").strip()
            ms = int(ms_raw) if ms_raw.isdigit() else 0
            w_raw = (q.get("w", ["0"])[0] or "0").strip()
            h_raw = (q.get("h", ["0"])[0] or "0").strip()
            rw = int(w_raw) if w_raw.isdigit() else 0
            rh = int(h_raw) if h_raw.isdigit() else 0
            if not vid_raw.isdigit() or not re.fullmatch(r"[A-Za-z0-9_\-|]{1,80}", route_key):
                self._send_json({"code": 0, "msg": "invalid report"})
                return
            conn = db.connect_db()
            try:
                with conn:
                    conn.execute(
                        """
                        INSERT INTO line_reports (vod_id, route_key, source_key, ok, startup_ms, width, height, ts)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT(vod_id, route_key) DO UPDATE SET
                            source_key = excluded.source_key, ok = excluded.ok,
                            startup_ms = excluded.startup_ms,
                            width = CASE WHEN excluded.width > 0 THEN excluded.width ELSE width END,
                            height = CASE WHEN excluded.height > 0 THEN excluded.height ELSE height END,
                            ts = excluded.ts
                        """,
                        (int(vid_raw), route_key, route_key.split("|")[0], ok, ms, rw, rh, int(time.time())),
                    )
            finally:
                conn.close()
            self._send_json({"code": 1})
            return

        # Only core TVBox-compatible actions are exposed; removed admin/stats endpoints return unsupported.
        if ac not in ("", "list", "detail", "suggest", "facets"):
            self._send_json({"code": 0, "msg": "unsupported", "list": []})
            return

        # 1. Detail by single or comma-separated batch IDs
        if ids_raw:
            req_ids = []
            seen = set()
            for part in ids_raw.split(","):
                p = part.strip()
                if p.isdigit():
                    val = int(p)
                    if val not in seen:
                        seen.add(val)
                        req_ids.append(val)
            if not req_ids:
                self._send_json({"code": 1, "msg": "数据列表", "page": 1, "pagecount": 1, "limit": str(PAGE_SIZE), "total": 0, "list": []})
                return
            conn = db.connect_db()
            try:
                ph = ",".join("?" for _ in req_ids)
                rows_map = {
                    r["id"]: r
                    for r in conn.execute(f"SELECT * FROM vods WHERE id IN ({ph})", req_ids).fetchall()
                }
                items = assemble_detail_with_variants(conn, req_ids, base_url)
            finally:
                conn.close()
            self._send_json({
                "code": 1,
                "msg": "数据列表",
                "page": 1,
                "pagecount": 1,
                "limit": str(len(items) or 1),
                "total": len(items),
                "list": items,
            })
            return

        # 2. Keyword search (handles both ac=list&wd= and ac=detail&wd=)
        if wd:
            self._send_json(perform_search(wd, pg, base_url, allow_remote=allow_remote))
            return

        # 3. Home / Class list (ac=list or empty, without category t)
        if ac in ("", "list") and t == 0:
            conn = db.connect_db()
            try:
                rows = conn.execute(
                    """
                    SELECT * FROM vods
                    WHERE vod_pic != '' AND source_count >= 3
                    ORDER BY hot_score DESC, vod_time DESC, id DESC
                    LIMIT ?
                    """,
                    (HOME_LIMIT,),
                ).fetchall()
                if len(rows) < HOME_LIMIT:
                    rows = conn.execute(
                        """
                        SELECT * FROM vods
                        WHERE vod_pic != ''
                        ORDER BY rank_score DESC, vod_time DESC, id DESC
                        LIMIT ?
                        """,
                        (HOME_LIMIT,),
                    ).fetchall()
                items = assemble_vods(conn, rows, base_url, full_routes=False)
                sections = assemble_home_sections(conn, base_url)
            finally:
                conn.close()
            self._send_json({
                "code": 1,
                "msg": "数据列表",
                "page": 1,
                "pagecount": 1,
                "limit": str(len(items)),
                "total": len(items),
                "class": [{"type_id": i, "type_pid": 0, "type_name": n} for i, n in db.CATS],
                "sections": sections,
                "list": items,
            })
            return

        # 4. Paginated category listing (curated hot / main / genre channels)
        conn = db.connect_db()
        try:
            offset = (pg - 1) * PAGE_SIZE
            if t in CHANNEL_QUERIES:
                base_where, default_order = CHANNEL_QUERIES[t]
                where_sql, params = _build_where(base_where, area_filter, year_filter, genre_filter)
                order_sql = SORT_SQL.get(sort_mode, default_order)
                total = conn.execute(f"SELECT COUNT(*) FROM vods WHERE {where_sql}", params).fetchone()[0]
                rows = conn.execute(
                    f"SELECT * FROM vods WHERE {where_sql} ORDER BY {order_sql} LIMIT ? OFFSET ?",
                    (*params, PAGE_SIZE, offset),
                ).fetchall()
                if sort_mode in ("", "hot") and not area_filter and t in (1, 2, 3, 4, 5, 6):
                    rows = _diversify_rows(rows)
                override_tid = t
            else:
                area_sql, area_params = _area_filter_sql(area_filter)
                extra_where = f" WHERE {area_sql}" if area_sql else ""
                total = conn.execute(f"SELECT COUNT(*) FROM vods{extra_where}", area_params).fetchone()[0]
                rows = conn.execute(
                    f"SELECT * FROM vods{extra_where} ORDER BY {HOT_EXPR} DESC, vod_time DESC, id DESC LIMIT ? OFFSET ?",
                    (*area_params, PAGE_SIZE, offset),
                ).fetchall()
                override_tid = None

            items = assemble_vods(conn, rows, base_url, full_routes=False, override_type_id=override_tid)
        finally:
            conn.close()

        pagecount = max(1, math.ceil(total / PAGE_SIZE)) if total else 1
        self._send_json({
            "code": 1,
            "msg": "数据列表",
            "page": pg,
            "pagecount": pagecount,
            "limit": str(PAGE_SIZE),
            "total": total,
            "list": items,
        })

    # ---------------- Android 5.1 HTTP Proxies ----------------

    def _handle_proxy_img(self, q: Dict[str, List[str]]) -> None:
        target = decode_and_verify_url(q.get("u", [""])[0], q.get("s", [""])[0])
        if not target:
            self._send_error_text(403, "Forbidden")
            return

        h = hashlib.sha256(target.encode("utf-8")).hexdigest()
        sub = os.path.join(db.IMG_CACHE_DIR, h[:2])
        cache_file = os.path.join(sub, h)
        meta_file = cache_file + ".ct"

        # Serve from disk cache if present
        if os.path.isfile(cache_file):
            try:
                ct = "image/jpeg"
                if os.path.isfile(meta_file):
                    with open(meta_file, "r", encoding="utf-8") as mf:
                        ct = mf.read().strip() or ct
                with open(cache_file, "rb") as cf:
                    body = cf.read()
                self.send_response(200)
                self.send_header("Content-Type", ct)
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Cache-Control", "public, max-age=604800")
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(body)
                return
            except OSError:
                pass

        if not PROXY_SEM.acquire(timeout=5.0):
            self._send_error_text(503, "Busy")
            return
        try:
            _ip = urllib.parse.urlsplit(target)
            resp, _ = safe_get(target, headers={"Accept": "image/*,*/*;q=0.8", "Referer": f"{_ip.scheme}://{_ip.netloc}/"}, timeout=(3.0, 8.0), stream=True)
            if resp is None:
                self._send_error_text(403, "Blocked")
                return
            try:
                if resp.status_code != 200:
                    self._send_error_text(502, f"Upstream {resp.status_code}")
                    return
                ct = (resp.headers.get("Content-Type") or "image/jpeg").split(";")[0].strip().lower()
                if not (ct.startswith("image/") or ct == "application/octet-stream"):
                    self._send_error_text(502, "Invalid image type")
                    return
                if ct == "application/octet-stream":
                    ct = "image/jpeg"

                chunks = []
                size = 0
                for chunk in resp.iter_content(chunk_size=16384):
                    if not chunk:
                        continue
                    size += len(chunk)
                    if size > MAX_IMG_BYTES:
                        self._send_error_text(413, "Image too large")
                        return
                    chunks.append(chunk)
                raw_body = b"".join(chunks)
            finally:
                resp.close()

            opt = optimize_poster_bytes(raw_body)
            if opt is None:
                self._send_error_text(502, "Corrupt image")
                return
            body, ct = opt

            # Write disk cache atomically
            try:
                os.makedirs(sub, exist_ok=True)
                tmp = f"{cache_file}.{threading.get_ident()}.tmp"
                with open(tmp, "wb") as tf:
                    tf.write(body)
                os.replace(tmp, cache_file)
                with open(meta_file, "w", encoding="utf-8") as mf:
                    mf.write(ct)
            except OSError:
                pass

            self.send_response(200)
            self.send_header("Content-Type", ct)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "public, max-age=604800")
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(body)
        finally:
            PROXY_SEM.release()

    def _handle_proxy_m3u8(self, q: Dict[str, List[str]]) -> None:
        target = decode_and_verify_url(q.get("u", [""])[0], q.get("s", [""])[0])
        if not target:
            self._send_error_text(403, "Forbidden")
            return
        if not PROXY_SEM.acquire(timeout=5.0):
            self._send_error_text(503, "Busy")
            return
        try:
            resp, final_url = safe_get(target, timeout=(4.0, 12.0), stream=True)
            if resp is None:
                self._send_error_text(403, "Blocked")
                return
            try:
                if resp.status_code != 200:
                    self._send_error_text(502, f"Upstream {resp.status_code}")
                    return

                ct = (resp.headers.get("Content-Type") or "").lower()
                # Peek first chunk to confirm whether it's actually an M3U8 playlist
                it = resp.iter_content(chunk_size=32768)
                first = next(it, b"")
                if b"#EXTM3U" not in first[:1024] and "mpegurl" not in ct:
                    # Direct media stream fallback
                    self.send_response(200)
                    self.send_header("Content-Type", resp.headers.get("Content-Type") or "application/octet-stream")
                    if resp.headers.get("Content-Length"):
                        self.send_header("Content-Length", resp.headers["Content-Length"])
                    self.send_header("Connection", "close")
                    self.end_headers()
                    if first:
                        self.wfile.write(first)
                    for chunk in it:
                        if chunk:
                            self.wfile.write(chunk)
                    return

                buf = [first]
                size = len(first)
                for chunk in it:
                    if not chunk:
                        continue
                    size += len(chunk)
                    if size > MAX_M3U8_BYTES:
                        self._send_error_text(413, "Playlist too large")
                        return
                    buf.append(chunk)
                text = b"".join(buf).decode("utf-8", errors="ignore")
            finally:
                resp.close()

            base_url = self._public_base()
            out_lines: List[str] = []
            next_is_playlist = False

            def rewrite_tag_uri(match):
                raw_uri = match.group(1)
                abs_uri = urllib.parse.urljoin(final_url, raw_uri)
                ep_kind = "m3u8" if ".m3u8" in abs_uri.lower() else "seg"
                return f'URI="{encode_proxy_url(base_url, ep_kind, abs_uri)}"'

            for raw_line in text.splitlines():
                line = raw_line.strip()
                if not line:
                    out_lines.append("")
                    continue
                if line.startswith("#"):
                    if 'URI="' in line:
                        line = _RE_HLS_URI.sub(rewrite_tag_uri, line)
                    next_is_playlist = line.startswith("#EXT-X-STREAM-INF")
                    out_lines.append(line)
                    continue
                abs_u = urllib.parse.urljoin(final_url, line)
                if next_is_playlist or ".m3u8" in urllib.parse.urlsplit(abs_u).path.lower():
                    out_lines.append(encode_proxy_url(base_url, "m3u8", abs_u))
                else:
                    out_lines.append(encode_proxy_url(base_url, "seg", abs_u))
                next_is_playlist = False

            body = ("\n".join(out_lines) + "\n").encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/vnd.apple.mpegurl")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-cache")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(body)
        finally:
            PROXY_SEM.release()

    def _handle_proxy_seg(self, q: Dict[str, List[str]]) -> None:
        target = decode_and_verify_url(q.get("u", [""])[0], q.get("s", [""])[0])
        if not target:
            self._send_error_text(403, "Forbidden")
            return
        if not PROXY_SEM.acquire(timeout=8.0):
            self._send_error_text(503, "Busy")
            return
        try:
            fwd_headers = {}
            if self.headers.get("Range"):
                fwd_headers["Range"] = self.headers["Range"]
            resp, _ = safe_get(target, headers=fwd_headers, timeout=(4.0, 20.0), stream=True)
            if resp is None:
                self._send_error_text(403, "Blocked")
                return
            try:
                if resp.status_code not in (200, 206):
                    self._send_error_text(502, f"Upstream {resp.status_code}")
                    return
                self.send_response(resp.status_code)
                self.send_header("Content-Type", resp.headers.get("Content-Type") or "video/mp2t")
                for hdr in ("Content-Length", "Content-Range", "Accept-Ranges"):
                    if resp.headers.get(hdr):
                        self.send_header(hdr, resp.headers[hdr])
                self.send_header("Cache-Control", "public, max-age=3600")
                self.send_header("Access-Control-Allow-Origin", "*")
                self.send_header("Connection", "close")
                self.end_headers()
                for chunk in resp.iter_content(chunk_size=32768):
                    if chunk:
                        self.wfile.write(chunk)
            finally:
                resp.close()
        finally:
            PROXY_SEM.release()


class ReusableThreadingHTTPServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True
    request_queue_size = 64


def main() -> None:
    db.init_db()
    # Make sure every locally known title (and the curated classics) is searchable
    # by Pinyin initials right after boot.
    try:
        conn = db.connect_db()
        try:
            db.seed_title_index(conn)
            db.sync_vods_to_title_index(conn)
            db.backfill_vod_tags(conn)
            db.backfill_core_titles(conn)
            db.backfill_area_codes(conn)
        finally:
            conn.close()
    except Exception as e:
        print(f"title_index warmup failed: {e}", flush=True)
    server = ReusableThreadingHTTPServer((LISTEN_HOST, LISTEN_PORT), TVBoxHandler)

    def _shutdown(signum, frame):
        threading.Thread(target=server.shutdown, daemon=True).start()

    signal.signal(signal.SIGTERM, _shutdown)
    signal.signal(signal.SIGINT, _shutdown)
    print(
        f"tvbox-agg listening on {LISTEN_HOST}:{LISTEN_PORT} | "
        f"sources={len(SOURCES)} | page_size={PAGE_SIZE} | "
        f"proxy_img={PROXY_IMG} | proxy_play={PROXY_PLAY_MODE}",
        flush=True,
    )
    server.serve_forever()


if __name__ == "__main__":
    main()
