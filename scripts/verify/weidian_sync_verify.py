#!/usr/bin/env python3
"""ADR-041 §9 acceptance driver for task 165 (source-product two-way sync).

The backend and the real Weidian store can only be exercised from a released
environment, so this script is a runbook: it drives the admin API and reads the
sync tables of the preview database, records operation / expectation / actual
value / evidence for each ADR-041 §9 row, and writes a markdown report.

Standard library only. It never prints or stores a token, a password or the
database password.

Safety:
- The only source products it writes to are --item-no-sku and --item-with-sku.
  Every other item id (copies taken from the sync details) is read-only.
- Each write is announced as ``WRITE item=<id> op=<...>`` before it is sent.
- --dry-run prints the plan of every step (HTTP method, path, body summary,
  SQL) and sends no request and opens no database connection.
- A failed step stops the run unless --continue-on-fail is given. When writes
  already happened and step 8 was selected, step 8 still runs to restore the
  system-side values recorded in step 1.
"""

import argparse
import json
import os
import re
import subprocess
import sys
import time
import unicodedata
import urllib.error
import urllib.request
from datetime import datetime, timezone
from decimal import Decimal

STEP_TITLES = {
    1: "回查真实返回",
    2: "更新后非同步字段保留",
    3: "店铺属性参数名",
    4: "上下架",
    5: "库存与型号",
    6: "消息推送",
    7: "调用量",
    8: "收尾恢复",
}
READ_STEPS = {1, 3, 6, 7}
WRITE_STEPS = {2, 4, 5, 8}
TERMINAL_TASK = {"completed", "partial_failed", "failed", "conflict"}
TOKEN_HEADER_DEFAULT = "X-Admin-Token"
STEP_ORDER = [1, 2, 3, 4, 5, 6, 7, 8]
# ADR-041 §9 row 1 asks whether these non-synchronised fields survive an update.
NON_SYNC_FIELDS = [
    ("crossedPrice", "划线价"),
    ("weight", "重量"),
    ("itemComment", "分享文案"),
    ("deliveryTime", "发货时间"),
    ("templateId", "运费模板"),
    ("free_delivery", "包邮"),
    ("shopPropertyDOS", "店铺属性"),
    ("cate_ids", "类目"),
]


class VerifyError(RuntimeError):
    """A step cannot continue; the message is safe to print and to store."""


def utcnow():
    return datetime.now(timezone.utc)


def iso(value):
    return value.isoformat(timespec="seconds")


def money(value):
    """Normalise a money value to two decimals without float rounding."""
    if value is None:
        return None
    try:
        return format(Decimal(str(value)).quantize(Decimal("0.01")), "f")
    except Exception:
        return str(value)


def same_money(left, right):
    return money(left) == money(right)


def same_rate(left, right):
    """The rate is four decimals; compare the decoded values instead of rounding them."""
    return (None if left in (None, "") else str(left)) == (
        None if right in (None, "") else str(right)
    )


def psql_target(dsn):
    """Split the password out of a postgresql:// DSN for psql (kept in PGPASSWORD)."""
    match = re.match(
        r"^(?P<head>[A-Za-z0-9+]+://)(?P<user>[^:/@]*):(?P<password>[^@/]*)@(?P<rest>.+)$", dsn
    )
    if not match:
        return dsn, dict(os.environ), dsn
    user, password, rest = match.group("user"), match.group("password"), match.group("rest")
    head = match.group("head")
    env = dict(os.environ)
    env["PGPASSWORD"] = password
    target = f"{head}{user}@{rest}"
    return target, env, target


class Db:
    """Read-only psql access. ``:name`` is raw substitution, ``:'name'`` quotes."""

    def __init__(self, dsn, dry_run):
        self.dry_run = dry_run
        self.target, self.env, self.masked = psql_target(dsn)
        self.queries = 0

    def _run(self, sql, params):
        if self.dry_run:
            raise VerifyError("dry-run 不执行 SQL")
        command = ["psql", self.target, "-X", "-A", "-t", "-v", "ON_ERROR_STOP=1"]
        # Feed the query on stdin so psql substitutes :name / :'name' as it does for a file.
        script = "".join(
            "\\set {} '{}'\n".format(key, str(value).replace("'", "''"))
            for key, value in params.items()
        ) + sql + "\n"
        try:
            done = subprocess.run(
                command,
                input=script,
                capture_output=True,
                text=True,
                env=self.env,
                timeout=60,
                check=False,
            )
        except FileNotFoundError as exc:
            raise VerifyError("找不到 psql，请安装 PostgreSQL 客户端") from exc
        except subprocess.TimeoutExpired as exc:
            raise VerifyError("psql 超时") from exc
        if done.returncode != 0:
            raise VerifyError("psql 失败：" + done.stderr.strip()[:400])
        self.queries += 1
        return done.stdout.strip()

    def text(self, sql, **params):
        return self._run(sql, params)

    def rows(self, sql, **params):
        out = self._run(sql, params)
        if not out:
            return []
        try:
            value = json.loads(out)
        except json.JSONDecodeError as exc:
            raise VerifyError("psql 输出不是 JSON：" + out[:200]) from exc
        return value or []

    def one(self, sql, **params):
        found = self.rows(sql, **params)
        return found[0] if found else None


class Api:
    """Admin API client. Requests carry the token header only; nothing is logged."""

    def __init__(self, base_url, dry_run):
        self.base_url = base_url.rstrip("/")
        self.dry_run = dry_run
        self.token = None
        self.header = TOKEN_HEADER_DEFAULT
        self.log = []

    def set_token(self, header, token):
        self.header = header or TOKEN_HEADER_DEFAULT
        self.token = token

    def request(self, method, path, body=None):
        if self.dry_run:
            raise VerifyError("dry-run 不发送请求")
        data = None if body is None else json.dumps(body, ensure_ascii=False).encode("utf-8")
        request = urllib.request.Request(
            self.base_url + path, data=data, method=method, headers={"Content-Type": "application/json"}
        )
        if self.token:
            request.add_header(self.header, self.token)
        self.log.append(f"{method} {path}")
        try:
            with urllib.request.urlopen(request, timeout=120) as response:
                raw = response.read().decode("utf-8", errors="replace")
        except urllib.error.HTTPError as exc:
            detail = exc.read().decode("utf-8", errors="replace")[:400]
            raise VerifyError(
                f"{method} {path} -> HTTP {exc.code} {envelope_summary(detail)}"
            ) from exc
        except urllib.error.URLError as exc:
            raise VerifyError(f"{method} {path} 连接失败：{exc.reason}") from exc
        if not raw.strip():
            return None
        try:
            payload = json.loads(raw)
        except json.JSONDecodeError as exc:
            raise VerifyError(f"{method} {path} 返回不是 JSON：{raw[:200]}") from exc
        code = payload.get("code")
        if code not in (0, "0", None):
            raise VerifyError(
                f"{method} {path} 失败：code={code} msg={payload.get('msg')} "
                f"errorCode={payload.get('errorCode')}"
            )
        return payload.get("data")

    def post(self, path, body=None):
        return self.request("POST", path, body)

    def put(self, path, body):
        return self.request("PUT", path, body)

    def get(self, path):
        return self.request("GET", path)


def envelope_summary(text):
    """Keep only code/msg of an error envelope; the body may echo a request."""
    try:
        payload = json.loads(text)
    except json.JSONDecodeError:
        return text.strip()[:200]
    if isinstance(payload, dict):
        parts = [f"code={payload.get('code')}", f"msg={payload.get('msg')}"]
        if payload.get("errorCode"):
            parts.append(f"errorCode={payload.get('errorCode')}")
        return " ".join(str(part) for part in parts)
    return text.strip()[:200]


def display_width(text):
    width = 0
    for char in text:
        width += 2 if unicodedata.east_asian_width(char) in "WF" else 1
    return width


def pad(text, width):
    text = "" if text is None else str(text)
    return text + " " * max(0, width - display_width(text))


def print_table(headers, rows):
    widths = [display_width(header) for header in headers]
    for row in rows:
        for index, cell in enumerate(row):
            widths[index] = max(widths[index], min(display_width(str(cell)), 60))
    line = "  ".join(pad(header, widths[index]) for index, header in enumerate(headers))
    print(line)
    print("  ".join("-" * width for width in widths))
    for row in rows:
        print(
            "  ".join(
                pad(_clip(str(cell), 60), widths[index]) for index, cell in enumerate(row)
            )
        )


def _clip(text, limit):
    if len(text) <= limit:
        return text
    return text[: limit - 1] + "…"


class Runner:
    def __init__(self, args):
        self.args = args
        self.db = Db(args.dsn, args.dry_run)
        self.api = Api(args.base_url, args.dry_run)
        self.steps = args.step_set
        self.results = []
        self.originals = {}
        self.products = {}
        self.pid = {}
        self.item_list = [args.item_no_sku, args.item_with_sku]
        self.read_only_items = set(args.copy_of_no_sku)
        self.applied = False
        self.recorded_steps = set()
        self.refresh_calls = 0
        self.started_at = utcnow()

    # ---------------------------------------------------------------- guards
    def guard_write(self, item, op):
        if item not in self.item_list:
            raise VerifyError(f"拒绝写非指定商品 item={item}")
        print(f"WRITE item={item} op={op}")

    def source_item(self, with_sku):
        return self.args.item_with_sku if with_sku else self.args.item_no_sku

    def pid_of(self, item):
        if item not in self.pid:
            raise VerifyError(f"商品 {item} 未解析到系统 ID")
        return self.pid[item]

    # ------------------------------------------------------------ primitives
    def product_row(self, item):
        return self.db.one(
            "select coalesce(json_agg(t), '[]')::text from ("
            " select p.id, p.name, p.category, p.price::text as price, p.status, p.stock,"
            "        p.images, p.shop_id, p.weidian_item_id,"
            "        s.id as state_id, s.revision, s.sync_status, s.copy_total, s.copy_failed,"
            "        s.remote_snapshot, s.last_task_id, s.last_synced_at, s.last_error"
            "   from crm_product p"
            "   left join crm_product_sync_state s on s.product_id = p.id"
            "   join crm_shop sh on sh.id = p.shop_id"
            "  where sh.weidian_shop_id = :'shop' and p.weidian_item_id = :'item'"
            "    and p.is_deleted = false) t",
            shop=self.args.shop_id,
            item=item,
        )

    def sku_rows(self, product_id):
        return self.db.rows(
            "select coalesce(json_agg(t), '[]')::text from ("
            " select id, attr_key, attr_values, price::text as price, stock"
            "   from crm_product_sku"
            "  where product_id = :product and is_deleted = false"
            "  order by sort, id) t",
            product=product_id,
        )

    def latest_task_id(self, product_id):
        text = self.db.text(
            "select coalesce(max(id), 0)::text from crm_product_sync_task"
            " where product_id = :product",
            product=product_id,
        )
        return int(text or 0)

    def task(self, product_id):
        return self.db.one(
            "select coalesce(json_agg(t), '[]')::text from ("
            " select id, trigger_type, based_on_revision, include_source, status,"
            "        total_count, success_count, fail_count, skip_count,"
            "        started_at, finished_at, error_message"
            "   from crm_product_sync_task"
            "  where product_id = :product order by id desc limit 1) t",
            product=product_id,
        )

    def task_items(self, task_id):
        return self.db.rows(
            "select coalesce(json_agg(t), '[]')::text from ("
            " select target_type, kol_item_id, kol_id, weidian_item_id, status, attempts,"
            "        pushed_revision, error_message, remark, finished_at"
            "   from crm_product_sync_task_item"
            "  where task_id = :task order by target_type, id) t",
            task=task_id,
        )

    def wait_task(self, product_id, since_id, label):
        deadline = time.monotonic() + self.args.wait_seconds
        while True:
            row = self.task(product_id)
            if row and row["id"] > since_id and row["status"] in TERMINAL_TASK:
                return row
            if time.monotonic() > deadline:
                last = row or {"id": None, "status": "无任务"}
                raise VerifyError(
                    f"{label} 等待同步任务超时（{self.args.wait_seconds}s），"
                    f"任务 id={last.get('id')} status={last.get('status')}"
                )
            time.sleep(5)

    def get_detail(self, product_id):
        detail = self.api.get(f"/admin-api/product/products/{product_id}")
        if not detail:
            raise VerifyError(f"商品 {product_id} 详情为空")
        expected = self.products.get(product_id, {}).get("item")
        if expected and str(detail.get("weidianItemId")) != str(expected):
            raise VerifyError(
                f"商品 {product_id} 的微店 ID 是 {detail.get('weidianItemId')}，"
                f"与指定 item={expected} 不符，停止"
            )
        return detail

    def original_from(self, detail):
        return {
            "name": detail.get("name"),
            "category": detail.get("category"),
            "rate": detail.get("rate"),
            "price": detail.get("price"),
            "stock": detail.get("stock"),
            "status": detail.get("status"),
            "images": list(detail.get("images") or []),
            "skus": [
                {
                    "id": sku.get("id"),
                    "price": sku.get("price"),
                    "stock": sku.get("stock"),
                }
                for sku in (detail.get("skus") or [])
            ],
            "revision": detail.get("revision"),
            "syncStatus": detail.get("syncStatus"),
        }

    def require_originals(self, item):
        if item not in self.originals:
            raise VerifyError(f"第 1 步没有记录商品 {item} 的原值，请把 --steps 加上 1")

    def edit_body(self, detail, **overrides):
        # category and rate are written unconditionally by the edit endpoint, so they are
        # echoed instead of dropped: the script must not change fields it does not verify.
        body = {
            "name": overrides.get("name", detail.get("name")),
            "category": overrides.get("category", detail.get("category")) or "",
            "imageUrl": detail.get("imageUrl") or "",
            "images": overrides.get("images", list(detail.get("images") or [])),
            "price": overrides.get("price", detail.get("price")),
            "expectedRevision": overrides.get(
                "expectedRevision", detail.get("revision")
            ),
        }
        rate = overrides.get("rate", detail.get("rate"))
        if rate is not None:
            body["rate"] = rate
        skus = overrides.get("skus", detail.get("skus"))
        if skus:
            body["skus"] = [
                {"id": sku["id"], "price": sku["price"], "stock": sku["stock"]}
                for sku in skus
            ]
        else:
            body["stock"] = overrides.get("stock", detail.get("stock"))
        if overrides.get("rate") is not None:
            body["rate"] = overrides["rate"]
        return body

    def send_edit(self, item, detail, label, **overrides):
        self.guard_write(item, f"PUT /admin-api/product/products/{detail['id']} {label}")
        body = self.edit_body(detail, **overrides)
        self.api.put(f"/admin-api/product/products/{detail['id']}", body)
        self.applied = True
        return body

    def send_status(self, item, detail, status):
        self.guard_write(
            item, f"PUT /admin-api/product/products/{detail['id']}/status status={status}"
        )
        self.api.put(f"/admin-api/product/products/{detail['id']}/status", {"status": status})
        self.applied = True

    def snapshot_gaps(self, snapshot, keys):
        present = [key for key in keys if key in snapshot]
        missing = [key for key in keys if key not in snapshot]
        return present, missing

    def compare_system_vs_snapshot(self, row, sku_rows):
        snapshot = row.get("remote_snapshot") or {}
        checks = []
        checks.append(("name", snapshot.get("name"), row.get("name"), snapshot.get("name") == row.get("name")))
        checks.append(
            (
                "images",
                snapshot.get("images"),
                row.get("images"),
                list(snapshot.get("images") or []) == list(row.get("images") or [])
                if "images" in snapshot
                else True,
            )
        )
        checks.append(
            ("price", snapshot.get("price"), row.get("price"), same_money(snapshot.get("price"), row.get("price")))
        )
        checks.append(("stock", snapshot.get("stock"), row.get("stock"), snapshot.get("stock") == row.get("stock")))
        checks.append(("status", snapshot.get("status"), row.get("status"), snapshot.get("status") == row.get("status")))
        if "skus" in snapshot:
            snap_skus = snapshot.get("skus") or []
            if not sku_rows:
                # An empty snapshot list is how a product without models is stored.
                checks.append(
                    ("skus", f"{len(snap_skus)} 个型号", "系统无型号行", not snap_skus)
                )
            else:
                snap_by_key = {entry.get("attrKey"): entry for entry in snap_skus}
                system_by_key = {entry.get("attr_key"): entry for entry in sku_rows}
                same_keys = set(snap_by_key) == set(system_by_key)
                same_values = same_keys and all(
                    same_money(snap_by_key[key].get("price"), system_by_key[key].get("price"))
                    and snap_by_key[key].get("stock") == system_by_key[key].get("stock")
                    for key in snap_by_key
                )
                checks.append(
                    (
                        "skus",
                        f"{len(snap_skus)} 个型号",
                        f"{len(sku_rows)} 个型号",
                        same_values,
                    )
                )
        return [check for check in checks if check[0] in snapshot], checks

    def task_summary(self, task, items):
        if not task:
            return "无任务"
        parts = [
            f"task={task.get('id')}",
            f"trigger={task.get('trigger_type')}",
            f"status={task.get('status')}",
            f"total={task.get('total_count')}",
            f"ok={task.get('success_count')}",
            f"fail={task.get('fail_count')}",
            f"skip={task.get('skip_count')}",
        ]
        detail_parts = []
        for item in items or []:
            target = item.get("target_type")
            suffix = f"({item.get('weidian_item_id')})"
            detail_parts.append(f"{target}{suffix}:{item.get('status')}")
        if detail_parts:
            parts.append("明细 " + " ".join(detail_parts))
        return " ".join(parts)

    def all_items_success(self, items):
        return bool(items) and all(item.get("status") == "success" for item in items)

    def item_evidence(self, items):
        lines = []
        for item in items or []:
            parts = [
                f"{item.get('target_type')} item={item.get('weidian_item_id')}",
                f"status={item.get('status')}",
                f"attempts={item.get('attempts')}",
                f"pushed_revision={item.get('pushed_revision')}",
            ]
            if item.get("kol_item_id"):
                parts.append(f"kol_item={item.get('kol_item_id')}")
            if item.get("error_message"):
                parts.append(f"error={item.get('error_message')}")
            if item.get("remark"):
                parts.append(f"remark={item.get('remark')}")
            lines.append(" ".join(parts))
        return lines

    # -------------------------------------------------------------- log read
    def log_lines(self):
        path = self.args.backend_log
        if not path:
            return []
        try:
            with open(path, encoding="utf-8", errors="replace") as handle:
                return handle.readlines()
        except OSError as exc:
            raise VerifyError(f"读不到后端日志 {path}：{exc}") from exc

    def read_log_field_names(self, item):
        pattern = f"Weidian vdian.item.get item={item} "
        found = None
        for line in self.log_lines():
            if pattern in line:
                found = line.rstrip("\n")
        if not found:
            return None
        match = re.search(r"fields=(\[.*?\])\s+skus=", found)
        if not match:
            return None
        return [token.strip().strip("'\"") for token in match.group(1).strip("[]").split(",") if token.strip()]

    def update_request_log_line(self):
        found = None
        for line in self.log_lines():
            if "vdian.item.update" in line:
                found = line.rstrip("\n")
        return found

    # ------------------------------------------------------------- lifecycle
    def run(self):
        print(f"微店同步验收（任务 165） 后端={self.args.base_url} 店铺={self.args.shop_id}")
        print(
            "商品：无型号 item={} 有型号 item={}".format(
                self.args.item_no_sku, self.args.item_with_sku
            )
        )
        if self.args.copy_of_no_sku:
            print("只读参考副本：" + " ".join(self.args.copy_of_no_sku))
        print("步骤：" + ",".join(str(step) for step in STEP_ORDER if step in self.steps))
        if self.args.dry_run:
            return self.print_plan()
        self.authenticate()
        self.resolve_products()
        return self.execute()

    def authenticate(self):
        if self.args.token:
            self.api.set_token(TOKEN_HEADER_DEFAULT, self.args.token)
            return
        try:
            data = self.api.post(
                "/admin-api/auth/login",
                {"username": self.args.username, "password": self.args.password},
            )
        except VerifyError as exc:
            raise VerifyError(
                "登录失败（登录需要图形验证码，脚本无法识别）。请改用 --token 传入管理端令牌。"
                f"原始响应：{exc}"
            ) from exc
        if not data or not data.get("token"):
            raise VerifyError("登录成功但没有返回 token")
        self.api.set_token(data.get("tokenName"), data["token"])

    def resolve_products(self):
        found = self.db.rows(
            "select coalesce(json_agg(t), '[]')::text from ("
            " select p.id, p.weidian_item_id, p.name, p.status, p.stock, p.price::text as price,"
            "        s.revision, s.sync_status, s.remote_snapshot"
            "   from crm_product p"
            "   left join crm_product_sync_state s on s.product_id = p.id"
            "   join crm_shop sh on sh.id = p.shop_id"
            "  where sh.weidian_shop_id = :'shop'"
            "    and p.weidian_item_id in (:'i1', :'i2')"
            "    and p.is_deleted = false) t",
            shop=self.args.shop_id,
            i1=self.args.item_no_sku,
            i2=self.args.item_with_sku,
        )
        by_item = {str(row["weidian_item_id"]): row for row in found}
        for item in self.item_list:
            if item not in by_item:
                raise VerifyError(
                    f"预览库里找不到店铺 {self.args.shop_id} 下 item={item} 的源商品"
                )
            self.products[by_item[item]["id"]] = {"item": item}
            self.pid[item] = by_item[item]["id"]
        print("系统 ID：" + " ".join(f"{item} -> {self.pid[item]}" for item in self.item_list))

    def execute(self):
        stopped_at = None
        for step in STEP_ORDER:
            if step in self.recorded_steps:
                continue
            if step not in self.steps:
                self.mark_skip(step, "未选择", "本次运行没有选择这一步")
                continue
            if stopped_at is not None:
                self.mark_skip(step, "未执行", f"第 {stopped_at} 步失败后停止")
                continue
            if step in WRITE_STEPS:
                print(f"[第 {step} 步] 写入步骤：只对 {', '.join(self.item_list)} 操作")
            try:
                self.run_step(step)
            except VerifyError as exc:
                self.recorded_steps.add(step)
                self.results.append(
                    self.result(step, self.expected_of(step), f"失败：{exc}", "FAIL", [str(exc)])
                )
                print(f"第 {step} 步失败：{exc}")
                if not self.args.continue_on_fail:
                    stopped_at = step
                    self.auto_restore(step)
        return self.finish(stopped_at)

    def auto_restore(self, failed_step):
        if failed_step == 8 or not self.applied or 8 not in self.steps:
            return
        if not self.originals:
            return
        print("检测到已经写入过测试商品，自动执行第 8 步恢复系统侧原值")
        self.recorded_steps.discard(8)
        try:
            self.run_step(8)
        except VerifyError as exc:
            self.recorded_steps.add(8)
            self.results.append(
                self.result(8, self.expected_of(8), f"自动恢复失败：{exc}", "FAIL", [str(exc)])
            )

    def run_step(self, step):
        handler = getattr(self, f"step{step}")
        handler()

    def result(self, step, expected, actual, status, evidence):
        return {
            "step": step,
            "title": STEP_TITLES[step],
            "kind": "写" if step in WRITE_STEPS else "只读",
            "expected": expected,
            "actual": actual,
            "status": status,
            "evidence": evidence,
        }

    def mark_skip(self, step, reason, detail):
        self.recorded_steps.add(step)
        self.results.append(self.result(step, reason, detail, "SKIP", [detail]))

    def record(self, step, expected, actual, status, evidence):
        self.recorded_steps.add(step)
        self.results.append(self.result(step, expected, actual, status, evidence))
        print(f"[第 {step} 步] {status}：{actual}")

    def expected_of(self, step):
        return {
            1: "回查成功，快照含同步字段，系统字段与快照一致，日志字段齐全",
            2: "只改名称后同步成功，系统其它字段不变，非同步字段清单给出",
            3: "回查与回传的店铺属性参数名一致",
            4: "下架再上架各同步成功，系统状态与任务明细一致",
            5: "改库存/型号价格与库存后源商品与副本明细均成功",
            6: "收件箱记录列全，能判断连续保存与回声",
            7: "本轮调用量可推导，频次上限有证据或未确认",
            8: "第 2/4/5 步改过的系统字段恢复为原值",
        }[step]

    # ---------------------------------------------------------------- step 1
    def step1(self):
        evidence = []
        failures = []
        for item in self.item_list:
            product_id = self.pid_of(item)
            since = self.latest_task_id(product_id)
            print(f"[1] 回查 item={item}（product {product_id}）")
            # The refresh call is synchronous: Weidian is read and the state is committed before
            # the response. It creates a push-back task only when the read differs from the system.
            self.api.post(f"/admin-api/product/products/{product_id}/remote-refreshes")
            self.refresh_calls += 1
            latest = self.task(product_id)
            task = None
            if latest and latest["id"] > since:
                task = self.wait_task(product_id, since, f"回查 item={item}")
            items = self.task_items(task["id"]) if task else []
            row = self.product_row(item)
            if not row:
                raise VerifyError(f"回查后找不到 item={item} 的源商品")
            detail = self.get_detail(product_id)
            self.originals[item] = self.original_from(detail)
            snapshot = row.get("remote_snapshot") or {}
            present, missing = self.snapshot_gaps(
                snapshot, ["name", "images", "price", "stock", "status", "skus"]
            )
            compared, all_checks = self.compare_system_vs_snapshot(row, self.sku_rows(product_id))
            bad = [check for check in compared if not check[3]]
            if bad:
                failures.append(f"item={item} 系统字段与快照不一致：{bad}")
            log_fields = self.read_log_field_names(item)
            if log_fields is None:
                log_note = "未提供 --backend-log，无法回答第 3 行（字段名日志）"
            else:
                wanted = [
                    "crossedPrice",
                    "weight",
                    "skus",
                    "attrList",
                    "cate_ids",
                    "itemDeliveryDTOs",
                    "itemTemplateInfo",
                ]
                found = [name for name in wanted if name in log_fields]
                absent = [name for name in wanted if name not in log_fields]
                log_note = (
                    f"回查日志字段：有 {found}；缺 {absent}；全部字段 {log_fields}"
                )
            if task and task.get("status") != "completed":
                failures.append(f"item={item} 回查后的推送任务状态 {task.get('status')}")
            evidence.append(
                f"item={item} product={product_id} revision={row.get('revision')} "
                f"sync_status={row.get('sync_status')} 快照含={present} 快照缺={missing}"
            )
            evidence.append(
                "  " + (self.task_summary(task, items) if task else "回查无变化，未建推送任务")
            )
            for line in self.item_evidence(items):
                evidence.append("  " + line)
            for check in all_checks:
                state = "一致" if check[3] else "不一致"
                if check[0] in snapshot:
                    evidence.append(
                        f"  比对 {check[0]}：快照={_clip(str(check[1]), 120)} "
                        f"系统={_clip(str(check[2]), 120)} {state}"
                    )
            evidence.append("  " + log_note)
            evidence.append(
                "  非同步字段清单（负责人肉眼核对）："
                + "、".join(label for _, label in NON_SYNC_FIELDS)
            )
            print(
                f"[1] item={item} 完成："
                + (self.task_summary(task, items) if task else "回查无变化，未建推送任务")
            )
        if failures:
            raise VerifyError("；".join(failures))
        self.record(
            1,
            self.expected_of(1),
            f"两个商品回查任务完成，快照与系统字段一致；日志字段{'已核对' if self.args.backend_log else '未核对'}",
            "PASS",
            evidence,
        )

    # ---------------------------------------------------------------- step 2
    def step2(self):
        item = self.args.item_no_sku
        self.require_originals(item)
        original = self.originals[item]
        product_id = self.pid_of(item)
        detail = self.get_detail(product_id)
        if detail.get("skus"):
            raise VerifyError(f"item={item} 是无型号测试商品，但系统里已有型号，请换商品")
        if not detail.get("images"):
            raise VerifyError(f"item={item} 没有图片，编辑接口要求 images 非空")
        if detail.get("revision") is None:
            raise VerifyError(f"item={item} 没有同步基线（revision 为空），请先执行第 1 步")
        new_name = (original["name"] or "") + " [T165]"
        if new_name == original["name"]:
            raise VerifyError("新名称与原名相同，无法验证更新")
        since = self.latest_task_id(product_id)
        body = self.send_edit(item, detail, "只改 name", name=new_name)
        task = self.wait_task(product_id, since, f"改名 item={item}")
        items = self.task_items(task["id"])
        after = self.get_detail(product_id)
        problems = []
        if after.get("name") != new_name:
            problems.append(f"系统名称是 {after.get('name')}，期望 {new_name}")
        if list(after.get("images") or []) != list(original["images"]):
            problems.append("图片列表被改动")
        if not same_money(after.get("price"), original["price"]):
            problems.append("价格被改动")
        if after.get("stock") != original["stock"]:
            problems.append("库存被改动")
        if after.get("status") != original["status"]:
            problems.append("状态被改动")
        if after.get("category") != original["category"]:
            problems.append("分类被改动")
        if not same_rate(after.get("rate"), original["rate"]):
            problems.append("佣金比例被改动")
        source_pushed = [
            entry
            for entry in items
            if entry.get("target_type") == "SOURCE" and entry.get("status") == "success"
        ]
        if not source_pushed:
            problems.append("源商品明细没有成功")
        if task.get("status") != "completed":
            problems.append(f"任务状态 {task.get('status')}")
        evidence = [
            f"item={item} product={product_id} 新名称={new_name} expectedRevision={body['expectedRevision']}",
            "  " + self.task_summary(task, items),
        ]
        for line in self.item_evidence(items):
            evidence.append("  " + line)
        evidence.append(
            "  非同步字段（脚本只能核对系统侧，微店侧标注「负责人肉眼核对」）："
            + "、".join(f"{label}({key})" for key, label in NON_SYNC_FIELDS)
        )
        evidence.append("  微店侧：负责人肉眼核对上述字段是否还在源商品与副本上")
        if problems:
            raise VerifyError("；".join(problems))
        self.record(
            2,
            self.expected_of(2),
            "名称推送成功，其余同步字段未变；非同步字段待负责人肉眼核对",
            "PASS",
            evidence,
        )

    # ---------------------------------------------------------------- step 3
    def step3(self):
        item = self.args.item_no_sku
        evidence = []
        fields = self.read_log_field_names(item)
        if fields is None:
            self.record(
                3,
                self.expected_of(3),
                "没有回查日志（--backend-log），无法判断店铺属性参数名；需第二轮验证",
                "UNVERIFIED",
                ["未提供 --backend-log 或日志里没有 item={} 的回查行".format(item)],
            )
            return
        read_name = None
        for candidate in ("shopPropertyDOS", "shopProperties"):
            if candidate in fields:
                read_name = candidate
        update_line = self.update_request_log_line()
        sent_name = None
        if update_line:
            for candidate in ("shopPropertyDOS", "shopProperties"):
                if candidate in update_line:
                    sent_name = candidate
        evidence.append(f"回查字段含店铺属性：{read_name or '无'}")
        evidence.append(
            "回传请求体日志：" + ("有 vdian.item.update 行" if update_line else "没有（后端不记录请求体）")
            + (f"，参数名 {sent_name}" if sent_name else "")
        )
        if not read_name or not sent_name:
            self.record(
                3,
                self.expected_of(3),
                "回查或回传缺店铺属性证据，分不清原因；需第二轮验证",
                "UNVERIFIED",
                evidence,
            )
            return
        if read_name != sent_name:
            raise VerifyError(f"回查参数名 {read_name} 与回传参数名 {sent_name} 不一致")
        self.record(3, self.expected_of(3), f"回查与回传都用 {read_name}", "PASS", evidence)

    # ---------------------------------------------------------------- step 4
    def step4(self):
        evidence = []
        for item in self.item_list:
            product_id = self.pid_of(item)
            detail = self.get_detail(product_id)
            current = detail.get("status")
            plan = [0, 1] if current == 1 else [1, 0]
            for status in plan:
                since = self.latest_task_id(product_id)
                self.send_status(item, detail, status)
                task = self.wait_task(product_id, since, f"上下架 item={item} status={status}")
                items = self.task_items(task["id"])
                after = self.get_detail(product_id)
                if after.get("status") != status:
                    raise VerifyError(
                        f"item={item} 设为 {status} 后系统状态是 {after.get('status')}"
                    )
                if not self.all_items_success(items):
                    raise VerifyError(
                        f"item={item} status={status} 任务明细没有全部成功：{self.task_summary(task, items)}"
                    )
                evidence.append(
                    f"item={item} status={status} " + self.task_summary(task, items)
                )
                detail = after
        self.record(4, self.expected_of(4), "两个商品各下架与上架一次，明细全部成功", "PASS", evidence)

    # ---------------------------------------------------------------- step 5
    def step5(self):
        evidence = []
        item = self.args.item_no_sku
        self.require_originals(item)
        product_id = self.pid_of(item)
        detail = self.get_detail(product_id)
        if detail.get("skus"):
            raise VerifyError(f"item={item} 已有型号，与「无型号测试商品」不符")
        base_stock = detail.get("stock")
        if base_stock is None:
            raise VerifyError(f"item={item} 系统库存为空，先做第 1 步刷新")
        new_stock = int(base_stock) + 1
        since = self.latest_task_id(product_id)
        self.send_edit(item, detail, f"库存 {base_stock} -> {new_stock}", stock=new_stock)
        task = self.wait_task(product_id, since, f"改库存 item={item}")
        items = self.task_items(task["id"])
        after = self.get_detail(product_id)
        if after.get("stock") != new_stock:
            raise VerifyError(f"item={item} 库存是 {after.get('stock')}，期望 {new_stock}")
        if not self.all_items_success(items):
            raise VerifyError(f"item={item} 库存明细未全部成功：{self.task_summary(task, items)}")
        evidence.append(f"无型号 item={item} 库存 {base_stock} -> {new_stock}")
        evidence.append("  " + self.task_summary(task, items))
        for line in self.item_evidence(items):
            evidence.append("  " + line)
        if self.read_only_items:
            pushed = {
                str(entry.get("weidian_item_id"))
                for entry in items
                if entry.get("target_type") == "COPY"
            }
            expected = set(self.read_only_items)
            evidence.append(
                f"  副本明细：期望 {sorted(expected)} 实际 {sorted(pushed)} "
                + ("齐全" if expected <= pushed else "缺副本")
            )
            if not expected <= pushed:
                raise VerifyError("副本明细缺少 --copy-of-no-sku 指定的商品")

        item = self.args.item_with_sku
        self.require_originals(item)
        product_id = self.pid_of(item)
        detail = self.get_detail(product_id)
        skus = detail.get("skus") or []
        if not skus:
            raise VerifyError(f"item={item} 没有型号，与「有型号测试商品」不符")
        target = skus[0]
        new_price = money(Decimal(str(target["price"])) + Decimal("0.01"))
        sku_new_stock = int(target.get("stock") or 0) + 1
        edited = []
        for sku in skus:
            price = new_price if sku["id"] == target["id"] else sku["price"]
            stock = sku_new_stock if sku["id"] == target["id"] else sku["stock"]
            edited.append({"id": sku["id"], "price": price, "stock": stock})
        since = self.latest_task_id(product_id)
        self.send_edit(
            item,
            detail,
            f"型号 id={target['id']} price {target['price']}->{new_price} stock {target.get('stock')}->{sku_new_stock}",
            skus=edited,
        )
        task = self.wait_task(product_id, since, f"改型号 item={item}")
        items = self.task_items(task["id"])
        after_skus = {
            entry["id"]: entry for entry in self.sku_rows(product_id)
        }
        stored = after_skus.get(target["id"])
        if not stored:
            raise VerifyError(f"item={item} 型号 {target['id']} 在系统里找不到")
        if not same_money(stored.get("price"), new_price):
            raise VerifyError(f"型号 {target['id']} 价格是 {stored.get('price')}，期望 {new_price}")
        if stored.get("stock") != sku_new_stock:
            raise VerifyError(f"型号 {target['id']} 库存是 {stored.get('stock')}，期望 {sku_new_stock}")
        if not self.all_items_success(items):
            raise VerifyError(f"item={item} 型号明细未全部成功：{self.task_summary(task, items)}")
        evidence.append(
            f"有型号 item={item} 型号 {target['id']} 价格 {target['price']} -> {new_price}，"
            f"库存 {target.get('stock')} -> {sku_new_stock}"
        )
        evidence.append("  " + self.task_summary(task, items))
        for line in self.item_evidence(items):
            evidence.append("  " + line)
        copy_ids = sorted(
            {
                str(entry.get("weidian_item_id"))
                for entry in items
                if entry.get("target_type") == "COPY"
            }
        )
        evidence.append(f"  副本明细：{copy_ids}")
        self.record(
            5,
            self.expected_of(5),
            "无型号改库存、有型号改价格与库存，源商品与副本明细全部成功",
            "PASS",
            evidence,
        )

    # ---------------------------------------------------------------- step 6
    def step6(self):
        rows = self.db.rows(
            "select coalesce(json_agg(t), '[]')::text from ("
            " select seq, msg_type, change_type, status, result_reason, received_at,"
            "        task_id, item_id, attempts, error_message"
            "   from crm_weidian_push_inbox"
            "  where weidian_shop_id = :'shop' and item_id in (:'i1', :'i2')"
            "  order by id) t",
            shop=self.args.shop_id,
            i1=self.args.item_no_sku,
            i2=self.args.item_with_sku,
        )
        evidence = [
            "SELECT seq, msg_type, change_type, status, result_reason, received_at"
            " FROM crm_weidian_push_inbox"
            f" WHERE weidian_shop_id = '{self.args.shop_id}'"
            f" AND item_id IN ('{self.args.item_no_sku}', '{self.args.item_with_sku}') ORDER BY id"
        ]
        if not rows:
            self.record(
                6,
                self.expected_of(6),
                "没有收件箱记录：推送地址未配置或本轮没有推送；手动改微店的场景未确认",
                "UNVERIFIED",
                evidence,
            )
            return
        for row in rows:
            evidence.append(
                f"seq={row.get('seq')} item={row.get('item_id')} type={row.get('msg_type')} "
                f"change={row.get('change_type')} status={row.get('status')} "
                f"reason={row.get('result_reason')} task={row.get('task_id')} "
                f"received={row.get('received_at')}"
            )
        superseded = [row for row in rows if row.get("result_reason") == "SUPERSEDED"]
        ignored = [row for row in rows if row.get("status") == "ignored"]
        with_task = [row for row in rows if row.get("task_id")]
        evidence.append(
            f"合计 {len(rows)} 条，ignored {len(ignored)} 条，SUPERSEDED {len(superseded)} 条，"
            f"产生任务的 {len(with_task)} 条"
        )
        evidence.append(
            "判断依据：连续保存只处理一次 → 同一商品的多条消息里出现 SUPERSEDED；"
            "系统自身写入不建新任务 → 本轮写入时段没有产生 WEIDIAN_CHANGE 任务"
        )
        self.record(
            6,
            self.expected_of(6),
            f"收件箱 {len(rows)} 条，SUPERSEDED {len(superseded)} 条；"
            "「三次连续保存」与「回声不建任务」按上方证据判读",
            "PASS",
            evidence,
        )

    # ---------------------------------------------------------------- step 7
    def step7(self):
        evidence = []
        scripted = len(self.api.log)
        evidence.append(f"脚本发起的接口请求 {scripted} 次（含管理端登录）：{self.api.log}")
        total_weidian = 0
        task_attempts = 0
        rate_limited = []
        for item in self.item_list:
            product_id = self.pid_of(item)
            tasks = self.db.rows(
                "select coalesce(json_agg(t), '[]')::text from ("
                " select t.id, t.trigger_type, t.status,"
                "        (select count(*) from crm_product_sync_task_item i where i.task_id = t.id) as items,"
                "        (select coalesce(sum(attempts), 0) from crm_product_sync_task_item i where i.task_id = t.id) as attempts,"
                "        (select count(*) from crm_product_sync_task_item i"
                "          where i.task_id = t.id and i.status = 'success') as ok,"
                "        (select string_agg(coalesce(i.error_message, ''), ' ')"
                "           from crm_product_sync_task_item i where i.task_id = t.id) as errors"
                "   from crm_product_sync_task t"
                "  where t.product_id = :product"
                "    and t.create_time >= :'since'"
                "  order by t.id) t",
                product=product_id,
                since=self.started_at.isoformat(timespec="seconds"),
            )
            for task in tasks:
                # attempts counts every Weidian call the detail made, failures and re-tries included.
                pushes = int(task.get("attempts") or 0)
                task_attempts += pushes
                evidence.append(
                    f"item={item} task={task.get('id')} trigger={task.get('trigger_type')} "
                    f"status={task.get('status')} 明细={task.get('items')} "
                    f"成功={task.get('ok')} 尝试合计={task.get('attempts')}"
                )
                errors = task.get("errors") or ""
                if "10004" in errors or "10005" in errors:
                    rate_limited.append(f"task={task.get('id')} {errors[:200]}")
        inbox = self.db.one(
            "select coalesce(json_agg(t), '[]')::text from ("
            " select count(*) as total,"
            "        count(*) filter (where status in ('done', 'ignored', 'failed')) as processed"
            "   from crm_weidian_push_inbox"
            "  where weidian_shop_id = :'shop' and received_at >= :'since') t",
            shop=self.args.shop_id,
            since=self.started_at.isoformat(timespec="seconds"),
        )
        processed_pushes = int((inbox or {}).get("processed") or 0)
        total_weidian = task_attempts + self.refresh_calls + processed_pushes
        evidence.append(
            f"明细尝试合计 {task_attempts} 次；本轮回查 {self.refresh_calls} 次；"
            f"本轮收件箱已处理 {processed_pushes} 条"
        )
        evidence.append(
            f"本轮微店调用合计约 {total_weidian} 次；"
            "ADR-041 估算一轮约为「副本数 × 2 + 3」"
        )
        if rate_limited:
            evidence.append("频次上限证据：" + " | ".join(rate_limited))
            actual = "发现 10004/10005 频次上限证据"
        else:
            evidence.append("没有 10004/10005；上限记为「未确认」")
            actual = f"推送尝试 {total_weidian} 次，未出现频次上限"
        self.record(7, self.expected_of(7), actual, "PASS", evidence)

    # ---------------------------------------------------------------- step 8
    def step8(self):
        evidence = []
        if not self.originals:
            self.record(
                8,
                self.expected_of(8),
                "本次运行没有第 1 步的原值，无法恢复",
                "SKIP",
                ["请先运行 --steps 1,2,4,5,8"],
            )
            return
        for item in self.item_list:
            product_id = self.pid_of(item)
            original = self.originals[item]
            detail = self.get_detail(product_id)
            changes = []
            if detail.get("name") != original["name"]:
                changes.append(f"name {detail.get('name')} -> {original['name']}")
            if list(detail.get("images") or []) != list(original["images"]):
                changes.append("images 恢复为原列表")
            if not same_money(detail.get("price"), original["price"]):
                changes.append(f"price {detail.get('price')} -> {original['price']}")
            if (detail.get("category") or None) != (original["category"] or None):
                changes.append(f"category {detail.get('category')} -> {original['category']}")
            if not same_rate(detail.get("rate"), original["rate"]):
                changes.append(f"rate {detail.get('rate')} -> {original['rate']}")
            if not original["skus"] and detail.get("stock") != original["stock"]:
                changes.append(f"stock {detail.get('stock')} -> {original['stock']}")
            current_skus = {sku["id"]: sku for sku in (detail.get("skus") or [])}
            sku_changed = False
            for sku in original["skus"]:
                current = current_skus.get(sku["id"])
                if current is None:
                    raise VerifyError(f"item={item} 型号 {sku['id']} 已不存在，无法恢复")
                if not same_money(current.get("price"), sku["price"]) or current.get("stock") != sku["stock"]:
                    sku_changed = True
            if sku_changed:
                changes.append("skus 价格/库存恢复为原值")
            if changes:
                restores = []
                for sku in original["skus"]:
                    restores.append(
                        {"id": sku["id"], "price": sku["price"], "stock": sku["stock"]}
                    )
                overrides = {
                    "name": original["name"],
                    "category": original["category"],
                    "rate": original["rate"],
                    "images": original["images"],
                    "price": original["price"],
                    "skus": restores,
                }
                if not original["skus"]:
                    overrides["stock"] = original["stock"]
                since = self.latest_task_id(product_id)
                self.send_edit(item, detail, "恢复系统侧原值：" + "；".join(changes), **overrides)
                task = self.wait_task(product_id, since, f"恢复 item={item}")
                items = self.task_items(task["id"])
                evidence.append(f"item={item} 恢复：" + "；".join(changes))
                evidence.append("  " + self.task_summary(task, items))
                for line in self.item_evidence(items):
                    evidence.append("  " + line)
                detail = self.get_detail(product_id)
            if detail.get("status") != original["status"]:
                since = self.latest_task_id(product_id)
                self.send_status(item, detail, original["status"])
                task = self.wait_task(product_id, since, f"恢复状态 item={item}")
                items = self.task_items(task["id"])
                evidence.append(
                    f"item={item} status {detail.get('status')} -> {original['status']} "
                    + self.task_summary(task, items)
                )
                for line in self.item_evidence(items):
                    evidence.append("  " + line)
                detail = self.get_detail(product_id)
            final = self.get_detail(product_id)
            problems = []
            if final.get("name") != original["name"]:
                problems.append(f"name={final.get('name')} 期望 {original['name']}")
            if not same_money(final.get("price"), original["price"]):
                problems.append(f"price={final.get('price')} 期望 {original['price']}")
            if final.get("status") != original["status"]:
                problems.append(f"status={final.get('status')} 期望 {original['status']}")
            if (final.get("category") or None) != (original["category"] or None):
                problems.append(f"category={final.get('category')} 期望 {original['category']}")
            if not same_rate(final.get("rate"), original["rate"]):
                problems.append(f"rate={final.get('rate')} 期望 {original['rate']}")
            if not original["skus"] and final.get("stock") != original["stock"]:
                problems.append(f"stock={final.get('stock')} 期望 {original['stock']}")
            final_skus = {sku["id"]: sku for sku in (final.get("skus") or [])}
            for sku in original["skus"]:
                current = final_skus.get(sku["id"])
                if current is None or not same_money(current.get("price"), sku["price"]) or current.get("stock") != sku["stock"]:
                    problems.append(f"型号 {sku['id']} 未恢复")
            if problems:
                raise VerifyError(f"item={item} 恢复后仍有差异：{problems}")
            evidence.append(f"item={item} 恢复校验通过（name/price/status/skus）")
        self.record(8, self.expected_of(8), "系统侧字段已恢复为第 1 步记录的原值", "PASS", evidence)

    # --------------------------------------------------------------- dry run
    def print_plan(self):
        items = self.item_list
        for step in STEP_ORDER:
            if step not in self.steps:
                continue
            kind = "写入" if step in WRITE_STEPS else "只读"
            print(f"\n=== 第 {step} 步 {STEP_TITLES[step]}（{kind}）")
            for line in PLAN[step](self, items):
                print("  " + line)
        print("\n--dry-run：没有发送请求、没有连接数据库。")
        if not (self.args.token or (self.args.username and self.args.password)):
            print("注意：未提供凭证；真实运行需要 --token 或 --username/--password。")
        return 0

    # ---------------------------------------------------------------- report
    def finish(self, stopped_at):
        self.results.sort(key=lambda item: item["step"])
        rows = []
        for item in self.results:
            rows.append(
                [
                    f"{item['step']} {item['title']}",
                    item["kind"],
                    item["expected"],
                    item["actual"],
                    item["status"],
                ]
            )
        print("\n步骤 / 预期 / 实际 / 结果")
        print_table(["步骤", "类型", "预期", "实际", "结果"], rows)
        print(f"接口请求 {len(self.api.log)} 次；数据库只读查询 {self.db.queries} 次")
        if stopped_at:
            print(f"第 {stopped_at} 步失败后停止；未执行完的步骤记为 SKIP")
        report = self.markdown_report(stopped_at)
        if self.args.report:
            with open(self.args.report, "w", encoding="utf-8") as handle:
                handle.write(report)
            print(f"报告已写入 {self.args.report}")
        else:
            print("未指定 --report，报告只在控制台输出")
        failed = [item for item in self.results if item["status"] == "FAIL"]
        return 1 if failed else 0

    def markdown_report(self, stopped_at):
        lines = [
            "# 微店同步验收（任务 165）运行报告",
            "",
            f"- 运行时间：{iso(self.started_at)} 至 {iso(utcnow())}",
            f"- 后端：{self.args.base_url}",
            f"- 预览库：{self.db.masked}",
            f"- 店铺：{self.args.shop_id}",
            f"- 无型号商品：{self.args.item_no_sku}；有型号商品：{self.args.item_with_sku}",
            f"- 只读参考副本：{', '.join(self.args.copy_of_no_sku) or '未提供'}",
            f"- 步骤：{','.join(str(step) for step in STEP_ORDER if step in self.steps)}",
            "",
            "脚本不记录 token、口令与数据库密码；商品与店铺 ID 按原样保留。",
            "",
            "## 结果",
            "",
            "| 步骤 | 类型 | 预期 | 实际 | 结果 |",
            "|---|---|---|---|---|",
        ]
        for item in self.results:
            lines.append(
                f"| {item['step']} {item['title']} | {item['kind']} | "
                f"{_cell(item['expected'])} | {_cell(item['actual'])} | {item['status']} |"
            )
        lines += ["", "| 接口请求 | 数量 |", "|---|---|"]
        lines.append(f"| 脚本发起 | {len(self.api.log)} |")
        lines.append(f"| 数据库只读查询 | {self.db.queries} |")
        lines += ["", "## 证据", ""]
        for item in self.results:
            lines.append(f"### 第 {item['step']} 步 {item['title']}（{item['status']}）")
            lines.append("")
            for entry in item["evidence"]:
                lines.append(f"- {entry}")
            lines.append("")
        if self.originals:
            lines += ["## 第 1 步记录的原值（第 8 步据此恢复）", ""]
            lines += ["| item | name | price | stock | status | skus |", "|---|---|---|---|---|---|"]
            for item, original in self.originals.items():
                skus = "; ".join(
                    f"{sku['id']}:{sku['price']}/{sku['stock']}" for sku in original["skus"]
                )
                lines.append(
                    f"| {item} | {_cell(original['name'])} | {original['price']} | "
                    f"{original['stock']} | {original['status']} | {_cell(skus) or '无'} |"
                )
            lines.append("")
        if stopped_at:
            lines += [
                "## 停止",
                "",
                f"第 {stopped_at} 步失败后停止，后续步骤记为 SKIP。"
                "已经写入的系统字段按第 8 步恢复；微店侧改动的字段由负责人在微店后台改回。",
                "",
            ]
        return "\n".join(lines) + "\n"


def _cell(text):
    return str(text).replace("|", "\\|").replace("\n", " ")


# ------------------------------------------------------------------ dry plan
def _plan_step1(runner, items):
    lines = []
    for item in items:
        lines += [
            f"GET   /admin-api/product/products/<product-id of {item}>（读取 revision 与当前值）",
            f"POST  /admin-api/product/products/<product-id of {item}>/remote-refreshes",
            "SQL   select p.*, s.revision, s.sync_status, s.remote_snapshot"
            " from crm_product p left join crm_product_sync_state s on s.product_id = p.id"
            " join crm_shop sh on sh.id = p.shop_id"
            " where sh.weidian_shop_id = '<shop>' and p.weidian_item_id = '<item>'",
            "SQL   select id, trigger_type, status, success_count, fail_count from crm_product_sync_task"
            " where product_id = <product-id> order by id desc limit 1（轮询至终态）",
            "SQL   select target_type, weidian_item_id, status, error_message, remark"
            " from crm_product_sync_task_item where task_id = <task-id>",
            "日志  grep 'Weidian vdian.item.get item=<item>'（--backend-log）取 fields= 与 skus=",
            "比对  remote_snapshot 的 name/images/price/stock/status/skus 与 crm_product、crm_product_sku",
        ]
    return lines


def _plan_step2(runner, items):
    item = items[0]
    return [
        f"GET   /admin-api/product/products/<product-id of {item}>",
        "PUT   /admin-api/product/products/<product-id>",
        "      请求体 {name: 原名称 + ' [T165]', category/rate 原值回传, images: 当前图片列表,"
        " price: 当前价格, stock: 当前库存, expectedRevision: 当前 revision}",
        "WRITE item=<item-no-sku> op=PUT /admin-api/product/products/<id> 只改 name"
        "（真实运行前先以 --steps 2 --dry-run 核对）",
        "SQL   轮询 crm_product_sync_task 至终态，再读 crm_product_sync_task_item",
        "SQL   select name, images, price, stock, status from crm_product where id = <product-id>",
    ]


def _plan_step3(runner, items):
    item = items[0]
    return [
        f"日志  grep 'Weidian vdian.item.get item={item}' 取 fields=，检查 shopPropertyDOS / shopProperties",
        "日志  grep 'vdian.item.update' 取回传请求体（后端目前不记录请求体）",
        "判定  两处参数名一致才算通过，缺证据输出「需第二轮验证」",
    ]


def _plan_step4(runner, items):
    lines = []
    for item in items:
        lines += [
            f"GET   /admin-api/product/products/<product-id of {item}> 读当前 status",
            f"PUT   /admin-api/product/products/<product-id of {item}>/status {{status: 0 或 1}}"
            "（先切相反的，再切回当前）",
            f"WRITE item={item} op=PUT /admin-api/product/products/<id>/status",
            "SQL   每个动作轮询任务终态并读 crm_product_sync_task_item",
            "校验  crm_product.status 与明细状态",
        ]
    return lines


def _plan_step5(runner, items):
    return [
        f"无型号 {items[0]}：PUT /admin-api/product/products/<product-id>"
        " {name, images, price, stock: 当前库存+1, expectedRevision}",
        f"WRITE item={items[0]} op=PUT /admin-api/product/products/<id> 库存 +1",
        f"有型号 {items[1]}：PUT /admin-api/product/products/<product-id>"
        " {name, images, price, skus: [{id, price: 首个型号+0.01, stock: 首个型号+1}, 其余原值], expectedRevision}",
        f"WRITE item={items[1]} op=PUT /admin-api/product/products/<id> 型号价格与库存",
        "SQL   select id, attr_key, price, stock from crm_product_sku where product_id = <product-id>",
        "SQL   读 crm_product_sync_task_item 核对 SOURCE 与 COPY 明细；副本 ID 与 --copy-of-no-sku 比较",
    ]


def _plan_step6(runner, items):
    return [
        "SQL   SELECT seq, msg_type, change_type, status, result_reason, received_at, task_id"
        " FROM crm_weidian_push_inbox"
        " WHERE weidian_shop_id = '<shop>' AND item_id IN ('<item-no-sku>', '<item-with-sku>')"
        " ORDER BY id",
        "判读  SUPERSEDED 说明连续保存被合并；本轮写入时段没有 WEIDIAN_CHANGE 任务说明回声被挡",
        "人工  负责人在微店后台依次做：人工修改、系统修改、下单扣库存",
    ]


def _plan_step7(runner, items):
    return [
        "SQL   按本轮起始时间取 crm_product_sync_task 与 crm_product_sync_task_item 的尝试次数",
        "计数  脚本接口请求次数 + 本轮推送尝试次数（一轮约为副本数 × 2 + 3）",
        "扫描  明细 error_message 中的 10004 / 10005，作为每日上限证据",
    ]


def _plan_step8(runner, items):
    lines = []
    for item in items:
        lines += [
            f"GET   /admin-api/product/products/<product-id of {item}> 与第 1 步原值比较",
            f"PUT   /admin-api/product/products/<product-id of {item}>"
            " {name, images, price, stock 或 skus, expectedRevision}（只补差异项）",
            f"WRITE item={item} op=PUT /admin-api/product/products/<id> 恢复原值",
            f"PUT   /admin-api/product/products/<product-id of {item}>/status {{status: 原状态}}",
            "SQL   任务终态与明细，再读一次详情校验与第 1 步一致",
        ]
    return lines


PLAN = {
    1: _plan_step1,
    2: _plan_step2,
    3: _plan_step3,
    4: _plan_step4,
    5: _plan_step5,
    6: _plan_step6,
    7: _plan_step7,
    8: _plan_step8,
}


# ------------------------------------------------------------------- args
def parse_args(argv):
    parser = argparse.ArgumentParser(
        description="ADR-041 §9 微店源商品同步验收脚本（任务 165）。不执行真实调用时加 --dry-run。"
    )
    parser.add_argument("--base-url", required=True, help="预览环境后端地址，如 http://127.0.0.1:8890")
    parser.add_argument("--dsn", required=True, help="预览库 DSN，如 postgresql://user:pass@host:port/db")
    parser.add_argument("--shop-id", required=True, help="微店店铺 ID（crm_shop.weidian_shop_id）")
    parser.add_argument("--item-no-sku", required=True, help="无型号测试商品的微店 item id")
    parser.add_argument("--item-with-sku", required=True, help="有型号测试商品的微店 item id")
    parser.add_argument(
        "--copy-of-no-sku",
        action="append",
        default=[],
        metavar="ITEM_ID",
        help="无型号测试商品的副本微店 item id，可重复；只读参考",
    )
    parser.add_argument("--username", help="管理端账号（登录需要图形验证码，通常改用 --token）")
    parser.add_argument("--password", help="管理端口令；不会打印或写入报告")
    parser.add_argument("--token", help="管理端令牌；不会打印或写入报告")
    parser.add_argument(
        "--steps",
        default="1,2,3,4,5,6,7,8",
        help="按 ADR-041 §9 行号选做，逗号分隔，默认全部",
    )
    parser.add_argument("--dry-run", action="store_true", help="只打印计划，不联网、不连库")
    parser.add_argument("--continue-on-fail", action="store_true", help="某步失败后继续执行后续步骤")
    parser.add_argument("--report", help="markdown 报告输出路径")
    parser.add_argument(
        "--backend-log",
        help="从预览环境导出的后端日志文件，用于第 1 步字段名与第 3 步回传参数名",
    )
    parser.add_argument("--wait-seconds", type=int, default=180, help="等待同步任务终态的秒数")
    args = parser.parse_args(argv)
    return validate(args, parser)


def validate(args, parser):
    def fail(message):
        parser.error(message)

    for name in ("shop_id", "item_no_sku", "item_with_sku"):
        if not re.fullmatch(r"[0-9]{1,32}", getattr(args, name)):
            fail(f"--{name.replace('_', '-')} 必须是数字字符串：{getattr(args, name)!r}")
    for item in args.copy_of_no_sku:
        if not re.fullmatch(r"[0-9]{1,32}", item):
            fail(f"--copy-of-no-sku 必须是数字字符串：{item!r}")
    all_ids = [args.item_no_sku, args.item_with_sku] + list(args.copy_of_no_sku)
    if len(set(all_ids)) != len(all_ids):
        fail("商品 ID 必须互不相同，避免对同一个商品重复写入")
    if args.item_no_sku == args.item_with_sku:
        fail("--item-no-sku 与 --item-with-sku 不能相同")
    try:
        steps = [int(part) for part in args.steps.split(",") if part.strip()]
    except ValueError:
        fail("--steps 必须是逗号分隔的数字")
    if not steps or any(step not in STEP_ORDER for step in steps):
        fail("--steps 只能取 1～8")
    args.step_set = set(steps)
    if not args.dry_run:
        if not args.token and not (args.username and args.password):
            fail("真实运行需要 --token 或 --username 与 --password")
        if args.password and not args.username:
            fail("--password 需要同时给 --username")
    return args


def main(argv=None):
    args = parse_args(sys.argv[1:] if argv is None else argv)
    return Runner(args).run()


if __name__ == "__main__":
    sys.exit(main())
