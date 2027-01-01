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
            for table in ("vod_sources", "vod_tags", "vod_aliases", "vods", "title_index", "search_log"):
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

    def test_feedback_increases_hot_order(self):
        conn = db.connect_db()
        try:
            # 黑珊瑚 starts below 黑社会 (curated tie-break); a big feedback boost should lift it.
            with conn:
                conn.execute("UPDATE vods SET feedback_score = 80 WHERE vod_name = '黑珊瑚'")
            facets = agg.compute_facets(conn, 2, "", "", "")
            self.assertGreaterEqual(facets["total"], 4)
            row = conn.execute(
                f"SELECT vod_name FROM vods WHERE cat_id = 2 ORDER BY {agg.HOT_EXPR} DESC LIMIT 1"
            ).fetchone()
            self.assertEqual(row["vod_name"], "黑珊瑚")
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
