#!/usr/bin/env python3
"""Unit tests for scripts/verify/weidian_sync_verify.py (task 180 steps 9/10)."""

import base64
import contextlib
import copy
import importlib.util
import io
import json
import os
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("verify") / "weidian_sync_verify.py"
SPEC = importlib.util.spec_from_file_location("weidian_sync_verify", SCRIPT)
verify = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(verify)

ITEM = "7933077648"
SHOP = "1846628383"
KEY = base64.b64encode(bytes(range(32))).decode("ascii")


def parse(argv):
    return verify.parse_args(
        [
            "--base-url",
            "http://127.0.0.1:8890",
            "--dsn",
            "postgresql://127.0.0.1:55432/tcrm",
            "--shop-id",
            SHOP,
            "--item-with-sku",
            ITEM,
            *argv,
        ]
    )


class World:
    def __init__(self, detail):
        self.detail = detail
        self.task_id = 0
        self.puts = []
        self.posts = []
        self.log = []
        self.system_rows = []
        self.remote_skus = []
        self.log_skus = []
        self.remote_ids = {}
        self.next_system = 20
        self.next_remote = 7003
        self.rebuild_remote(initial=True)

    def rebuild_remote(self, initial=False):
        if initial:
            self.remote_ids = {str(sku["id"]): str(7001 + index) for index, sku in enumerate(self.detail["skus"])}
            self.next_remote = 7001 + len(self.detail["skus"])
        system_rows = []
        remote_skus = []
        log_skus = []
        for sku in self.detail["skus"]:
            attr_values = copy.deepcopy(sku.get("attrValues") or [])
            key = verify.Runner.attr_key(attr_values)
            system_rows.append(
                {
                    "id": sku["id"],
                    "attr_key": key,
                    "attr_values": attr_values,
                    "price": sku["price"],
                    "stock": sku["stock"],
                }
            )
            system_id = str(sku["id"])
            if system_id not in self.remote_ids:
                self.remote_ids[system_id] = str(self.next_remote)
                self.next_remote += 1
            remote_skus.append(
                {
                    "attrKey": key,
                    "attrValues": attr_values,
                    "price": sku["price"],
                    "stock": sku["stock"],
                }
            )
            attr_ids = "-".join(str(100 + index) for index in range(len(attr_values)))
            log_skus.append({"id": self.remote_ids[system_id], "attrIds": attr_ids})
        self.system_rows = system_rows
        self.remote_skus = remote_skus
        self.log_skus = log_skus


class FakeApi:
    def __init__(self, world):
        self.world = world
        self.log = []

    def get(self, path):
        self.log.append("GET " + path)
        return copy.deepcopy(self.world.detail)

    def post(self, path, body=None):
        self.log.append("POST " + path)
        self.world.posts.append(path)
        return None

    def put(self, path, body):
        self.log.append("PUT " + path)
        world = self.world
        world.puts.append(copy.deepcopy(body))
        new_skus = []
        for row in body.get("skus") or []:
            if row.get("id") is not None:
                old = next(
                    sku
                    for sku in world.detail["skus"]
                    if str(sku["id"]) == str(row["id"])
                )
                merged = copy.deepcopy(old)
                merged["price"] = row["price"]
                merged["stock"] = row["stock"]
                new_skus.append(merged)
            else:
                new_skus.append(
                    {
                        "id": f"sys-{world.next_system}",
                        "attrValues": copy.deepcopy(row["attrValues"]),
                        "price": row["price"],
                        "stock": row["stock"],
                    }
                )
                world.next_system += 1
        world.detail["skus"] = new_skus
        world.detail["revision"] = str(int(world.detail["revision"]) + 1)
        world.task_id += 1
        world.rebuild_remote()
        return {}


class SimRunner(verify.Runner):
    def __init__(self, args, world):
        super().__init__(args)
        self.world = world
        self.api = FakeApi(world)
        self.item_list = [ITEM]
        self.no_sku_item = None
        self.sku_item = ITEM
        self.pid = {ITEM: 1}
        self.products = {1: {"item": ITEM}}

    def latest_task_id(self, product_id):
        return self.world.task_id

    def task(self, product_id):
        if not self.world.task_id:
            return None
        return {
            "id": self.world.task_id,
            "trigger_type": "SYSTEM_EDIT",
            "status": "completed",
            "total_count": 1,
            "success_count": 1,
            "fail_count": 0,
            "skip_count": 0,
        }

    def wait_task(self, product_id, since_id, label):
        return self.task(product_id)

    def task_items(self, task_id):
        return [
            {
                "target_type": "SOURCE",
                "weidian_item_id": ITEM,
                "status": "success",
                "attempts": 1,
                "pushed_revision": self.world.detail["revision"],
                "error_message": None,
                "remark": None,
            }
        ]

    def product_row(self, item):
        return {"remote_snapshot": {"skus": copy.deepcopy(self.world.remote_skus)}}

    def sku_rows(self, product_id):
        return copy.deepcopy(self.world.system_rows)

    def read_log_skus(self, item):
        return copy.deepcopy(self.world.log_skus)


def base_detail(skus=None):
    if skus is None:
        skus = [
            {
                "id": "11",
                "attrValues": [
                    {"attrTitle": "颜色", "attrValue": "红"},
                    {"attrTitle": "尺码", "attrValue": "S"},
                ],
                "price": "10.00",
                "stock": 5,
            },
            {
                "id": "12",
                "attrValues": [
                    {"attrTitle": "颜色", "attrValue": "蓝"},
                    {"attrTitle": "尺码", "attrValue": "M"},
                ],
                "price": "12.00",
                "stock": 3,
            },
        ]
    return {
        "id": 1,
        "weidianItemId": ITEM,
        "name": "测试商品",
        "category": None,
        "rate": None,
        "imageUrl": "https://img/main.jpg",
        "images": ["https://img/main.jpg"],
        "price": "10.00",
        "stock": None,
        "status": 1,
        "revision": "1",
        "skus": skus,
    }


class StepsNineTenTest(unittest.TestCase):
    def test_shouldAddAndDeleteExistingCombination_andWriteEvidence(self):
        world = World(base_detail())
        runner = SimRunner(parse(["--steps", "9,10", "--token", "admin", "--backend-log", "fake.log"]), world)
        runner.step9()
        result9 = runner.results[-1]
        self.assertEqual(result9["status"], "PASS")
        self.assertIn("源商品明细", "\n".join(result9["evidence"]))
        self.assertIn("微店 sku_id=7003", "\n".join(result9["evidence"]))
        self.assertIn("型号数 2 -> 3", "\n".join(result9["evidence"]))
        first_body = world.puts[0]
        self.assertEqual(first_body["skus"][0], {"id": "11", "price": "10.00", "stock": 5})
        self.assertEqual(first_body["skus"][1], {"id": "12", "price": "12.00", "stock": 3})
        new_row = first_body["skus"][2]
        self.assertNotIn("id", new_row)
        self.assertEqual(
            new_row["attrValues"],
            [{"attrTitle": "颜色", "attrValue": "红"}, {"attrTitle": "尺码", "attrValue": "M"}],
        )
        self.assertEqual(new_row["price"], "10.00")
        self.assertEqual(new_row["stock"], 0)

        runner.step10()
        result10 = runner.results[-1]
        self.assertEqual(result10["status"], "PASS")
        self.assertIn("源商品明细", "\n".join(result10["evidence"]))
        self.assertIn("型号数 3 -> 2", "\n".join(result10["evidence"]))
        self.assertIn("原有 sku_id 不变", "\n".join(result10["evidence"]))
        second_body = world.puts[1]
        self.assertEqual(len(second_body["skus"]), 2)
        self.assertTrue(all("id" in row for row in second_body["skus"]))
        with tempfile.TemporaryDirectory() as folder:
            report_path = Path(folder) / "report.md"
            runner.args.report = str(report_path)
            self.assertEqual(runner.finish(None), 0)
            report = report_path.read_text(encoding="utf-8")
        self.assertIn("源商品明细 item=7933077648 status=success", report)
        self.assertIn("微店 sku_id=7003", report)
        self.assertIn("型号数 3 -> 2", report)

    def test_shouldStop_whenAllExistingCombinationsAreUsed(self):
        skus = []
        for index, (color, size) in enumerate(
            [("红", "S"), ("红", "M"), ("蓝", "S"), ("蓝", "M")]
        ):
            skus.append(
                {
                    "id": str(10 + index),
                    "attrValues": [
                        {"attrTitle": "颜色", "attrValue": color},
                        {"attrTitle": "尺码", "attrValue": size},
                    ],
                    "price": "10.00",
                    "stock": 1,
                }
            )
        world = World(base_detail(skus))
        runner = SimRunner(parse(["--steps", "9,10", "--token", "admin", "--backend-log", "fake.log"]), world)
        with self.assertRaises(verify.VerifyError) as caught:
            runner.step9()
        self.assertIn("找不到可新增的组合", str(caught.exception))
        self.assertEqual(world.puts, [])

    def test_shouldMarkUnverified_whenLogIsMissing(self):
        world = World(base_detail())
        runner = SimRunner(parse(["--steps", "9,10", "--token", "admin", "--backend-log", "fake.log"]), world)
        runner.read_log_skus = lambda item: None
        runner.step9()
        self.assertEqual(runner.results[-1]["status"], "UNVERIFIED")
        self.assertIn("缺少 --backend-log", "\n".join(runner.results[-1]["evidence"]))

    def test_dryRun_shouldPrintStepsNineAndTen_withoutRequests(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            code = verify.main(
                [
                    "--base-url",
                    "http://127.0.0.1:8890",
                    "--dsn",
                    "postgresql://127.0.0.1:55432/tcrm",
                    "--shop-id",
                    SHOP,
                    "--item-with-sku",
                    ITEM,
                    "--steps",
                    "9,10",
                    "--dry-run",
                ]
            )
        text = output.getvalue()
        self.assertEqual(code, 0)
        self.assertIn("=== 第 9 步 系统内新增型号并同步（写入）", text)
        self.assertIn("=== 第 10 步 系统内删除型号并同步（写入）", text)
        self.assertIn("attrValues", text)
        self.assertIn("remote-refreshes", text)
        self.assertIn("没有发送请求、没有连接数据库", text)

    def test_stepTen_requiresStepNineSelected(self):
        with self.assertRaises(SystemExit):
            verify.main(
                [
                    "--base-url",
                    "http://127.0.0.1:8890",
                    "--dsn",
                    "postgresql://127.0.0.1:55432/tcrm",
                    "--shop-id",
                    SHOP,
                    "--item-with-sku",
                    ITEM,
                    "--steps",
                    "10",
                    "--dry-run",
                ]
            )


class TokenImportTest(unittest.TestCase):
    def test_encryptSecret_matchesSecretCipherShape(self):
        cipher = verify.encrypt_secret(
            base64.b64encode(bytes(range(32))).decode("ascii"),
            "hello world",
            bytes(range(12)),
        )
        self.assertEqual(
            cipher,
            "v1:AAECAwQFBgcICQoLL2e6d6rFtXT/LfMFMBxWQ34jd7mO85YcJxko",
        )

    def test_importToken_shouldEncryptWrite_andNotExposePlaintext(self):
        token = "fake-token-value-123"
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "token"
            path.write_text(token, encoding="utf-8")
            path.chmod(0o600)
            args = parse(
                [
                    "--steps",
                    "9,10",
                    "--token",
                    "admin",
                    "--backend-log",
                    "fake.log",
                    "--import-token-file",
                    str(path),
                    "--import-token-expires-at",
                    "2026-12-17T00:00:00Z",
                ]
            )
            runner = SimRunner(args, World(base_detail()))
            runner.db = type(
                "FakeDb",
                (),
                {
                    "updates": [],
                    "update": lambda self, sql, **params: self._update(sql, params),
                    "_update": lambda self, sql, params: self.updates.append((sql, params)) or "1",
                },
            )()
            old_env = os.environ.get("TCRM_SECRET_KEY")
            os.environ["TCRM_SECRET_KEY"] = KEY
            try:
                output = io.StringIO()
                with contextlib.redirect_stdout(output):
                    runner.import_token()
            finally:
                if old_env is None:
                    os.environ.pop("TCRM_SECRET_KEY", None)
                else:
                    os.environ["TCRM_SECRET_KEY"] = old_env
            self.assertEqual(len(runner.db.updates), 1)
            sql, params = runner.db.updates[0]
            self.assertIn("access_token_cipher", sql)
            self.assertIn("access_expires_at", sql)
            self.assertTrue(params["cipher"].startswith("v1:"))
            self.assertNotIn(token, params["cipher"])
            self.assertNotIn(token, sql)
            self.assertNotIn(token, output.getvalue())
            self.assertNotIn(KEY, output.getvalue())
            self.assertEqual(params["expires"], "2026-12-17T00:00:00Z")

    def test_importToken_rejectsNon0600File(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "token"
            path.write_text("fake-token", encoding="utf-8")
            path.chmod(0o644)
            args = parse(
                [
                    "--steps",
                    "9,10",
                    "--token",
                    "admin",
                    "--backend-log",
                    "fake.log",
                    "--import-token-file",
                    str(path),
                ]
            )
            runner = SimRunner(args, World(base_detail()))
            runner.db = type("FakeDb", (), {"update": lambda self, sql, **params: "1"})()
            with self.assertRaises(verify.VerifyError) as caught:
                runner.import_token()
            self.assertIn("0600", str(caught.exception))


if __name__ == "__main__":
    unittest.main()
