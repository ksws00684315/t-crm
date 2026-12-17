#!/usr/bin/env python3
"""Unit tests for scripts/verify/weidian_delivery_verify.py.

Covers argument validation, the default read-only step, the write-confirmation gate,
the full dry-run plan and backend-log method counting. No network, database or
real Weidian call is made.
"""

import contextlib
import importlib.util
import io
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("verify") / "weidian_delivery_verify.py"
SPEC = importlib.util.spec_from_file_location("weidian_delivery_verify", SCRIPT)
delivery = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(delivery)

SHOP = "1846628383"
NO_SKU = "1000000001"
WITH_SKU = "7933077648"
COPY1 = "7933077649"
COPY2 = "7933077650"
FRESH = "7933077699"
BASE = [
    "--base-url",
    "http://127.0.0.1:8890",
    "--dsn",
    "postgresql://127.0.0.1:55432/tcrm",
    "--shop-id",
    SHOP,
    "--item-no-sku",
    NO_SKU,
    "--item-with-sku",
    WITH_SKU,
    "--copy-item",
    COPY1,
    "--copy-item",
    COPY2,
]


def parse(argv):
    return delivery.parse_args([*BASE, *argv])


class ArgsTest(unittest.TestCase):
    def test_default_steps_isReadOnlyPreflight(self):
        args = parse(["--dry-run"])
        self.assertEqual(args.step_set, {1})
        self.assertFalse(args.confirm_write)

    def test_shouldRefuseWriteStepsWithoutConfirmWrite(self):
        with self.assertRaises(SystemExit):
            parse(["--steps", "2,8", "--token", "admin", "--backend-log", "fake.log"])

    def test_shouldRefuseWriteStepsWithoutStep8(self):
        with self.assertRaises(SystemExit):
            parse(
                [
                    "--steps",
                    "2",
                    "--token",
                    "admin",
                    "--confirm-write",
                    "--backend-log",
                    "fake.log",
                ]
            )

    def test_shouldRequireBackendLogForRealVerificationSteps(self):
        with self.assertRaises(SystemExit):
            parse(
                [
                    "--steps",
                    "2,8",
                    "--token",
                    "admin",
                    "--confirm-write",
                ]
            )

    def test_shouldAcceptFullAuthorizedRun(self):
        args = parse(
            [
                "--steps",
                "1,2,3,4,5,6,7,8",
                "--token",
                "admin",
                "--confirm-write",
                "--backend-log",
                "/tmp/crm-admin.log",
                "--fresh-no-attrlist-item",
                FRESH,
                "--conflict-decision",
                "SYSTEM",
            ]
        )
        self.assertEqual(args.step_set, {1, 2, 3, 4, 5, 6, 7, 8})
        self.assertTrue(args.confirm_write)
        self.assertEqual(args.fresh_no_attrlist_item, FRESH)
        self.assertEqual(args.copy_items, [COPY1, COPY2])

    def test_shouldRejectDuplicateIdsAndBadImageUrl(self):
        with self.assertRaises(SystemExit):
            delivery.parse_args(
                [
                    "--base-url",
                    "http://127.0.0.1:8890",
                    "--dsn",
                    "postgresql://127.0.0.1:55432/tcrm",
                    "--shop-id",
                    SHOP,
                    "--item-with-sku",
                    WITH_SKU,
                    "--copy-item",
                    WITH_SKU,
                    "--dry-run",
                ]
            )
        with self.assertRaises(SystemExit):
            parse(
                [
                    "--dry-run",
                    "--new-image-url",
                    "https://img.example.com/a.jpg?token=secret",
                ]
            )

    def test_deleteFirstRequiresTargetAndStep4(self):
        with self.assertRaises(SystemExit):
            parse(["--dry-run", "--steps", "4", "--sku-order", "delete-first"])
        with self.assertRaises(SystemExit):
            parse(
                [
                    "--dry-run",
                    "--steps",
                    "1",
                    "--sku-target",
                    "颜色=红",
                ]
            )


class DryRunTest(unittest.TestCase):
    def test_fullPlan_shouldPrintAllSteps_withoutRequestsOrDatabase(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            code = delivery.main(
                [
                    *BASE,
                    "--steps",
                    "1,2,3,4,5,6,7,8",
                    "--dry-run",
                    "--backend-log",
                    "/definitely/not/read-in-dry-run.log",
                    "--fresh-no-attrlist-item",
                    FRESH,
                    "--new-image-url",
                    "https://img.example.com/new-main.jpg",
                    "--conflict-decision",
                    "WEIDIAN",
                ]
            )
        text = output.getvalue()
        self.assertEqual(code, 0)
        for marker in (
            "=== 第 1 步 验收前置与只读基线（只读）",
            "=== 第 2 步 首次接入/刷新与基线字段（写入）",
            "=== 第 3 步 系统内编辑同步与 stock.update（写入）",
            "=== 第 4 步 型号增删与多属性组合限制（写入）",
            "=== 第 5 步 副本同步验证（写入）",
            "=== 第 6 步 失败与异常分支（写入）",
            "=== 第 7 步 调用量统计与清理清单（只读）",
            "=== 第 8 步 收尾恢复（写入）",
            "vdian.item.stock.update",
            "vdian.item.sku.add",
            "vdian.item.sku.delete",
            "sync-conflict/resolutions",
            "retries",
            "Weidian API method",
            "清理",
            "没有发送请求、没有连接数据库",
        ):
            self.assertIn(marker, text)
        self.assertNotIn("Fatal", text)

    def test_defaultDryRun_shouldShowOnlyPreflight(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            code = delivery.main([*BASE, "--dry-run"])
        text = output.getvalue()
        self.assertEqual(code, 0)
        self.assertIn("=== 第 1 步 验收前置与只读基线（只读）", text)
        self.assertNotIn("=== 第 2 步", text)
        self.assertIn("默认只读", text)


class HelperTest(unittest.TestCase):
    def test_parseMethodCalls_countsPerMethodAndStatus(self):
        lines = [
            "crm-admin-1  | 2026-12-17T01:00:00.000Z  INFO 1 --- [app] [sync-1] [] "
            "c.WeidianClient : Weidian API method=vdian.item.get shopId=1846628383 "
            "statusCode=0 durationMs=12 retries=0",
            "2026-12-17T01:00:01.000Z  INFO 1 --- [app] [sync-1] [] "
            "c.WeidianClient : Weidian API method=vdian.item.update shopId=1846628383 "
            "statusCode=0 durationMs=20 retries=0",
            "2026-12-17T01:00:02.000Z  INFO 1 --- [app] [sync-1] [] "
            "c.WeidianClient : Weidian API method=vdian.item.sku.add shopId=1846628383 "
            "statusCode=200053 durationMs=20 retries=0",
            "unrelated line",
        ]
        counts = delivery.parse_method_calls(lines)
        self.assertEqual(counts["vdian.item.get"]["total"], 1)
        self.assertEqual(counts["vdian.item.get"]["ok"], 1)
        self.assertEqual(counts["vdian.item.update"]["ok"], 1)
        self.assertEqual(counts["vdian.item.sku.add"]["failed"], 1)
        self.assertEqual(counts["vdian.item.sku.add"]["codes"], {"200053": 1})

    def test_parseFailureLines_dropsRequestParams(self):
        lines = [
            "2026-12-17T01:00:02Z  WARN 1 --- [app] [sync-1] [] c.WeidianClient : "
            "Weidian API failure method=vdian.item.update version=1.5 shopId=1846628383 "
            "statusCode=200053 reason=商品状态不允许修改 params={\"token\":\"secret-token\","
            "\"itemId\":7933077648}"
        ]
        failures = delivery.parse_failure_lines(lines)
        self.assertEqual(len(failures), 1)
        self.assertEqual(failures[0]["method"], "vdian.item.update")
        self.assertEqual(failures[0]["statusCode"], 200053)
        self.assertEqual(failures[0]["reason"], "商品状态不允许修改")
        self.assertNotIn("secret-token", str(failures))

    def test_selectFreeCombination_handlesMultiAttributeGrid(self):
        runner = object.__new__(delivery.DeliveryRunner)
        skus = [
            {
                "id": "1",
                "attrValues": [
                    {"attrTitle": "颜色", "attrValue": "红"},
                    {"attrTitle": "尺码", "attrValue": "S"},
                ],
            },
            {
                "id": "2",
                "attrValues": [
                    {"attrTitle": "颜色", "attrValue": "蓝"},
                    {"attrTitle": "尺码", "attrValue": "M"},
                ],
            },
        ]
        free = runner.select_free_combination("7933077648", skus)
        self.assertIsNotNone(free)
        values, key, categories = free
        self.assertEqual(categories, ["颜色", "尺码"])
        self.assertEqual(key, "尺码:M;颜色:红")
        # All four combinations occupied -> no free combination.
        full = []
        for index, (color, size) in enumerate(
            [("红", "S"), ("红", "M"), ("蓝", "S"), ("蓝", "M")]
        ):
            full.append(
                {
                    "id": str(index + 1),
                    "attrValues": [
                        {"attrTitle": "颜色", "attrValue": color},
                        {"attrTitle": "尺码", "attrValue": size},
                    ],
                }
            )
        self.assertIsNone(runner.select_free_combination("7933077648", full))


if __name__ == "__main__":
    unittest.main()
