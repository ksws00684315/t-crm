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
            # Non-dry-run runs that select write steps require explicit owner confirmation.
            *([] if "--dry-run" in argv else ["--confirm-write"]),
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
        self.attr_list = []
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
        self.attr_list = []
        titles = []
        for sku in self.detail["skus"]:
            for attr in sku.get("attrValues") or []:
                if attr["attrTitle"] not in titles:
                    titles.append(attr["attrTitle"])
        for title in titles:
            values = [
                {"attrValue": attr["attrValue"]}
                for sku in self.detail["skus"]
                for attr in sku.get("attrValues") or []
                if attr["attrTitle"] == title
            ]
            self.attr_list.append({"attrTitle": title, "attrValues": values})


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
        if path.endswith("/remote-refreshes"):
            # A successful refresh updates the baseline and bumps revision.
            self.world.detail["revision"] = str(int(self.world.detail["revision"]) + 1)
        return None

    def put(self, path, body):
        self.log.append("PUT " + path)
        world = self.world
        world.puts.append(copy.deepcopy(body))
        if str(body.get("expectedRevision")) != str(world.detail["revision"]):
            raise verify.VerifyError(
                "HTTP 409 PRODUCT_REVISION_CONFLICT: The product was changed by someone else; "
                "reload it"
            )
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
        return {
            "remote_snapshot": {
                "skus": copy.deepcopy(self.world.remote_skus),
                "attrList": copy.deepcopy(self.world.attr_list),
            }
        }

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


class ConfirmWriteTest(unittest.TestCase):
    def test_shouldRefuseWriteStepsWithoutConfirmWrite(self):
        with self.assertRaises(SystemExit):
            verify.parse_args(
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
                    "--token",
                    "admin",
                ]
            )

    def test_shouldAllowReadOnlyStepsWithoutConfirmWrite(self):
        args = verify.parse_args(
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
                "1,3,6,7",
                "--token",
                "admin",
            ]
        )
        self.assertFalse(args.confirm_write)

    def test_shouldAllowWriteStepsWithConfirmWrite(self):
        args = verify.parse_args(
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
                "--token",
                "admin",
                "--confirm-write",
            ]
        )
        self.assertTrue(args.confirm_write)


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


class DeleteFirstTest(unittest.TestCase):
    @staticmethod
    def detail_three():
        return base_detail(
            [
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
                        {"attrTitle": "颜色", "attrValue": "红"},
                        {"attrTitle": "尺码", "attrValue": "M"},
                    ],
                    "price": "10.50",
                    "stock": 4,
                },
                {
                    "id": "13",
                    "attrValues": [
                        {"attrTitle": "颜色", "attrValue": "蓝"},
                        {"attrTitle": "尺码", "attrValue": "M"},
                    ],
                    "price": "12.00",
                    "stock": 3,
                },
            ]
        )

    def runner(self, world, extra):
        return SimRunner(
            parse(["--steps", "9,10", "--token", "admin", "--backend-log", "fake.log", *extra]),
            world,
        )

    def test_shouldDeleteTargetThenAddBack_whenOrderIsReversedInArgument(self):
        world = World(self.detail_three())
        runner = self.runner(
            world,
            ["--sku-order", "delete-first", "--sku-target", "尺码=M,颜色=蓝"],
        )
        runner.step9()
        result9 = runner.results[-1]
        self.assertEqual(result9["status"], "PASS")
        evidence9 = "\n".join(result9["evidence"])
        self.assertIn("删除的微店旧 sku_id=7003", evidence9)
        self.assertIn("型号数 3 -> 2", evidence9)
        self.assertIn("快照型号数 2", evidence9)
        self.assertIn("attrList 2 组沿用", evidence9)
        first_body = world.puts[0]
        self.assertEqual(
            [row["id"] for row in first_body["skus"]], ["11", "12"]
        )
        # Delete-first refreshes before editing; the PUT must carry the post-refresh revision.
        self.assertEqual(first_body["expectedRevision"], "2")
        refresh_at = next(
            index for index, entry in enumerate(runner.api.log) if entry.endswith("/remote-refreshes")
        )
        put_at = next(index for index, entry in enumerate(runner.api.log) if entry.startswith("PUT "))
        self.assertTrue(
            any(entry.startswith("GET ") for entry in runner.api.log[refresh_at + 1 : put_at])
        )
        self.assertEqual(len(world.system_rows), 2)

        runner.step10()
        result10 = runner.results[-1]
        self.assertEqual(result10["status"], "PASS")
        evidence10 = "\n".join(result10["evidence"])
        self.assertIn("旧 sku_id=7003 -> 新 sku_id=7004", evidence10)
        self.assertIn("型号数 2 -> 3", evidence10)
        second_body = world.puts[1]
        added = second_body["skus"][-1]
        self.assertNotIn("id", added)
        self.assertEqual(
            added["attrValues"],
            [{"attrTitle": "颜色", "attrValue": "蓝"}, {"attrTitle": "尺码", "attrValue": "M"}],
        )
        self.assertEqual(added["price"], "12.00")
        self.assertEqual(added["stock"], 3)

    def test_shouldSupportBothOrders_whenCombinationsAreNotFull(self):
        # add-first with an explicit free combination
        world = World(base_detail())
        add_runner = self.runner(world, ["--sku-target", "尺码=M,颜色=红"])
        add_runner.step9()
        self.assertEqual(add_runner.results[-1]["status"], "PASS")
        added = world.puts[0]["skus"][-1]
        self.assertEqual(
            added["attrValues"],
            [{"attrTitle": "颜色", "attrValue": "红"}, {"attrTitle": "尺码", "attrValue": "M"}],
        )
        add_runner.step10()
        self.assertEqual(add_runner.results[-1]["status"], "PASS")

        # delete-first on the same grid still has free combinations and must work
        world = World(base_detail())
        del_runner = self.runner(
            world, ["--sku-order", "delete-first", "--sku-target", "尺码=S,颜色=红"]
        )
        del_runner.step9()
        self.assertEqual(del_runner.results[-1]["status"], "PASS")
        del_runner.step10()
        self.assertEqual(del_runner.results[-1]["status"], "PASS")

    def test_shouldFail_whenSnapshotLacksAttrList_afterDelete(self):
        world = World(self.detail_three())
        runner = self.runner(world, ["--sku-order", "delete-first", "--sku-target", "颜色=蓝,尺码=M"])
        runner.product_row = lambda item: {
            "remote_snapshot": {"skus": copy.deepcopy(world.remote_skus)}
        }
        with self.assertRaises(verify.VerifyError) as caught:
            runner.step9()
        self.assertIn("attrList", str(caught.exception))

    def test_deleteFirst_requiresTargetAndBothSteps(self):
        with self.assertRaises(SystemExit):
            parse(["--steps", "9,10", "--token", "admin", "--sku-order", "delete-first"])
        with self.assertRaises(SystemExit):
            parse(
                [
                    "--steps",
                    "9",
                    "--token",
                    "admin",
                    "--sku-order",
                    "delete-first",
                    "--sku-target",
                    "颜色=蓝",
                ]
            )

    def test_dryRun_shouldPrintDeleteFirstPlan(self):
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
                    "--sku-order",
                    "delete-first",
                    "--sku-target",
                    "颜色分类=紫色,尺码=XXL",
                    "--dry-run",
                ]
            )
        text = output.getvalue()
        self.assertEqual(code, 0)
        self.assertIn("=== 第 9 步 系统内删除型号并同步（写入）", text)
        self.assertIn("=== 第 10 步 系统内加回删除的型号并同步（写入）", text)
        self.assertIn("删除型号", text)
        self.assertIn("加回型号", text)
        self.assertIn("没有发送请求、没有连接数据库", text)


class WaitTaskConflictTest(unittest.TestCase):
    class ConflictRunner(SimRunner):
        def wait_task(self, product_id, since_id, label):
            return verify.Runner.wait_task(self, product_id, since_id, label)

        def task(self, product_id):
            return {"id": 77, "status": "conflict", "trigger_type": "SYSTEM_EDIT"}

        def product_row(self, item):
            return {"sync_status": "CONFLICT", "last_task_id": 77}

    def test_waitTask_shouldRaiseTaskConflict_withTaskId(self):
        world = World(base_detail())
        runner = self.ConflictRunner(
            parse(["--steps", "9,10", "--token", "admin", "--backend-log", "fake.log"]),
            world,
        )
        with self.assertRaises(verify.TaskConflict) as caught:
            runner.wait_task(1, 77, "改库存 item=7933077648")
        message = str(caught.exception)
        self.assertIn("冲突", message)
        self.assertIn("id=77", message)

    def test_waitTask_shouldRaiseTaskConflict_whenReturnedTaskIsConflict(self):
        class ReturnedConflictRunner(WaitTaskConflictTest.ConflictRunner):
            def current_conflict_task(self, product_id):
                return None

        world = World(base_detail())
        runner = ReturnedConflictRunner(
            parse(["--steps", "9,10", "--token", "admin", "--backend-log", "fake.log"]),
            world,
        )
        world.task_id = 77
        with self.assertRaises(verify.TaskConflict) as caught:
            runner.wait_task(1, 0, "改库存 item=7933077648")
        self.assertIn("id=77", str(caught.exception))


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

    def test_report_shouldCountTheTokenImportWrite(self):
        class CountingDb:
            def __init__(self):
                self.queries = 0
                self.writes = 0
                self.masked = "127.0.0.1:55432/tcrm"

            def update(self, sql, **params):
                self.writes += 1
                return "1"

        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "token"
            path.write_text("fake-access-token", encoding="utf-8")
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
                ]
            )
            runner = SimRunner(args, World(base_detail()))
            runner.db = CountingDb()
            old_env = os.environ.get("TCRM_SECRET_KEY")
            os.environ["TCRM_SECRET_KEY"] = KEY
            try:
                with contextlib.redirect_stdout(io.StringIO()):
                    runner.import_token()
            finally:
                if old_env is None:
                    os.environ.pop("TCRM_SECRET_KEY", None)
                else:
                    os.environ["TCRM_SECRET_KEY"] = old_env
            report = runner.markdown_report(None)

        self.assertEqual(1, runner.db.writes)
        self.assertIn("| 数据库写库 | 1 |", report)
        self.assertIn("| 数据库只读查询 | 0 |", report)
        self.assertNotIn("fake-access-token", report)


if __name__ == "__main__":
    unittest.main()
