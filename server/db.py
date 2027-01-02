#!/usr/bin/env python3
"""Shared database, precision classification, consensus reconciliation, and HTTP helpers."""

import datetime
import json
import os
import re
import socket
import sqlite3
import time
import unicodedata
import urllib.parse
import xml.etree.ElementTree as ET
from typing import Dict, Iterable, List, Optional, Tuple

import requests
import urllib3
from requests.adapters import HTTPAdapter

try:
    from pypinyin import Style as _PyStyle, lazy_pinyin as _lazy_pinyin, load_phrases_dict as _load_phrases_dict
    _load_phrases_dict({
        "长津湖": [["chang"], ["jin"], ["hu"]],
        "长安": [["chang"], ["an"]],
        "长城": [["chang"], ["cheng"]],
        "长春": [["chang"], ["chun"]],
        "长相思": [["chang"], ["xiang"], ["si"]],
        "长风": [["chang"], ["feng"]],
        "长歌": [["chang"], ["ge"]],
        "长空": [["chang"], ["kong"]],
        "长月": [["chang"], ["yue"]],
        "长夜": [["chang"], ["ye"]],
        "长生": [["chang"], ["sheng"]],
        "藏海传": [["zang"], ["hai"], ["zhuan"]],
        "甄嬛传": [["zhen"], ["huan"], ["zhuan"]],
        "如懿传": [["ru"], ["yi"], ["zhuan"]],
        "芈月传": [["mi"], ["yue"], ["zhuan"]],
        "楚乔传": [["chu"], ["qiao"], ["zhuan"]],
        "武林外传": [["wu"], ["lin"], ["wai"], ["zhuan"]],
        "白蛇传": [["bai"], ["she"], ["zhuan"]],
        "斗罗": [["dou"], ["luo"]],
        "斗破": [["dou"], ["po"]],
        "重案": [["zhong"], ["an"]],
        "行尸": [["xing"], ["shi"]],
        "阿凡达": [["a"], ["fan"], ["da"]],
        "王朝": [["wang"], ["chao"]],
    })
    _HAS_PYPINYIN = True
except Exception:
    _HAS_PYPINYIN = False

try:
    from zhconv import convert as _zh_convert
except Exception:
    _zh_convert = None

urllib3.disable_warnings(urllib3.exceptions.InsecureRequestWarning)

# Force IPv4 globally (VPS blocks outbound IPv6 to Cloudflare ranges)
_ORIG_GETADDRINFO = socket.getaddrinfo


def _ipv4_getaddrinfo(host, port, family=0, type=0, proto=0, flags=0):
    return _ORIG_GETADDRINFO(host, port, socket.AF_INET, type, proto, flags)


socket.getaddrinfo = _ipv4_getaddrinfo

APP_DIR = os.environ.get("TVBOX_APP_DIR", "/srv/apps/tvbox")
DATA_DIR = os.environ.get("TVBOX_DATA_DIR", "/srv/data/tvbox")
DB_PATH = os.environ.get("TVBOX_DB_PATH", os.path.join(DATA_DIR, "tvbox.db"))
SOURCES_PATH = os.environ.get("TVBOX_SOURCES_PATH", os.path.join(APP_DIR, "sources.json"))
KIDS_KEYWORDS_PATH = os.environ.get("TVBOX_KIDS_PATH", os.path.join(APP_DIR, "kids_keywords.json"))
CLASSICS_PATH = os.environ.get("TVBOX_CLASSICS_PATH", os.path.join(APP_DIR, "classic_seeds.json"))
SECRET_PATH = os.environ.get("TVBOX_SECRET_PATH", os.path.join(DATA_DIR, "secret.key"))
IMG_CACHE_DIR = os.environ.get("TVBOX_IMG_CACHE_DIR", os.path.join(DATA_DIR, "cache", "img"))

USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
)

CATS = [
    (10, "热门电影"),
    (11, "热播剧"),
    (1, "动画片"),
    (2, "最新电影"),
    (3, "电视剧"),
    (4, "动漫"),
    (5, "纪录片"),
    (6, "综艺"),
    (21, "动作片"),
    (22, "喜剧片"),
    (23, "科幻片"),
    (24, "剧情片"),
    (25, "爱情片"),
    (26, "恐怖悬疑"),
    (27, "动画电影"),
    (31, "国产剧"),
    (32, "欧美剧"),
    (33, "日韩剧"),
    (34, "港台剧"),
]
CAT_NAME_MAP = dict(CATS)

NSFW_KEYWORDS = (
    "伦理", "福利", "午夜", "成人", "写真", "理论", "里番", "擦边", "情色", "三级",
    "无码", "有码", "麻豆", "糖心", "自拍", "偷拍",
)
JUNK_TYPE_KEYWORDS = NSFW_KEYWORDS + (
    "短剧", "爽剧", "爽文", "反转", "脑洞", "女恋", "女频",
    "言情总裁", "现代都市", "古装仙侠", "穿越年代", "年代穿越",
    "重生民国", "闪婚", "现代言情", "AI漫剧", "AI制作", "漫剧",
    "解说", "预告", "花絮", "体育", "足球", "篮球", "网球", "台球", "斯诺克", "赛事",
)
TITLE_JUNK_KEYWORDS = (
    "解说", "同人AI", "AI剧", "AI漫", "AI短片", "预告片", "先导片",
    "花絮", "几分钟看完", "速看", "电影剪辑",
)

# Dark / teen / adult anime signals that must NEVER enter kids t=1
NON_KIDS_ANIME_HINTS = NSFW_KEYWORDS + (
    "恐怖", "惊悚", "血腥", "丧尸", "僵尸", "杀戮", "鬼片", "电锯", "虐杀", "R级", "限制级",
    "鬼灭", "进击的巨人", "咒术回战", "夏洛特", "春宵苦短", "白小飞", "尸兄", "镇魂街",
    "死灵法师", "诡异", "修仙", "玄幻", "动态漫画", "斗罗", "斗破", "完美世界", "吞噬星空",
    "遮天", "凡人修仙", "沧元图", "仙逆", "大主宰", "灵武大陆", "无上神帝", "全民转职",
    "全民御兽", "开局签到", "毒医", "神帝", "剑尊", "魔道", "天官赐福", "诡秘", "恶魔",
    "黑暗", "复仇", "三国第一部", "假面骑士", "香肠派对", "怪异", "末日", "成仙",
)

# Genuine family / kids cartoons & family animated films (allowed in t=1 动画片)
KIDS_SAFE_HINTS = (
    "小猪佩奇", "汪汪队", "熊出没", "超级飞侠", "喜羊羊", "宝宝巴士", "儿歌",
    "托马斯", "海绵宝宝", "猫和老鼠", "哆啦A梦", "蜡笔小新", "猪猪侠", "奥特曼",
    "小马宝莉", "贝乐虎", "大头儿子", "小头爸爸", "巴啦啦", "铠甲勇士", "海底小纵队",
    "巧虎", "葫芦娃", "黑猫警长", "舒克贝塔", "蓝精灵", "冰雪奇缘", "疯狂动物城",
    "功夫熊猫", "小黄人", "神偷奶爸", "玩具总动员", "驯龙高手", "冰河世纪", "海底总动员",
    "寻梦环游记", "头脑特工队", "超能陆战队", "疯狂原始人", "马达加斯加", "怪兽电力",
    "飞屋环游记", "无敌破坏王", "狮子王", "米奇", "唐老鸭", "精灵宝可梦", "宝可梦",
    "神奇宝贝", "宠物小精灵", "樱桃小丸子", "愤怒的小鸟", "超级宝贝", "贝瓦", "兔小贝",
    "嘟拉", "叶罗丽", "开心超人", "赛尔号", "洛克王国", "熊大", "光头强", "哪吒之魔童",
    "哪吒传奇", "哪吒·魔童", "天赐灵机", "咕咕嘎嘎", "奥秘实验室", "启蒙", "早教",
    "亲子", "童话", "少儿", "儿童", "屁屁侦探", "萌鸡小队", "猪屁登", "棉花糖和云朵妈妈",
    "奶龙", "阿衰", "果宝特攻", "超兽武装", "百变马丁", "舒克和贝塔", "大耳朵图图",
    "麦兜", "加菲猫", "蓝猫", "虹猫蓝兔", "小鲤鱼历险记", "神兵小将", "哪吒闹海",
    "西游记之大圣归来", "长安三万里", "白蛇：缘起", "白蛇：浮生", "深海", "雄狮少年", "姜子牙",
    "汽车总动员", "赛车总动员", "机器人总动员", "美食总动员", "超人总动员", "勇敢传说",
    "海洋奇缘", "魔法满屋", "星愿", "疯狂元素城", "坏蛋联盟", "穿靴子的猫", "怪物史莱克",
    "里约大冒险", "精灵旅社", "欢乐好声音", "爱宠大机密", "帕丁顿熊", "彼得兔",
)

# Animated/anime title signals that must NEVER leak into live-action Movie (t=2)
ANIMATION_TITLE_HINTS = KIDS_SAFE_HINTS + (
    "动画电影", "动漫电影", "剧场版", "特别篇", "小剧场", "番外篇", "动态漫画",
    "3D动漫", "鬼灭之刃", "海贼王", "航海王", "火影忍者", "名侦探柯南", "七龙珠",
    "龙珠超", "进击的巨人", "咒术回战", "铃芽之旅", "你的名字", "天气之子", "千与千寻",
    "龙猫", "哈尔的移动城堡", "你想活出怎样的人生", "灌篮高手", "排球少年", "间谍过家家",
    "假面骑士", "三国第一部：争洛阳", "夏洛特", "春宵苦短", "白小飞", "火团团", "少虎孙仲谋",
)

_RE_HTML = re.compile(r"<[^>]+>")
_RE_BRACKET_NOISE = re.compile(
    r"[\(\[（【](?:HD|BD|TC|TS|4K|1080P|720P|超清|高清|标清|抢先版?|尝鲜版?|国语|粤语|英语|日语|韩语|"
    r"中字|中英双字|双语|字幕|无字|正片|全集|完结|更新至[^)\]）】]*|未删减版?|加长版?|修复版?|"
    r"国配|台配|中配|原声|(?:19|20)\d{2})[\)\]）】]",
    re.IGNORECASE,
)
_RE_SUFFIX_NOISE = re.compile(
    r"(?:HD中字|HD国语|HD粤语|BD中字|BD国语|TC抢先版?|TC中字|TS抢先版?|"
    r"抢先版|尝鲜版|未删减版|完整版|蓝光版?|4K版?|1080P|高清版?|正片|"
    r"国语版?|粤语版?|英语版?|英文版?|日语版?|韩语版?|中文版?|中配版?|台配版?|国配版?|原声版?|"
    r"3D动漫版|动态漫画)+$",
    re.IGNORECASE,
)
_RE_TRAILING_YEAR = re.compile(r"[\s\-_]*(?:19|20)\d{2}$")
_RE_PUNCT = re.compile(r"[\s·•:：\-—_~～!！?？,，.。'\"“”‘’()（）\[\]【】《》/\\|]+")
_RE_ALNUM_ONLY = re.compile(r"[^a-z0-9]+")
_RE_DIRECT_MEDIA = re.compile(r"\.(?:m3u8|mp4|flv|mkv|ts)(?:\?|$|#)", re.IGNORECASE)
_RE_BAD_ROUTE = re.compile(r"(?:yun|iframe|share|web|html|player)$", re.IGNORECASE)
_RE_SERIES_REMARKS = re.compile(r"(?:第\s*\d+\s*集|全\s*\d+\s*集|更新至?\s*\d+\s*集|更新第\s*\d+\s*集|全剧集)")
_RE_VARIETY_REMARKS = re.compile(r"(?:第\s*\d+\s*期|更新至?\s*\d+\s*期|期陪看|期加更|期抢鲜|期上|期下)")
_RE_CAM_REMARKS = re.compile(r"(?:TC|TS|枪版|抢先|尝鲜|CAM|清晰版)", re.IGNORECASE)

_CN_SEASON_MAP = [
    ("第二十", "第20"), ("第十九", "第19"), ("第十八", "第18"), ("第十七", "第17"),
    ("第十六", "第16"), ("第十五", "第15"), ("第十四", "第14"), ("第十三", "第13"),
    ("第十二", "第12"), ("第十一", "第11"), ("第十", "第10"), ("第九", "第9"),
    ("第八", "第8"), ("第七", "第7"), ("第六", "第6"), ("第五", "第5"),
    ("第四", "第4"), ("第三", "第3"), ("第二", "第2"), ("第一", "第1"),
]


def make_http_session(pool_size: int = 24) -> requests.Session:
    s = requests.Session()
    adapter = HTTPAdapter(pool_connections=pool_size, pool_maxsize=pool_size, max_retries=0)
    s.mount("http://", adapter)
    s.mount("https://", adapter)
    s.headers.update({"User-Agent": USER_AGENT, "Accept": "application/json, text/plain, */*"})
    return s


def load_secret_key() -> bytes:
    with open(SECRET_PATH, "r", encoding="utf-8") as f:
        return f.read().strip().encode("utf-8")


def clean_api_url(url: str) -> str:
    p = urllib.parse.urlsplit(url.strip())
    return urllib.parse.urlunsplit((p.scheme, p.netloc, p.path, "", ""))


def load_sources() -> List[Dict]:
    with open(SOURCES_PATH, "r", encoding="utf-8") as f:
        raw = json.load(f)
    out = []
    seen_apis = set()
    for idx, item in enumerate(raw):
        if isinstance(item, str):
            api = clean_api_url(item)
            if api in seen_apis:
                continue
            seen_apis.add(api)
            host = urllib.parse.urlsplit(api).netloc.split(":")[0]
            key = re.sub(r"[^a-z0-9]+", "_", host.lower()).strip("_") or f"src_{idx}"
            out.append({
                "key": key,
                "name": f"线路{idx + 1}",
                "api": api,
                "priority": 100 + idx,
                "enabled": True,
                "relay_ok": False,
                "extra_tids": {},
            })
        elif isinstance(item, dict):
            if not item.get("enabled", True):
                continue
            api = clean_api_url(item["api"])
            if api in seen_apis:
                continue
            seen_apis.add(api)
            out.append({
                "key": item["key"],
                "name": item.get("name") or item["key"],
                "api": api,
                "priority": int(item.get("priority", 100)),
                "enabled": True,
                "relay_ok": bool(item.get("relay_ok", False)),
                "extra_tids": item.get("extra_tids") or {},
            })
    out.sort(key=lambda x: x["priority"])
    return out


def load_kids_keywords() -> List[str]:
    try:
        with open(KIDS_KEYWORDS_PATH, "r", encoding="utf-8") as f:
            data = json.load(f)
        return [str(x).strip() for x in data if str(x).strip()]
    except Exception:
        return ["小猪佩奇", "汪汪队", "熊出没", "超级飞侠", "喜羊羊", "宝宝巴士", "海绵宝宝", "猫和老鼠"]


def load_classic_seeds() -> List[str]:
    try:
        with open(CLASSICS_PATH, "r", encoding="utf-8") as f:
            data = json.load(f)
        return [str(x).strip() for x in data if str(x).strip()]
    except Exception:
        return ["灌篮高手", "地球脉动", "肖申克的救赎", "星际穿越", "流浪地球", "庆余年", "武林外传", "甄嬛传"]


def connect_db() -> sqlite3.Connection:
    os.makedirs(os.path.dirname(DB_PATH), exist_ok=True)
    conn = sqlite3.connect(DB_PATH, timeout=15.0)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("PRAGMA synchronous=NORMAL")
    conn.execute("PRAGMA busy_timeout=15000")
    conn.execute("PRAGMA cache_size=-8000")
    conn.execute("PRAGMA temp_store=MEMORY")
    return conn


def init_db() -> None:
    conn = connect_db()
    try:
        conn.executescript(
            """
            CREATE TABLE IF NOT EXISTS vods (
                id           INTEGER PRIMARY KEY AUTOINCREMENT,
                merge_key    TEXT UNIQUE NOT NULL,
                norm_title   TEXT NOT NULL DEFAULT '',
                cat_id       INTEGER NOT NULL,
                sub_type     TEXT DEFAULT '',
                is_kids      INTEGER DEFAULT 0,
                vod_name     TEXT NOT NULL,
                vod_pic      TEXT DEFAULT '',
                vod_remarks  TEXT DEFAULT '',
                vod_year     TEXT DEFAULT '',
                vod_area     TEXT DEFAULT '',
                vod_actor    TEXT DEFAULT '',
                vod_director TEXT DEFAULT '',
                vod_content  TEXT DEFAULT '',
                vod_time     TEXT DEFAULT '',
                vod_sub      TEXT DEFAULT '',
                vod_en       TEXT DEFAULT '',
                vod_letter   TEXT DEFAULT '',
                vod_class    TEXT DEFAULT '',
                core_title   TEXT DEFAULT '',
                area_codes   TEXT DEFAULT '',
                source_count INTEGER DEFAULT 1,
                max_ep       INTEGER DEFAULT 1,
                rank_score   REAL DEFAULT 0,
                hot_score    REAL DEFAULT 0,
                pinyin_abbr  TEXT DEFAULT '',
                pinyin_full  TEXT DEFAULT '',
                updated_at   INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS vod_sources (
                vod_id           INTEGER NOT NULL,
                source_key       TEXT NOT NULL,
                source_name      TEXT NOT NULL,
                source_priority  INTEGER DEFAULT 100,
                remote_vod_id    TEXT NOT NULL,
                source_cat_id    INTEGER DEFAULT 0,
                source_type_name TEXT DEFAULT '',
                vod_play_from    TEXT NOT NULL,
                vod_play_url     TEXT NOT NULL,
                episode_count    INTEGER DEFAULT 1,
                vod_remarks      TEXT DEFAULT '',
                vod_time         TEXT DEFAULT '',
                updated_at       INTEGER NOT NULL,
                PRIMARY KEY (vod_id, source_key)
            );

            CREATE TABLE IF NOT EXISTS source_health (
                source_key     TEXT PRIMARY KEY,
                fail_count     INTEGER DEFAULT 0,
                avg_latency_ms INTEGER DEFAULT 1000,
                cooldown_until INTEGER DEFAULT 0,
                last_ok_at     INTEGER DEFAULT 0
            );

            CREATE INDEX IF NOT EXISTS idx_vods_cat_rank
                ON vods(cat_id, rank_score DESC, vod_time DESC, id DESC);
            CREATE INDEX IF NOT EXISTS idx_vods_kids_rank
                ON vods(is_kids, rank_score DESC, vod_time DESC, id DESC);
            CREATE INDEX IF NOT EXISTS idx_vods_home_rank
                ON vods(rank_score DESC, vod_time DESC, id DESC);
            CREATE INDEX IF NOT EXISTS idx_vods_norm
                ON vods(norm_title);
            CREATE INDEX IF NOT EXISTS idx_vods_name
                ON vods(vod_name);
            CREATE INDEX IF NOT EXISTS idx_vs_vod
                ON vod_sources(vod_id);
            """
        )
        # Safe migration for existing DB files
        cols = {r[1] for r in conn.execute("PRAGMA table_info(vods)").fetchall()}
        if "max_ep" not in cols:
            conn.execute("ALTER TABLE vods ADD COLUMN max_ep INTEGER DEFAULT 1")
        if "hot_score" not in cols:
            conn.execute("ALTER TABLE vods ADD COLUMN hot_score REAL DEFAULT 0")
        if "pinyin_abbr" not in cols:
            conn.execute("ALTER TABLE vods ADD COLUMN pinyin_abbr TEXT DEFAULT ''")
        if "pinyin_full" not in cols:
            conn.execute("ALTER TABLE vods ADD COLUMN pinyin_full TEXT DEFAULT ''")
        for col in ("vod_sub", "vod_en", "vod_letter", "vod_class", "core_title", "area_codes"):
            if col not in cols:
                conn.execute(f"ALTER TABLE vods ADD COLUMN {col} TEXT DEFAULT ''")
        conn.execute("CREATE INDEX IF NOT EXISTS idx_vods_cat_hot ON vods(cat_id, hot_score DESC, vod_time DESC, id DESC)")
        conn.execute("CREATE INDEX IF NOT EXISTS idx_vods_cat_sub ON vods(cat_id, sub_type, hot_score DESC, id DESC)")
        conn.execute("CREATE INDEX IF NOT EXISTS idx_vods_py_abbr ON vods(pinyin_abbr)")
        conn.execute("CREATE INDEX IF NOT EXISTS idx_vods_py_full ON vods(pinyin_full)")
        conn.execute("CREATE INDEX IF NOT EXISTS idx_vods_year ON vods(vod_year)")
        conn.execute("CREATE INDEX IF NOT EXISTS idx_vods_core_title ON vods(core_title, cat_id)")
        conn.execute("CREATE INDEX IF NOT EXISTS idx_vods_area_codes ON vods(area_codes)")
        conn.executescript(
            """
            CREATE TABLE IF NOT EXISTS title_index (
                norm_title  TEXT PRIMARY KEY,
                title       TEXT NOT NULL,
                pinyin_abbr TEXT NOT NULL,
                pinyin_full TEXT NOT NULL,
                weight      INTEGER DEFAULT 1,
                updated_at  INTEGER NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_tidx_abbr ON title_index(pinyin_abbr);
            CREATE INDEX IF NOT EXISTS idx_tidx_full ON title_index(pinyin_full);
            CREATE TABLE IF NOT EXISTS vod_tags (
                vod_id INTEGER NOT NULL,
                tag    TEXT NOT NULL,
                PRIMARY KEY (vod_id, tag)
            );
            CREATE INDEX IF NOT EXISTS idx_vod_tags_tag ON vod_tags(tag, vod_id);
            CREATE TABLE IF NOT EXISTS vod_aliases (
                vod_id      INTEGER NOT NULL,
                alias       TEXT NOT NULL,
                norm_alias  TEXT NOT NULL,
                pinyin_abbr TEXT NOT NULL DEFAULT '',
                pinyin_full TEXT NOT NULL DEFAULT '',
                kind        TEXT NOT NULL DEFAULT '',
                PRIMARY KEY (vod_id, norm_alias, kind)
            );
            CREATE INDEX IF NOT EXISTS idx_vod_aliases_norm ON vod_aliases(norm_alias);
            CREATE INDEX IF NOT EXISTS idx_vod_aliases_abbr ON vod_aliases(pinyin_abbr);
            CREATE INDEX IF NOT EXISTS idx_vod_aliases_full ON vod_aliases(pinyin_full);
            CREATE TABLE IF NOT EXISTS search_log (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                keyword     TEXT NOT NULL,
                norm_key    TEXT NOT NULL,
                ts          INTEGER NOT NULL,
                local_hits  INTEGER DEFAULT 0,
                remote_hits INTEGER DEFAULT 0,
                total_hits  INTEGER DEFAULT 0,
                elapsed_ms  INTEGER DEFAULT 0,
                partial     INTEGER DEFAULT 0,
                cached      INTEGER DEFAULT 0
            );
            CREATE INDEX IF NOT EXISTS idx_search_log_ts ON search_log(ts);
            CREATE TABLE IF NOT EXISTS line_probes (
                vod_id      INTEGER NOT NULL,
                source_key  TEXT NOT NULL,
                url_hash    TEXT NOT NULL DEFAULT '',
                status      TEXT NOT NULL DEFAULT 'unknown',
                playable    INTEGER NOT NULL DEFAULT 0,
                width       INTEGER DEFAULT 0,
                height      INTEGER DEFAULT 0,
                bandwidth   INTEGER DEFAULT 0,
                quality     TEXT DEFAULT '',
                ttfb_ms     INTEGER DEFAULT 0,
                speed_kb_s  INTEGER DEFAULT 0,
                is_master   INTEGER DEFAULT 0,
                probed_at   INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (vod_id, source_key)
            );
            CREATE INDEX IF NOT EXISTS idx_line_probes_vod ON line_probes(vod_id);
            CREATE TABLE IF NOT EXISTS line_reports (
                vod_id      INTEGER NOT NULL,
                route_key   TEXT NOT NULL,
                source_key  TEXT DEFAULT '',
                ok          INTEGER NOT NULL DEFAULT 0,
                startup_ms  INTEGER DEFAULT 0,
                width       INTEGER DEFAULT 0,
                height      INTEGER DEFAULT 0,
                ts          INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (vod_id, route_key)
            );
            CREATE INDEX IF NOT EXISTS idx_line_reports_vod ON line_reports(vod_id);
            CREATE TABLE IF NOT EXISTS backfill_state (
                source_key TEXT NOT NULL,
                scope      TEXT NOT NULL DEFAULT 'general',
                next_page  INTEGER NOT NULL DEFAULT 1,
                updated_at INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (source_key, scope)
            );
            CREATE TABLE IF NOT EXISTS merge_state (
                vod_id     INTEGER PRIMARY KEY,
                matched    INTEGER NOT NULL DEFAULT 0,
                status     TEXT DEFAULT '',
                updated_at INTEGER NOT NULL DEFAULT 0
            );
            """
        )
        lcols = {r[1] for r in conn.execute("PRAGMA table_info(line_reports)").fetchall()}
        if "width" not in lcols:
            conn.execute("ALTER TABLE line_reports ADD COLUMN width INTEGER DEFAULT 0")
        if "height" not in lcols:
            conn.execute("ALTER TABLE line_reports ADD COLUMN height INTEGER DEFAULT 0")
        conn.commit()
    finally:
        conn.close()


def normalize_title(name: str) -> str:
    s = unicodedata.normalize("NFKC", str(name or "")).strip()
    for cn, num in _CN_SEASON_MAP:
        if cn in s:
            s = s.replace(cn, num)
    s = _RE_BRACKET_NOISE.sub("", s).strip()
    s = _RE_SUFFIX_NOISE.sub("", s).strip()
    # Strip trailing 4-digit year if remaining title has >= 2 chars (keep e.g. "2012")
    stripped_yr = _RE_TRAILING_YEAR.sub("", s).strip()
    if len(_RE_PUNCT.sub("", stripped_yr)) >= 2:
        s = stripped_yr
    s = _RE_SUFFIX_NOISE.sub("", s).strip()
    s = _RE_PUNCT.sub("", s).lower()
    return s


def to_simplified(text: str) -> str:
    """Normalize traditional Chinese to simplified when zhconv is available."""
    s = str(text or "")
    if not s or _zh_convert is None:
        return s
    try:
        return _zh_convert(s, "zh-cn")
    except Exception:
        return s


_RE_TRAILING_BRACKET = re.compile(r"[\(\[（【]([^\)\]）】]*)[\)\]）】]\s*$")
_RE_VERSION_TOKENS = re.compile(
    r"(?:hd|bd|tc|ts|4k|1080p?|720p?|480p?|超清|高清|标清|蓝光|修复|未删减|完整|加长|删减|精编|"
    r"导演剪辑|抢先|尝鲜|正片|全集|完结|中字|中文字幕|中英双字|双语|字幕|原声|原音|"
    r"国语|粤语|普通话|国配|中配|台配|英配|台语|闽南语|听译|纯享|加更|国|粤|台|港|英|日|韩|版|配音)",
    re.IGNORECASE,
)


def _is_version_tag(text: str) -> bool:
    t = re.sub(r"\s+", "", str(text or "")).lower()
    if not t:
        return False
    pos = 0
    while pos < len(t):
        m = _RE_VERSION_TOKENS.match(t, pos)
        if not m or m.end() == pos:
            return False
        pos = m.end()
    return True


def core_title(name: str) -> str:
    """Base title used to collapse dubs/editions into one search result group."""
    s = unicodedata.normalize("NFKC", str(name or "")).strip()
    changed = True
    while changed:
        changed = False
        m = _RE_TRAILING_BRACKET.search(s)
        if m and _is_version_tag(m.group(1)):
            s = s[: m.start()].strip()
            changed = True
    s = re.sub(
        r"[\s\-_.·]*(?:hd|bd|tc|ts|4k|1080p?|720p?|超清|高清|蓝光|国语版?|粤语版?|普通话版?|"
        r"原声版?|中英双字|中文字幕|中字|双语|正片|完整版?|未删减版?|加长版?|修复版?|纯享版?|加更版?|"
        r"英文版?|英语版?|原声版?|台配版?|国配版?|中配版?|导演剪辑版?)+$",
        "",
        s,
        flags=re.IGNORECASE,
    ).strip()
    return normalize_title(s)


def extract_version_label(name: str) -> str:
    """Return a short human label such as 粤语版 / 国 / 普通话版 for a variant title."""
    s = unicodedata.normalize("NFKC", str(name or "")).strip()
    labels = []
    for m in re.finditer(r"[\(\[（【]([^\)\]）】]*)[\)\]）】]", s):
        content = m.group(1).strip()
        if _is_version_tag(content):
            labels.append(content)
    if labels:
        return labels[-1]
    m = re.search(
        r"(?:hd|bd|tc|ts|4k|1080p?|720p?|超清|高清|蓝光|国语版?|粤语版?|普通话版?|"
        r"原声版?|中英双字|中文字幕|中字|双语|正片|完整版?|未删减版?|加长版?|修复版?|纯享版?|加更版?)\s*$",
        s,
        flags=re.IGNORECASE,
    )
    return m.group(0).strip() if m else ""


def split_aliases(vod_sub: str, vod_en: str, title: str) -> List[Tuple[str, str, str, str]]:
    """Parse vod_sub / vod_en into (alias, norm_alias, pinyin_abbr, pinyin_full)."""
    raw_parts: List[str] = []
    for raw in (vod_sub or "", vod_en or ""):
        for part in re.split(r"[/,，、|;；\n]+", str(raw)):
            part = part.strip()
            if not part:
                continue
            raw_parts.append(part)
            # Some sources separate Traditional / Simplified aliases with a space.
            if re.search(r"[\u4e00-\u9fff]", part) and " " in part:
                for sp in part.split():
                    sp = sp.strip()
                    if len(sp) >= 2:
                        raw_parts.append(sp)
    title_norm = normalize_title(title)
    out: List[Tuple[str, str, str, str]] = []
    seen = set()
    for raw in raw_parts:
        alias = to_simplified(raw).strip()[:120]
        if len(alias) < 2:
            continue
        norm = normalize_title(alias)
        if not norm or len(norm) > 80 or norm == title_norm or norm in seen:
            continue
        seen.add(norm)
        abbr, full = compute_pinyin(alias)
        out.append((alias, norm, abbr, full))
    return out


def sync_vod_aliases(
    conn: sqlite3.Connection,
    vod_id: int,
    title: str,
    vod_sub: str = "",
    vod_en: str = "",
) -> List[Tuple[str, str, str, str]]:
    aliases = split_aliases(vod_sub, vod_en, title)
    conn.execute("DELETE FROM vod_aliases WHERE vod_id = ?", (vod_id,))
    for alias, norm, abbr, full in aliases:
        conn.execute(
            """
            INSERT OR IGNORE INTO vod_aliases
                (vod_id, alias, norm_alias, pinyin_abbr, pinyin_full, kind)
            VALUES (?, ?, ?, ?, ?, 'alias')
            """,
            (vod_id, alias, norm, abbr, full),
        )
    return aliases


WEST_AREA_KEYWORDS = (
    "美国", "英国", "法国", "德国", "西班牙", "意大利", "加拿大", "澳大利亚",
    "欧美", "俄罗斯", "瑞典", "丹麦", "挪威", "荷兰", "比利时", "波兰",
    "爱尔兰", "土耳其", "新西兰", "巴西", "墨西哥", "阿根廷",
)


def compute_area_codes(vod_area: str, sub_type: str = "", type_name: str = "") -> str:
    """Normalize raw country/region strings (and fall back to source category hints) into ,cn,jp,... codes."""
    a = str(vod_area or "")
    codes = set()
    if a:
        if ("中国大陆" in a or "大陆" in a or "国产" in a or "内地" in a or a == "中国"):
            codes.add("cn")
        if ("香港" in a or "港台" in a):
            codes.add("hk")
        if "台湾" in a:
            codes.add("tw")
        if "日本" in a:
            codes.add("jp")
        if ("韩国" in a or "韩" in a):
            codes.add("kr")
        if any(c in a for c in WEST_AREA_KEYWORDS):
            codes.add("west")
        if not codes:
            codes.add("other")
    if not codes:
        hint = f"{sub_type or ''} {type_name or ''}"
        if any(k in hint for k in ("国产", "大陆", "内地", "中国", "国漫")):
            codes.add("cn")
        if any(k in hint for k in ("香港", "港台", "港澳")):
            codes.add("hk")
        if "台湾" in hint:
            codes.add("tw")
        if any(k in hint for k in ("日本", "日漫", "日剧", "日韩")):
            codes.add("jp")
        if any(k in hint for k in ("韩国", "韩剧", "韩综", "日韩")):
            codes.add("kr")
        if any(k in hint for k in ("欧美", "美国", "英国")):
            codes.add("west")
        if any(k in hint for k in ("泰国", "泰剧")):
            codes.add("other")
    if not codes:
        return ""
    return "," + ",".join(sorted(codes)) + ","


def backfill_area_codes(conn: sqlite3.Connection) -> int:
    rows = conn.execute(
        "SELECT v.id, v.vod_area, v.sub_type, COALESCE((SELECT vs.source_type_name FROM vod_sources vs WHERE vs.vod_id = v.id ORDER BY vs.source_priority LIMIT 1), '') AS tn FROM vods v"
    ).fetchall()
    updates = []
    for r in rows:
        codes = compute_area_codes(r["vod_area"] or "", r["sub_type"] or "", r["tn"] or "")
        updates.append((codes, r["id"]))
    if updates:
        with conn:
            conn.executemany("UPDATE vods SET area_codes = ? WHERE id = ?", updates)
    return len(updates)


def backfill_core_titles(conn: sqlite3.Connection) -> int:
    rows = conn.execute("SELECT id, vod_name, core_title FROM vods").fetchall()
    updates = []
    for r in rows:
        core = core_title(r["vod_name"])
        if core != (r["core_title"] or ""):
            updates.append((core, r["id"]))
    if updates:
        with conn:
            conn.executemany("UPDATE vods SET core_title = ? WHERE id = ?", updates)
    return len(updates)


def compute_pinyin(name: str) -> Tuple[str, str]:
    """Return (pinyin_initials, pinyin_full) as pure lowercase alphanumeric strings for fast TV search."""
    s = unicodedata.normalize("NFKC", str(name or "")).strip()
    s = _RE_BRACKET_NOISE.sub("", s).strip()
    s = _RE_PUNCT.sub("", s)
    if not s:
        return "", ""
    if _HAS_PYPINYIN:
        abbr_raw = "".join(_lazy_pinyin(s, style=_PyStyle.FIRST_LETTER)).lower()
        full_raw = "".join(_lazy_pinyin(s, style=_PyStyle.NORMAL)).lower()
    else:
        abbr_raw = s.lower()
        full_raw = s.lower()
    abbr = _RE_ALNUM_ONLY.sub("", abbr_raw)[:64]
    full = _RE_ALNUM_ONLY.sub("", full_raw)[:160]
    return abbr, full


def backfill_pinyin(conn: sqlite3.Connection, force: bool = False) -> int:
    """Populate pinyin_abbr / pinyin_full for existing rows."""
    sql = "SELECT id, vod_name FROM vods" if force else "SELECT id, vod_name FROM vods WHERE pinyin_abbr = '' OR pinyin_abbr IS NULL"
    rows = conn.execute(sql).fetchall()
    if not rows:
        return 0
    updates = []
    for r in rows:
        abbr, full = compute_pinyin(r["vod_name"])
        updates.append((abbr, full, r["id"]))
    with conn:
        conn.executemany("UPDATE vods SET pinyin_abbr = ?, pinyin_full = ? WHERE id = ?", updates)
    return len(updates)


def _clean_index_title(raw_name: str) -> str:
    s = unicodedata.normalize("NFKC", str(raw_name or "")).strip()
    s = _RE_BRACKET_NOISE.sub("", s).strip()
    s = _RE_SUFFIX_NOISE.sub("", s).strip()
    return s[:80]


def upsert_title_index(conn: sqlite3.Connection, entries: Iterable[Tuple[str, str, int]]) -> int:
    """Batch-upsert lightweight (title, type_name, weight) records into title_index."""
    now = int(time.time())
    dedup: Dict[str, Tuple[str, str, str, int]] = {}
    for raw_name, raw_type, w in entries:
        if raw_type and any(k in raw_type for k in JUNK_TYPE_KEYWORDS):
            continue
        title = _clean_index_title(raw_name)
        if not title or len(title) < 2:
            continue
        if any(k in title for k in TITLE_JUNK_KEYWORDS) or any(k in title for k in NSFW_KEYWORDS):
            continue
        norm = normalize_title(title)
        if not norm or len(norm) < 2:
            continue
        abbr, full = compute_pinyin(title)
        if not abbr:
            continue
        prev = dedup.get(norm)
        if prev is None:
            dedup[norm] = (title, abbr, full, max(1, int(w)))
        else:
            better_title = title if 2 <= len(title) < len(prev[0]) else prev[0]
            dedup[norm] = (better_title, prev[1], prev[2], prev[3] + max(1, int(w)))

    if not dedup:
        return 0

    rows = [(norm, t, abbr, full, w, now) for norm, (t, abbr, full, w) in dedup.items()]
    with conn:
        conn.executemany(
            """
            INSERT INTO title_index (norm_title, title, pinyin_abbr, pinyin_full, weight, updated_at)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(norm_title) DO UPDATE SET
                title      = CASE WHEN length(excluded.title) < length(title) AND length(excluded.title) >= 2 THEN excluded.title ELSE title END,
                weight     = MIN(100, weight + excluded.weight),
                updated_at = excluded.updated_at
            """,
            rows,
        )
    return len(rows)


def sync_vods_to_title_index(conn: sqlite3.Connection) -> int:
    """Mirror all playable local vods into title_index with higher weight."""
    rows = conn.execute(
        "SELECT norm_title, vod_name, pinyin_abbr, pinyin_full, source_count FROM vods WHERE norm_title != '' AND pinyin_abbr != ''"
    ).fetchall()
    if not rows:
        return 0
    now = int(time.time())
    payload = []
    for r in rows:
        t = _clean_index_title(r["vod_name"]) or r["vod_name"]
        w = max(3, int(r["source_count"] or 1) * 3)
        payload.append((r["norm_title"], t, r["pinyin_abbr"], r["pinyin_full"], w, now))
    with conn:
        conn.executemany(
            """
            INSERT INTO title_index (norm_title, title, pinyin_abbr, pinyin_full, weight, updated_at)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(norm_title) DO UPDATE SET
                title      = CASE WHEN length(excluded.title) < length(title) AND length(excluded.title) >= 2 THEN excluded.title ELSE title END,
                weight     = MAX(weight, excluded.weight),
                updated_at = excluded.updated_at
            """,
            payload,
        )
    return len(payload)


def query_suggestions(conn: sqlite3.Connection, wd: str, limit: int = 8) -> List[str]:
    """Millisecond Pinyin/Chinese title autocomplete from title_index (100k+ catalog)."""
    q = str(wd or "").strip()
    if not q:
        return []
    key = q.lower()
    alnum = _RE_ALNUM_ONLY.sub("", key)
    is_ascii = bool(alnum) and bool(re.fullmatch(r"[a-z0-9\s\-_:：.'\"&+]+", key))

    out: List[str] = []
    seen = set()

    def _collect(rows):
        for r in rows:
            t = r["title"]
            if t and t not in seen:
                seen.add(t)
                out.append(t)
                if len(out) >= limit:
                    break

    if is_ascii:
        pfx = f"{alnum}%"
        rows = conn.execute(
            """
            SELECT title FROM title_index
            WHERE pinyin_abbr LIKE ? OR pinyin_full LIKE ?
            ORDER BY (pinyin_abbr = ?) DESC,
                     (pinyin_full = ?) DESC,
                     (pinyin_abbr LIKE ?) DESC,
                     (pinyin_full LIKE ?) DESC,
                     weight DESC,
                     length(title) ASC
            LIMIT ?
            """,
            (pfx, pfx, alnum, alnum, pfx, pfx, limit * 3),
        ).fetchall()
        _collect(rows)

        # Only fall back to "contains" for 4+ chars AND only on full pinyin / title.
        # Never match pinyin initials as a substring: HSH must not match 交换生活的我们(jhshdwm).
        if len(out) < limit and len(alnum) >= 4:
            any_q = f"%{alnum}%"
            rows2 = conn.execute(
                """
                SELECT title, norm_title, pinyin_full FROM title_index
                WHERE pinyin_full LIKE ? OR norm_title LIKE ?
                ORDER BY (pinyin_full LIKE ?) DESC, weight DESC, length(title) ASC
                LIMIT ?
                """,
                (any_q, any_q, pfx, limit * 6),
            ).fetchall()
            filtered = []
            for r in rows2:
                title = r["title"] or ""
                title_l = title.lower()
                norm_title = r["norm_title"] or ""
                full = r["pinyin_full"] or ""
                word_boundary = re.search(r"(?<![a-z0-9])" + re.escape(alnum), title_l) is not None
                norm_boundary = re.search(r"(?<![a-z0-9])" + re.escape(alnum), norm_title) is not None
                pure_cn = not re.search(r"[a-z]", title_l) and alnum in full
                if word_boundary or norm_boundary or pure_cn:
                    filtered.append(r)
            _collect(filtered)
    else:
        pfx = f"{q}%"
        any_q = f"%{q}%"
        norm_q = normalize_title(q) or q
        norm_any = f"%{norm_q}%"
        rows = conn.execute(
            """
            SELECT title FROM title_index
            WHERE title LIKE ? OR norm_title LIKE ?
            ORDER BY (title = ? OR norm_title = ?) DESC,
                     (title LIKE ? OR norm_title LIKE ?) DESC,
                     weight DESC,
                     length(title) ASC
            LIMIT ?
            """,
            (any_q, norm_any, q, norm_q, pfx, f"{norm_q}%", limit * 3),
        ).fetchall()
        _collect(rows)

    return out[:limit]


def query_suggestions_rich(conn: sqlite3.Connection, wd: str, limit: int = 8) -> List[Dict]:
    """Suggestions with lightweight metadata so the TV client can show a richer chip."""
    titles = query_suggestions(conn, wd, limit)
    if not titles:
        return []
    norms = [normalize_title(t) for t in titles]
    placeholders = ",".join("?" for _ in norms)
    rows = conn.execute(
        f"""
        SELECT id, norm_title, vod_name, vod_year, vod_area, vod_pic, cat_id
        FROM vods WHERE norm_title IN ({placeholders})
        ORDER BY hot_score DESC, source_count DESC, id DESC
        """,
        norms,
    ).fetchall()
    by_norm = {}
    for r in rows:
        by_norm.setdefault(r["norm_title"], r)
    out = []
    for t in titles:
        nr = normalize_title(t)
        r = by_norm.get(nr)
        item = {"title": t, "vod_id": 0, "year": "", "area": "", "type": "", "vod_pic": ""}
        if r is not None:
            item.update({
                "title": r["vod_name"] or t,
                "vod_id": int(r["id"]),
                "year": r["vod_year"] or "",
                "area": r["vod_area"] or "",
                "type": CAT_NAME_MAP.get(r["cat_id"], ""),
                "vod_pic": r["vod_pic"] or "",
            })
        out.append(item)
    return out


def seed_title_index(conn: sqlite3.Connection) -> int:
    """Seed curated classic titles into the pinyin catalog (idempotent, safe on every start)."""
    seeds = load_classic_seeds()
    now = int(time.time())
    rows = []
    for raw in seeds:
        title = _clean_index_title(raw)
        if not title or len(title) < 2:
            continue
        if any(k in title for k in TITLE_JUNK_KEYWORDS) or any(k in title for k in NSFW_KEYWORDS):
            continue
        norm = normalize_title(title)
        abbr, full = compute_pinyin(title)
        if not norm or not abbr:
            continue
        rows.append((norm, title, abbr, full, 8, now))
    if not rows:
        return 0
    with conn:
        conn.executemany(
            """
            INSERT INTO title_index (norm_title, title, pinyin_abbr, pinyin_full, weight, updated_at)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(norm_title) DO UPDATE SET
                title       = CASE WHEN length(excluded.title) < length(title) THEN excluded.title ELSE title END,
                pinyin_abbr = CASE WHEN pinyin_abbr = '' THEN excluded.pinyin_abbr ELSE pinyin_abbr END,
                pinyin_full = CASE WHEN pinyin_full = '' THEN excluded.pinyin_full ELSE pinyin_full END,
                weight      = MAX(weight, excluded.weight),
                updated_at  = excluded.updated_at
            """,
            rows,
        )
    return len(rows)


def clean_text(val: Optional[str], max_len: int = 500) -> str:
    if not val:
        return ""
    s = _RE_HTML.sub("", str(val)).replace("\r", " ").replace("\n", " ").strip()
    s = re.sub(r"\s+", " ", s)
    return s[:max_len]


def normalize_pic(pic: Optional[str], api_url: str) -> str:
    s = str(pic or "").strip()
    if not s:
        return ""
    if s.startswith("mac://"):
        s = "https://" + s[6:]
    elif s.startswith("//"):
        s = "https:" + s
    elif s.startswith("/"):
        s = urllib.parse.urljoin(api_url, s)
    if not s.startswith(("http://", "https://")):
        return ""
    return s


def _has_any(text: str, words: Iterable[str]) -> bool:
    for w in words:
        if w in text:
            return True
    return False


def _extract_sub_type(cat_id: int, tn: str) -> str:
    leaf = tn.split("/")[-1] if "/" in tn else tn
    if cat_id == 2:
        for k in ("动作", "喜剧", "科幻", "悬疑", "爱情", "恐怖", "惊悚", "剧情", "战争", "犯罪", "奇幻", "冒险", "灾难", "历史", "家庭", "4K"):
            if k in leaf:
                return k + ("电影" if k == "4K" else "片")
        return "电影"
    if cat_id == 3:
        for k, v in (
            ("国产", "国产剧"), ("大陆", "国产剧"), ("内地", "国产剧"),
            ("香港", "港台剧"), ("港澳", "港台剧"), ("台湾", "港台剧"), ("港台", "港台剧"),
            ("欧美", "欧美剧"), ("韩", "韩剧"), ("日", "日剧"), ("泰", "泰剧"),
        ):
            if k in leaf:
                return v
        return "电视剧"
    if cat_id == 4:
        for k, v in (("国产", "国漫"), ("中国", "国漫"), ("日本", "日漫"), ("日韩", "日漫"), ("欧美", "欧美动漫"), ("动画电影", "动画电影"), ("动漫电影", "动画电影"), ("动画片", "动画电影")):
            if k in leaf:
                return v
        return "动漫"
    if cat_id == 1:
        return "少儿动画"
    if cat_id == 5:
        return "纪录片"
    if cat_id == 6:
        return "综艺"
    return ""


def compute_rank_score(
    vod_time: str,
    source_count: int,
    vod_remarks: str,
    vod_name: str,
    vod_pic: str,
    cat_id: int,
) -> float:
    """Balance recency with multi-source credibility; penalize unverified single-source / CAM / PPT."""
    day_ord = 739000.0
    if vod_time and len(vod_time) >= 10:
        try:
            day_ord = float(datetime.date.fromisoformat(vod_time[:10]).toordinal())
        except ValueError:
            pass

    sc = max(1, int(source_count or 1))
    # Credibility boost: 10 sources = +18 days over 1 source
    cred = min(sc, 10) * 1.8
    penalty = 0.0
    if sc == 1:
        penalty += 6.0
    if not vod_pic:
        penalty += 8.0
    if _RE_CAM_REMARKS.search(vod_remarks or ""):
        penalty += 3.5
    if "动态漫画" in (vod_name or ""):
        penalty += 10.0
    if cat_id == 2 and ("特别篇" in (vod_name or "") or "小剧场" in (vod_name or "")):
        penalty += 4.0
    return round(day_ord + cred - penalty, 2)


_MAINSTREAM_AREAS = ("中国", "大陆", "内地", "香港", "台湾", "美国", "英国", "日本", "韩国", "法国", "德国", "加拿大", "澳大利亚")


def compute_hot_score(
    vod_time: str,
    vod_year: str,
    vod_area: str,
    source_count: int,
    vod_remarks: str,
    vod_name: str,
    vod_pic: str,
    cat_id: int,
) -> float:
    """Popularity-first score for 热门电影 / 热播剧 / genre charts."""
    sc = max(1, int(source_count or 1))
    score = min(sc, 12) * 3.5
    if sc == 1:
        score -= 10.0
    if not vod_pic:
        score -= 12.0

    # Release year freshness boost
    yr = 0
    if vod_year and len(vod_year) >= 4 and vod_year[:4].isdigit():
        yr = int(vod_year[:4])
    if yr >= 2026:
        score += 7.0
    elif yr == 2025:
        score += 5.0
    elif yr == 2024:
        score += 3.0
    elif yr >= 2020:
        score += 1.0

    # Mainstream cinema / drama region slight tie-breaker
    area = vod_area or ""
    if any(a in area for a in _MAINSTREAM_AREAS):
        score += 2.0

    # Prefer HD/正片 over CAM/TC rips; penalize PPT dynamic comics
    if _RE_CAM_REMARKS.search(vod_remarks or ""):
        score -= 5.0
    else:
        score += 2.0
    if "动态漫画" in (vod_name or ""):
        score -= 10.0

    # Mild recency tie-breaker (scaled so multi-source popularity dominates over raw upload minute)
    if vod_time and len(vod_time) >= 10:
        try:
            days_ago = max(0, (datetime.date.today() - datetime.date.fromisoformat(vod_time[:10])).days)
            score += max(0.0, 5.0 - days_ago * 0.15)
        except ValueError:
            pass
    return round(score, 2)


def classify_item(
    type_name: str,
    vod_name: str,
    vod_class: str = "",
    vod_remarks: str = "",
    episode_count: int = 1,
    force_kids: bool = False,
    allow_unclassified: bool = False,
) -> Optional[Tuple[int, int, str]]:
    """Return (cat_id, is_kids, sub_type) or None if rejected.

    Key guarantees:
    - t=2 电影 is 100% live-action movies (no cartoons, no animated movies, no multi-ep dramas, no commentary).
    - t=1 动画片 is 100% kid/family-safe cartoons & family animated films (no teen/dark anime, no AI fanfic).
    - t=4 动漫 holds general anime series + non-kids anime movies/OVAs.
    """
    tn = str(type_name or "").strip()
    vn = str(vod_name or "").strip()
    vc = str(vod_class or "").strip()
    vr = str(vod_remarks or "").strip()
    combined = f"{tn} {vc} {vn}"

    # 1. Always reject NSFW & title junk (commentary / AI fan-fic / trailers)
    if _has_any(tn, NSFW_KEYWORDS) or _has_any(vc, NSFW_KEYWORDS) or _has_any(vn, NSFW_KEYWORDS):
        return None
    if _has_any(vn, TITLE_JUNK_KEYWORDS):
        return None

    # 2. During background sync, also reject micro-dramas, sports, trailers
    if not allow_unclassified and _has_any(tn, JUNK_TYPE_KEYWORDS):
        return None

    leaf = tn.split("/")[-1] if "/" in tn else tn
    is_non_kids = _has_any(combined, NON_KIDS_ANIME_HINTS)
    is_kids_hint = (
        _has_any(tn, ("少儿", "儿童", "亲子", "幼教", "早教"))
        or _has_any(vc, ("少儿", "儿童", "亲子", "幼教", "早教", "益智", "童话", "启蒙"))
        or _has_any(vn, KIDS_SAFE_HINTS)
    )
    is_anim_signal = (
        _has_any(tn, ("动漫", "动画", "番剧", "少儿", "儿童"))
        or _has_any(vc, ("动画", "动漫", "少儿", "儿童"))
        or _has_any(vn, ANIMATION_TITLE_HINTS)
    )
    is_series_signal = episode_count >= 3 or bool(_RE_SERIES_REMARKS.search(vr))
    is_variety_signal = bool(_RE_VARIETY_REMARKS.search(vr))

    cat_id: Optional[int] = None
    is_kids = 0

    # A. Documentary (check before movie/drama to catch "电影/纪录片", "纪录剧集")
    if _has_any(tn, ("纪录", "记录", "纪实")):
        # Prevent rogue source putting dating variety show ("第1期陪看") into Documentary
        if is_variety_signal and "纪录" not in vc and "纪实" not in vc:
            cat_id = 6
        else:
            cat_id = 5

    # B. Variety
    elif _has_any(tn, ("综艺", "晚会", "演唱会", "脱口秀", "相声")):
        cat_id = 6

    # C. Dedicated kids category (e.g. 少儿动漫)
    elif _has_any(tn, ("少儿", "儿童", "亲子", "幼教", "早教")):
        if is_non_kids:
            cat_id = 4
            is_kids = 0
        else:
            cat_id = 1
            is_kids = 1

    # D. Animated movies / 动画片 / 动漫电影 -> NEVER goes to t=2 电影!
    elif leaf in ("动画片", "动画电影", "动漫电影") or _has_any(tn, ("动画电影", "动漫电影", "动画片")):
        if not is_non_kids and (is_kids_hint or force_kids):
            cat_id = 1
            is_kids = 1
        else:
            cat_id = 4
            is_kids = 0

    # E. General Anime
    elif _has_any(tn, ("动漫", "番剧")):
        cat_id = 4
        if not is_non_kids and (is_kids_hint or force_kids):
            is_kids = 1

    # F. Movies -> STRICTLY live-action movies!
    elif _has_any(
        tn,
        (
            "电影", "动作片", "喜剧片", "爱情片", "科幻片", "恐怖片", "剧情片",
            "战争片", "灾难片", "悬疑片", "犯罪片", "奇幻片", "冒险片", "惊悚片",
            "历史片", "家庭片", "音乐片", "西部片", "4K",
        ),
    ):
        if is_anim_signal:
            # Redirect animated movies accidentally filed under 喜剧片/奇幻片/动作片 out of Movie!
            if not is_non_kids and (is_kids_hint or force_kids):
                cat_id = 1
                is_kids = 1
            else:
                cat_id = 4
                is_kids = 0
        elif is_variety_signal:
            cat_id = 6
        elif is_series_signal or "小剧场" in vn:
            # Multi-episode drama mistakenly filed under Movie!
            cat_id = 3
        else:
            cat_id = 2

    # G. TV Dramas
    elif _has_any(
        tn,
        (
            "连续剧", "电视剧", "国产剧", "大陆剧", "内地剧", "香港剧", "港澳剧",
            "台湾剧", "港台剧", "韩剧", "韩国剧", "日剧", "日本剧", "欧美剧",
            "海外剧", "泰剧", "泰国剧", "马泰剧", "东南亚剧", "剧集",
        ),
    ):
        if is_variety_signal and "剧" not in vc:
            cat_id = 6
        else:
            cat_id = 3
            # Tokusatsu kids shows (奥特曼/铠甲勇士) filed as drama can also show in kids
            if not is_non_kids and _has_any(vn, ("奥特曼", "铠甲勇士", "巴啦啦")):
                is_kids = 1

    elif allow_unclassified:
        if is_anim_signal:
            cat_id = 1 if (not is_non_kids and (is_kids_hint or force_kids)) else 4
            is_kids = 1 if cat_id == 1 else 0
        elif is_variety_signal:
            cat_id = 6
        elif is_series_signal:
            cat_id = 3
        else:
            cat_id = 2
    else:
        return None

    # Allow force_kids ONLY for genuinely animated/kids items (never tag a live-action thriller!)
    if force_kids and not is_non_kids and cat_id in (1, 4):
        is_kids = 1

    # Final invariant: t=2 live-action movie NEVER has is_kids=1
    if cat_id == 2:
        is_kids = 0

    sub_type = _extract_sub_type(cat_id, tn)
    return cat_id, is_kids, sub_type


_MOVIE_SUB_TYPE_TAGS = {
    "动作片": "action",
    "喜剧片": "comedy",
    "爱情片": "romance",
    "科幻片": "scifi",
    "奇幻片": "fantasy",
    "悬疑片": "mystery",
    "惊悚片": "thriller",
    "恐怖片": "horror",
    "犯罪片": "crime",
    "战争片": "war",
    "剧情片": "drama",
    "冒险片": "adventure",
    "历史片": "history",
    "家庭片": "family",
    "灾难片": "disaster",
    "动画电影": "animation",
    "动画片": "animation",
    "古装片": "historical",
    "武侠片": "wuxia",
    "音乐片": "music",
    "西部片": "western",
    "运动片": "sports",
    "纪录片": "documentary",
}

# Lightweight editorial tags computed from the only metadata upstream gives us
# (source category + title + synopsis). They power the same 类型/地区/年份/排序
# filter sheet that mainstream TV apps offer for every channel.
_CAT_TAG_RULES = {
    2: [
        ("mystery", ("悬疑", "谜案", "凶手", "密室", "真相", "失踪", "侦探", "推理", "破案", "罪案")),
        ("crime", ("犯罪", "黑帮", "卧底", "黑社会", "杀手", "劫案", "绑架", "毒枭", "警探", "警察", "追凶", "监狱", "扫黑", "通缉")),
        ("fantasy", ("奇幻", "魔法", "仙境", "魔幻", "神话", "封神", "西游", "聊斋", "仙侠", "妖精")),
        ("adventure", ("冒险", "探险", "寻宝", "丛林", "荒岛", "航海", "远征", "夺宝")),
        ("historical", ("古装", "武侠", "江湖", "皇帝", "王爷", "功夫", "宗师", "武林")),
        ("scifi", ("科幻", "太空", "外星", "未来", "机器人", "人工智能", "星际", "时间旅行", "末日", "丧尸")),
        ("family", ("家庭", "亲情", "父子", "母女", "兄妹", "宠物", "治愈")),
        ("disaster", ("灾难", "地震", "海啸", "火山", "飓风", "洪水")),
        ("history", ("历史", "古代", "王朝", "帝国", "抗战", "传记")),
        ("music", ("音乐", "歌舞", "乐队", "歌手", "钢琴", "吉他")),
        ("war", ("战争", "抗战", "战火", "士兵", "狙击", "战场", "将军")),
        ("drama", ("剧情", "人生", "命运", "家族", "成长")),
    ],
    3: [
        ("historical", ("古装", "皇帝", "皇后", "王爷", "太子", "公主", "宫廷", "王朝", "朝堂", "侯府", "嫡女", "庶女", "大宋", "大明", "大唐", "大秦", "长安", "凤", "王妃", "郡主", "仙侠", "修仙", "上神", "帝君", "天君")),
        ("mystery", ("悬疑", "真相", "凶手", "案件", "谋杀", "谜", "秘密", "侦探", "推理", "失踪", "命案", "追凶", "破案", "罪案")),
        ("crime", ("犯罪", "黑帮", "毒枭", "走私", "绑架", "杀人", "凶手", "警察", "警探", "卧底", "扫黑", "反黑", "监狱", "通缉", "黑社会")),
        ("romance", ("爱情", "恋爱", "心动", "初恋", "婚姻", "结婚", "离婚", "前妻", "前夫", "总裁", "契约", "暗恋", "告白", "相亲", "闪婚", "良缘", "甜宠", "蜜恋", "佳人", "恋人", "宠爱")),
        ("urban", ("都市", "职场", "公司", "总裁", "白领", "创业", "商战", "写字楼", "北漂", "沪漂", "公寓", "邻居", "社区", "大厂")),
        ("family", ("家庭", "父母", "母亲", "父亲", "孩子", "亲情", "婆媳", "亲人", "女儿", "儿子", "家长", "一家")),
        ("comedy", ("喜剧", "搞笑", "爆笑", "欢喜", "笑", "奇葩", "逗", "囧")),
        ("fantasy", ("奇幻", "魔法", "仙侠", "修仙", "神仙", "妖族", "妖魔", "穿越", "重生", "系统", "天庭", "仙界", "灵", "幻境", "异能", "超能力", "神尊", "仙尊")),
        ("scifi", ("科幻", "太空", "宇宙", "外星", "未来", "机器人", "人工智能", "时间旅行", "星际", "三体", "末日", "丧尸", "基因")),
        ("youth", ("青春", "校园", "学生", "高考", "大学", "同桌", "少年", "毕业", "高中", "初中", "篮球", "游泳")),
        ("history", ("历史", "王朝", "朝堂", "将军", "战争", "抗战", "民国", "长征", "革命", "觉醒")),
        ("war", ("战争", "抗战", "军旅", "战场", "士兵", "部队", "军人", "特种兵", "志愿军", "敌后", "谍战", "狙击")),
        ("wuxia", ("武侠", "江湖", "侠客", "门派", "武林", "功夫", "宗师", "剑客", "少侠")),
        ("idol", ("偶像", "甜宠", "霸道总裁", "契约", "选秀", "练习生")),
        ("spy", ("谍战", "间谍", "特工", "卧底", "情报", "特务")),
        ("military", ("军旅", "军人", "部队", "士兵", "特种兵", "战场", "军营")),
        ("period", ("年代", "民国", "知青", "改革", "老字号", "七八十年代", "七十年代", "八十年代")),
        ("rural", ("农村", "乡村", "村庄", "农民", "扶贫", "致富", "屯", "山村", "支书")),
        ("drama", ("剧情", "命运", "人生", "家族", "奋斗", "成长", "传奇")),
    ],
    4: [
        ("hotblood", ("热血", "战斗", "对决", "决战", "武道", "忍", "死神", "火影", "海贼", "龙珠", "英雄", "冠军", "魔王", "勇者", "战神", "斗罗", "斗破", "吞噬", "完美世界", "凡人", "仙逆", "神帝", "剑尊", "至尊")),
        ("adventure", ("冒险", "探险", "旅程", "旅行", "异世界", "海岛", "海盗", "宝可梦", "数码", "魔导", "精灵", "勇者", "地下城", "迷宫")),
        ("comedy", ("搞笑", "喜剧", "爆笑", "沙雕", "呆", "搞笑", "兄", "搞怪", "日常", "轻松")),
        ("romance", ("恋爱", "恋爱", "甜蜜", "女友", "男友", "婚约", "心动", "告白", "约会", "伪恋", "青梅竹马", "老婆", "恋人", "女神", "约会")),
        ("fantasy", ("奇幻", "魔法", "魔女", "魔王", "仙", "神", "妖精", "异世界", "转生", "穿越", "召唤", "勇者", "精灵", "兽", "巨龙", "龙", "幻想")),
        ("scifi", ("科幻", "机甲", "赛博", "未来", "宇宙", "星际", "太空", "机器人", "人工智能", "高达", "钢弹", "星舰", "末世", "末日")),
        ("mystery", ("悬疑", "推理", "侦探", "谜", "真相", "案件", "凶手", "杀人", "诅咒", "怪谈", "幽灵", "鬼", "怪异", "诡")),
        ("healing", ("治愈", "温泉", "猫", "狗", "慢", "轻松", "咖啡", "花", "夏", "春", "旅途", "食堂", "日常")),
        ("school", ("校园", "学园", "高中", "学院", "学生", "老师", "社团", "班级", "同桌", "放学", "青春")),
        ("sports", ("运动", "篮球", "足球", "排球", "网球", "棒球", "游泳", "拳", "摔跤", "跑步", "比赛", "灌篮", "网球", "乒乓", "滑板")),
        ("mecha", ("机甲", "高达", "钢弹", "机器人", "变形", "机甲战士", "装甲")),
        ("xianxia", ("修仙", "仙尊", "仙帝", "飞升", "宗门", "修真", "灵根", "剑修", "丹药", "炼气", "凡人", "仙途", "神王", "武帝", "战神")),
        ("daily", ("日常", "生活", "咖啡", "美食", "温泉", "小猫", "宿舍", "便利店", "上班", "社畜")),
        ("movie", ("剧场版", "大电影", "电影版")),
    ],
    6: [
        ("reality", ("真人秀", "挑战", "奔跑", "极限", "户外", "生存", "冒险", "旅行", "客栈", "农场", "舞台", "体验", "请就位", "出发", "现在就", "徒步", "露营")),
        ("music", ("音乐", "歌", "唱", "声生", "乐队", "演唱会", "音乐会", "歌谣", "歌手", "说唱", "嘻哈", "舞台", "好声音", "唱作")),
        ("comedy", ("喜剧", "脱口秀", "相声", "小品", "笑", "大会", "奇葩", "吐槽")),
        ("romance", ("恋爱", "心动", "恋", "约会", "相亲", "结婚", "离婚", "夫妻", "爱的", "浪漫", "再见爱人", "喜欢你", "婚礼", "女儿们的", "妻子的")),
        ("travel", ("旅行", "旅游", "自驾", "出发", "远方", "环游", "漫游", "打卡", "假期", "说走就走")),
        ("food", ("美食", "美味", "厨房", "餐厅", "做饭", "吃", "味道", "火锅", "烧烤", "中餐厅", "厨", "下饭", "夜宵")),
        ("talk", ("脱口秀", "访谈", "对话", "圆桌", "十三邀", "鲁豫", "面对面", "专访", "奇葩说")),
        ("parenting", ("亲子", "爸爸", "妈妈", "孩子", "宝贝", "萌娃", "带娃", "我们的爸爸", "爸爸当家", "妈妈是超人")),
        ("culture", ("文化", "国宝", "诗词", "读书", "汉字", "博物馆", "典籍", "非遗", "国风", "戏曲", "戏剧", "诗词大会", "国家宝藏")),
        ("mystery", ("推理", "侦探", "密室", "剧本", "大逃脱", "谜", "案件", "悬疑", "探案", "名侦探", "明星大侦探")),
        ("game", ("游戏", "电竞", "王者", "吃鸡", "英雄联盟", "桌游", "狼人杀", "峡谷")),
        ("life", ("生活", "日常", "向往", "慢", "宿舍", "客栈", "民宿", "农场", "种地", "家务", "改造", "装修")),
        ("gala", ("晚会", "春晚", "跨年", "中秋", "元宵", "盛典", "颁奖", "歌会", "演唱会", "之夜", "大赏", "音乐节")),
        ("talent", ("选秀", "练习生", "偶像", "创造", "青春有你", "乘风", "披荆斩棘", "歌手", "好声音", "唱跳", "成团")),
        ("interview", ("访谈", "对话", "访问", "圆桌", "十三邀", "鲁豫", "面对面", "专访", "聊聊")),
        ("competition", ("竞技", "比赛", "对决", "大赛", "联赛", "淘汰", "冠军", "炸场", "对决", "pk")),
    ],
    5: [
        ("nature", ("自然", "地球", "海洋", "深海", "森林", "草原", "沙漠", "极地", "冰川", "山脉", "河流", "野生", "鸟类", "鲸", "星球", "生态", "季节", "自然")),
        ("animal", ("动物", "猫", "狗", "狮子", "老虎", "豹", "熊", "鸟", "鲸", "鲨", "企鹅", "猴", "熊猫", "象", "昆虫", "宠物", "野生", "海豚", "美洲豹")),
        ("history", ("历史", "古代", "王朝", "皇", "帝国", "战争", "文明", "遗址", "考古", "文物", "故宫", "丝绸之路", "长征", "二战", "一战", "古罗马", "埃及")),
        ("humanities", ("人文", "文化", "艺术", "音乐", "文学", "书", "诗", "非遗", "古琴", "书法", "绘画", "舞蹈", "电影", "匠", "手作", "村落", "风俗", "国宝")),
        ("tech", ("科技", "科学", "物理", "宇宙", "太空", "火箭", "航天", "人工智能", "机器人", "工程", "未来", "量子", "实验", "数学", "化学", "生物", "基因", "医学")),
        ("food", ("美食", "味道", "舌尖", "餐厅", "厨师", "烹饪", "风味", "烧烤", "火锅", "面", "茶", "咖啡", "甜点", "食")),
        ("society", ("社会", "犯罪", "警察", "医院", "学校", "城市", "乡村", "生活", "人物", "故事", "人间", "真实", "调查", "案件", "生存", "打工", "家庭", "女性", "儿童", "守护解放西")),
        ("military", ("军事", "战争", "武器", "坦克", "飞机", "航母", "士兵", "战役", "特种", "导弹", "军")),
        ("universe", ("宇宙", "太空", "星球", "行星", "恒星", "银河", "外星", "航天", "天文", "火星", "月球", "太阳", "地球")),
        ("geography", ("地理", "地图", "航拍", "城市", "国家", "河流", "山脉", "大陆", "极地", "国家公园", "边境")),
        ("art", ("艺术", "绘画", "音乐", "舞蹈", "摄影", "建筑", "设计", "文学", "书法", "电影", "戏剧", "雕塑", "时尚", "涂鸦", "画家")),
        ("sports", ("体育", "足球", "篮球", "奥运", "冠军", "比赛", "运动员", "极限", "攀岩", "滑雪", "冲浪")),
        ("medicine", ("医学", "医院", "医生", "疾病", "健康", "人体", "大脑", "基因", "疫苗", "疫情", "手术", "病人")),
    ],
    1: [
        ("kidsong", ("儿歌", "童谣", "宝宝", "贝瓦", "巴塔木", "唱歌", "律动", "亲子操", "舞蹈")),
        ("edu", ("早教", "益智", "启蒙", "学习", "数学", "英语", "拼音", "识字", "课堂", "学堂", "巴士", "颜色", "形状", "数字", "积木", "专注力", "思维", "小课堂", "宝宝巴士")),
        ("science", ("科普", "科学", "自然", "动物", "恐龙", "宇宙", "太空", "实验", "十万个为什么", "百科", "世界", "探索", "海底")),
        ("adventure", ("冒险", "探险", "超级飞侠", "汪汪队", "海底小纵队", "救援", "英雄", "超人", "奥特曼", "铠甲", "勇气", "力量", "宠物", "小马", "精灵", "宝可梦")),
        ("family", ("亲子", "爸爸", "妈妈", "家庭", "宝宝", "孩子", "成长", "陪伴", "一家人", "大头儿子", "小猪佩奇")),
    ],
}


_TAG_OVERRIDES: Optional[Dict[str, List[str]]] = None


def _load_tag_overrides() -> Dict[str, List[str]]:
    global _TAG_OVERRIDES
    if _TAG_OVERRIDES is None:
        path = os.path.join(APP_DIR, "tag_overrides.json")
        try:
            with open(path, "r", encoding="utf-8") as f:
                raw = json.load(f)
            _TAG_OVERRIDES = {
                normalize_title(k): [str(t).strip() for t in v if str(t).strip()]
                for k, v in raw.items() if isinstance(v, list)
            }
        except Exception:
            _TAG_OVERRIDES = {}
    return _TAG_OVERRIDES


def compute_tags(
    cat_id: int,
    vod_name: str,
    vod_content: str = "",
    type_name: str = "",
    sub_type: str = "",
    max_ep: int = 1,
    vod_class: str = "",
) -> List[str]:
    text = f"{vod_name or ''} {vod_content or ''} {type_name or ''} {vod_class or ''}".lower()
    tags = set()
    st = sub_type or ""
    tn = type_name or ""
    if cat_id == 2:
        mapped = _MOVIE_SUB_TYPE_TAGS.get(st)
        if mapped:
            tags.add(mapped)
        if "动画" in st or "动画" in tn or "动漫" in tn:
            tags.add("animation")
        if "纪录" in tn or "记录" in tn:
            tags.add("documentary")
        if st in ("4K片", "电影") and not tags:
            tags.add("drama")
    elif cat_id == 4:
        if st == "动画电影" or (max_ep or 1) <= 2 or "剧场版" in (vod_name or ""):
            tags.add("movie")
        if st in ("国漫", "日漫", "欧美动漫", "动漫"):
            # keep sub_type info as a tag too for "全部" sorting parity
            pass
    elif cat_id == 1:
        if (max_ep or 1) <= 2 and not any(k in (vod_name or "") for k in ("儿歌", "童谣", "宝宝巴士", "贝瓦")):
            tags.add("movie")
        else:
            tags.add("series")
    for tag, kws in _CAT_TAG_RULES.get(cat_id, []):
        if any(k in text for k in kws):
            tags.add(tag)
    if not tags and cat_id in (3, 4, 5, 6):
        tags.add("drama" if cat_id == 3 else "life")
    override = _load_tag_overrides().get(normalize_title(vod_name))
    if override is not None:
        tags = set(override)
    return sorted(tags)


def _set_vod_tags(conn: sqlite3.Connection, vod_id: int, tags: Iterable[str]) -> None:
    conn.execute("DELETE FROM vod_tags WHERE vod_id = ?", (vod_id,))
    for tag in tags:
        conn.execute("INSERT OR IGNORE INTO vod_tags (vod_id, tag) VALUES (?, ?)", (vod_id, tag))


def backfill_vod_tags(conn: sqlite3.Connection) -> int:
    """Recompute editorial tags for all existing vods (idempotent, fast for ~10k rows)."""
    rows = conn.execute(
        """
        SELECT v.id, v.cat_id, v.vod_name, v.vod_content, v.sub_type, v.max_ep, v.vod_class,
               COALESCE((SELECT vs.source_type_name FROM vod_sources vs
                         WHERE vs.vod_id = v.id ORDER BY vs.source_priority LIMIT 1), '') AS tn
        FROM vods v
        """
    ).fetchall()
    with conn:
        conn.execute("DELETE FROM vod_tags")
        for r in rows:
            tags = compute_tags(
                r["cat_id"], r["vod_name"], r["vod_content"], r["tn"], r["sub_type"], r["max_ep"],
                r["vod_class"] or "",
            )
            conn.executemany(
                "INSERT OR IGNORE INTO vod_tags (vod_id, tag) VALUES (?, ?)",
                [(r["id"], t) for t in tags],
            )
    return len(rows)


def _media_group(cat_id: int) -> str:
    if cat_id in (1, 4):
        return "a"
    if cat_id == 2:
        return "m"
    if cat_id == 3:
        return "d"
    if cat_id == 5:
        return "c"
    if cat_id == 6:
        return "v"
    return "o"


def clean_play_routes(vod_play_from: str, vod_play_url: str, source_name: str) -> Optional[Tuple[str, str, int]]:
    """Keep only direct playable (m3u8/mp4) routes and clean formatting."""
    if not vod_play_url:
        return None
    froms = [x.strip() for x in str(vod_play_from or "").split("$$$")]
    urls = [x.strip() for x in str(vod_play_url or "").split("$$$")]
    if len(froms) < len(urls):
        froms.extend([""] * (len(urls) - len(froms)))

    direct_routes: List[Tuple[str, str, int]] = []
    for frm, block in zip(froms, urls):
        if not block:
            continue
        eps: List[str] = []
        direct_hits = 0
        for raw_ep in block.split("#"):
            ep = raw_ep.strip().replace("\r", "").replace("\n", "")
            if not ep:
                continue
            if "$" in ep:
                ep_name, ep_url = ep.split("$", 1)
                ep_name = ep_name.strip() or "正片"
                ep_url = ep_url.strip()
            elif ep.startswith(("http://", "https://")):
                ep_name, ep_url = "正片", ep
            else:
                continue
            if not ep_url.startswith(("http://", "https://")):
                continue
            if _RE_DIRECT_MEDIA.search(ep_url):
                direct_hits += 1
                eps.append(f"{ep_name}${ep_url}")
            elif "m3u8" in frm.lower() and not ep_url.lower().endswith(".html") and "/share/" not in ep_url.lower():
                direct_hits += 1
                eps.append(f"{ep_name}${ep_url}")

        if not eps or direct_hits == 0:
            continue
        if _RE_BAD_ROUTE.search(frm) and direct_hits < len(eps):
            continue
        direct_routes.append((frm, "#".join(eps), len(eps)))

    if not direct_routes:
        return None

    direct_routes.sort(key=lambda r: -r[2])
    _, best_url, best_cnt = direct_routes[0]
    return source_name, best_url, best_cnt


def _parse_maccms_xml(text: str) -> Optional[Dict]:
    try:
        root = ET.fromstring(text)
    except Exception:
        return None
    out: Dict = {"code": 1, "list": [], "class": []}
    cls_node = root.find("class")
    if cls_node is not None:
        for ty in cls_node.findall("ty"):
            tid = ty.attrib.get("id", "")
            out["class"].append({
                "type_id": int(tid) if tid.isdigit() else tid,
                "type_name": (ty.text or "").strip(),
            })
    lst_node = root.find("list")
    if lst_node is not None:
        out["page"] = int(lst_node.attrib.get("page") or 1)
        out["pagecount"] = int(lst_node.attrib.get("pagecount") or 1)
        out["total"] = int(lst_node.attrib.get("recordcount") or 0)
        for v in lst_node.findall("video"):
            def _gt(tag):
                n = v.find(tag)
                return (n.text or "").strip() if n is not None else ""
            dl = v.find("dl")
            froms, urls = [], []
            if dl is not None:
                for dd in dl.findall("dd"):
                    flag = (dd.attrib.get("flag") or "m3u8").strip()
                    val = (dd.text or "").strip()
                    if val:
                        froms.append(flag)
                        urls.append(val)
            out["list"].append({
                "vod_id": _gt("id"),
                "vod_name": _gt("name"),
                "type_id": _gt("tid"),
                "type_name": _gt("type"),
                "vod_pic": _gt("pic"),
                "vod_remarks": _gt("note"),
                "vod_year": _gt("year"),
                "vod_area": _gt("area"),
                "vod_actor": _gt("actor"),
                "vod_director": _gt("director"),
                "vod_content": _gt("des"),
                "vod_time": _gt("last"),
                "vod_play_from": "$$$".join(froms),
                "vod_play_url": "$$$".join(urls),
            })
    return out


def fetch_source_json(
    session: requests.Session,
    api_url: str,
    params: Dict,
    timeout: Tuple[float, float] = (3.0, 6.0),
) -> Tuple[Optional[Dict], int]:
    """Fetch JSON (or fallback XML) from upstream MacCMS tolerating BOM, PHP warnings, and bad SSL."""
    t0 = time.monotonic()
    try:
        try:
            resp = session.get(api_url, params=params, timeout=timeout)
        except requests.exceptions.SSLError:
            resp = session.get(api_url, params=params, timeout=timeout, verify=False)
        latency_ms = int((time.monotonic() - t0) * 1000)
        if resp.status_code != 200:
            return None, latency_ms
        text = resp.content.decode("utf-8", errors="ignore").lstrip("\ufeff").strip()
        if not text:
            return None, latency_ms
        brace = text.find("{")
        if brace != -1 and (brace == 0 or brace < 512):
            end = text.rfind("}")
            if end > brace:
                try:
                    return json.loads(text[brace : end + 1]), latency_ms
                except Exception:
                    pass
        if "<rss" in text[:256] or "<list" in text[:256]:
            parsed = _parse_maccms_xml(text)
            if parsed is not None:
                return parsed, latency_ms
        return None, latency_ms
    except Exception:
        latency_ms = int((time.monotonic() - t0) * 1000)
        return None, latency_ms


def record_source_ok(conn: sqlite3.Connection, source_key: str, latency_ms: int) -> None:
    now = int(time.time())
    conn.execute(
        """
        INSERT INTO source_health (source_key, fail_count, avg_latency_ms, cooldown_until, last_ok_at)
        VALUES (?, 0, ?, 0, ?)
        ON CONFLICT(source_key) DO UPDATE SET
            fail_count = 0,
            avg_latency_ms = CAST(avg_latency_ms * 0.7 + excluded.avg_latency_ms * 0.3 AS INTEGER),
            cooldown_until = 0,
            last_ok_at = excluded.last_ok_at
        """,
        (source_key, max(1, int(latency_ms)), now),
    )


def record_source_fail(conn: sqlite3.Connection, source_key: str) -> None:
    now = int(time.time())
    row = conn.execute("SELECT fail_count FROM source_health WHERE source_key = ?", (source_key,)).fetchone()
    fails = (row["fail_count"] if row else 0) + 1
    cooldown = now + 1200 if fails >= 3 else 0
    conn.execute(
        """
        INSERT INTO source_health (source_key, fail_count, avg_latency_ms, cooldown_until, last_ok_at)
        VALUES (?, ?, 3000, ?, 0)
        ON CONFLICT(source_key) DO UPDATE SET
            fail_count = excluded.fail_count,
            cooldown_until = CASE WHEN excluded.fail_count >= 3 THEN excluded.cooldown_until ELSE cooldown_until END
        """,
        (source_key, fails, cooldown),
    )


def get_source_health_map(conn: sqlite3.Connection) -> Dict[str, Dict]:
    rows = conn.execute("SELECT * FROM source_health").fetchall()
    return {r["source_key"]: dict(r) for r in rows}


def upsert_items(
    conn: sqlite3.Connection,
    source: Dict,
    raw_items: List[Dict],
    force_kids: bool = False,
    allow_unclassified: bool = False,
    type_map: Optional[Dict[str, str]] = None,
) -> List[int]:
    """Normalize, classify, clean, and batch-upsert upstream items into SQLite."""
    now = int(time.time())
    src_key = source["key"]
    src_name = source["name"]
    src_prio = int(source.get("priority", 100))
    api_url = source["api"]

    prepared = []
    for x in raw_items:
        if not isinstance(x, dict):
            continue
        vod_name = clean_text(x.get("vod_name"), 120)
        if not vod_name:
            continue
        cleaned = clean_play_routes(x.get("vod_play_from", ""), x.get("vod_play_url", ""), src_name)
        if not cleaned:
            continue
        play_from, play_url, ep_cnt = cleaned

        raw_tn = clean_text(
            x.get("type_name") or (type_map.get(str(x.get("type_id", "")), "") if type_map else ""),
            60,
        )
        vod_remarks = clean_text(x.get("vod_remarks"), 60)
        cls = classify_item(
            type_name=raw_tn,
            vod_name=vod_name,
            vod_class=x.get("vod_class", ""),
            vod_remarks=vod_remarks,
            episode_count=ep_cnt,
            force_kids=force_kids,
            allow_unclassified=allow_unclassified,
        )
        if cls is None:
            continue
        cat_id, is_kids, sub_type = cls
        norm = normalize_title(vod_name)
        if not norm:
            continue
        mkey = f"{_media_group(cat_id)}:{norm}"

        vod_pic = normalize_pic(x.get("vod_pic"), api_url)
        vod_year = clean_text(x.get("vod_year"), 16)
        vod_area = clean_text(x.get("vod_area"), 40)
        vod_actor = clean_text(x.get("vod_actor"), 200)
        vod_director = clean_text(x.get("vod_director"), 100)
        vod_content = clean_text(x.get("vod_content") or x.get("vod_blurb"), 500)
        vod_time = clean_text(x.get("vod_time"), 32)
        vod_sub = clean_text(x.get("vod_sub"), 300)
        vod_en = clean_text(x.get("vod_en"), 200)
        vod_letter = clean_text(x.get("vod_letter"), 16)
        vod_class = clean_text(x.get("vod_class"), 120)
        remote_id = str(x.get("vod_id", ""))
        py_abbr, py_full = compute_pinyin(vod_name)
        core = core_title(vod_name)
        tags = compute_tags(cat_id, vod_name, vod_content, raw_tn, sub_type, ep_cnt, vod_class)

        prepared.append((
            mkey, norm, cat_id, sub_type, is_kids, vod_name, vod_pic, vod_remarks,
            vod_year, vod_area, vod_actor, vod_director, vod_content,
            vod_time, py_abbr, py_full, remote_id, raw_tn, play_from, play_url, ep_cnt,
            tags, vod_sub, vod_en, vod_letter, vod_class, core,
        ))

    if not prepared:
        return []

    affected_ids: List[int] = []
    seen_ids = set()
    extra_title_entries = []

    with conn:
        for row in prepared:
            (
                mkey, norm, cat_id, sub_type, is_kids, vod_name, vod_pic, vod_remarks,
                vod_year, vod_area, vod_actor, vod_director, vod_content,
                vod_time, py_abbr, py_full, remote_id, raw_tn, play_from, play_url, ep_cnt,
                tags, vod_sub, vod_en, vod_letter, vod_class, core,
            ) = row

            area_codes = compute_area_codes(vod_area, sub_type, raw_tn)
            init_rank = compute_rank_score(vod_time, 1, vod_remarks, vod_name, vod_pic, cat_id)
            conn.execute(
                """
                INSERT INTO vods (
                    merge_key, norm_title, cat_id, sub_type, is_kids, vod_name, vod_pic, vod_remarks,
                    vod_year, vod_area, vod_actor, vod_director, vod_content,
                    vod_time, vod_sub, vod_en, vod_letter, vod_class, core_title, area_codes,
                    source_count, rank_score, pinyin_abbr, pinyin_full, updated_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?, ?)
                ON CONFLICT(merge_key) DO UPDATE SET
                    is_kids      = CASE WHEN cat_id = 2 THEN 0 ELSE MAX(is_kids, excluded.is_kids) END,
                    sub_type     = CASE WHEN sub_type = '' AND excluded.sub_type != '' THEN excluded.sub_type ELSE sub_type END,
                    vod_name     = CASE WHEN length(excluded.vod_name) < length(vod_name) AND length(excluded.vod_name) >= 2 THEN excluded.vod_name ELSE vod_name END,
                    pinyin_abbr  = CASE WHEN pinyin_abbr = '' OR (length(excluded.vod_name) < length(vod_name) AND length(excluded.vod_name) >= 2) THEN excluded.pinyin_abbr ELSE pinyin_abbr END,
                    pinyin_full  = CASE WHEN pinyin_full = '' OR (length(excluded.vod_name) < length(vod_name) AND length(excluded.vod_name) >= 2) THEN excluded.pinyin_full ELSE pinyin_full END,
                    vod_pic      = CASE WHEN vod_pic = '' AND excluded.vod_pic != '' THEN excluded.vod_pic ELSE vod_pic END,
                    vod_remarks  = CASE WHEN excluded.vod_time >= vod_time AND excluded.vod_remarks != '' THEN excluded.vod_remarks ELSE vod_remarks END,
                    vod_year     = CASE WHEN vod_year = '' AND excluded.vod_year != '' THEN excluded.vod_year ELSE vod_year END,
                    vod_area     = CASE WHEN vod_area = '' AND excluded.vod_area != '' THEN excluded.vod_area ELSE vod_area END,
                    vod_actor    = CASE WHEN length(excluded.vod_actor) > length(vod_actor) THEN excluded.vod_actor ELSE vod_actor END,
                    vod_director = CASE WHEN vod_director = '' AND excluded.vod_director != '' THEN excluded.vod_director ELSE vod_director END,
                    vod_content  = CASE WHEN length(excluded.vod_content) > length(vod_content) THEN excluded.vod_content ELSE vod_content END,
                    vod_time     = CASE WHEN excluded.vod_time > vod_time THEN excluded.vod_time ELSE vod_time END,
                    vod_sub      = CASE WHEN excluded.vod_sub != '' THEN excluded.vod_sub ELSE vod_sub END,
                    vod_en       = CASE WHEN excluded.vod_en != '' THEN excluded.vod_en ELSE vod_en END,
                    vod_letter   = CASE WHEN excluded.vod_letter != '' THEN excluded.vod_letter ELSE vod_letter END,
                    vod_class    = CASE WHEN excluded.vod_class != '' THEN excluded.vod_class ELSE vod_class END,
                    core_title   = excluded.core_title,
                    area_codes   = CASE WHEN excluded.area_codes != '' THEN excluded.area_codes ELSE area_codes END,
                    updated_at   = excluded.updated_at
                """,
                (
                    mkey, norm, cat_id, sub_type, is_kids, vod_name, vod_pic, vod_remarks,
                    vod_year, vod_area, vod_actor, vod_director, vod_content,
                    vod_time, vod_sub, vod_en, vod_letter, vod_class, core, area_codes,
                    init_rank, py_abbr, py_full, now,
                ),
            )
            vod_id = conn.execute("SELECT id FROM vods WHERE merge_key = ?", (mkey,)).fetchone()["id"]
            _set_vod_tags(conn, vod_id, tags)
            aliases = sync_vod_aliases(conn, vod_id, vod_name, vod_sub, vod_en)
            for alias_entry in aliases:
                extra_title_entries.append((alias_entry[0], raw_tn, 1))

            conn.execute(
                """
                INSERT INTO vod_sources (
                    vod_id, source_key, source_name, source_priority, remote_vod_id,
                    source_cat_id, source_type_name, vod_play_from, vod_play_url,
                    episode_count, vod_remarks, vod_time, updated_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(vod_id, source_key) DO UPDATE SET
                    source_name      = excluded.source_name,
                    source_priority  = excluded.source_priority,
                    remote_vod_id    = excluded.remote_vod_id,
                    source_cat_id    = excluded.source_cat_id,
                    source_type_name = excluded.source_type_name,
                    vod_play_from    = excluded.vod_play_from,
                    vod_play_url     = excluded.vod_play_url,
                    episode_count    = excluded.episode_count,
                    vod_remarks      = excluded.vod_remarks,
                    vod_time         = excluded.vod_time,
                    updated_at       = excluded.updated_at
                """,
                (
                    vod_id, src_key, src_name, src_prio, remote_id,
                    cat_id, raw_tn, play_from, play_url, ep_cnt, vod_remarks, vod_time, now,
                ),
            )
            if vod_id not in seen_ids:
                seen_ids.add(vod_id)
                affected_ids.append(vod_id)

        for vid in affected_ids:
            row = conn.execute(
                "SELECT cat_id, vod_time, vod_year, vod_area, vod_remarks, vod_name, vod_pic FROM vods WHERE id = ?",
                (vid,),
            ).fetchone()
            agg_row = conn.execute(
                "SELECT COUNT(*) AS sc, COALESCE(MAX(episode_count), 1) AS mep FROM vod_sources WHERE vod_id = ?",
                (vid,),
            ).fetchone()
            sc, mep = agg_row["sc"], agg_row["mep"]
            rscore = compute_rank_score(
                row["vod_time"], sc, row["vod_remarks"], row["vod_name"], row["vod_pic"], row["cat_id"]
            )
            hscore = compute_hot_score(
                row["vod_time"], row["vod_year"], row["vod_area"], sc, row["vod_remarks"], row["vod_name"], row["vod_pic"], row["cat_id"]
            )
            conn.execute(
                "UPDATE vods SET source_count = ?, max_ep = ?, rank_score = ?, hot_score = ? WHERE id = ?",
                (sc, mep, rscore, hscore, vid),
            )

    # Keep the pinyin autocomplete catalog fresh: anything playable that we have
    # seen (including titles fetched by a keyword search) becomes searchable by initials.
    try:
        upsert_title_index(
            conn,
            [(row[5], row[17], 1) for row in prepared] + extra_title_entries,
        )
    except Exception:
        pass

    return affected_ids


def reconcile_db(conn: sqlite3.Connection) -> Tuple[int, int]:
    """Cross-category majority-consensus deduplication and rank_score refresh.

    Eliminates single-source misclassifications (e.g. 1 rogue source putting a 14-source TV drama
    into Movies, or a 14-source Variety show into Documentary).
    Returns (merged_rogues, recomputed_rows).
    """
    merged = 0
    with conn:
        # 1. Merge minority cross-category collisions into the clear majority category
        dups = conn.execute(
            """
            SELECT norm_title FROM vods
            WHERE norm_title != ''
            GROUP BY norm_title
            HAVING COUNT(*) > 1
            """
        ).fetchall()

        for d in dups:
            rows = conn.execute(
                "SELECT id, cat_id, is_kids, source_count, vod_time, vod_pic FROM vods WHERE norm_title = ? ORDER BY source_count DESC, id ASC",
                (d["norm_title"],),
            ).fetchall()
            if len(rows) < 2:
                continue
            winner = rows[0]
            for loser in rows[1:]:
                # Merge if winner clearly dominates (e.g. 3+ vs 1, or 5+ vs 2)
                if winner["source_count"] >= 3 and (
                    loser["source_count"] <= 1
                    or winner["source_count"] >= loser["source_count"] * 3
                ):
                    conn.execute(
                        "UPDATE OR IGNORE vod_sources SET vod_id = ? WHERE vod_id = ?",
                        (winner["id"], loser["id"]),
                    )
                    conn.execute("DELETE FROM vod_sources WHERE vod_id = ?", (loser["id"],))
                    if winner["cat_id"] != 2 and loser["is_kids"] == 1:
                        conn.execute("UPDATE vods SET is_kids = 1 WHERE id = ?", (winner["id"],))
                    conn.execute("DELETE FROM vods WHERE id = ?", (loser["id"],))
                    merged += 1

        # 2. Demote any cat_id=2 Movie whose actual max episode count >= 3 into TV Drama (cat_id=3)
        bad_movies = conn.execute(
            """
            SELECT v.id, v.norm_title
            FROM vods v
            JOIN vod_sources vs ON vs.vod_id = v.id
            WHERE v.cat_id = 2
            GROUP BY v.id
            HAVING MAX(vs.episode_count) >= 3
            """
        ).fetchall()
        for bm in bad_movies:
            target_mkey = f"d:{bm['norm_title']}"
            existing = conn.execute("SELECT id FROM vods WHERE merge_key = ?", (target_mkey,)).fetchone()
            if existing:
                conn.execute("UPDATE OR IGNORE vod_sources SET vod_id = ? WHERE vod_id = ?", (existing["id"], bm["id"]))
                conn.execute("DELETE FROM vod_sources WHERE vod_id = ?", (bm["id"],))
                conn.execute("DELETE FROM vods WHERE id = ?", (bm["id"],))
            else:
                conn.execute(
                    "UPDATE vods SET cat_id = 3, is_kids = 0, merge_key = ? WHERE id = ?",
                    (target_mkey, bm["id"]),
                )
            merged += 1

        # 3. Recompute source_count & rank_score cleanly for all vods
        all_rows = conn.execute(
            """
            SELECT v.id, v.cat_id, v.vod_time, v.vod_year, v.vod_area, v.vod_remarks, v.vod_name, v.vod_pic,
                   (SELECT COUNT(*) FROM vod_sources vs WHERE vs.vod_id = v.id) AS sc,
                   (SELECT COALESCE(MAX(episode_count), 1) FROM vod_sources vs WHERE vs.vod_id = v.id) AS mep
            FROM vods v
            """
        ).fetchall()
        recomputed = 0
        for r in all_rows:
            if r["sc"] == 0:
                conn.execute("DELETE FROM vods WHERE id = ?", (r["id"],))
                continue
            rscore = compute_rank_score(
                r["vod_time"], r["sc"], r["vod_remarks"], r["vod_name"], r["vod_pic"], r["cat_id"]
            )
            hscore = compute_hot_score(
                r["vod_time"], r["vod_year"], r["vod_area"], r["sc"], r["vod_remarks"], r["vod_name"], r["vod_pic"], r["cat_id"]
            )
            conn.execute(
                "UPDATE vods SET source_count = ?, max_ep = ?, rank_score = ?, hot_score = ? WHERE id = ?",
                (r["sc"], r["mep"], rscore, hscore, r["id"]),
            )
            recomputed += 1

    backfill_pinyin(conn, force=False)
    sync_vods_to_title_index(conn)
    return merged, recomputed
