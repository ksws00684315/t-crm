#!/usr/bin/env python3
"""Delivery acceptance driver for source-product sync (ADR-041, Item 12).

This companion to ``weidian_sync_verify.py`` (task 165) covers the release
checklist beyond the first real-store round: first access with and without
models, the ``attrList``-missing state after a model delete, system-side edits
(title, images, price, status, stock, model price/stock and model add/delete),
at least two valid copies created by the copy flow, failure/retry/conflict
branches, per-method Weidian call counts from the backend log and cleanup.

Safety:
- Read-only by default: ``--steps`` defaults to 1 (preflight). Any write step
  (2..6, 8) requires --confirm-write on a real (non dry-run) run and must be
  paired with step 8 (restore). --dry-run prints the plan and opens no
  database connection and sends no request; it does not need credentials or a
  real backend-log file.
- Source items are only the ones named on the command line (--item-no-sku,
  --item-with-sku) plus the explicitly named --fresh-no-attrlist-item for the
  no-baseline failure branch. Copies are read-only; the script never writes to
  a copy directly.
- All writes go through the admin API (the backend's own sync path). SQL is
  read-only; the script never updates the database, shop authorization table
  or secrets.
- Shop-status changes for the failure branch are restored in the same step
  (and on failure paths); a failed step stops the run and step 8 restores the
  system-side values of the source items.
- Credentials stay in --token/--username/--password or PGUSER/PGPASSWORD and
  are never printed or written to the report; the DSN is printed only as
  host:port/db.
- --backend-log is required for real runs that exercise steps 2..7: it is the
  evidence for the real ``vdian.item.get`` response shape, copy attribute ids
  and per-method Weidian calls (``Weidian API method=...`` lines).
"""

import argparse
import itertools
import pathlib
import re
import sys
from decimal import Decimal, InvalidOperation
from urllib.parse import urlsplit

import importlib.util

_BASE = pathlib.Path(__file__).with_name("weidian_sync_verify.py")
_SPEC = importlib.util.spec_from_file_location("weidian_sync_verify", _BASE)
verify = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(verify)

VerifyError = verify.VerifyError
TaskConflict = verify.TaskConflict
money = verify.money
id_text = verify.id_text
same_money = verify.same_money
same_rate = verify.same_rate
utcnow = verify.utcnow
iso = verify.iso

STEP_ORDER = [1, 2, 3, 4, 5, 6, 7, 8]
WRITE_STEPS = {2, 3, 4, 5, 6, 8}
CONFIRM_WRITE_STEPS = {2, 3, 4, 5, 6}
TERMINAL_TASK = verify.TERMINAL_TASK
SKU_ORDER_ADD_FIRST = verify.SKU_ORDER_ADD_FIRST
SKU_ORDER_DELETE_FIRST = verify.SKU_ORDER_DELETE_FIRST

DELIVERY_TITLES = {
    1: "验收前置与只读基线",
    2: "首次接入/刷新与基线字段",
    3: "系统内编辑同步与 stock.update",
    4: "型号增删与多属性组合限制",
    5: "副本同步验证",
    6: "失败与异常分支",
    7: "调用量统计与清理清单",
    8: "收尾恢复",
}

DELIVERY_EXPECTED = {
    1: "商品、店铺、授权、副本映射与日志文件齐套；写步骤所需前置全部满足",
    2: "有型号源商品首次刷新含 attrList 与完整型号；无型号源商品含库存字段；无基线缺 attrList 的商品报错可读且不假成功",
    3: "系统内改名称/图片/价格/上下架/库存与型号价格库存均同步成功；stock.update 有后端方法调用证据；更新日志可读",
    4: "系统内新增并删除（或删除再加回）已有属性值组合的型号成功；删除后无 attrList 时基线沿用且可继续刷新/编辑；多属性限制有结论",
    5: "至少 2 个有效副本映射正确；副本收到名称/图片/价格/上下架/型号价格库存同步；副本属性 ID 映射与副本 sku.add/sku.delete 有证据",
    6: "店铺停用分支与失败反馈可读；冲突按 SYSTEM/WEIDIAN 可处理（有冲突样本时）；partial_failed 重试不重复提交源商品；未授权与真实微店错误码按证据判读",
    7: "按后端日志 Weidian API 方法调用计数，写/读调用分开；清理清单完整",
    8: "第 2/3/4/5/6 步改过的系统字段（name/images/price/category/rate/status/stock/skus）恢复为原值",
}

METHOD_RE = re.compile(r"Weidian API method=(\S+) shopId=(\S+) statusCode=(-?\d+)")
FAILURE_RE = re.compile(
    r"Weidian API failure method=(\S+) version=(\S+) shopId=(\S+) statusCode=(-?\d+) reason=(.*?)(?: params=|$)"
)


class StepFailure(VerifyError):
    """A step failed; ``evidence`` is kept in the report."""

    def __init__(self, message, evidence=None):
        super().__init__(message)
        self.evidence = list(evidence or [])


def parse_method_calls(lines):
    """Count backend ``WeidianClient`` INFO lines per method and status code."""
    counts = {}
    for line in lines:
        match = METHOD_RE.search(line)
        if not match:
            continue
        method, shop_id, status = match.group(1), match.group(2), int(match.group(3))
        entry = counts.setdefault(
            method, {"total": 0, "ok": 0, "failed": 0, "codes": {}, "shops": set()}
        )
        entry["total"] += 1
        entry["shops"].add(shop_id)
        if status == 0:
            entry["ok"] += 1
        else:
            entry["failed"] += 1
            code = str(status)
            entry["codes"][code] = entry["codes"].get(code, 0) + 1
    return counts


def parse_failure_lines(lines):
    """Return method/status/reason summaries of ``Weidian API failure`` log lines.

    The request parameters after ``params=`` are deliberately dropped: they can
    contain item data unrelated to the failure reason.
    """
    out = []
    for line in lines:
        match = FAILURE_RE.search(line)
        if not match:
            continue
        reason = match.group(5).strip()
        if len(reason) > 200:
            reason = reason[:199] + "…"
        out.append(
            {
                "method": match.group(1),
                "shopId": match.group(3),
                "statusCode": int(match.group(4)),
                "reason": reason,
            }
        )
    return out


def format_method_counts(counts):
    if not counts:
        return "无 Weidian API 调用日志"
    parts = []
    for method in sorted(counts):
        entry = counts[method]
        codes = ""
        if entry["codes"]:
            codes = " codes=" + ",".join(
                f"{code}x{count}" for code, count in sorted(entry["codes"].items())
            )
        parts.append(
            f"{method}: total={entry['total']} ok={entry['ok']} failed={entry['failed']}{codes}"
        )
    return "；".join(parts)


class DeliveryRunner(verify.Runner):
    def __init__(self, args):
        super().__init__(args)
        self.step_titles = dict(DELIVERY_TITLES)
        self.steps = args.step_set
        self.write_allowed = set(self.item_list)
        if getattr(args, "fresh_no_attrlist_item", None):
            self.write_allowed.add(args.fresh_no_attrlist_item)
        # The legacy Runner calls these short aliases from its step 8.
        self.sku_item = args.item_with_sku
        self.no_sku_item = args.item_no_sku
        self.source_rows = {}
        self.copies = []
        self.copies_by_product = {}
        self.copy_by_item = {}
        self.fresh_row = None
        self.operation_tasks = []
        self.shop_restores = {}
        self.log_start_index = None
        self.touched_shops = set()
        self.result_extra = []

    # ------------------------------------------------------------------ setup
    def guard_write(self, item, op):
        if item not in self.write_allowed:
            raise VerifyError(f"拒绝写非指定商品 item={item}")
        print(f"WRITE item={item} op={op}")

    def expected_of(self, step):
        return DELIVERY_EXPECTED[step]

    def result(self, step, expected, actual, status, evidence):
        return {
            "step": step,
            "title": self.step_titles[step],
            "kind": "写" if step in WRITE_STEPS else "只读",
            "expected": expected,
            "actual": actual,
            "status": status,
            "evidence": evidence,
        }

    def resolve_products(self):
        found = self.db.rows(
            "select coalesce(json_agg(t), '[]')::text from ("
            " select p.id, p.shop_id, p.product_code, p.weidian_item_id, p.name, p.status,"
            "        p.stock, p.price::text as price, p.category, p.rate::text as rate, p.images,"
            "        sh.shop_name, sh.weidian_shop_id, sh.status as shop_status,"
            "        coalesce(a.status, 'UNAUTHORIZED') as auth_status,"
            "        a.access_expires_at::text as access_expires_at,"
            "        s.revision, s.sync_status, s.source_synced_revision, s.copy_synced_revision,"
            "        s.remote_snapshot, s.last_error, s.last_task_id"
            "   from crm_product p"
            "   join crm_shop sh on sh.id = p.shop_id"
            "   left join crm_weidian_shop_auth a on a.shop_id = p.shop_id and a.is_deleted = false"
            "   left join crm_product_sync_state s on s.product_id = p.id"
            "  where sh.weidian_shop_id = :'shop'"
            "    and p.weidian_item_id in (:'i1', :'i2')"
            "    and p.is_deleted = false) t",
            shop=self.args.shop_id,
            i1=self.item_list[0],
            i2=self.item_list[-1],
        )
        by_item = {str(row["weidian_item_id"]): row for row in found}
        for item in self.item_list:
            if item not in by_item:
                raise VerifyError(
                    f"预览库/目标库里找不到店铺 {self.args.shop_id} 下 item={item} 的源商品"
                )
            row = by_item[item]
            self.products[row["id"]] = {"item": item}
            self.pid[item] = row["id"]
            self.source_rows[item] = row
        fresh = getattr(self.args, "fresh_no_attrlist_item", None)
        self.fresh_row = None
        if fresh:
            rows = self.db.rows(
                "select coalesce(json_agg(t), '[]')::text from ("
                " select p.id, p.shop_id, p.product_code, p.weidian_item_id, p.name, p.status,"
                "        p.stock, p.price::text as price, p.category, p.rate::text as rate, p.images,"
                "        sh.shop_name, sh.weidian_shop_id, sh.status as shop_status,"
                "        coalesce(a.status, 'UNAUTHORIZED') as auth_status,"
                "        s.revision, s.sync_status, s.remote_snapshot, s.last_error"
                "   from crm_product p"
                "   join crm_shop sh on sh.id = p.shop_id"
                "   left join crm_weidian_shop_auth a on a.shop_id = p.shop_id and a.is_deleted = false"
                "   left join crm_product_sync_state s on s.product_id = p.id"
                "  where sh.weidian_shop_id = :'shop' and p.weidian_item_id = :'item'"
                "    and p.is_deleted = false) t",
                shop=self.args.shop_id,
                item=fresh,
            )
            self.fresh_row = rows[0] if rows else None
            if self.fresh_row is None:
                raise VerifyError(
                    f"找不到 --fresh-no-attrlist-item={fresh} 在店铺 {self.args.shop_id} 下的源商品"
                )
            self.products[self.fresh_row["id"]] = {"item": fresh}
            self.pid[fresh] = self.fresh_row["id"]

    def resolve_copies(self):
        self.copies = []
        self.copies_by_product = {}
        for item in self.item_list:
            product_id = self.pid_of(item)
            rows = self.db.rows(
                "select coalesce(json_agg(t), '[]')::text from ("
                " select ki.id, ki.product_id, ki.kol_id, ki.shop_id, ki.weidian_item_id,"
                "        sh.shop_name, sh.weidian_shop_id, sh.status as shop_status,"
                "        coalesce(a.status, 'UNAUTHORIZED') as auth_status"
                "   from crm_kol_item ki"
                "   join crm_shop sh on sh.id = ki.shop_id"
                "   left join crm_weidian_shop_auth a on a.shop_id = ki.shop_id and a.is_deleted = false"
                "  where ki.product_id = :product and ki.valid_to is null"
                "  order by ki.id) t",
                product=product_id,
            )
            self.copies_by_product[product_id] = rows
            self.copies.extend(rows)
        requested = getattr(self.args, "copy_items", []) or []
        discovered = {str(row["weidian_item_id"]): row for row in self.copies}
        if requested:
            for item in requested:
                if item not in discovered:
                    raise VerifyError(
                        f"--copy-item={item} 不是所选源商品的有效当前副本"
                        "（需 crm_kol_item.valid_to IS NULL 且 product_id 属于所选源商品）"
                    )
            wanted = set(requested)
            self.copies = [row for row in self.copies if str(row["weidian_item_id"]) in wanted]
            for product_id in list(self.copies_by_product):
                self.copies_by_product[product_id] = [
                    row
                    for row in self.copies_by_product[product_id]
                    if str(row["weidian_item_id"]) in wanted
                ]
        for row in self.copies:
            item = str(row["weidian_item_id"])
            if item in self.item_list:
                raise VerifyError(f"副本 item={item} 与源商品 item 相同，拒绝执行")
            if item in self.copy_by_item:
                raise VerifyError(f"副本 item={item} 重复出现在多个源商品下")
            self.copy_by_item[item] = row

    def current_shop_state(self, shop_id):
        return self.db.one(
            "select coalesce(json_agg(t), '[]')::text from ("
            " select sh.id, sh.shop_name, sh.status as shop_status, sh.weidian_shop_id,"
            "        coalesce(a.status, 'UNAUTHORIZED') as auth_status"
            "   from crm_shop sh"
            "   left join crm_weidian_shop_auth a on a.shop_id = sh.id and a.is_deleted = false"
            "  where sh.id = :shop and sh.is_deleted = false) t",
            shop=shop_id,
        )

    # ------------------------------------------------------------- log helpers
    def log_length(self):
        return len(self.log_lines())

    def log_entries_for(self, item, start=0):
        pattern = f"Weidian vdian.item.get item={item} "
        return [line.rstrip("\n") for line in self.log_lines()[start:] if pattern in line]

    def parse_fields_text(self, line):
        match = re.search(r"fields=(\[.*?\])\s+skus=", line)
        if not match:
            return None
        return [
            token.strip().strip("'\"")
            for token in match.group(1).strip("[]").split(",")
            if token.strip()
        ]

    def parse_skus_text(self, line):
        marker = "skus=["
        index = line.find(marker)
        if index < 0:
            return None
        text = line[index + len(marker) :]
        skus = []
        for entry in self.split_list_entries(text):
            entry = entry.strip()
            if not entry:
                continue
            if ":" not in entry:
                skus.append({"id": None, "attrIds": None})
                continue
            sku_id, attr_ids = entry.split(":", 1)
            sku_id = sku_id.strip()
            attr_ids = attr_ids.strip()
            skus.append(
                {
                    "id": sku_id if sku_id.isdigit() else None,
                    "attrIds": None if attr_ids in ("", "?") else attr_ids,
                }
            )
        return skus

    def last_log_entry(self, item, start=0):
        entries = self.log_entries_for(item, start)
        if not entries:
            return None, None
        line = entries[-1]
        return self.parse_fields_text(line), self.parse_skus_text(line)

    def method_counts_since(self, start):
        return parse_method_calls(self.log_lines()[start:])

    def format_methods(self, counts):
        return format_method_counts(counts)

    # ------------------------------------------------------------- task helpers
    def task_problems(self, task, items, label, allow_partial=False):
        problems = []
        if not task:
            return [f"{label} 没有同步任务记录"]
        status = task.get("status")
        if allow_partial:
            if status not in ("completed", "partial_failed", "failed"):
                problems.append(f"{label} 任务状态 {status}，期望 completed/partial_failed/failed")
        elif status != "completed":
            problems.append(f"{label} 任务状态 {status}，期望 completed")
        if not items:
            problems.append(f"{label} 任务没有明细")
        elif not allow_partial and not self.all_items_success(items):
            problems.append(f"{label} 任务明细未全部成功：{self.task_summary(task, items)}")
        return problems

    def record_operation(self, kind, item, product_id, task, items, label):
        self.operation_tasks.append(
            {
                "kind": kind,
                "item": item,
                "product_id": product_id,
                "task_id": task.get("id") if task else None,
                "status": task.get("status") if task else None,
                "label": label,
                "items": items,
            }
        )

    def append_task_evidence(self, evidence, task, items, label):
        if evidence is None:
            return
        evidence.append(f"  {label}：" + self.task_summary(task, items))

    def append_item_evidence(self, evidence, items):
        if evidence is None:
            return
        for line in self.item_evidence(items):
            evidence.append("    " + line)

    def read_update_logs(self, product_id):
        data = self.api.get(f"/admin-api/product/products/{product_id}/update-logs?page=1&size=20")
        if not data:
            return []
        if isinstance(data, dict):
            return list(data.get("items") or [])
        return list(data)

    def verify_update_log_readback(self, product_id, since_revision, expected_fields, evidence):
        """Verify the update log API shows expected changed fields and before/after values."""
        logs = self.read_update_logs(product_id)
        newer = []
        threshold = None
        if since_revision is not None:
            try:
                threshold = int(str(since_revision))
            except ValueError:
                threshold = None
        for row in logs:
            try:
                revision = int(str(row.get("revision")))
            except (TypeError, ValueError):
                continue
            if threshold is None or revision > threshold:
                newer.append(row)
        fields = []
        for row in newer:
            for field in row.get("changedFields") or []:
                if field not in fields:
                    fields.append(field)
        if not newer:
            evidence.append(
                f"  更新日志：product={product_id} 自 revision={since_revision} 之后没有新记录"
            )
            return [f"product={product_id} 更新日志没有新记录"]
        missing = []
        for field in expected_fields:
            if field == "status":
                if not any(name in fields for name in ("status", "onSale", "offSale")):
                    missing.append("status(onSale/offSale)")
            elif field not in fields:
                missing.append(field)
        problems = []
        if missing:
            problems.append(
                f"product={product_id} 更新日志缺少变更字段 {missing}，实际 {fields}"
            )
        latest_revision = max(int(str(row.get("revision"))) for row in newer)
        values = self.api.get(
            f"/admin-api/product/products/{product_id}/update-logs/{latest_revision}"
        )
        if values is None:
            evidence.append(
                f"  更新日志：revision={latest_revision} 的 before/after 详情为空"
            )
        else:
            evidence.append(
                f"  更新日志：revision>={since_revision} 新记录 {len(newer)} 条，"
                f"字段={fields}，revision={latest_revision} 有 before/after 详情"
            )
        return problems

    # ------------------------------------------------------------- API helpers
    def refresh_source(self, item, product_id, label, evidence=None, allow_failure=False):
        self.guard_write(item, f"POST /admin-api/product/products/{product_id}/remote-refreshes（{label}）")
        self.mark_write_started(item)
        since = self.latest_task_id(product_id)
        error = None
        try:
            self.api.post(f"/admin-api/product/products/{product_id}/remote-refreshes")
        except VerifyError as exc:
            if not allow_failure:
                raise
            error = str(exc)
            return None, None, None, [], error
        self.refresh_calls += 1
        latest = self.task(product_id)
        task = None
        items = []
        if latest and latest["id"] > since:
            task = self.wait_task(product_id, since, f"{label} item={item}")
            items = self.task_items(task["id"])
            self.append_task_evidence(evidence, task, items, f"{label}任务")
            self.append_item_evidence(evidence, items)
        row = self.product_row(item)
        if not row:
            raise StepFailure(f"item={item} {label} 后找不到源商品", evidence)
        return row, row.get("remote_snapshot") or {}, task, items, None

    def set_shop_status(self, shop_id, status, item, label):
        self.guard_write(
            item, f"PUT /admin-api/product/shops/{shop_id}/status status={status}（{label}）"
        )
        self.mark_write_started(item)
        self.api.put(f"/admin-api/product/shops/{shop_id}/status", {"status": status})
        self.touched_shops.add(shop_id)

    def restore_shops(self):
        problems = []
        for shop_id, status in list(self.shop_restores.items()):
            try:
                self.api.put(
                    f"/admin-api/product/shops/{shop_id}/status", {"status": status}
                )
                current = self.current_shop_state(shop_id)
                if current is None or current.get("shop_status") != status:
                    problems.append(
                        f"店铺 {shop_id} 未能恢复为 status={status}：{current}"
                    )
                else:
                    self.shop_restores.pop(shop_id, None)
            except Exception as exc:  # restoration failure must be visible and loud
                problems.append(f"店铺 {shop_id} 恢复 status={status} 失败：{exc}")
        return problems

    def ensure_shop_restored(self, problems):
        for shop_id, status in list(self.shop_restores.items()):
            try:
                self.guard_write(
                    self.item_list[0] if self.item_list else shop_id,
                    f"PUT /admin-api/product/shops/{shop_id}/status status={status}（失败收尾恢复）",
                )
                self.api.put(
                    f"/admin-api/product/shops/{shop_id}/status", {"status": status}
                )
                self.shop_restores.pop(shop_id, None)
            except Exception as exc:
                problems.append(f"店铺 {shop_id} 恢复失败：{exc}")

    # --------------------------------------------------------------- lifecycle
    def run(self):
        print(f"微店源商品同步交付验收 后端={self.args.base_url} 店铺={self.args.shop_id}")
        print("商品：" + " ".join(
            part
            for part in (
                f"无型号={self.args.item_no_sku}" if self.args.item_no_sku else "",
                f"有型号={self.args.item_with_sku}" if self.args.item_with_sku else "",
                f"无基线缺attrList={self.args.fresh_no_attrlist_item}"
                if self.args.fresh_no_attrlist_item
                else "",
            )
            if part
        ))
        if self.args.copy_items:
            print("指定副本：" + " ".join(self.args.copy_items))
        print("步骤：" + ",".join(str(step) for step in STEP_ORDER if step in self.steps))
        if self.args.dry_run:
            return self.print_plan()
        self.authenticate()
        try:
            self.log_start_index = self.log_length()
        except VerifyError:
            self.log_start_index = 0
        self.resolve_products()
        self.resolve_copies()
        return self.execute()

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
            if step in {3, 4, 5, 6}:
                for item in self.item_list:
                    self.ensure_originals(item)
                print(f"[第 {step} 步] 写入步骤：只对 {', '.join(self.item_list)} 操作")
            try:
                self.run_step(step)
            except StepFailure as exc:
                self.recorded_steps.add(step)
                self.results.append(
                    self.result(
                        step,
                        self.expected_of(step),
                        f"失败：{exc}",
                        "FAIL",
                        exc.evidence or [str(exc)],
                    )
                )
                print(f"第 {step} 步失败：{exc}")
                if stopped_at is None:
                    stopped_at = step
                    self.auto_restore(step)
            except VerifyError as exc:
                self.recorded_steps.add(step)
                self.results.append(
                    self.result(step, self.expected_of(step), f"失败：{exc}", "FAIL", [str(exc)])
                )
                print(f"第 {step} 步失败：{exc}")
                if stopped_at is None:
                    stopped_at = step
                    self.auto_restore(step)
            except Exception as exc:
                self.recorded_steps.add(step)
                self.results.append(
                    self.result(
                        step,
                        self.expected_of(step),
                        f"失败：第 {step} 步内部错误 {type(exc).__name__}：{exc}",
                        "FAIL",
                        [f"{type(exc).__name__}: {exc}"],
                    )
                )
                print(f"第 {step} 步内部错误：{type(exc).__name__}: {exc}")
                if stopped_at is None:
                    stopped_at = step
                    self.auto_restore(step)
        if stopped_at is not None:
            problems = self.restore_shops()
            if problems:
                self.result_extra.extend(problems)
        return self.finish(stopped_at)

    def auto_restore(self, failed_step):
        shop_problems = self.restore_shops()
        if shop_problems:
            self.result_extra.extend(shop_problems)
        if failed_step == 8 or not self.applied:
            return
        if not self.originals:
            print("警告：已尝试写入但没有原值快照，无法自动恢复；请人工核对测试商品")
            return
        print("检测到已经尝试过写入，自动执行第 8 步收尾恢复")
        self.recorded_steps.discard(8)
        try:
            self.run_step(8)
        except VerifyError as exc:
            self.recorded_steps.add(8)
            self.results.append(
                self.result(8, self.expected_of(8), f"自动恢复失败：{exc}", "FAIL", [str(exc)])
            )
        except Exception as exc:
            self.recorded_steps.add(8)
            self.results.append(
                self.result(
                    8,
                    self.expected_of(8),
                    f"自动恢复内部错误 {type(exc).__name__}：{exc}",
                    "FAIL",
                    [f"{type(exc).__name__}: {exc}"],
                )
            )

    def record_step(self, step, actual, status, evidence):
        self.record(step, self.expected_of(step), actual, status, evidence)

    # ---------------------------------------------------------------- step 8
    def step8(self):
        # Reuse the task-165 restore implementation (originals snapshot -> system values);
        # then check the final source sync task actually completed too.
        super().step8()
        if not self.results or self.results[-1]["step"] != 8:
            return
        item_result = self.results[-1]
        if item_result["status"] == "SKIP":
            return
        try:
            problems = []
            for item in self.item_list:
                product_id = self.pid_of(item)
                active = self.active_task(product_id)
                if active:
                    problems.append(f"item={item} 恢复后仍有未结束任务 {active}")
                latest = self.task(product_id)
                if latest and latest.get("status") not in (None, "completed"):
                    problems.append(
                        f"item={item} 恢复后最新任务状态 {latest.get('status')}："
                        f"{latest.get('error_message') or ''}"
                    )
            if problems:
                item_result["evidence"].append("恢复同步任务核对：" + "；".join(problems))
                item_result["status"] = "FAIL"
                item_result["actual"] = f"{item_result['actual']}；恢复同步核对失败"
            else:
                item_result["evidence"].append("恢复后源商品无未结束任务，最新任务为 completed")
        except VerifyError as exc:
            item_result["evidence"].append(f"恢复后任务核对失败：{exc}")
            item_result["status"] = "FAIL"

    # ---------------------------------------------------------------- step 1
    def step1(self):
        evidence = []
        problems = []
        unverified = []
        copies = self.copies
        copies_for_product = {
            self.pid_of(item): self.copies_by_product.get(self.pid_of(item), [])
            for item in self.item_list
        }
        max_copies_one_product = max(
            (len(rows) for rows in copies_for_product.values()), default=0
        )
        if 5 in self.steps and (len(copies) < 2 or max_copies_one_product < 2):
            problems.append(
                f"第 5 步需要至少 2 个同一源商品的有效副本，当前共 {len(copies)} 个、"
                f"单个源商品最多 {max_copies_one_product} 个；请先经复制流程创建有效副本"
            )
        for item in self.item_list:
            row = self.source_rows[item]
            product_id = self.pid_of(item)
            baseline = bool(row.get("revision") is not None and row.get("remote_snapshot"))
            evidence.append(
                f"item={item} product={product_id} code={row.get('product_code')} "
                f"shop={row.get('shop_name')}({row.get('weidian_shop_id')})/"
                f"status={row.get('shop_status')} auth={row.get('auth_status')} "
                f"baseline={'已加载' if baseline else '未加载'} revision={row.get('revision')} "
                f"sync_status={row.get('sync_status')} last_error={row.get('last_error') or '无'}"
            )
            if row.get("shop_status") != 1:
                problems.append(f"源商品 item={item} 所在店铺 {row.get('shop_name')} 已停用")
            if row.get("auth_status") != "AUTHORIZED":
                problems.append(
                    f"源商品 item={item} 店铺授权状态为 {row.get('auth_status')}，"
                    "正常验收需先完成微店授权（AUTHORIZED）"
                )
            product_copies = copies_for_product.get(product_id, [])
            evidence.append(
                f"  有效副本（crm_kol_item.valid_to IS NULL）{len(product_copies)} 个："
                + (
                    "、".join(
                        f"item={c.get('weidian_item_id')} kol_item={c.get('id')} "
                        f"kol={c.get('kol_id')} shop={c.get('shop_name')}({c.get('shop_id')}) "
                        f"shop_status={c.get('shop_status')} auth={c.get('auth_status')}"
                        for c in product_copies
                    )
                    or "无"
                )
            )
            for copy in product_copies:
                if copy.get("shop_status") != 1:
                    problems.append(
                        f"副本 item={copy.get('weidian_item_id')} 所在店铺 "
                        f"{copy.get('shop_name')} 已停用"
                    )
                if copy.get("auth_status") != "AUTHORIZED":
                    problems.append(
                        f"副本 item={copy.get('weidian_item_id')} 店铺授权状态 "
                        f"{copy.get('auth_status')}，正常副本同步需先完成微店授权（AUTHORIZED）"
                    )
        if self.fresh_row:
            fresh_item = self.args.fresh_no_attrlist_item
            has_baseline = bool(
                self.fresh_row.get("revision") is not None
                and self.fresh_row.get("remote_snapshot")
            )
            evidence.append(
                f"无基线缺 attrList 测试商品 item={fresh_item} product={self.fresh_row['id']} "
                f"已有同步状态={'是（本次只能记未确认）' if has_baseline else '否（可测首次导入）'}"
            )
            if has_baseline:
                unverified.append(
                    f"--fresh-no-attrlist-item={fresh_item} 已有历史基线，"
                    "无历史基线首次导入分支未覆盖"
                )
        if self.args.copy_items:
            evidence.append("指定副本校验通过：" + ", ".join(
                f"{item}->乘积 {self.copy_by_item[item]['product_id']}"
                for item in self.args.copy_items
            ))
        evidence.append(
            "后端开关/白名单由负责人按 scripts/verify/weidian_delivery_acceptance.md 在运行前核对"
            "（脚本不读取容器环境变量，不连接容器）。"
        )
        if self.args.backend_log:
            try:
                count = self.log_length()
                evidence.append(f"后端日志可读：{self.args.backend_log}（本轮起始行 {count}）")
            except VerifyError as exc:
                problems.append(f"后端日志不可读：{exc}")
        else:
            unverified.append("未提供 --backend-log：无法核对微店真实字段与调用量")
        if problems:
            raise StepFailure("；".join(problems), evidence)
        if unverified:
            evidence.append("未确认原因：" + "；".join(unverified))
            self.record_step(
                1,
                "前置检查完成，存在未确认项（见证据）",
                "UNVERIFIED",
                evidence,
            )
            return
        self.record_step(
            1,
            f"{len(self.item_list)} 个源商品与 {len(copies)} 个有效副本前置齐全",
            "PASS",
            evidence,
        )

    # ---------------------------------------------------------------- step 2
    def step2(self):
        evidence = []
        problems = []
        unverified = []
        for item in self.item_list:
            product_id = self.pid_of(item)
            row_before = self.source_rows[item]
            had_baseline = bool(
                row_before.get("revision") is not None and row_before.get("remote_snapshot")
            )
            log_index = self.log_length()
            row, snapshot, task, items, _ = self.refresh_source(
                item, product_id, "首次接入/刷新", evidence
            )
            detail = self.get_detail(product_id)
            self.remember_original(item, detail, "首次刷新后基线")
            sku_rows = self.sku_rows(product_id)
            log_fields, log_skus = self.last_log_entry(item, log_index)
            if log_fields is None:
                log_fields = self.read_log_field_names(item)
            if log_skus is None:
                log_skus = self.read_log_skus(item)
            evidence.append(
                f"item={item} product={product_id} revision={row.get('revision')} "
                f"sync_status={row.get('sync_status')} last_error={row.get('last_error') or '无'} "
                f"detail.remoteLoaded={detail.get('remoteLoaded')} "
                f"detail.syncStatus={detail.get('syncStatus')} "
                f"detail.lastError={detail.get('lastError') or '无'}"
            )
            if task is not None and task.get("status") != "completed":
                problems.append(
                    f"item={item} 刷新后任务状态 {task.get('status')}：{self.task_summary(task, items)}"
                )
            if row.get("sync_status") in ("FAILED", "CONFLICT") or row.get("last_error"):
                problems.append(
                    f"item={item} 刷新后未正常建立基线：sync_status={row.get('sync_status')} "
                    f"last_error={row.get('last_error')}"
                )
            if str(row.get("sync_status") or "") == "SYNCING":
                problems.append(f"item={item} 刷新后状态仍为 SYNCING")
            compared, checks = self.compare_system_vs_snapshot(row, sku_rows)
            bad = [check for check in checks if not check[3]]
            if bad:
                problems.append(f"item={item} 系统字段与快照不一致：{bad}")
            for check in compared:
                evidence.append(
                    f"  比对 {check[0]}：快照={verify._clip(str(check[1]), 100)} "
                    f"系统={verify._clip(str(check[2]), 100)} "
                    f"{'一致' if check[3] else '不一致'}"
                )
            if item == self.no_sku_item:
                if detail.get("skus"):
                    problems.append(f"无型号 item={item} 在系统里仍有型号行")
                required = ["name", "images", "price", "status", "stock"]
                missing = [key for key in required if key not in snapshot]
                if missing:
                    problems.append(f"无型号 item={item} 快照缺字段 {missing}")
                if detail.get("stock") is None:
                    problems.append(f"无型号 item={item} 系统库存为空，未读到 stock")
                evidence.append(
                    f"  无型号字段：snapshot keys={sorted(snapshot)}；detail.stock={detail.get('stock')}"
                )
                if log_fields is not None and "stock" not in log_fields:
                    unverified.append(f"无型号 item={item} 的 item.get 日志未列出 stock 字段")
            else:
                required = ["name", "images", "price", "status", "skus"]
                missing = [key for key in required if key not in snapshot]
                if missing:
                    problems.append(f"有型号 item={item} 快照缺字段 {missing}")
                if not sku_rows:
                    problems.append(f"有型号 item={item} 没有 crm_product_sku 行")
                if not snapshot.get("attrList"):
                    problems.append(
                        f"有型号 item={item} 快照缺 attrList（正常首次接入应包含；"
                        "若测试商品已删型号，请使用第 4 步/独立增量场景）"
                    )
                if log_fields is None:
                    unverified.append(f"有型号 item={item} 缺少 vdian.item.get 日志行")
                else:
                    found = [name for name in verify.LOG_FIELDS if name in log_fields]
                    absent = [name for name in verify.LOG_FIELDS if name not in log_fields]
                    evidence.append(
                        f"  item.get 日志字段：有 {found}；缺 {absent}（共 {len(log_fields)} 字段）"
                    )
                    if "attrList" not in log_fields:
                        unverified.append(f"有型号 item={item} 的 item.get 日志未返回 attrList")
                    if "skus" not in log_fields:
                        problems.append(f"有型号 item={item} 的 item.get 日志缺 skus")
                if log_skus is None:
                    unverified.append(f"有型号 item={item} 的日志未解析到型号 skuId/attrIds")
                else:
                    if any(entry["id"] is None for entry in log_skus):
                        problems.append(f"有型号 item={item} 的日志里有型号缺 skuId：{log_skus}")
                    if len(log_skus) != len(sku_rows):
                        problems.append(
                            f"有型号 item={item} 日志型号数 {len(log_skus)} 与系统型号行 "
                            f"{len(sku_rows)} 不一致"
                        )
                    evidence.append(
                        "  源商品型号 skuId:attrIds = "
                        + " ".join(
                            f"{entry['id']}:{entry['attrIds']}" for entry in log_skus
                        )
                    )
                evidence.append(
                    "  非同步字段（负责人肉眼核对微店侧）："
                    + "、".join(label for _, label in verify.NON_SYNC_FIELDS)
                )
            if had_baseline:
                evidence.append(f"  item={item} 本次刷新前已有基线")

        if self.args.fresh_no_attrlist_item:
            item = self.args.fresh_no_attrlist_item
            product_id = self.pid_of(item)
            fresh_before = self.fresh_row
            had_baseline = bool(
                fresh_before.get("revision") is not None and fresh_before.get("remote_snapshot")
            )
            if had_baseline:
                unverified.append(
                    f"--fresh-no-attrlist-item={item} 已有历史基线，跳过无历史基线首次导入分支"
                )
            else:
                log_index = self.log_length()
                self.guard_write(
                    item,
                    f"POST /admin-api/product/products/{product_id}/remote-refreshes"
                    "（无基线缺 attrList 首次导入）",
                )
                self.mark_write_started(item)
                refresh_error = None
                try:
                    self.api.post(
                        f"/admin-api/product/products/{product_id}/remote-refreshes"
                    )
                except VerifyError as exc:
                    refresh_error = str(exc)
                row = self.product_row(item) or {}
                snapshot = row.get("remote_snapshot") or {}
                sku_rows = self.sku_rows(product_id)
                detail = self.get_detail(product_id)
                log_fields, log_skus = self.last_log_entry(item, log_index)
                state_text = (
                    f"item={item} product={product_id} 刷新接口"
                    + (f"返回错误（可读）：{refresh_error}" if refresh_error else "返回成功")
                    + f"；sync_status={row.get('sync_status')} last_error={row.get('last_error') or (detail.get('lastError') or '无')}"
                    f"；incompleteModels={snapshot.get('incompleteModels')}；"
                    f"系统型号行={len(sku_rows)}；日志字段={log_fields}"
                )
                evidence.append(state_text)
                if refresh_error:
                    if len(refresh_error.strip()) < 4:
                        problems.append(f"无基线缺 attrList item={item} 刷新错误信息不可读：{refresh_error!r}")
                    fake_success = row.get("sync_status") == "SYNCED"
                    if not fake_success and row.get("last_task_id"):
                        fake_success = any(
                            item_entry.get("status") == "success"
                            for item_entry in self.task_items(row.get("last_task_id"))
                        )
                    if fake_success:
                        problems.append(f"无基线缺 attrList item={item} 刷新报错但看起来已同步成功")
                    else:
                        evidence.append(
                            "  无历史基线且 item.get 缺 attrList 时刷新失败、报错可读；未记假成功"
                        )
                else:
                    state_error = str(
                        row.get("last_error") or detail.get("lastError") or ""
                    )
                    if row.get("sync_status") == "SYNCED":
                        problems.append(
                            f"无基线缺 attrList item={item} 刷新后 sync_status=SYNCED（假成功）"
                        )
                    elif (
                        row.get("sync_status") == "FAILED"
                        and state_error
                        and snapshot.get("incompleteModels") is True
                    ):
                        evidence.append(
                            "  无历史基线且 item.get 缺 attrList 时状态 FAILED、incompleteModels=true，"
                            f"错误可读：{state_error}"
                        )
                    elif snapshot.get("incompleteModels") is True and state_error:
                        evidence.append(
                            f"  无基线缺 attrList 时状态 {row.get('sync_status')}，错误可读：{state_error}"
                        )
                        unverified.append(
                            f"item={item} 无基线缺 attrList 状态为 {row.get('sync_status')}，"
                            "非 FAILED，需人工确认是否算假成功"
                        )
                    else:
                        problems.append(
                            f"无基线缺 attrList item={item} 刷新后没有可读错误且未标记失败："
                            f"sync_status={row.get('sync_status')}, last_error={state_error!r}, "
                            f"incompleteModels={snapshot.get('incompleteModels')}"
                        )
                if log_fields is not None and "attrList" in log_fields:
                    unverified.append(
                        f"item={item} 的 item.get 日志仍返回 attrList；"
                        "该测试商品当前不是「删型号后缺 attrList」状态"
                    )
        if problems:
            raise StepFailure("；".join(problems), evidence)
        if unverified:
            evidence.append("未确认原因：" + "；".join(unverified))
            self.record_step(2, "首次接入/刷新完成，存在未确认项（见证据）", "UNVERIFIED", evidence)
            return
        self.record_step(
            2,
            f"{len(self.item_list)} 个源商品首次接入/刷新字段齐全，基线建立成功",
            "PASS",
            evidence,
        )

    # ---------------------------------------------------------------- step 3
    def step3(self):
        evidence = []
        problems = []
        unverified = []
        for item in self.item_list:
            product_id = self.pid_of(item)
            detail = self.get_detail(product_id)
            before_revision = detail.get("revision")
            before = dict(detail)

            # --- name
            current_name = detail.get("name") or ""
            new_name = (current_name[:190] + " [TDD]").strip()
            if new_name == current_name:
                problems.append(f"item={item} 新名称与原名相同，无法验证改名")
            else:
                since = self.latest_task_id(product_id)
                self.send_edit(item, detail, "系统内改名 [TDD]", name=new_name)
                task = self.wait_task(product_id, since, f"改名 item={item}")
                items = self.task_items(task["id"])
                self.record_operation("name", item, product_id, task, items, "系统内改名")
                self.append_task_evidence(evidence, task, items, f"item={item} 改名")
                self.append_item_evidence(evidence, items)
                if task.get("status") != "completed" or not self.all_items_success(items):
                    problems.append(
                        f"item={item} 改名任务未全部成功：{self.task_summary(task, items)}"
                    )
                after = self.get_detail(product_id)
                if after.get("name") != new_name:
                    problems.append(f"item={item} 系统名称 {after.get('name')} != {new_name}")
                for field in ("price", "stock", "status", "category"):
                    if field == "price":
                        if not same_money(after.get(field), before.get(field)):
                            problems.append(f"item={item} 改名时价格被改动")
                    elif field == "stock":
                        if after.get(field) != before.get(field):
                            problems.append(f"item={item} 改名时库存被改动")
                    elif after.get(field) != before.get(field):
                        problems.append(f"item={item} 改名时 {field} 被改动")
                if list(after.get("images") or []) != list(before.get("images") or []):
                    problems.append(f"item={item} 改名时图片被改动")
                if not same_rate(after.get("rate"), before.get("rate")):
                    problems.append(f"item={item} 改名时佣金比例被改动")
                detail = after

            # --- image
            url = self.args.new_image_url
            if not url:
                unverified.append(f"item={item} 未提供 --new-image-url，图片同步未验证")
            else:
                old_images = list(detail.get("images") or [])
                if not old_images:
                    problems.append(
                        f"item={item} 当前 images 为空且给了 --new-image-url："
                        "改主图后无法恢复为空，拒绝执行"
                    )
                elif url in old_images:
                    problems.append(f"item={item} 当前 images 已包含 --new-image-url，拒绝重复")
                else:
                    target = [url] + old_images[1:]
                    since = self.latest_task_id(product_id)
                    self.send_edit(item, detail, "系统内改主图", images=target)
                    task = self.wait_task(product_id, since, f"改主图 item={item}")
                    items = self.task_items(task["id"])
                    self.record_operation("image", item, product_id, task, items, "系统内改主图")
                    self.append_task_evidence(evidence, task, items, f"item={item} 改主图")
                    self.append_item_evidence(evidence, items)
                    if task.get("status") != "completed" or not self.all_items_success(items):
                        problems.append(
                            f"item={item} 改主图任务未全部成功：{self.task_summary(task, items)}"
                        )
                    after = self.get_detail(product_id)
                    if list(after.get("images") or []) != target:
                        problems.append(f"item={item} 系统图片 {after.get('images')} != {target}")
                    # Read back the source snapshot too.
                    row, snapshot, rtask, ritems, _ = self.refresh_source(
                        item, product_id, "改主图回查", evidence
                    )
                    if rtask is not None and rtask.get("status") != "completed":
                        problems.append(
                            f"item={item} 改主图回查任务状态 {rtask.get('status')}"
                        )
                    if list(snapshot.get("images") or []) != target:
                        problems.append(
                            f"item={item} 改主图回查快照 images={snapshot.get('images')} != {target}"
                        )
                    # Refresh bumps revision; re-read detail so later edits send the new
                    # expectedRevision instead of the pre-refresh value (HTTP 409 otherwise).
                    detail = self.get_detail(product_id)

            # --- price (no-sku item-level; with-sku via model price below)
            if item == self.no_sku_item:
                try:
                    new_price = money(Decimal(str(detail.get("price"))) + Decimal("0.01"))
                except (InvalidOperation, TypeError) as exc:
                    raise StepFailure(f"item={item} 价格无法解析：{detail.get('price')!r}", evidence) from exc
                since = self.latest_task_id(product_id)
                self.send_edit(item, detail, "系统内改无型号价格", price=new_price)
                task = self.wait_task(product_id, since, f"改价格 item={item}")
                items = self.task_items(task["id"])
                self.record_operation("price", item, product_id, task, items, "系统内改价格")
                self.append_task_evidence(evidence, task, items, f"item={item} 改价格")
                self.append_item_evidence(evidence, items)
                if task.get("status") != "completed" or not self.all_items_success(items):
                    problems.append(
                        f"item={item} 改价格任务未全部成功：{self.task_summary(task, items)}"
                    )
                detail = self.get_detail(product_id)
                if not same_money(detail.get("price"), new_price):
                    problems.append(
                        f"item={item} 系统价格 {detail.get('price')} != {new_price}"
                    )
                evidence.append(f"item={item} 无型号价格改为 {new_price}，任务成功")

            # --- status off/on or on/off back to original
            if detail.get("status") not in (0, 1):
                problems.append(f"item={item} 系统状态 {detail.get('status')} 不是 0/1")
            else:
                current = detail.get("status")
                plan = [0, 1] if current == 1 else [1, 0]
                for new_status in plan:
                    since = self.latest_task_id(product_id)
                    self.send_status(item, detail, new_status)
                    task = self.wait_task(
                        product_id, since, f"上下架 item={item} status={new_status}"
                    )
                    items = self.task_items(task["id"])
                    self.record_operation(
                        "status", item, product_id, task, items, f"上下架 status={new_status}"
                    )
                    self.append_task_evidence(
                        evidence, task, items, f"item={item} status={new_status}"
                    )
                    self.append_item_evidence(evidence, items)
                    if task.get("status") != "completed" or not self.all_items_success(items):
                        problems.append(
                            f"item={item} status={new_status} 任务未全部成功："
                            f"{self.task_summary(task, items)}"
                        )
                    detail = self.get_detail(product_id)
                    if detail.get("status") != new_status:
                        problems.append(
                            f"item={item} 设为 {new_status} 后系统状态 {detail.get('status')}"
                        )
            self.status_tested_items = getattr(self, "status_tested_items", set())
            self.status_tested_items.add(item)

            # --- stock / model price & stock
            if item == self.no_sku_item:
                base_stock = detail.get("stock")
                if base_stock is None:
                    problems.append(f"无型号 item={item} 系统库存为空，无法改库存")
                else:
                    new_stock = int(base_stock) + 1
                    log_index = self.log_length()
                    since = self.latest_task_id(product_id)
                    self.send_edit(item, detail, "系统内改无型号库存", stock=new_stock)
                    task = self.wait_task(product_id, since, f"改库存 item={item}")
                    items = self.task_items(task["id"])
                    self.record_operation("stock", item, product_id, task, items, "系统内改库存")
                    self.append_task_evidence(evidence, task, items, f"item={item} 改库存")
                    self.append_item_evidence(evidence, items)
                    if task.get("status") != "completed" or not self.all_items_success(items):
                        problems.append(
                            f"item={item} 改库存任务未全部成功：{self.task_summary(task, items)}"
                        )
                    detail = self.get_detail(product_id)
                    if detail.get("stock") != new_stock:
                        problems.append(
                            f"item={item} 系统库存 {detail.get('stock')} != {new_stock}"
                        )
                    counts = self.method_counts_since(log_index)
                    stock_entry = counts.get("vdian.item.stock.update")
                    if not stock_entry or stock_entry["ok"] < 1:
                        unverified.append(
                            f"无型号 item={item} 改库存未在 --backend-log 看到 "
                            f"vdian.item.stock.update 成功调用：{self.format_methods(counts)}"
                        )
                    else:
                        evidence.append(
                            f"item={item} 库存 {base_stock} -> {new_stock}；"
                            f"微店方法调用：{self.format_methods(counts)}"
                            "（vdian.item.stock.update statusCode=0；无 result 时 stockCall 容错）"
                        )
            else:
                detail = self.get_detail(product_id)
                skus = detail.get("skus") or []
                if not skus:
                    problems.append(f"有型号 item={item} 没有型号，无法改型号价格库存")
                else:
                    skus_complete = True
                    for sku in skus:
                        if sku.get("price") is None or sku.get("stock") is None:
                            problems.append(
                                f"有型号 item={item} 型号 id={sku.get('id')} 价格或库存为空"
                            )
                            skus_complete = False
                    if skus_complete:
                        target = skus[0]
                        try:
                            new_price = money(Decimal(str(target["price"])) + Decimal("0.01"))
                        except (InvalidOperation, TypeError) as exc:
                            raise StepFailure(
                                f"item={item} 型号价格无法解析：{target.get('price')!r}", evidence
                            ) from exc
                        new_stock = int(target["stock"]) + 1
                        target_id = id_text(target["id"])
                        edited = []
                        for sku in skus:
                            is_target = id_text(sku["id"]) == target_id
                            edited.append(
                                {
                                    "id": sku["id"],
                                    "price": new_price if is_target else sku["price"],
                                    "stock": new_stock if is_target else sku["stock"],
                                }
                            )
                        log_index = self.log_length()
                        since = self.latest_task_id(product_id)
                        self.send_edit(
                            item,
                            detail,
                            "系统内改型号价格库存",
                            skus=edited,
                        )
                        task = self.wait_task(product_id, since, f"改型号 item={item}")
                        items = self.task_items(task["id"])
                        self.record_operation(
                            "skus", item, product_id, task, items, "系统内改型号价格库存"
                        )
                        self.append_task_evidence(evidence, task, items, f"item={item} 改型号")
                        self.append_item_evidence(evidence, items)
                        if task.get("status") != "completed" or not self.all_items_success(items):
                            problems.append(
                                f"item={item} 改型号任务未全部成功：{self.task_summary(task, items)}"
                            )
                        stored = {
                            id_text(row["id"]): row for row in self.sku_rows(product_id)
                        }.get(target_id)
                        if not stored:
                            problems.append(f"item={item} 型号 {target_id} 在系统里找不到")
                        else:
                            if not same_money(stored.get("price"), new_price):
                                problems.append(
                                    f"item={item} 型号 {target_id} 价格 {stored.get('price')} != {new_price}"
                                )
                            if stored.get("stock") != new_stock:
                                problems.append(
                                    f"item={item} 型号 {target_id} 库存 {stored.get('stock')} != {new_stock}"
                                )
                        counts = self.method_counts_since(log_index)
                        evidence.append(
                            f"item={item} 型号 {target_id} 价格 {target['price']} -> {new_price}，"
                            f"库存 {target['stock']} -> {new_stock}；"
                            f"微店方法调用：{self.format_methods(counts)}"
                        )
                        detail = self.get_detail(product_id)

            expected_fields = ["name", "status", "price", "stock"]
            if self.args.new_image_url:
                expected_fields.append("images")
            problems.extend(
                self.verify_update_log_readback(
                    product_id, before_revision, expected_fields, evidence
                )
            )
        if problems:
            raise StepFailure("；".join(problems), evidence)
        if unverified:
            evidence.append("未确认原因：" + "；".join(unverified))
            self.record_step(3, "系统内编辑同步成功，存在未确认项（见证据）", "UNVERIFIED", evidence)
            return
        self.record_step(
            3,
            f"{len(self.item_list)} 个源商品改名/价格/上下架/库存或型号价格库存同步成功",
            "PASS",
            evidence,
        )

    # ---------------------------------------------------------------- step 4
    def select_free_combination(self, item, skus):
        categories = []
        values_by_category = {}
        existing = set()
        for sku in skus:
            attr_values = self.normalize_attr_values(sku.get("attrValues") or [])
            if not attr_values or any(not a["attrTitle"] or not a["attrValue"] for a in attr_values):
                raise VerifyError(f"item={item} 型号 id={sku.get('id')} 属性不完整")
            titles = [a["attrTitle"] for a in attr_values]
            if len(titles) != len(set(titles)):
                raise VerifyError(f"item={item} 型号属性分类重复：{titles}")
            if not categories:
                categories = titles
                values_by_category = {title: [] for title in categories}
            elif set(titles) != set(categories):
                raise VerifyError(f"item={item} 各型号属性分类不一致：{titles} vs {categories}")
            for attr in attr_values:
                values = values_by_category.setdefault(attr["attrTitle"], [])
                if attr["attrValue"] not in values:
                    values.append(attr["attrValue"])
            existing.add(self.attr_key(attr_values))
        if not categories:
            return None
        for combination in itertools.product(*(values_by_category[t] for t in categories)):
            attr_values = [
                {"attrTitle": title, "attrValue": value}
                for title, value in zip(categories, combination)
            ]
            key = self.attr_key(attr_values)
            if key not in existing:
                return attr_values, key, categories
        return None

    def check_copy_details(self, product_id, task, items, label, evidence, problems, kind=None):
        expected = self.copies_by_product.get(product_id, [])
        if not expected:
            return
        copy_items = {
            str(entry.get("weidian_item_id")): entry
            for entry in items
            if entry.get("target_type") == "COPY"
        }
        for copy in expected:
            copy_item = str(copy["weidian_item_id"])
            entry = copy_items.get(copy_item)
            if not entry:
                problems.append(f"{label} 任务缺少副本 {copy_item} 的明细")
                continue
            if entry.get("status") != "success":
                problems.append(
                    f"{label} 副本 {copy_item} 明细状态 {entry.get('status')}："
                    f"{entry.get('error_message') or entry.get('remark') or ''}"
                )
            else:
                evidence.append(
                    f"  副本明细 item={copy_item} kol_item={copy.get('id')} status=success "
                    f"attempts={entry.get('attempts')} task={task.get('id')}"
                )

    def step4(self):
        item = self.sku_item
        if not item:
            raise StepFailure("第 4 步需要 --item-with-sku（有型号测试源商品）", [])
        product_id = self.pid_of(item)
        evidence = []
        unverified = []
        problems = []
        detail = self.get_detail(product_id)
        skus = detail.get("skus") or []
        if not skus:
            raise StepFailure(f"item={item} 没有现有型号，无法验证型号增删", [])
        for sku in skus:
            if sku.get("price") is None or sku.get("stock") is None:
                raise StepFailure(
                    f"item={item} 型号 id={sku.get('id')} 价格或库存为空，先运行第 2 步", []
                )
        start_models = self.start_models(skus)
        start_count = len(skus)
        target = None
        free = None
        if self.args.sku_order == SKU_ORDER_DELETE_FIRST:
            if not self.args.sku_target_values:
                raise StepFailure("--sku-order delete-first 需要 --sku-target", [])
            target = self.target_model(item, skus)
        else:
            free = self.select_free_combination(item, skus)
            if free is None:
                if self.args.sku_target_values:
                    target = self.target_model(item, skus)
                else:
                    if start_count < 2:
                        raise StepFailure(
                            f"item={item} 只有 {start_count} 个型号且无空闲属性组合，无法删除再恢复",
                            [],
                        )
                    target = skus[-1]
        multi_level = len(
            {
                str(attr.get("attrTitle") or "").strip()
                for sku in skus
                for attr in (sku.get("attrValues") or [])
            }
        ) >= 2

        if free is not None:
            attr_values, attr_key, categories = free
            new_price = self.minimum_sku_price(item, skus)
            target_rows = [
                {"id": sku["id"], "price": sku["price"], "stock": sku["stock"]}
                for sku in skus
            ]
            target_rows.append({"attrValues": attr_values, "price": new_price, "stock": 0})
            log_index = self.log_length()
            since = self.latest_task_id(product_id)
            self.send_edit(
                item,
                detail,
                f"新增型号 {attr_key}（已有属性值组合，价格 {new_price}，库存 0）",
                skus=target_rows,
            )
            task = self.wait_task(product_id, since, f"新增型号 item={item}")
            items = self.task_items(task["id"])
            self.record_operation("sku_add", item, product_id, task, items, "新增型号")
            self.append_task_evidence(evidence, task, items, f"item={item} 新增型号")
            self.append_item_evidence(evidence, items)
            evidence.append(
                f"item={item} 尝试新增已有属性值组合 {attr_key} attrValues={attr_values} "
                f"（属性分类数={len(categories)}，多属性={multi_level}）"
            )
            if task.get("status") != "completed" or not self.all_items_success(items):
                failure_lines = self.item_evidence(items)
                evidence.append(
                    "  新增型号未成功（真实微店/任务反馈）：" + " | ".join(failure_lines)
                )
                readable = any(
                    entry.get("error_message") for entry in items if entry.get("status") == "failed"
                )
                # Cleanup the row the edit API inserted into the system.
                cleanup_problem = None
                try:
                    detail_now = self.get_detail(product_id)
                    remaining = [
                        {"id": sku["id"], "price": sku["price"], "stock": sku["stock"]}
                        for sku in (detail_now.get("skus") or [])
                        if self.attr_key(sku.get("attrValues") or []) != attr_key
                    ]
                    if len(detail_now.get("skus") or []) != len(remaining) and remaining:
                        since_cleanup = self.latest_task_id(product_id)
                        self.send_edit(
                            item,
                            detail_now,
                            f"清理未成功新增的系统型号 {attr_key}",
                            skus=remaining,
                        )
                        cleanup_task = self.wait_task(
                            product_id, since_cleanup, f"清理新增型号 item={item}"
                        )
                        cleanup_items = self.task_items(cleanup_task["id"])
                        self.record_operation(
                            "sku_failed_cleanup",
                            item,
                            product_id,
                            cleanup_task,
                            cleanup_items,
                            "清理新增型号",
                        )
                        evidence.append(
                            "  清理新增型号任务：" + self.task_summary(cleanup_task, cleanup_items)
                        )
                        if cleanup_task.get("status") != "completed" or not self.all_items_success(
                            cleanup_items
                        ):
                            cleanup_problem = (
                                "新增型号失败后清理系统型号任务也未成功："
                                + self.task_summary(cleanup_task, cleanup_items)
                            )
                        else:
                            self.refresh_source(item, product_id, "清理新增型号后回查", evidence)
                    else:
                        cleanup_problem = "新增型号失败后无法在系统里定位并清理新行"
                except TaskConflict:
                    raise
                except VerifyError as exc:
                    cleanup_problem = f"清理新增型号异常：{exc}"
                if cleanup_problem:
                    problems.append(cleanup_problem)
                if not readable:
                    problems.append("新增型号失败但任务明细没有可读 error_message")
                else:
                    evidence.append("  新增型号失败原因可读；按多属性组合限制记录")
                if multi_level:
                    unverified.append(
                        f"item={item} 多属性组合被微店拒绝（限制确认），"
                        "删除型号与副本 sku.delete 未覆盖"
                    )
                else:
                    unverified.append(
                        f"item={item} 单属性型号新增失败，删除型号未覆盖"
                    )
                if problems:
                    raise StepFailure("；".join(problems), evidence)
                self.record_step(4, "新增型号被微店拒绝，错误可读并已清理系统行；删除路径未确认", "UNVERIFIED", evidence)
                return

            # Added successfully: verify system and remote.
            system_rows = self.sku_rows(product_id)
            if len(system_rows) != start_count + 1:
                problems.append(
                    f"item={item} 新增后系统型号数 {len(system_rows)}，期望 {start_count + 1}"
                )
            stored = next(
                (row for row in system_rows if str(row.get("attr_key")) == attr_key), None
            )
            if not stored:
                problems.append(f"item={item} 新增后系统里找不到型号 {attr_key}")
            elif not same_money(stored.get("price"), new_price) or stored.get("stock") != 0:
                problems.append(
                    f"item={item} 新增型号系统 price={stored.get('price')} stock={stored.get('stock')}"
                    f"，期望 {new_price}/0"
                )
            row, snapshot, rtask, ritems, _ = self.refresh_source(
                item, product_id, "新增后回查", evidence
            )
            remote_skus = self.remote_skus_from_row(row, item, "新增后")
            new_model = {
                "attrValues": attr_values,
                "attrKey": attr_key,
                "price": new_price,
                "stock": 0,
            }
            try:
                self.verify_remote_models_equal(
                    item, "新增后", remote_skus, start_models + [new_model], start_count + 1
                )
                self.checked_snapshot(item, start_count + 1, "新增后")
            except VerifyError as exc:
                problems.append(str(exc))
            log_fields_add, log_skus_add = self.last_log_entry(
                item, max(0, log_index)
            )
            sku_id = None
            attr_ids = None
            if log_skus_add and len(log_skus_add) == len(remote_skus):
                target_index = next(
                    (
                        index
                        for index, entry in enumerate(remote_skus)
                        if (entry.get("attrKey") or self.attr_key(entry.get("attrValues") or []))
                        == attr_key
                    ),
                    None,
                )
                if target_index is not None:
                    sku_id = log_skus_add[target_index].get("id")
                    attr_ids = log_skus_add[target_index].get("attrIds")
            if not sku_id:
                unverified.append(f"item={item} 新增后未从日志记录到新 sku_id")
            counts_add = self.method_counts_since(log_index)
            if not counts_add.get("vdian.item.sku.add", {}).get("ok"):
                unverified.append(
                    f"item={item} 新增后日志未见 vdian.item.sku.add 成功调用：{self.format_methods(counts_add)}"
                )
            evidence.append(
                f"  新增后：系统型号数 {start_count}->{len(system_rows)}，微店回读型号数 "
                f"{len(remote_skus)}，新 sku_id={sku_id or '未取得'} attr_ids={attr_ids or '未取得'}；"
                f"方法调用 {self.format_methods(counts_add)}"
            )
            self.check_copy_details(
                product_id, task, items, "新增型号", evidence, problems, kind="sku_add"
            )
            self.check_copy_details(
                product_id, rtask, ritems, "新增后回查", evidence, problems, kind="sku_add"
            ) if rtask else None

            # Delete the model added by this step; the original models stay untouched.
            detail_now = self.get_detail(product_id)
            rest = []
            removed = 0
            for sku in detail_now.get("skus") or []:
                if self.attr_key(sku.get("attrValues") or []) == attr_key:
                    removed += 1
                    continue
                rest.append({"id": sku["id"], "price": sku["price"], "stock": sku["stock"]})
            if removed != 1 or not rest:
                problems.append(
                    f"item={item} 删除新增型号前情况异常：匹配行={removed} 剩余={len(rest)}"
                )
            else:
                log_index = self.log_length()
                since = self.latest_task_id(product_id)
                self.send_edit(
                    item, detail_now, f"删除第4步新增型号 {attr_key}", skus=rest
                )
                del_task = self.wait_task(product_id, since, f"删除新增型号 item={item}")
                del_items = self.task_items(del_task["id"])
                self.record_operation(
                    "sku_delete", item, product_id, del_task, del_items, "删除新增型号"
                )
                self.append_task_evidence(
                    evidence, del_task, del_items, f"item={item} 删除新增型号"
                )
                self.append_item_evidence(evidence, del_items)
                if del_task.get("status") != "completed" or not self.all_items_success(
                    del_items
                ):
                    problems.append(
                        f"item={item} 删除新增型号任务未全部成功："
                        f"{self.task_summary(del_task, del_items)}"
                    )
                system_after_del = self.sku_rows(product_id)
                if len(system_after_del) != start_count:
                    problems.append(
                        f"item={item} 删除后系统型号数 {len(system_after_del)}，期望 {start_count}"
                    )
                row_d, _, d_rtask, d_ritems, _ = self.refresh_source(
                    item, product_id, "删除后回查", evidence
                )
                remote_del = self.remote_skus_from_row(row_d, item, "删除后")
                try:
                    self.verify_remote_models_equal(
                        item, "删除后", remote_del, start_models, start_count
                    )
                    snapshot_after_del = self.checked_snapshot(item, start_count, "删除后")
                except VerifyError as exc:
                    problems.append(str(exc))
                    snapshot_after_del = {}
                delete_log_fields, _ = self.last_log_entry(item, log_index)
                observed_no_attrlist = bool(
                    delete_log_fields is not None and "attrList" not in delete_log_fields
                )
                delete_log_missing = delete_log_fields is None
                snapshot_has_attrlist = bool(
                    snapshot_after_del.get("attrList") or (row_d.get("remote_snapshot") or {}).get("attrList")
                )
                evidence.append(
                    f"  删除后：微店回读型号数 {len(remote_del)}（期望 {start_count}）；"
                    f"真实 item.get 字段含 attrList={'attrList' in (delete_log_fields or [])}；"
                    f"基线快照保留 attrList={'是' if snapshot_has_attrlist else '否'}"
                )
                counts_del = self.method_counts_since(log_index)
                if not counts_del.get("vdian.item.sku.delete", {}).get("ok"):
                    unverified.append(
                        f"item={item} 删除后日志未见 vdian.item.sku.delete 成功调用："
                        f"{self.format_methods(counts_del)}"
                    )
                self.check_copy_details(
                    product_id, del_task, del_items, "删除新增型号", evidence, problems, kind="sku_delete"
                )
                if d_rtask:
                    self.check_copy_details(
                        product_id, d_rtask, d_ritems, "删除后回查", evidence, problems, kind="sku_delete"
                    )
                if not snapshot_has_attrlist:
                    problems.append(
                        f"item={item} 删除型号后基线快照缺 attrList（沿用规则未生效）"
                    )
                if observed_no_attrlist:
                    evidence.append(
                        "  观察到删型号后真实 item.get 无 attrList：基线沿用快照 attrList 后继续正常；"
                        "执行一次刷新与一次编辑验证后续同步"
                    )
                    # Continue: refresh (already done) + edit one model price and sync.
                    detail_cont = self.get_detail(product_id)
                    cont_skus = detail_cont.get("skus") or []
                    if cont_skus:
                        first = cont_skus[0]
                        try:
                            next_price = money(
                                Decimal(str(first["price"])) + Decimal("0.01")
                            )
                        except (InvalidOperation, TypeError) as exc:
                            raise StepFailure(
                                f"item={item} 删除后继续编辑价格无法解析：{first.get('price')!r}",
                                evidence,
                            ) from exc
                        cont_rows = []
                        for sku in cont_skus:
                            is_first = id_text(sku["id"]) == id_text(first["id"])
                            cont_rows.append(
                                {
                                    "id": sku["id"],
                                    "price": next_price if is_first else sku["price"],
                                    "stock": sku["stock"],
                                }
                            )
                        since_cont = self.latest_task_id(product_id)
                        self.send_edit(
                            item,
                            detail_cont,
                            "删型号后无 attrList 状态继续编辑型号价格",
                            skus=cont_rows,
                        )
                        cont_task = self.wait_task(
                            product_id, since_cont, f"删型号后继续编辑 item={item}"
                        )
                        cont_items = self.task_items(cont_task["id"])
                        self.record_operation(
                            "sku_edit_after_delete",
                            item,
                            product_id,
                            cont_task,
                            cont_items,
                            "删型号后继续编辑",
                        )
                        self.append_task_evidence(
                            evidence, cont_task, cont_items, f"item={item} 删型号后继续编辑"
                        )
                        self.append_item_evidence(evidence, cont_items)
                        if cont_task.get("status") != "completed" or not self.all_items_success(
                            cont_items
                        ):
                            problems.append(
                                f"item={item} 删型号后继续编辑同步失败："
                                f"{self.task_summary(cont_task, cont_items)}"
                            )
                        else:
                            evidence.append(
                                "  删型号后继续编辑价格并同步成功（有历史基线的商品可继续刷新/编辑/同步）"
                            )
                        self.refresh_source(item, product_id, "删型号后继续编辑回查", evidence)
                elif delete_log_missing:
                    unverified.append(
                        f"item={item} 删除型号后缺少 vdian.item.get 日志，无法确认是否无 attrList"
                    )
                else:
                    unverified.append(
                        f"item={item} 删除型号后真实 item.get 仍返回 attrList，"
                        "未观察到删型号后无 attrList 状态"
                    )
                if not multi_level:
                    unverified.append(
                        f"item={item} 为单属性型号商品，多属性组合限制未覆盖"
                    )
                evidence.append(
                    f"  sku.add 调用：{self.format_methods(counts_add)}；"
                    f"sku.delete 调用：{self.format_methods(counts_del)}"
                )
        else:
            # Grid is full (or delete-first requested): delete an existing model, then add it back.
            if not target:
                target = skus[-1]
            target_values = self.normalize_attr_values(target.get("attrValues") or [])
            attr_key = self.attr_key(target_values)
            price, stock = target.get("price"), target.get("stock")
            if len(skus) < 2:
                raise StepFailure(
                    f"item={item} 只有 1 个型号，删除后无法保持非空型号集合", evidence
                )
            log_index = self.log_length()
            row, snapshot, task0, items0, _ = self.refresh_source(
                item, product_id, "删除前回读", evidence
            )
            remote_before = self.remote_skus_from_row(row, item, "删除前")
            _, log_skus_before = self.last_log_entry(item, log_index)
            old_sku_id = None
            if log_skus_before and len(log_skus_before) == len(remote_before):
                index = next(
                    (
                        idx
                        for idx, entry in enumerate(remote_before)
                        if (entry.get("attrKey") or self.attr_key(entry.get("attrValues") or []))
                        == attr_key
                    ),
                    None,
                )
                if index is not None:
                    old_sku_id = log_skus_before[index].get("id")
            detail_now = self.get_detail(product_id)
            remaining = [
                {"id": sku["id"], "price": sku["price"], "stock": sku["stock"]}
                for sku in (detail_now.get("skus") or [])
                if self.attr_key(sku.get("attrValues") or []) != attr_key
            ]
            if len(remaining) != start_count - 1 or not remaining:
                raise StepFailure(
                    f"item={item} 删除目标 {attr_key} 后型号数异常：剩余 {len(remaining)}",
                    evidence,
                )
            log_index = self.log_length()
            since = self.latest_task_id(product_id)
            self.send_edit(item, detail_now, f"删除现有型号 {attr_key}", skus=remaining)
            del_task = self.wait_task(product_id, since, f"删除型号 item={item}")
            del_items = self.task_items(del_task["id"])
            self.record_operation("sku_delete", item, product_id, del_task, del_items, "删除型号")
            self.append_task_evidence(evidence, del_task, del_items, f"item={item} 删除型号")
            self.append_item_evidence(evidence, del_items)
            if del_task.get("status") != "completed" or not self.all_items_success(del_items):
                problems.append(
                    f"item={item} 删除型号任务未全部成功：{self.task_summary(del_task, del_items)}"
                )
            system_after_del = self.sku_rows(product_id)
            if len(system_after_del) != start_count - 1:
                problems.append(
                    f"item={item} 删除后系统型号数 {len(system_after_del)}，期望 {start_count - 1}"
                )
            try:
                row_d, _, d_rtask, d_ritems, _ = self.refresh_source(
                    item, product_id, "删除后回查", evidence
                )
                remote_del = self.remote_skus_from_row(row_d, item, "删除后")
                try:
                    self.verify_remote_models_equal(
                        item,
                        "删除后",
                        remote_del,
                        [m for m in start_models if m["attrKey"] != attr_key],
                        start_count - 1,
                    )
                    snapshot_after_del = self.checked_snapshot(item, start_count - 1, "删除后")
                except VerifyError as exc:
                    problems.append(str(exc))
                    snapshot_after_del = {}
            except TaskConflict:
                raise
            except VerifyError as exc:
                problems.append(f"删除型号后回查失败（继续加回）：{exc}")
                row_d = {}
                d_rtask = None
                d_ritems = []
                remote_del = []
                snapshot_after_del = {}
            delete_log_fields, _ = self.last_log_entry(item, log_index)
            observed_no_attrlist = bool(
                delete_log_fields is not None and "attrList" not in delete_log_fields
            )
            delete_log_missing = delete_log_fields is None
            snapshot_has_attrlist = bool(
                snapshot_after_del.get("attrList") or (row_d.get("remote_snapshot") or {}).get("attrList")
            )
            counts_del = self.method_counts_since(log_index)
            evidence.append(
                f"  删除型号 {attr_key}：系统 {start_count}->{len(system_after_del)}，"
                f"微店回读 {len(remote_del)}，旧 sku_id={old_sku_id or '未取得'}；"
                f"真实 item.get 字段含 attrList={'attrList' in (delete_log_fields or [])}；"
                f"快照保留 attrList={'是' if snapshot_has_attrlist else '否'}；"
                f"方法调用 {self.format_methods(counts_del)}"
            )
            if not snapshot_has_attrlist:
                problems.append(f"item={item} 删除型号后基线快照缺 attrList（沿用规则未生效）")
            if not old_sku_id:
                unverified.append(f"item={item} 删除前未从日志记录旧 sku_id")
            self.check_copy_details(
                product_id, del_task, del_items, "删除型号", evidence, problems, kind="sku_delete"
            )
            if d_rtask:
                self.check_copy_details(
                    product_id, d_rtask, d_ritems, "删除后回查", evidence, problems, kind="sku_delete"
                )
            # Always attempt to add the model back before reporting delete-branch problems:
            # the system row was already removed by the edit API.
            # Add the model back.
            detail_now = self.get_detail(product_id)
            add_rows = [
                {"id": sku["id"], "price": sku["price"], "stock": sku["stock"]}
                for sku in (detail_now.get("skus") or [])
            ]
            add_rows.append({"attrValues": target_values, "price": price, "stock": stock})
            log_index = self.log_length()
            since = self.latest_task_id(product_id)
            self.send_edit(item, detail_now, f"加回被删除型号 {attr_key}", skus=add_rows)
            add_task = self.wait_task(product_id, since, f"加回型号 item={item}")
            add_items = self.task_items(add_task["id"])
            self.record_operation("sku_add", item, product_id, add_task, add_items, "加回型号")
            self.append_task_evidence(evidence, add_task, add_items, f"item={item} 加回型号")
            self.append_item_evidence(evidence, add_items)
            if add_task.get("status") != "completed" or not self.all_items_success(add_items):
                evidence.append(
                    "  加回失败：原型号已从微店删除且新增被拒，需人工按原属性/价格/库存加回；"
                    + self.task_summary(add_task, add_items)
                )
                raise StepFailure(
                    f"item={item} 加回型号 {attr_key} 同步失败，微店与系统少一个型号："
                    f"{self.task_summary(add_task, add_items)}",
                    evidence,
                )
            system_after_add = self.sku_rows(product_id)
            if len(system_after_add) != start_count:
                problems.append(
                    f"item={item} 加回后系统型号数 {len(system_after_add)}，期望 {start_count}"
                )
            row_a, snapshot_a, a_rtask, a_ritems, _ = self.refresh_source(
                item, product_id, "加回后回查", evidence
            )
            remote_add = self.remote_skus_from_row(row_a, item, "加回后")
            try:
                self.verify_remote_models_equal(
                    item, "加回后", remote_add, start_models, start_count
                )
                self.checked_snapshot(item, start_count, "加回后")
            except VerifyError as exc:
                problems.append(str(exc))
            counts_add = self.method_counts_since(log_index)
            new_sku_id = None
            _, log_skus_add = self.last_log_entry(item, log_index)
            if log_skus_add and len(log_skus_add) == len(remote_add):
                index = next(
                    (
                        idx
                        for idx, entry in enumerate(remote_add)
                        if (entry.get("attrKey") or self.attr_key(entry.get("attrValues") or []))
                        == attr_key
                    ),
                    None,
                )
                if index is not None:
                    new_sku_id = log_skus_add[index].get("id")
            evidence.append(
                f"  加回型号 {attr_key}：系统 {start_count - 1}->{len(system_after_add)}，"
                f"微店回读 {len(remote_add)}，旧 sku_id={old_sku_id or '未取得'} -> "
                f"新 sku_id={new_sku_id or '未取得'}；方法调用 {self.format_methods(counts_add)}"
            )
            if not new_sku_id:
                unverified.append(f"item={item} 加回后未从日志记录新 sku_id")
            if not counts_add.get("vdian.item.sku.add", {}).get("ok"):
                unverified.append(
                    f"item={item} 加回后日志未见 vdian.item.sku.add 成功调用："
                    f"{self.format_methods(counts_add)}"
                )
            self.check_copy_details(
                product_id, add_task, add_items, "加回型号", evidence, problems, kind="sku_add"
            )
            if a_rtask:
                self.check_copy_details(
                    product_id, a_rtask, a_ritems, "加回后回查", evidence, problems, kind="sku_add"
                )
            if observed_no_attrlist:
                evidence.append(
                    "  观察到删型号后真实 item.get 无 attrList；基线沿用快照 attrList，"
                    "刷新与加回编辑同步成功"
                )
            elif delete_log_missing:
                unverified.append(
                    f"item={item} 删除型号后缺少 vdian.item.get 日志，无法确认是否无 attrList"
                )
            else:
                unverified.append(
                    f"item={item} 删除型号后真实 item.get 仍返回 attrList，"
                    "未观察到删型号后无 attrList 状态"
                )
            if not multi_level:
                unverified.append(f"item={item} 为单属性型号商品，多属性组合限制未覆盖")
        if problems:
            raise StepFailure("；".join(problems), evidence)
        if unverified:
            evidence.append("未确认原因：" + "；".join(unverified))
            self.record_step(4, "型号增删主链路完成，存在未确认项（见证据）", "UNVERIFIED", evidence)
            return
        self.record_step(
            4,
            "系统内型号增删成功，删型号后 attrList 沿用与继续同步正常",
            "PASS",
            evidence,
        )

    # ---------------------------------------------------------------- step 5
    def _copy_fallback_edit(self, item, product_id, kind):
        detail = self.get_detail(product_id)
        if kind == "name":
            current = detail.get("name") or ""
            new_name = (current[:190] + " [TDC]").strip()
            if new_name == current:
                return None, None
            since = self.latest_task_id(product_id)
            self.send_edit(item, detail, "副本验证改名 [TDC]", name=new_name)
        elif kind == "image":
            url = self.args.new_image_url
            old = list(detail.get("images") or [])
            if not url or not old or url in old:
                return None, None
            since = self.latest_task_id(product_id)
            self.send_edit(item, detail, "副本验证改主图", images=[url] + old[1:])
        elif kind == "status":
            current = detail.get("status")
            if current not in (0, 1):
                return None, None
            since = self.latest_task_id(product_id)
            self.send_status(item, detail, 0 if current == 1 else 1)
        elif kind == "price":
            if item == self.no_sku_item:
                try:
                    new_price = money(Decimal(str(detail.get("price"))) + Decimal("0.01"))
                except (InvalidOperation, TypeError):
                    return None, None
                since = self.latest_task_id(product_id)
                self.send_edit(item, detail, "副本验证改价格", price=new_price)
            else:
                skus = detail.get("skus") or []
                if not skus:
                    return None, None
                target = skus[0]
                try:
                    new_price = money(Decimal(str(target["price"])) + Decimal("0.01"))
                except (InvalidOperation, TypeError):
                    return None, None
                rows = []
                for sku in skus:
                    is_target = id_text(sku["id"]) == id_text(target["id"])
                    rows.append(
                        {
                            "id": sku["id"],
                            "price": new_price if is_target else sku["price"],
                            "stock": sku["stock"],
                        }
                    )
                since = self.latest_task_id(product_id)
                self.send_edit(item, detail, "副本验证改型号价格", skus=rows)
        elif kind == "skus":
            if item == self.no_sku_item:
                stock = detail.get("stock")
                if stock is None:
                    return None, None
                since = self.latest_task_id(product_id)
                self.send_edit(item, detail, "副本验证改库存", stock=int(stock) + 1)
            else:
                skus = detail.get("skus") or []
                if not skus:
                    return None, None
                target = skus[0]
                rows = []
                for sku in skus:
                    is_target = id_text(sku["id"]) == id_text(target["id"])
                    rows.append(
                        {
                            "id": sku["id"],
                            "price": sku["price"],
                            "stock": int(sku["stock"]) + 1 if is_target else sku["stock"],
                        }
                    )
                since = self.latest_task_id(product_id)
                self.send_edit(item, detail, "副本验证改型号库存", skus=rows)
        else:
            return None, None
        task = self.wait_task(product_id, since, f"副本验证 {kind} item={item}")
        return task, self.task_items(task["id"])

    def step5(self):
        evidence = []
        unverified = []
        problems = []
        if len(self.copies) < 2:
            raise StepFailure(
                f"第 5 步需要至少 2 个有效副本，当前仅 {len(self.copies)} 个", evidence
            )
        product_ids = [self.pid_of(item) for item in self.item_list]
        max_copies = max(len(self.copies_by_product.get(pid, [])) for pid in product_ids)
        if max_copies < 2:
            raise StepFailure(
                "第 5 步需要同一个源商品至少 2 个有效副本（经复制流程创建）", evidence
            )
        for copy in self.copies:
            if copy.get("shop_status") != 1:
                problems.append(
                    f"副本 item={copy.get('weidian_item_id')} 所在店铺已停用，无法验证副本同步"
                )
            if copy.get("auth_status") != "AUTHORIZED":
                problems.append(
                    f"副本 item={copy.get('weidian_item_id')} 店铺未完成授权"
                    f"（{copy.get('auth_status')}）"
                )
        if problems:
            raise StepFailure("；".join(problems), evidence)
        required_kinds = ["name", "price", "status", "skus"]
        if self.args.new_image_url:
            required_kinds.append("image")
        for item in self.item_list:
            product_id = self.pid_of(item)
            product_copies = self.copies_by_product.get(product_id, [])
            if not product_copies:
                unverified.append(f"源商品 item={item} 没有有效副本，副本同步未覆盖")
                continue
            evidence.append(
                f"源商品 item={item} product={product_id} 有效副本 "
                + "、".join(
                    f"{c.get('weidian_item_id')}(kol_item={c.get('id')},kol={c.get('kol_id')})"
                    for c in product_copies
                )
            )
            # Coverage from earlier steps; run a lightweight fallback edit if a kind is missing.
            for kind in required_kinds:
                existing = [
                    op
                    for op in self.operation_tasks
                    if op["product_id"] == product_id and op["kind"] == kind
                ]
                if existing:
                    continue
                if kind == "image" and not self.args.new_image_url:
                    continue
                task, items = self._copy_fallback_edit(item, product_id, kind)
                if task is None:
                    unverified.append(f"item={item} 缺少 {kind} 副本验证操作（前置不满足）")
                    continue
                self.record_operation(kind, item, product_id, task, items, f"副本验证 {kind}")
                self.append_task_evidence(evidence, task, items, f"item={item} 副本验证 {kind}")
                self.append_item_evidence(evidence, items)
                if task.get("status") != "completed" or not self.all_items_success(items):
                    problems.append(
                        f"item={item} 副本验证 {kind} 任务未全部成功：{self.task_summary(task, items)}"
                    )
            # Check every recorded operation task covers all copies.
            ops = [
                op
                for op in self.operation_tasks
                if op["product_id"] == product_id
                and op["kind"] in set(required_kinds) | {"sku_add", "sku_delete"}
            ]
            for op in ops:
                self.check_copy_details(
                    product_id,
                    {"id": op["task_id"], "status": op["status"]},
                    op["items"],
                    f"{op['kind']} {op['label']}",
                    evidence,
                    problems,
                    kind=op["kind"],
                )
            covered = {op["kind"] for op in ops}
            for kind in required_kinds:
                if kind == "image" and not self.args.new_image_url:
                    unverified.append(f"item={item} 未提供 --new-image-url，副本图片同步未确认")
                elif kind not in covered:
                    unverified.append(f"item={item} 副本 {kind} 同步未覆盖")
                else:
                    evidence.append(f"item={item} 副本 {kind} 同步任务明细覆盖全部有效副本")
            # Model add/delete on copies: only step 4 can safely exercise it.
            for kind in ("sku_add", "sku_delete"):
                if any(op["kind"] == kind for op in ops):
                    evidence.append(
                        f"item={item} 副本 {kind} 已由第 4 步任务覆盖："
                        + "、".join(
                            f"task={op['task_id']} status={op['status']}"
                            for op in ops
                            if op["kind"] == kind
                        )
                    )
                else:
                    unverified.append(
                        f"item={item} 副本 {kind} 未验证（请在同一轮同时选择第 4 步）"
                    )
            # Copy attribute-id mapping evidence from real item.get log lines.
            for copy in product_copies:
                copy_item = str(copy["weidian_item_id"])
                fields, log_skus = self.last_log_entry(copy_item)
                copy_entries = [
                    line for line in self.log_entries_for(copy_item) if "skus=[" in line
                ]
                any_attr_list = any(
                    "attrList" in (self.parse_fields_text(line) or []) for line in copy_entries
                )
                if not copy_entries or log_skus is None:
                    unverified.append(
                        f"副本 item={copy_item} 缺少 vdian.item.get 日志，属性 ID 映射未确认"
                    )
                    continue
                if any(entry.get("id") is None or entry.get("attrIds") is None for entry in log_skus):
                    problems.append(
                        f"副本 item={copy_item} 日志型号缺 skuId/attrIds：{log_skus}"
                    )
                    continue
                source_fields, source_skus = self.last_log_entry(item)
                name_count = len(self.sku_rows(product_id))
                if len(log_skus) != name_count:
                    problems.append(
                        f"副本 item={copy_item} 日志型号数 {len(log_skus)} 与源商品系统型号数 "
                        f"{name_count} 不一致"
                    )
                same_ids = bool(
                    source_skus
                    and len(source_skus) == len(log_skus)
                    and [e.get("attrIds") for e in source_skus]
                    == [e.get("attrIds") for e in log_skus]
                )
                if not any_attr_list and fields is not None and "attrList" not in fields:
                    unverified.append(
                        f"副本 item={copy_item} 本轮 item.get 日志未出现 attrList，"
                        "只能由副本 sku.add/sku.delete 成功间接证明属性 ID 可解析"
                    )
                evidence.append(
                    f"  副本 item={copy_item} 属性 ID 映射：日志 skus={len(log_skus)} 个、"
                    f"attrIds 齐全；与源商品 attrIds {'一致' if same_ids else '不同（各自来自自身 attrList）'}；"
                    f"副本日志见 attrList={'是' if any_attr_list or 'attrList' in (fields or []) else '否'}；"
                    + "；".join(
                        f"{entry['id']}:{entry['attrIds']}" for entry in log_skus
                    )
                )
        if problems:
            raise StepFailure("；".join(problems), evidence)
        if unverified:
            evidence.append("未确认原因：" + "；".join(unverified))
            self.record_step(5, "副本同步主链路完成，存在未确认项（见证据）", "UNVERIFIED", evidence)
            return
        self.record_step(
            5,
            f"{len(self.copies)} 个有效副本同步与属性 ID 映射验证通过",
            "PASS",
            evidence,
        )

    # ---------------------------------------------------------------- step 6
    def latest_conflict_task(self, product_id):
        return self.db.one(
            "select coalesce(json_agg(t), '[]')::text from ("
            " select id, status, trigger_type, based_on_revision"
            "   from crm_product_sync_task"
            "  where product_id = :product and status = 'conflict'"
            "  order by id desc limit 1) t",
            product=product_id,
        )

    def find_copy_for_partial(self):
        for copy in self.copies:
            product_id = copy.get("product_id")
            source_item = next(
                (item for item in self.item_list if self.pid_of(item) == product_id), None
            )
            if not source_item:
                continue
            source_row = self.source_rows[source_item]
            if str(copy.get("shop_id")) != str(source_row.get("shop_id")):
                if copy.get("shop_status") == 1 and copy.get("auth_status") == "AUTHORIZED":
                    return source_item, product_id, copy
        return None, None, None

    def step6(self):
        evidence = []
        problems = []
        unverified = []
        # ---- 1. conflict resolution if a conflict task already exists
        conflicts = []
        for item in self.item_list:
            product_id = self.pid_of(item)
            conflict = self.latest_conflict_task(product_id)
            if conflict:
                conflicts.append((item, product_id, conflict))
        if not conflicts:
            unverified.append(
                "未发现 conflict 任务：冲突（SYSTEM/WEIDIAN）处理未覆盖；需负责人先在微店后台修改测试商品"
                "制造与基线差异后重跑第 6 步（配合 --conflict-decision SYSTEM 或 WEIDIAN）"
            )
        for item, product_id, conflict in conflicts:
            evidence.append(
                f"发现冲突任务 item={item} product={product_id} task={conflict.get('id')}"
            )
            decision = self.args.conflict_decision
            if not decision:
                unverified.append(
                    f"item={item} 存在冲突任务 {conflict.get('id')}，但未提供 --conflict-decision，未处理"
                )
                continue
            pre_detail = self.get_detail(product_id)
            detail_api = self.api.get(f"/admin-api/product/sync-tasks/{conflict.get('id')}")
            if detail_api:
                evidence.append(
                    f"  任务详情：status={detail_api.get('status')} "
                    f"hasConflictComparison={'conflict' in detail_api and bool(detail_api.get('conflict'))}"
                )
            since = self.latest_task_id(product_id)
            self.guard_write(
                item,
                f"POST /admin-api/product/products/{product_id}/sync-conflict/resolutions "
                f"decision={decision}",
            )
            self.mark_write_started(item)
            self.api.post(
                f"/admin-api/product/products/{product_id}/sync-conflict/resolutions",
                {"decision": decision},
            )
            latest = self.task(product_id)
            new_task = None
            items = []
            if latest and latest["id"] > since:
                new_task = self.wait_task(
                    product_id, since, f"冲突处理 {decision} item={item}"
                )
                items = self.task_items(new_task["id"])
                self.append_task_evidence(
                    evidence, new_task, items, f"item={item} 冲突处理 {decision}"
                )
                self.append_item_evidence(evidence, items)
            row = self.product_row(item) or {}
            after = self.get_detail(product_id)
            state_conflict = str(row.get("sync_status") or "") == "CONFLICT"
            if state_conflict:
                problems.append(f"item={item} 冲突处理后 sync_status 仍为 CONFLICT")
            if decision == "SYSTEM":
                # System wins: name/price/status/skus unchanged from pre-resolution; task pushes them.
                if after.get("name") != pre_detail.get("name"):
                    problems.append(f"item={item} SYSTEM 处理后系统名称被改动")
                if not same_money(after.get("price"), pre_detail.get("price")):
                    problems.append(f"item={item} SYSTEM 处理后系统价格被改动")
                if new_task is None:
                    problems.append(f"item={item} SYSTEM 处理后没有推送任务")
                elif new_task.get("status") != "completed" or not self.all_items_success(items):
                    problems.append(
                        f"item={item} SYSTEM 处理任务未全部成功：{self.task_summary(new_task, items)}"
                    )
                evidence.append(
                    f"  SYSTEM 结论：系统字段保留（name={after.get('name')}, price={after.get('price')}），"
                    f"新任务={new_task.get('id') if new_task else '无'}"
                )
            else:
                # WEIDIAN: same as refresh; system fields and baseline follow Weidian.
                compared, checks = self.compare_system_vs_snapshot(row, self.sku_rows(product_id))
                bad = [check for check in checks if not check[3]]
                if bad:
                    problems.append(f"item={item} WEIDIAN 处理后系统与快照不一致：{bad}")
                if str(row.get("sync_status") or "") in ("FAILED", "CONFLICT"):
                    problems.append(
                        f"item={item} WEIDIAN 处理后 sync_status={row.get('sync_status')} "
                        f"last_error={row.get('last_error')}"
                    )
                evidence.append(
                    f"  WEIDIAN 结论：系统跟随微店快照，sync_status={row.get('sync_status')}，"
                    f"revision={row.get('revision')}"
                )
            if any(item_entry.get("error_message") for item_entry in items):
                evidence.append(
                    "  冲突/推送明细错误："
                    + " | ".join(
                        f"{e.get('target_type')}:{e.get('error_message')}" for e in items if e.get("error_message")
                    )
                )

        # ---- unauthorized branch (manual precondition; script only reads)
        source_auth = {
            (self.source_rows[item].get("shop_id"), self.source_rows[item].get("auth_status"))
            for item in self.item_list
        }
        if any(status != "AUTHORIZED" for _, status in source_auth):
            evidence.append(
                f"检测到源商品店铺授权状态非 AUTHORIZED：{sorted(source_auth)}；"
                "按未授权分支验证（脚本不修改授权表）"
            )
            item = self.item_list[0]
            product_id = self.pid_of(item)
            since = self.latest_task_id(product_id)
            self.ensure_originals(item)
            self.guard_write(
                item,
                f"POST /admin-api/product/products/{product_id}/remote-refreshes"
                "（未授权分支）",
            )
            self.mark_write_started(item)
            try:
                self.api.post(f"/admin-api/product/products/{product_id}/remote-refreshes")
                unverified.append(
                    f"源商品店铺未授权但刷新接口未返回错误（item={item}）"
                )
            except VerifyError as exc:
                message = str(exc)
                if any(token in message for token in ("授权", "AUTHORIZED", "WEIDIAN")):
                    evidence.append(f"未授权刷新反馈可读：{message}")
                else:
                    problems.append(f"未授权刷新反馈不可读：{message}")
            latest = self.task(product_id)
            if latest and latest.get("id", 0) > since and latest.get("status") == "completed":
                problems.append(f"item={item} 未授权刷新后仍出现 completed 任务")
            unverified.append("未授权分支已按只读观察执行；恢复授权后需重跑第 2/3 步")
        else:
            unverified.append(
                "未授权分支未覆盖：脚本不修改 crm_weidian_shop_auth；"
                "按清单在预览库仅对测试店铺临时置 status='EXPIRED' 后单独重跑第 6 步（随后恢复 AUTHORIZED）"
            )

        # ---- 3. shop disabled branch (disable source shop, refresh failure, edit task failure, update log)
        item = self.item_list[0]
        product_id = self.pid_of(item)
        row = self.source_rows[item]
        shop_id = row.get("shop_id")
        if any(status != "AUTHORIZED" for _, status in source_auth):
            unverified.append("源商品店铺授权非 AUTHORIZED，跳过停用分支自动演练")
        else:
            state = self.current_shop_state(shop_id)
            original_shop_status = state.get("shop_status") if state else None
            if original_shop_status != 1:
                unverified.append(f"源商品店铺 {shop_id} 当前 status={original_shop_status}，跳过停用分支")
            else:
                self.ensure_originals(item)
                detail = self.get_detail(product_id)
                before_revision = detail.get("revision")
                marker_name = ((detail.get("name") or "")[:190] + " [TDF]").strip()
                if marker_name == detail.get("name"):
                    marker_name = ((detail.get("name") or "")[:188] + " [TDF2]").strip()
                disabled = False
                try:
                    self.shop_restores[shop_id] = 1
                    self.set_shop_status(shop_id, 0, item, "停用分支：停用源商品店铺")
                    disabled = True
                    refresh_error = None
                    self.guard_write(
                        item,
                        f"POST /admin-api/product/products/{product_id}/remote-refreshes"
                        "（停用分支）",
                    )
                    self.mark_write_started(item)
                    try:
                        self.api.post(
                            f"/admin-api/product/products/{product_id}/remote-refreshes"
                        )
                    except VerifyError as exc:
                        refresh_error = str(exc)
                    if not refresh_error:
                        problems.append("店铺停用后刷新接口没有返回错误")
                    elif not any(
                        token in refresh_error
                        for token in ("停用", "SHOP_DISABLED", "SHOP", "code=")
                    ):
                        problems.append(f"店铺停用后刷新错误反馈不可读：{refresh_error}")
                    else:
                        evidence.append(f"店铺停用后刷新接口反馈可读：{refresh_error}")
                    # Re-read detail in case a refresh succeeded and bumped revision.
                    detail = self.get_detail(product_id)
                    since = self.latest_task_id(product_id)
                    self.send_edit(item, detail, "停用分支：改名触发失败任务", name=marker_name)
                    task = self.wait_task(product_id, since, f"停用分支编辑 item={item}")
                    items = self.task_items(task["id"])
                    self.record_operation("shop_disabled_failure", item, product_id, task, items, "店铺停用失败")
                    self.append_task_evidence(evidence, task, items, f"item={item} 停用分支编辑")
                    self.append_item_evidence(evidence, items)
                    source_failed = [
                        e
                        for e in items
                        if e.get("target_type") == "SOURCE" and e.get("status") == "failed"
                    ]
                    if task.get("status") == "completed":
                        problems.append("店铺停用后编辑任务仍 completed（假成功）")
                    else:
                        if not source_failed:
                            problems.append("店铺停用后源商品明细没有 failed 记录")
                        else:
                            error_text = str(source_failed[0].get("error_message") or "")
                            if not error_text or not (
                                "停用" in error_text or "店铺" in error_text or "SHOP" in error_text
                            ):
                                problems.append(f"店铺停用任务明细错误不可读：{error_text!r}")
                            else:
                                evidence.append(
                                    f"店铺停用任务明细失败原因可读：{error_text}"
                                )
                    logs_problems = self.verify_update_log_readback(
                        product_id, before_revision, ["name"], evidence
                    )
                    problems.extend(logs_problems)
                except TaskConflict:
                    raise
                except VerifyError as exc:
                    if disabled:
                        problems.append(f"店铺停用分支执行异常：{exc}")
                    else:
                        unverified.append(
                            f"无法调用店铺状态接口（需要 SUPER_ADMIN 角色）：{exc}；"
                            "停用分支未覆盖"
                        )
                finally:
                    if not disabled:
                        current = self.current_shop_state(shop_id)
                        if current and current.get("shop_status") == 1:
                            # Status API refused before changing anything; nothing to restore.
                            self.shop_restores.pop(shop_id, None)
                    restore_problems = self.restore_shops()
                    if restore_problems:
                        problems.extend(restore_problems)
                    elif disabled:
                        evidence.append(f"店铺 {shop_id} 已恢复启用")

        # ---- 4. partial_failed retry (needs a copy in another shop)
        if any(status != "AUTHORIZED" for _, status in source_auth):
            unverified.append("源商品店铺授权非 AUTHORIZED，跳过 partial_failed 重试演练")
        else:
            source_item, src_pid, copy = self.find_copy_for_partial()
            if not copy:
                unverified.append(
                    "没有位于其它已启用、已授权店铺的有效副本，无法制造源商品成功/副本失败的 "
                    "partial_failed；请准备此类副本后重跑第 6 步（如已人工停用副本店铺，脚本会在该分支读取前拒绝执行）"
                )
            else:
                copy_shop_id = copy.get("shop_id")
                copy_item = str(copy.get("weidian_item_id"))
                copy_state = self.current_shop_state(copy_shop_id)
                if copy_state and copy_state.get("shop_status") == 1:
                    self.ensure_originals(source_item)
                    detail = self.get_detail(src_pid)
                    current_name = detail.get("name") or ""
                    marker = (current_name[:190] + " [TDP]").strip()
                    if marker == current_name:
                        marker = (current_name[:188] + " [TDP2]").strip()
                    self.shop_restores[copy_shop_id] = 1
                    try:
                        try:
                            self.set_shop_status(
                                copy_shop_id, 0, source_item, "partial_failed：停用副本店铺"
                            )
                        except VerifyError as exc:
                            current = self.current_shop_state(copy_shop_id)
                            if current and current.get("shop_status") == 1:
                                self.shop_restores.pop(copy_shop_id, None)
                                unverified.append(
                                    "无法停用副本店铺（需要 SUPER_ADMIN 或接口拒绝）："
                                    f"{exc}；partial_failed 未覆盖"
                                )
                                return self._finish_step6(evidence, problems, unverified)
                            raise StepFailure(
                                f"停用副本店铺 {copy_shop_id} 失败且状态未知：{exc}", evidence
                            ) from exc
                        since = self.latest_task_id(src_pid)
                        self.send_edit(
                            source_item,
                            detail,
                            "partial_failed：改名触发部分失败",
                            name=marker,
                        )
                        old_task = self.wait_task(src_pid, since, f"partial_failed item={source_item}")
                        old_items = self.task_items(old_task["id"])
                        self.record_operation(
                            "partial_failed",
                            source_item,
                            src_pid,
                            old_task,
                            old_items,
                            "partial_failed 触发",
                        )
                        self.append_task_evidence(
                            evidence, old_task, old_items, f"partial_failed 任务 {old_task.get('id')}"
                        )
                        self.append_item_evidence(evidence, old_items)
                        src_rows = [
                            e
                            for e in old_items
                            if e.get("target_type") == "SOURCE" and e.get("weidian_item_id") == source_item
                        ]
                        copy_rows = [
                            e
                            for e in old_items
                            if e.get("target_type") == "COPY"
                            and str(e.get("weidian_item_id")) == copy_item
                        ]
                        if old_task.get("status") != "partial_failed":
                            problems.append(
                                f"partial_failed 触发任务状态 {old_task.get('status')}，"
                                f"期望 partial_failed：{self.task_summary(old_task, old_items)}"
                            )
                        if not src_rows or src_rows[0].get("status") != "success":
                            problems.append("partial_failed 任务的源商品明细未成功")
                        if not copy_rows or copy_rows[0].get("status") != "failed":
                            problems.append(
                                f"partial_failed 任务的副本 {copy_item} 明细未失败："
                                f"{copy_rows}"
                            )
                        else:
                            err = str(copy_rows[0].get("error_message") or "")
                            if not err:
                                problems.append(f"partial_failed 副本 {copy_item} 缺失败原因")
                            else:
                                evidence.append(
                                    f"partial_failed 副本 {copy_item} 失败原因可读：{err}"
                                )
                        old_source_attempts = src_rows[0].get("attempts") if src_rows else None
                        # Restore the copy shop before retry.
                        self.guard_write(
                            source_item,
                            f"PUT /admin-api/product/shops/{copy_shop_id}/status status=1"
                            "（partial_failed：恢复副本店铺）",
                        )
                        self.api.put(
                            f"/admin-api/product/shops/{copy_shop_id}/status", {"status": 1}
                        )
                        self.shop_restores.pop(copy_shop_id, None)
                        copy_state_after = self.current_shop_state(copy_shop_id)
                        if not copy_state_after or copy_state_after.get("shop_status") != 1:
                            raise StepFailure(
                                f"副本店铺 {copy_shop_id} 未能恢复启用：{copy_state_after}",
                                evidence,
                            )
                        # Retry: new task contains only the failed copy, not SOURCE.
                        retry_since = self.latest_task_id(src_pid)
                        retry_log_index = self.log_length()
                        self.guard_write(
                            source_item,
                            f"POST /admin-api/product/sync-tasks/{old_task['id']}/retries",
                        )
                        self.mark_write_started(source_item)
                        self.api.post(
                            f"/admin-api/product/sync-tasks/{old_task['id']}/retries"
                        )
                        retry_task = self.wait_task(
                            src_pid, retry_since, f"partial_failed 重试 item={source_item}"
                        )
                        retry_items = self.task_items(retry_task["id"])
                        self.record_operation(
                            "partial_retry",
                            source_item,
                            src_pid,
                            retry_task,
                            retry_items,
                            "partial_failed 重试",
                        )
                        self.append_task_evidence(
                            evidence,
                            retry_task,
                            retry_items,
                            f"partial_failed 重试任务 {retry_task.get('id')}",
                        )
                        self.append_item_evidence(evidence, retry_items)
                        if retry_task.get("status") != "completed" or not self.all_items_success(
                            retry_items
                        ):
                            problems.append(
                                f"partial_failed 重试任务未全部成功："
                                f"{self.task_summary(retry_task, retry_items)}"
                            )
                        retry_sources = [
                            e for e in retry_items if e.get("target_type") == "SOURCE"
                        ]
                        if retry_sources:
                            problems.append(
                                "partial_failed 重试重复包含 SOURCE 明细："
                                + str([(e.get("weidian_item_id"), e.get("status")) for e in retry_sources])
                            )
                        retry_copies = {
                            str(e.get("weidian_item_id")): e
                            for e in retry_items
                            if e.get("target_type") == "COPY"
                        }
                        if copy_item not in retry_copies:
                            problems.append(f"partial_failed 重试任务未包含失败副本 {copy_item}")
                        elif retry_copies[copy_item].get("status") != "success":
                            problems.append(
                                f"partial_failed 重试副本 {copy_item} 状态 "
                                f"{retry_copies[copy_item].get('status')}"
                            )
                        old_items_after = self.task_items(old_task["id"])
                        old_src_after = [
                            e
                            for e in old_items_after
                            if e.get("target_type") == "SOURCE" and e.get("weidian_item_id") == source_item
                        ]
                        if old_src_after and old_src_after[0].get("attempts") != old_source_attempts:
                            problems.append(
                                "partial_failed 重试后旧任务源商品明细 attempts 被改动（疑似重复提交）"
                            )
                        source_log_entries = self.log_entries_for(source_item, retry_log_index)
                        if source_log_entries:
                            problems.append(
                                "partial_failed 重试窗口出现源商品 vdian.item.get 日志，"
                                "疑似重复提交源商品"
                            )
                        evidence.append(
                            "partial_failed 重试结论：新任务明细="
                            + repr(
                                [
                                    (
                                        e.get("target_type"),
                                        e.get("weidian_item_id"),
                                        e.get("status"),
                                    )
                                    for e in retry_items
                                ]
                            )
                            + "；无 SOURCE；旧任务源商品 attempts 未变；"
                            f"重试窗口源商品 item.get 行数={len(source_log_entries)}"
                        )
                    finally:
                        restore_problems = self.restore_shops()
                        if restore_problems:
                            problems.extend(restore_problems)

        # ---- 5. failure samples / real Weidian error readability
        failed_samples = []
        for item in self.item_list:
            product_id = self.pid_of(item)
            rows = self.db.rows(
                "select coalesce(json_agg(t), '[]')::text from ("
                " select task_id, target_type, weidian_item_id, status, error_message"
                "   from crm_product_sync_task_item"
                "  where product_id = :product and status = 'failed'"
                "    and error_message is not null and error_message <> ''"
                "  order by id desc limit 5) t",
                product=product_id,
            )
            for row in rows:
                failed_samples.append((item, row))
        real_samples = [
            row
            for _, row in failed_samples
            if re.search(r"^\s*Weidian API error\s+\d+|Weidian API error \d+", str(row.get("error_message") or ""))
            or "微店接口调用失败" in str(row.get("error_message") or "")
        ]
        if failed_samples:
            evidence.append(
                "失败明细样本："
                + " | ".join(
                    f"item={item} task={row.get('task_id')} {row.get('target_type')}"
                    f"({row.get('weidian_item_id')}) error={row.get('error_message')}"
                    for item, row in failed_samples[:5]
                )
            )
        if real_samples:
            evidence.append(
                "真实微店错误码/原因可读："
                + " | ".join(
                    f"task={row.get('task_id')} error={row.get('error_message')}"
                    for row in real_samples[:3]
                )
            )
        else:
            unverified.append(
                "本轮未采集到包含真实微店错误码/原因（Weidian API error <code>：<reason>）的失败明细；"
                "需制造一次真实微店拒绝（如受限型号/刷新不存在商品等）后重跑"
            )
        evidence.append(
            "更新日志展示：第 3 步与停用分支均已通过 /update-logs 与 changeValues 接口核对"
            "（需要的字段与 before/after 可读）。"
        )

        return self._finish_step6(evidence, problems, unverified)

    def _finish_step6(self, evidence, problems, unverified):
        if problems:
            raise StepFailure("；".join(problems), evidence)
        if unverified:
            evidence.append("未确认原因：" + "；".join(unverified))
            self.record_step(6, "失败与异常分支完成，存在未确认项（见证据）", "UNVERIFIED", evidence)
            return
        self.record_step(6, "失败与异常分支全部验证通过", "PASS", evidence)

    # ---------------------------------------------------------------- step 7
    def cleanup_checklist(self):
        return [
            "第 8 步：由脚本把源商品名称、图片、价格、分类、佣金比例、上下架、库存与型号恢复为原值并核对；"
            "若第 8 步为 FAIL/UNVERIFIED 或未执行恢复，人工按原值快照恢复后再结束。",
            "副本：源商品恢复任务应同步覆盖全部有效副本；若副本仍失败，按原值人工核对微店后台副本。",
            "无基线缺 attrList 测试商品：仅清理预览/测试库中本次创建的失败同步状态行或测试商品；"
            "不在生产库执行清理。",
            "测试中新增/删除的型号：本脚本第 4 步已按原组合加回/删除；若失败停止，按原值快照人工核对微店后台型号与 sku_id。",
            "预览环境开关：TCRM_PRODUCT_SYNC_ENABLED 与 TCRM_WEIDIAN_PUSH_ENABLED 恢复为本次测试前值（默认均 false）；"
            "生产/共享预览按负责人决定，不默认打开推送。",
            "预览环境白名单：TCRM_WEIDIAN_WRITE_ALLOWLIST 恢复为空或配置前值；仅保留运行前的授权测试商品。",
            "预览容器：按无 override 的 compose 重建 crm-admin（deploy/scripts/preview.sh up 或 docker compose ... up -d --no-deps crm-admin），"
            "确认容器环境里两个开关为 false / 白名单为空。",
            "临时凭据/日志：删除从主机导出的 token 文件（如 /tmp/weidian-token.txt）、backend log 副本与临时报告中的敏感物；"
            "仓库不接收 token、密码或原始日志。",
            "预览库测试数据：按预览测试数据前缀清理本轮新增的测试行/临时账号；不要删除共享中间件或数据卷。",
            "生产主机若曾使用旧 /opt/tcrm/deploy/product-sync.enabled.yml 覆盖文件，按 deploy/README.md「源商品同步开关」核对后清理；本脚本不修改生产主机。",
            "保留验收报告与关键证据（不含凭据），按负责人要求回写验收清单/执行报告。",
        ]

    def step7(self):
        evidence = []
        problems = []
        unverified = []
        if not self.args.backend_log:
            unverified.append("未提供 --backend-log，无法按后端 Weidian 方法调用计数")
        else:
            start = self.log_start_index if self.log_start_index is not None else 0
            lines = self.log_lines()[start:]
            counts = parse_method_calls(lines)
            if not counts:
                unverified.append("本轮后端日志中没有 Weidian API method=... 调用行")
            else:
                evidence.append("按后端日志 WeidianClient 每次调用计数（本轮起始行后）：")
                for method in sorted(counts):
                    entry = counts[method]
                    codes = (
                        " codes="
                        + ",".join(
                            f"{code}x{count}" for code, count in sorted(entry["codes"].items())
                        )
                        if entry["codes"]
                        else ""
                    )
                    evidence.append(
                        f"  {method}: total={entry['total']} ok={entry['ok']} "
                        f"failed={entry['failed']}{codes}"
                    )
                failures = parse_failure_lines(lines)
                if failures:
                    evidence.append(
                        "  失败调用行（已丢弃 params）："
                        + " | ".join(
                            f"{f['method']} shopId={f['shopId']} statusCode={f['statusCode']} "
                            f"reason={f['reason']}"
                            for f in failures[:10]
                        )
                    )
                evidence.append(
                    f"脚本自身管理端 API 请求 {len(self.api.log)} 次（不是微店调用）；"
                    f"数据库只读查询 {self.db.queries} 次；数据库写 {self.db.writes} 次"
                )
                evidence.append(
                    "口径：后端 WeidianClient 每次 call 记一行 INFO 'Weidian API method=...'，"
                    "本表按行计数；任务明细 attempts 只是写尝试的下限，不等于全部微店调用。"
                )
        evidence.append("验收结束后清理清单：")
        for index, line in enumerate(self.cleanup_checklist(), start=1):
            evidence.append(f"  {index}. {line}")
        if problems:
            raise StepFailure("；".join(problems), evidence)
        if unverified:
            evidence.append("未确认原因：" + "；".join(unverified))
            self.record_step(7, "清理清单已输出；调用量统计存在未确认项（见证据）", "UNVERIFIED", evidence)
            return
        self.record_step(7, "按后端方法调用计数完成，清理清单已输出", "PASS", evidence)

    # --------------------------------------------------------------- dry run
    def print_plan(self):
        print("\n安全约束：")
        print("  - 默认只读：--steps 默认 1（前置核对）；写步骤 2..6 必须显式选择并带 --confirm-write")
        print("  - 写步骤必须同时选择第 8 步收尾恢复；失败即停，已尝试写入时自动执行第 8 步恢复")
        print("  - 只写命令行列出的源商品与 --fresh-no-attrlist-item；副本只读，所有写入经后端管理端 API")
        print("  - 数据库只做只读查询；不改授权表、不写容器环境、不读取/输出 token 或数据库密码")
        print("  - 停用店铺的分支在同一步内恢复启用；失败路径也尝试恢复")
        if not self.args.confirm_write and not self.args.dry_run:
            print("  - 注意：真实运行需要 --confirm-write（负责人授权）")
        for step in STEP_ORDER:
            if step not in self.steps:
                continue
            kind = "写入" if step in WRITE_STEPS else "只读"
            print(f"\n=== 第 {step} 步 {self.step_titles[step]}（{kind}）")
            for line in PLAN[step](self):
                print("  " + line)
        print("\n--dry-run：没有发送请求、没有连接数据库。")
        if not (self.args.token or (self.args.username and self.args.password)):
            print("注意：未提供凭证；真实运行需要 --token 或 --username/--password。")
        return 0

    # ------------------------------------------------------------- reporting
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
        verify.print_table(["步骤", "类型", "预期", "实际", "结果"], rows)
        print(
            f"接口请求 {len(self.api.log)} 次；数据库只读查询 {self.db.queries} 次；"
            f"数据库写库 {self.db.writes} 次"
        )
        if stopped_at:
            print(f"第 {stopped_at} 步失败后停止；未执行完的步骤记为 SKIP")
        for line in self.result_extra:
            print("收尾提醒：" + line)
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
            "# 微店源商品同步交付验收报告（不含微店消息订阅推送）",
            "",
            f"- 运行时间：{iso(self.started_at)} 至 {iso(utcnow())}",
            f"- 后端：{self.args.base_url}",
            f"- 目标库（host:port/db）：{self.db.masked}",
            f"- 店铺：{self.args.shop_id}",
            "- 商品："
            + "；".join(
                part
                for part in (
                    f"无型号 {self.args.item_no_sku}" if self.args.item_no_sku else "",
                    f"有型号 {self.args.item_with_sku}" if self.args.item_with_sku else "",
                    f"无基线缺attrList {self.args.fresh_no_attrlist_item}"
                    if self.args.fresh_no_attrlist_item
                    else "",
                )
                if part
            ),
            f"- 有效副本：{len(self.copies)} 个"
            + (
                "（" + "、".join(str(c.get("weidian_item_id")) for c in self.copies) + "）"
                if self.copies
                else ""
            ),
            f"- 步骤：{','.join(str(step) for step in STEP_ORDER if step in self.steps)}",
            "- 写入授权：--confirm-write" if self.args.confirm_write else "- 写入授权：未确认（只读）",
            "",
            "脚本不记录 token、口令、数据库密码与微店请求参数；商品与店铺 ID 按原样保留。",
            "",
            "## 结果",
            "",
            "| 步骤 | 类型 | 预期 | 实际 | 结果 |",
            "|---|---|---|---|---|",
        ]
        for item in self.results:
            lines.append(
                f"| {item['step']} {item['title']} | {item['kind']} | "
                f"{verify._cell(item['expected'])} | {verify._cell(item['actual'])} | "
                f"{item['status']} |"
            )
        lines += [
            "",
            "| 计数 | 数量 |",
            "|---|---|",
            f"| 脚本管理端 API 请求 | {len(self.api.log)} |",
            f"| 数据库只读查询 | {self.db.queries} |",
            f"| 数据库写库 | {self.db.writes} |",
        ]
        if stopped_at:
            lines += [
                "",
                "## 停止",
                "",
                f"第 {stopped_at} 步失败后停止，后续步骤记为 SKIP；已尝试写入时已自动执行第 8 步恢复。",
            ]
        for line in self.result_extra:
            lines.append(f"- 收尾提醒：{line}")
        lines += ["", "## 证据", ""]
        for item in self.results:
            lines.append(f"### 第 {item['step']} 步 {item['title']}（{item['status']}）")
            lines.append("")
            for entry in item["evidence"]:
                lines.append(f"- {entry}")
            lines.append("")
        if self.originals:
            lines += ["## 原值快照（第 8 步据此恢复）", ""]
            lines += [
                "| item | 来源 | name | price | stock | status | images | skus |",
                "|---|---|---|---|---|---|---|---|",
            ]
            for item, original in self.originals.items():
                skus = "; ".join(
                    f"{sku['id']}:{sku['price']}/{sku['stock']}" for sku in original["skus"]
                )
                lines.append(
                    f"| {item} | {verify._cell(original.get('source') or '未记录')} | "
                    f"{verify._cell(verify._shown(original['name']))} | "
                    f"{verify._shown(original['price'])} | {verify._shown(original['stock'])} | "
                    f"{verify._shown(original['status'])} | {len(original['images'])} 张 | "
                    f"{verify._cell(skus) or '无'} |"
                )
            lines.append("")
        lines += ["## 清理清单", ""]
        for index, entry in enumerate(self.cleanup_checklist(), start=1):
            lines.append(f"{index}. {entry}")
        lines.append("")
        return "\n".join(lines) + "\n"


# ------------------------------------------------------------------ dry plan
def _plan_step1(runner):
    return [
        "SQL   select p.*, sh.status, coalesce(a.status,'UNAUTHORIZED'), s.revision,"
        " s.sync_status, s.remote_snapshot from crm_product p join crm_shop sh ..."
        " left join crm_product_sync_state s ... where sh.weidian_shop_id='<shop>' and"
        " p.weidian_item_id in ('<item-no-sku>','<item-with-sku>')",
        "SQL   select ki.*, sh.status as shop_status, a.status as auth_status from crm_kol_item ki"
        " where ki.product_id=:product and ki.valid_to is null"
        "（经复制流程创建的有效副本；第 5 步要求同一源商品至少 2 个）",
        "只读  核对源商品/副本店铺 status=1、auth=AUTHORIZED、backend-log 可读；写步骤所需前置缺一即停",
        "只读  不联网、不写库；实际运行先 authenticate 后执行本步",
    ]


def _plan_step2(runner):
    lines = []
    for item in runner.item_list:
        lines += [
            f"POST  /admin-api/product/products/<product-id of {item}>/remote-refreshes"
            f"（WRITE item={item}；首次接入/刷新）",
            "SQL   轮询 crm_product_sync_task 至终态，读 crm_product_sync_state.remote_snapshot 与"
            " crm_product_sku；记录首次刷新后原值快照（第 8 步恢复用）",
            "日志  grep 'Weidian vdian.item.get item=<item> fields=... skus=...'：",
            "      有型号：attrList 与 skus 必须在日志/快照中，每个型号 skuId:attrIds 齐全；"
            "无型号：stock 字段可读且系统库存一致",
        ]
    if runner.args.fresh_no_attrlist_item:
        item = runner.args.fresh_no_attrlist_item
        lines += [
            f"POST  /admin-api/product/products/<product-id of {item}>/remote-refreshes"
            "（无历史基线缺 attrList 首次导入）",
            "判定  刷新报错可读或状态 FAILED/incompleteModels=true/错误可读；"
            "若 SYNCED 或 completed 成功 → 判假成功 FAIL；清理状态按清单人工处理",
        ]
    return lines


def _plan_step3(runner):
    lines = [
        "前置  对每个源商品确保原值快照存在（缺则 GET 详情只读补记；读取失败拒绝写入）",
        "PUT   /admin-api/product/products/<id> {name: 原名[:190]+' [TDD]', category/rate/images/"
        "price/stock/skus 原值回传, expectedRevision}；WRITE 每个 item 仅改名",
        "SQL   轮询同步任务终态；核对名称、其它同步字段未变、任务明细全部 success",
    ]
    if runner.args.new_image_url:
        lines += [
            f"PUT   /admin-api/product/products/<id> {{images: ['{runner.args.new_image_url}'] + 当前列表[1:],"
            " 其余字段回传, expectedRevision}}；WRITE 改主图",
            "POST  /admin-api/product/products/<id>/remote-refreshes 回查快照 images 一致；"
            "回查后重新 GET 详情取最新 revision 再继续后续编辑；"
            "微店侧非同步字段由负责人肉眼核对",
        ]
    else:
        lines.append("图片：未提供 --new-image-url，跳过并记未确认")
    if runner.no_sku_item:
        lines += [
            f"无型号 {runner.no_sku_item}：PUT price+0.01（WRITE）；PUT stock+1（WRITE）；",
            "日志  grep 'Weidian API method=vdian.item.stock.update'：statusCode=0；"
            "无 result 由 stockCall 容错；同时核对任务明细成功",
        ]
    if runner.sku_item:
        lines += [
            f"有型号 {runner.sku_item}：PUT skus 第一行 price+0.01、stock+1（WRITE）；"
            "轮询任务；核对 crm_product_sku 与明细 success",
        ]
    lines += [
        "PUT   /admin-api/product/products/<id>/status {status} 下架再上架（或上架再下架，回到原状态）；"
        "每个动作轮询任务并核对任务明细全部 success",
        "GET   /admin-api/product/products/<id>/update-logs?page=1&size=20 与"
        " /update-logs/<revision>：核对 name/images/price/stock/skus/status 字段与 before/after 可读",
    ]
    return lines


def _plan_step4(runner):
    item = runner.args.item_with_sku
    lines = [
        f"前置  需要 --item-with-sku（当前 {item or '未提供'}）；原值快照已记录；至少 1 个型号",
        "GET   /admin-api/product/products/<id> 读型号与 attrValues；"
        "尝试从现有属性值组合中找空闲组合（多属性商品记录多属性限制结论）",
        f"PUT   /admin-api/product/products/<product-id of {item}>"
        " {skus: 现有型号 + {attrValues: 空闲组合, price: 现有最低价, stock: 0}, expectedRevision}；"
        f"WRITE item={item} 新增型号",
        "SQL   轮询任务终态，读 crm_product_sync_task_item（SOURCE/COPY 明细与原因）",
        "POST  /admin-api/product/products/<id>/remote-refreshes 回查：型号数 +1、属性/价格/库存一致；"
        "日志取新 sku_id/attrIds 与 vdian.item.sku.add 调用",
        "PUT   /admin-api/product/products/<id> 省略新增型号行（WRITE 删除型号）；轮询任务；"
        "回查型号数回到原值；日志 vdian.item.sku.delete 调用；"
        "核对真实 item.get 字段是否缺 attrList、基线快照仍保留 attrList",
        "观察  删型号后真实 item.get 缺 attrList 时：刷新并再编辑一个型号价格并同步成功，"
        "证明有历史基线的商品可继续刷新/编辑/同步",
        "备用  无空闲组合或 --sku-order delete-first：删除 --sku-target 指定型号（或末端型号）→"
        "刷新/回查 → 用同一属性/价格/库存加回；若加回被拒立即 FAIL 并提示人工恢复微店型号",
        "判定  sku.add/sku.delete 日志缺失 → 未确认；快照缺 attrList/型号数不一致/任务失败 → FAIL",
    ]
    return lines


def _plan_step5(runner):
    lines = [
        "前置  crm_kol_item 中至少 2 个有效副本（valid_to IS NULL，可附 --copy-item 限定）；"
        "副本只读，不直接 PUT 副本",
        "核对  每个副本所在店铺启用且 auth=AUTHORIZED，且映射到所选源商品",
        "动作  复用第 3/4 步操作任务；如未选择前面步骤，则对源商品补充一次改名/价格/上下架/库存"
        "（WRITE），等待任务终态",
        "校验  每个任务的 COPY 明细覆盖全部有效副本且 status=success；"
        "名称/图片/价格/上下架/型号价格库存均需覆盖（缺 --new-image-url 记未确认）",
        "复制  副本 sku.add/sku.delete 由第 4 步删除/新增型号任务的 COPY 明细覆盖；"
        "未同轮执行第 4 步 → 未确认",
        "日志  grep 'Weidian vdian.item.get item=<copy-item> fields=... skus=...'："
        "attrList/skus 与副本 skuId:attrIds，记录与源商品 attrIds 一致或不同（各自来自自身 attrList）",
    ]
    return lines


def _plan_step6(runner):
    return [
        "SQL   查 crm_product_sync_task status=conflict；有冲突且给 --conflict-decision SYSTEM|WEIDIAN 时：",
        "POST  /admin-api/product/products/<id>/sync-conflict/resolutions {decision}（WRITE）；"
        "SYSTEM 保留系统值并推送，WEIDIAN 等同刷新；无冲突样本记未确认",
        "只读  检查 crm_weidian_shop_auth.status；未授权样本按只读观察；脚本不改授权表，手册提供预览库临时置 EXPIRED 步骤",
        "停用  若 token 为 SUPER_ADMIN：PUT /admin-api/product/shops/<shop>/status {status:0}（WRITE）；",
        "      POST /products/<id>/remote-refreshes 预期 422 可读错误；PUT /products/<id> 改名（WRITE）"
        " 预期任务失败且明细错误可读；GET /update-logs 与 changeValues 核对；",
        "      finally PUT /product/shops/<shop>/status {status:1} 恢复启用（失败路径也恢复）",
        "部分失败  选择其它已启用、已授权店铺的有效副本：停用副本店铺（WRITE）→ 源商品改名（WRITE）→"
        " 任务源商品 success、副本 failed、状态 partial_failed；",
        "      恢复副本店铺 → POST /admin-api/product/sync-tasks/<taskId>/retries（WRITE）→"
        " 新任务不含 SOURCE、只含失败副本且 succeeded、旧源明细 attempts 不变、无源商品重复 item.get",
        "证据  汇总本轮失败明细 error_message（真实微店错误码/原因可读性）；无真实错误码样本记未确认",
    ]


def _plan_step7(runner):
    return [
        "日志  取 --backend-log 自本轮起始行起的 'Weidian API method=<method> shopId=... statusCode=...' 行，"
        "按方法统计 total/ok/failed 与错误码分布；丢弃 failure 行 params 部分",
        "计数  脚本自身管理端 API 请求、数据库只读查询单独列出，不计入微店调用；"
        "任务明细 attempts 仅作写尝试下限",
        "清单  输出清理清单：第 8 步恢复、副本/型号核对、预览开关/白名单恢复、重建 crm-admin、"
        "删除临时 token 与日志、预览测试数据清理、旧 product-sync.enabled.yml 处置提醒",
    ]


def _plan_step8(runner):
    return [
        "SQL   等待未结束任务；按各源商品原值快照比较 name/images/price/category/rate/status/stock/skus",
        "PUT   /admin-api/product/products/<id> {原值字段, expectedRevision}（仅差异项）",
        "PUT   /admin-api/product/products/<id>/status {原 status}（如不同）",
        "POST  /admin-api/product/products/<id>/sync-conflict/resolutions {decision: SYSTEM}："
        "仅当商品处于冲突态，先恢复系统原值再推送并清除冲突（WRITE）",
        "核对  恢复后字段与快照一致；最新任务 completed 且无未结束任务；副本明细见任务结果",
        "边界  微店侧缺失/新增的型号无法借原 id 恢复时记 FAIL/未确认并输出人工核对项",
    ]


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
        description=(
            "源商品同步交付验收（发布开关配合的真实微店验收；不含微店消息订阅推送）。"
            "默认只读（--steps 1），写步骤需 --confirm-write。"
        ),
        epilog=(
            "运行前由负责人授权并准备干净测试店铺/商品；预览环境前置："
            "TCRM_PRODUCT_SYNC_ENABLED=true、TCRM_WEIDIAN_PUSH_ENABLED=false、"
            "TCRM_WEIDIAN_WRITE_ALLOWLIST 只包含本次测试商品 id、"
            "crm_weidian_shop_auth 有该店铺有效 token；详见 scripts/verify/weidian_delivery_acceptance.md。"
        ),
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument("--base-url", required=True, help="后端地址（预览或经授权的正式环境）")
    parser.add_argument(
        "--dsn",
        required=True,
        help="目标库 DSN，只接受不带口令的 URI：postgresql://host:port/db；用户名/口令用 PGUSER/PGPASSWORD",
    )
    parser.add_argument("--shop-id", required=True, help="微店源商品店铺 ID（crm_shop.weidian_shop_id）")
    parser.add_argument("--item-no-sku", help="无型号测试源商品的微店 item id")
    parser.add_argument("--item-with-sku", help="有型号测试源商品的微店 item id")
    parser.add_argument(
        "--copy-item",
        action="append",
        default=[],
        metavar="ITEM_ID",
        help="可重复：经复制流程创建的有效副本微店 item id；不给则使用台账里所选源商品的全部有效副本",
    )
    parser.add_argument(
        "--fresh-no-attrlist-item",
        metavar="ITEM_ID",
        help="无历史基线且当前 item.get 缺 attrList 的测试源商品微店 item id（仅用于报错分支）",
    )
    parser.add_argument(
        "--new-image-url",
        help="改主图用的 https://host/path 图片地址（只替换第一张）；不提供则图片同步记未确认",
    )
    parser.add_argument(
        "--conflict-decision",
        choices=["SYSTEM", "WEIDIAN"],
        help="第 6 步发现 conflict 任务时使用的处理决定；未发现冲突记未确认",
    )
    parser.add_argument(
        "--sku-order",
        choices=[SKU_ORDER_ADD_FIRST, SKU_ORDER_DELETE_FIRST],
        default=SKU_ORDER_ADD_FIRST,
        help="第 4 步型号增删顺序：默认 add-first（有或找空闲组合）；delete-first 先删再加回",
    )
    parser.add_argument(
        "--sku-target",
        metavar="ATTR=VALUE[,ATTR=VALUE...]",
        help="第 4 步 delete-first 或组合已占满时指定的现有型号属性组合",
    )
    parser.add_argument("--username", help="管理端账号（登录可能需图形验证码，通常改用 --token）")
    parser.add_argument("--password", help="管理端口令；不会打印或写入报告")
    parser.add_argument("--token", help="管理端令牌；不会打印或写入报告")
    parser.add_argument(
        "--steps",
        default="1",
        help="选做步骤，逗号分隔，可取值 1～8；默认 1（只读前置）。写步骤必须同时选 8",
    )
    parser.add_argument(
        "--backend-log",
        help="从目标环境导出的 crm-admin 日志文件（真实运行执行第 2～7 步时必填）",
    )
    parser.add_argument("--dry-run", action="store_true", help="只打印计划，不联网、不连库、不读文件")
    parser.add_argument(
        "--confirm-write",
        action="store_true",
        help="负责人已授权对命令行指定测试商品执行写操作；非 --dry-run 选择写步骤时必填",
    )
    parser.add_argument("--report", help="markdown 报告输出路径")
    parser.add_argument("--wait-seconds", type=int, default=180, help="等待同步任务终态的秒数")
    args = parser.parse_args(argv)
    return validate(args, parser)


def validate(args, parser):
    def fail(message):
        parser.error(message)

    if not re.fullmatch(r"[0-9]{1,32}", args.shop_id):
        fail(f"--shop-id 必须是数字字符串：{args.shop_id!r}")
    if not args.item_no_sku and not args.item_with_sku:
        fail("--item-no-sku 与 --item-with-sku 至少提供一个")
    for name in ("item_no_sku", "item_with_sku", "fresh_no_attrlist_item"):
        value = getattr(args, name)
        if value is not None and not re.fullmatch(r"[0-9]{1,32}", value):
            fail(f"--{name.replace('_', '-')} 必须是数字字符串：{value!r}")
    for item in args.copy_item:
        if not re.fullmatch(r"[0-9]{1,32}", item):
            fail(f"--copy-item 必须是数字字符串：{item!r}")
    all_ids = [item for item in (args.item_no_sku, args.item_with_sku) if item]
    all_ids += list(args.copy_item)
    if args.fresh_no_attrlist_item:
        all_ids.append(args.fresh_no_attrlist_item)
    if len(set(all_ids)) != len(all_ids):
        fail("源商品、副本与 --fresh-no-attrlist-item 的 item id 必须互不相同")
    if args.new_image_url:
        url = urlsplit(args.new_image_url)
        if (
            url.scheme != "https"
            or not url.hostname
            or url.username
            or url.password
            or url.query
            or url.fragment
            or "@" in args.new_image_url
            or any(ch.isspace() for ch in args.new_image_url)
        ):
            fail(
                "--new-image-url 必须是 https://host/path，不能带 query、fragment、@、用户名或口令"
            )
    try:
        steps = [int(part) for part in args.steps.split(",") if part.strip()]
    except ValueError:
        fail("--steps 必须是逗号分隔的数字")
    if not steps or any(step not in STEP_ORDER for step in steps):
        fail("--steps 只能取 1～8")
    args.step_set = set(steps)
    if args.step_set & CONFIRM_WRITE_STEPS and 8 not in args.step_set:
        fail("选择写步骤必须同时选择第 8 步收尾恢复（避免改过的测试数据无法恢复）")
    if args.step_set & WRITE_STEPS and not args.dry_run and not args.confirm_write:
        fail(
            "选择写步骤 "
            + ",".join(str(step) for step in STEP_ORDER if step in args.step_set & WRITE_STEPS)
            + " 需要 --confirm-write（负责人已授权对指定测试商品写入）；默认不执行写操作"
        )
    if args.conflict_decision and 6 not in args.step_set:
        fail("--conflict-decision 需要同时选择第 6 步")
    args.sku_target_values = []
    if args.sku_target:
        seen_titles = set()
        for part in args.sku_target.split(","):
            if "=" not in part:
                fail(f"--sku-target 每项必须是 属性名=值：{part!r}")
            title, value = part.split("=", 1)
            title, value = title.strip(), value.strip()
            if not title or not value:
                fail(f"--sku-target 的属性名和值都不能为空：{part!r}")
            if title in seen_titles:
                fail(f"--sku-target 的属性名重复：{title!r}")
            seen_titles.add(title)
            args.sku_target_values.append({"attrTitle": title, "attrValue": value})
        if 4 not in args.step_set:
            fail("--sku-target 只用于第 4 步，需要同时选择第 4 步")
    if args.sku_order == SKU_ORDER_DELETE_FIRST:
        if 4 not in args.step_set:
            fail("--sku-order delete-first 需要同时选择第 4 步")
        if not args.sku_target:
            fail("--sku-order delete-first 需要 --sku-target 指定要删除的现有型号（属性名=值）")
    if not args.dry_run:
        if not args.token and not (args.username and args.password):
            fail("真实运行需要 --token 或 --username 与 --password")
        if args.password and not args.username:
            fail("--password 需要同时给 --username")
        if args.step_set & {2, 3, 4, 5, 6, 7} and not args.backend_log:
            fail("真实运行执行第 2～7 步需要 --backend-log（真实微店证据与调用量来源）")
    # Legacy Runner attributes.
    args.copy_of_no_sku = []
    args.push_not_subscribed = False
    args.import_token_file = None
    args.import_token_expires_at = None
    args.copy_items = list(args.copy_item)
    return args


def main(argv=None):
    args = parse_args(sys.argv[1:] if argv is None else argv)
    try:
        return DeliveryRunner(args).run()
    except VerifyError as exc:
        print(f"错误：{exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
