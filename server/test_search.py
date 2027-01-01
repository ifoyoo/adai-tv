#!/usr/bin/env python3
"""Regression tests for the search/filter engine (run: python -m unittest discover -s server -p 'test_*.py')."""
import json
import os
import shutil
import sys
import tempfile
import unittest

_TMP = tempfile.mkdtemp(prefix="adai_search_test_")
os.makedirs(os.path.join(_TMP, "data", "img"), exist_ok=True)
os.environ.update({
    "TVBOX_APP_DIR": os.path.dirname(os.path.abspath(__file__)),
    "TVBOX_DATA_DIR": os.path.join(_TMP, "data"),
    "TVBOX_DB_PATH": os.path.join(_TMP, "data", "test.db"),
    "TVBOX_SECRET_PATH": os.path.join(_TMP, "data", "secret.key"),
    "TVBOX_IMG_CACHE_DIR": os.path.join(_TMP, "data", "img"),
    "TVBOX_SOURCES_PATH": os.path.join(_TMP, "sources.json"),
    "TVBOX_LINE_PROBE": "0",
})
with open(os.path.join(_TMP, "sources.json"), "w", encoding="utf-8") as _f:
    _f.write("[]")
with open(os.path.join(_TMP, "data", "secret.key"), "w", encoding="utf-8") as _f:
    _f.write("test-secret-key-for-unit-tests-only")

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import db  # noqa: E402
import agg  # noqa: E402
import sqlite3  # noqa: E402


SOURCE = {"key": "test_src", "name": "测试源", "api": "https://example.invalid/api/", "priority": 1}


def _item(name, type_name="剧情片", **extra):
    d = {
        "vod_id": name,
        "vod_name": name,
        "type_name": type_name,
        "vod_year": "2005",
        "vod_area": "中国香港",
        "vod_remarks": "HD",
        "vod_pic": "https://example.invalid/pic.jpg",
        "vod_content": "黑帮犯罪剧情片",
        "vod_play_from": "m3u8",
        "vod_play_url": "正片$https://example.invalid/a.m3u8",
    }
    d.update(extra)
    return d


class SearchRegressionTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        db.init_db()

    def setUp(self):
        conn = db.connect_db()
        with conn:
            for table in ("vod_sources", "vod_tags", "vod_aliases", "vods", "title_index", "search_log", "line_probes"):
                conn.execute(f"DELETE FROM {table}")
        agg._SEARCH_CACHE.clear()
        agg._SEARCH_CACHE_EPOCH += 1
        self.items = [
            _item(
                "黑社会", type_name="剧情片", vod_year="2005",
                vod_sub="龙城岁月,选老坐,Election,Hak Se Wui,黑社会 黑社會",
                vod_en="heishehui", vod_class="犯罪,剧情,惊悚",
            ),
            _item(
                "黑社会（粤语版）", type_name="剧情片", vod_year="2005",
                vod_sub="龙城岁月,选老坐,Election,Hak Se Wui,黑社会 黑社會",
                vod_en="heishehuiyueyu", vod_class="犯罪,剧情,惊悚",
            ),
            _item(
                "黑社会（普通话版）", type_name="剧情片", vod_year="2005",
                vod_sub="龙城岁月,选老坐,Election,Hak Se Wui,黑社会 黑社會",
                vod_en="heishehuiputonghua", vod_class="犯罪,剧情,惊悚",
            ),
            _item(
                "黑社会2：以和为贵", type_name="剧情片", vod_year="2006",
                vod_sub="Election 2,以和为贵", vod_en="heishehui2yiheweigui",
                vod_class="犯罪,剧情",
            ),
            _item("黑珊瑚", type_name="剧情片", vod_year="2006", vod_area="中国大陆"),
            _item("交换生活的我们2", type_name="大陆综艺", vod_year="2026", vod_area="中国大陆"),
            _item("如果国宝会说话", type_name="纪录片", vod_year="2018", vod_area="中国大陆"),
            _item("偶像梦幻祭 追忆Selection", type_name="日剧", vod_year="2024", vod_area="日本"),
        ]
        ids = db.upsert_items(conn, SOURCE, self.items, allow_unclassified=True)
        self.assertEqual(len(ids), len(self.items))
        conn.close()
        db.seed_title_index(db.connect_db())

    def _search(self, wd, allow_remote=False):
        return agg.perform_search(wd, 1, "http://test", allow_remote=allow_remote)

    def _names(self, res):
        return [x["vod_name"] for x in res["list"]]

    def test_core_title_strips_version_tags(self):
        self.assertEqual(db.core_title("黑社会（粤语版）"), "黑社会")
        self.assertEqual(db.core_title("黑社会(粤语)"), "黑社会")
        self.assertEqual(db.core_title("黑社会（国）"), "黑社会")
        self.assertEqual(db.core_title("黑社会（普通话版）"), "黑社会")
        self.assertEqual(
            db.core_title("黑社会2：以和为贵(普通话版)"),
            db.core_title("黑社会2：以和为贵"),
        )
        # Distinct titles must NOT be stripped into the same group.
        self.assertNotEqual(db.core_title("黑社会2：以和为贵"), db.core_title("黑社会"))

    def test_aliases_parsed_from_sub_and_en(self):
        aliases = db.split_aliases(
            "龙城岁月,选老坐,Election,Hak Se Wui,黑社会 黑社會", "heishehui", "黑社会"
        )
        norms = {a[1] for a in aliases}
        self.assertIn("龙城岁月", norms)
        self.assertIn("election", norms)
        self.assertIn("haksewui", norms)
        self.assertIn("heishehui", norms)
        # Main title itself should not be duplicated as an alias.
        self.assertNotIn("黑社会", norms)

    def test_hsh_matches_black_society_without_substring_noise(self):
        res = self._search("HSH")
        names = self._names(res)
        self.assertEqual(names[0], "黑社会", names)
        self.assertNotIn("交换生活的我们2", names)
        self.assertNotIn("如果国宝会说话", names)
        self.assertTrue(res["partial"])

    def test_full_pinyin_and_shehui_contains(self):
        self.assertEqual(self._names(self._search("heishehui"))[0], "黑社会")
        # 4+ chars of full pinyin may match in the middle (hei-shehui).
        names = self._names(self._search("shehui"))
        self.assertIn("黑社会", names)

    def test_traditional_and_alias_and_english_search(self):
        self.assertEqual(self._names(self._search("黑社會"))[0], "黑社会")
        self.assertIn("黑社会", self._names(self._search("龙城岁月")))
        self.assertIn("黑社会", self._names(self._search("Election")))
        self.assertNotIn("偶像梦幻祭 追忆Selection", self._names(self._search("Election")))
        self.assertIn("黑社会", self._names(self._search("lcsy")))
        self.assertIn("黑社会", self._names(self._search("longcheng")))

    def test_suggestions_rank_and_no_initials_substring(self):
        conn = db.connect_db()
        try:
            hsh = db.query_suggestions(conn, "HSH", limit=8)
            self.assertIn("黑社会", hsh)
            self.assertNotIn("交换生活的我们2", hsh)
            self.assertIn("黑社会", db.query_suggestions(conn, "黑社会", limit=8))
            elec_sugg = db.query_suggestions(conn, "election", limit=8)
            self.assertFalse(any("Selection" in s for s in elec_sugg), elec_sugg)
            rich = db.query_suggestions_rich(conn, "HSH", limit=8)
            self.assertTrue(any(x["title"] == "黑社会" for x in rich))
        finally:
            conn.close()

    def test_versions_grouped_into_one_result(self):
        res = self._search("黑社会")
        names = self._names(res)
        # 黑社会 + its 粤语/普通话 variants collapse into one card.
        self.assertEqual(names.count("黑社会"), 1)
        self.assertNotIn("黑社会（粤语版）", names)
        self.assertNotIn("黑社会（普通话版）", names)
        # Sequel stays a separate card.
        self.assertIn("黑社会2：以和为贵", names)
        first = res["list"][0]
        self.assertEqual(first["vod_name"], "黑社会")
        self.assertGreaterEqual(len(first.get("versions") or []), 3)

    def test_detail_merges_variant_routes(self):
        res = self._search("黑社会")
        rep_id = int(res["list"][0]["vod_id"])
        conn = db.connect_db()
        try:
            items = agg.assemble_detail_with_variants(conn, [rep_id], "http://test")
        finally:
            conn.close()
        self.assertEqual(len(items), 1)
        item = items[0]
        self.assertGreaterEqual(len(item.get("versions") or []), 2)
        froms = item["vod_play_from"].split("$$$")
        self.assertTrue(any("粤语" in f for f in froms), froms)

    def test_facets_counts_and_filters(self):
        conn = db.connect_db()
        try:
            facets = agg.compute_facets(conn, 2, "", "", "")
            self.assertGreaterEqual(facets["total"], 4)
            self.assertGreaterEqual(facets["genre"].get("crime", 0), 3)
            self.assertGreaterEqual(facets["area"].get("hk", 0), 4)
            self.assertGreaterEqual(facets["year"].get("2005", 0), 3)
            facets_hk = agg.compute_facets(conn, 2, "hk", "2005", "crime")
            self.assertGreaterEqual(facets_hk["total"], 3)
            facets_jp = agg.compute_facets(conn, 2, "jp", "", "")
            self.assertEqual(facets_jp["total"], 0)
        finally:
            conn.close()

    def test_area_codes_backfill_and_fallback(self):
        conn = db.connect_db()
        try:
            db.backfill_area_codes(conn)
            row = conn.execute("SELECT area_codes FROM vods WHERE vod_name = '黑社会'").fetchone()
            self.assertIn(",hk,", row["area_codes"])
            row2 = conn.execute("SELECT area_codes FROM vods WHERE vod_name = '黑珊瑚'").fetchone()
            self.assertIn(",cn,", row2["area_codes"])
            # fallback from source category hints when area is empty
            codes = db.compute_area_codes("", "国漫", "国产动漫")
            self.assertIn(",cn,", codes)
            codes_jp = db.compute_area_codes("", "日漫", "日本动漫")
            self.assertIn(",jp,", codes_jp)
            facets = agg.compute_facets(conn, 2, "", "", "")
            self.assertGreaterEqual(facets["area"].get("hk", 0), 4)
        finally:
            conn.close()

    def test_home_sections_include_multiple_rows(self):
        conn = db.connect_db()
        try:
            sections = agg.assemble_home_sections(conn, "http://test", limit_per_section=8)
            keys = [s["key"] for s in sections]
            self.assertIn("movie", keys)
            self.assertTrue(any(s["title"] == "热门推荐" for s in sections))
            for sec in sections:
                self.assertTrue(sec["items"])
        finally:
            conn.close()

    def test_diversity_interleaves_regions(self):
        conn = db.connect_db()
        try:
            rows = conn.execute(
                "SELECT * FROM vods WHERE cat_id = 2 AND area_codes IN (',hk,', ',cn,') ORDER BY id"
            ).fetchall()
            out = agg._diversify_rows(rows)
            self.assertEqual(len(out), len(rows))
            # first two should be different regions when both exist
            if len(rows) >= 2:
                self.assertNotEqual(out[0]["area_codes"], out[1]["area_codes"])
        finally:
            conn.close()

    def test_hls_quality_parsing(self):
        master = (
            "#EXTM3U\n"
            "#EXT-X-STREAM-INF:PROGRAM-ID=1,BANDWIDTH=2000000,RESOLUTION=1920x848\n"
            "720.m3u8\n"
            "#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080\n"
            "1080.m3u8\n"
        )
        best = agg._parse_hls_master(master, "http://example.invalid/a/master.m3u8")
        self.assertIsNotNone(best)
        (w, h, bw), variant = best
        self.assertEqual((w, h, bw), (1920, 1080, 5000000))
        self.assertEqual(variant, "http://example.invalid/a/1080.m3u8")
        self.assertEqual(agg._quality_label_from_height(848), "720P")
        self.assertEqual(agg._quality_label_from_height(1080), "1080P")
        self.assertEqual(agg._quality_label_from_height(2160), "4K")
        self.assertEqual(agg._quality_hint_from_url("https://x/video/foo/HD/index.m3u8")[0], "720P")

    def test_route_sort_prefers_verified_hd_and_fast(self):
        def sr(key, prio=100):
            return {
                "source_key": key, "vod_play_url": "正片$https://example.invalid/a.m3u8",
                "episode_count": 1, "source_priority": prio, "source_name": key, "vod_play_from": key,
            }
        now = int(__import__("time").time())
        def probe(playable, quality, height, ttfb, speed):
            return {"playable": playable, "quality": quality, "height": height, "ttfb_ms": ttfb,
                    "speed_kb_s": speed, "url_hash": ""}
        entries = [
            {"kind": "direct", "sr": sr("slow720"), "probe": probe(1, "720P", 720, 2500, 200), "state": 1},
            {"kind": "direct", "sr": sr("fast1080"), "probe": probe(1, "1080P", 1080, 500, 900), "state": 1},
            {"kind": "direct", "sr": sr("dead"), "probe": probe(0, "", 0, 0, 0), "state": -1},
            {"kind": "proxy", "sr": sr("dead"), "probe": probe(0, "", 0, 0, 0), "state": -1},
        ]
        for e in entries:
            e["route_key"] = f"{e['sr']['source_key']}|{e['kind']}"
        ordered = sorted(entries, key=lambda e: agg._route_entry_sort_key(e, {}, now, 1))
        self.assertEqual(ordered[0]["sr"]["source_key"], "fast1080")
        proxy_pos = next(i for i, e in enumerate(ordered) if e["kind"] == "proxy")
        direct_dead_pos = next(
            i for i, e in enumerate(ordered) if e["kind"] == "direct" and e["sr"]["source_key"] == "dead"
        )
        self.assertLess(proxy_pos, direct_dead_pos)
        self.assertEqual(ordered[-1]["sr"]["source_key"], "dead")
        # A recent client-side playback failure demotes the otherwise-best line.
        reports = {"fast1080|direct": {"ok": 0, "ts": now}}
        ordered2 = sorted(entries, key=lambda e: agg._route_entry_sort_key(e, {}, now, 1, reports))
        self.assertNotEqual(ordered2[0]["sr"]["source_key"], "fast1080")
        self.assertEqual(ordered[-1]["kind"], "direct")

    def test_detail_routes_show_quality_and_speed_labels(self):
        res = self._search("黑社会")
        rep_id = int(res["list"][0]["vod_id"])
        conn = db.connect_db()
        try:
            row = conn.execute("SELECT * FROM vod_sources WHERE vod_id = ? LIMIT 1", (rep_id,)).fetchone()
            url = agg.first_episode_url(row["vod_play_url"])
            with conn:
                conn.execute(
                    "INSERT INTO line_probes (vod_id, source_key, url_hash, status, playable, width, height, bandwidth, quality, ttfb_ms, speed_kb_s, is_master, probed_at) "
                    "VALUES (?, ?, ?, 'ok', 1, 1920, 1080, 3000000, '1080P', 600, 800, 1, ?)",
                    (rep_id, row["source_key"], agg._url_hash(url), int(__import__("time").time())),
                )
            items = agg.assemble_detail_with_variants(conn, [rep_id], "http://test")
        finally:
            conn.close()
        froms = items[0]["vod_play_from"].split("$$$")
        self.assertTrue(any("1080P" in f and "快速" in f for f in froms), froms)
        self.assertEqual(len(items[0].get("vod_route_keys") or []), len(froms))

    def test_search_log_records_zero_results(self):
        res = self._search("zzzznotfound", allow_remote=True)
        self.assertEqual(res["total"], 0)
        conn = db.connect_db()
        try:
            row = conn.execute(
                "SELECT keyword, total_hits FROM search_log WHERE keyword = ? ORDER BY id DESC LIMIT 1",
                ("zzzznotfound",),
            ).fetchone()
            self.assertIsNotNone(row)
            self.assertEqual(row["total_hits"], 0)
        finally:
            conn.close()


if __name__ == "__main__":
    unittest.main()
