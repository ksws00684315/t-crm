#!/usr/bin/env python3
"""ADR-041 §9 acceptance driver for task 165 (source-product two-way sync).

The backend and the real Weidian store can only be exercised from a released
environment, so this script is a runbook: it drives the admin API and reads the
sync tables of the preview database, records operation / expectation / actual
value / evidence for each ADR-041 §9 row, and writes a markdown report.

Standard library only. It never prints or stores a token, a password or the
database password.

Safety:
- The only source products it writes to are the item ids given on the command
  line (--item-no-sku and/or --item-with-sku, at least one); giving only one
  runs in single-product mode. Every other item id is read-only.
- Each write is announced as ``WRITE item=<id> op=<...>`` before it is sent.
- A write is marked as attempted before the request leaves: a timeout or a 5xx
  still triggers the restore, because the backend may already have committed.
- Every write step first makes sure the pre-write values of its products are
  recorded. A missing snapshot is read once, read-only; a failed read refuses
  the write instead of guessing.
- --dry-run prints the plan of every step (HTTP method, path, body summary,
  SQL) and sends no request and opens no database connection.
- Steps 9 and 10 use the system edit API to add then delete one existing
  attribute-value combination on --item-with-sku, wait for the sync task,
  and read the Weidian result back through the existing remote-refresh /
  vdian.item.get log channel; step 10 restores the original model count and
  deletes only the model added by step 9 (existing sku_ids stay unchanged;
  a re-added model would receive a new sku_id).
- --import-token-file is an explicit opt-in write to the preview database:
  reads a 0600 token file, encrypts it with TCRM_SECRET_KEY (SecretCipher v1)
  and updates crm_weidian_shop_auth; the token/key are never printed. Dry-run
  does not read the token file. All other SQL stays read-only.
- A failed step stops the run; there is no continue-on-fail switch. When a
  write was attempted, step 8 still runs to restore the system-side values.
- Real (non --dry-run) runs that select any write step require
  --confirm-write: the owner has authorized writes to the listed test items
  only. The default step list includes write steps, so an unconfirmed run is
  refused before any request is sent.
- --dsn must not carry a password (userinfo or query); credentials come from
  PGUSER/PGPASSWORD and only host:port/db is ever printed, logged or reported.
"""

import argparse
import base64
import itertools
import json
import os
import re
import stat
import subprocess
import sys
import time
import unicodedata
import urllib.error
import urllib.request
from datetime import datetime, timezone
from decimal import Decimal, InvalidOperation
from urllib.parse import unquote, urlsplit

STEP_TITLES = {
    1: "回查真实返回",
    2: "更新后非同步字段保留",
    3: "店铺属性参数名",
    4: "上下架",
    5: "库存与型号",
    6: "消息推送",
    7: "调用量",
    8: "收尾恢复",
    9: "系统内新增型号并同步",
    10: "系统内删除型号并同步",
}
# 第 9/10 步的顺序：默认先加后删；delete-first 先删一个基线中已有的型号再加回。
SKU_ORDER_ADD_FIRST = "add-first"
SKU_ORDER_DELETE_FIRST = "delete-first"
DELETE_FIRST_TITLES = {
    9: "系统内删除型号并同步",
    10: "系统内加回删除的型号并同步",
}
WRITE_STEPS = {2, 4, 5, 8, 9, 10}
TERMINAL_TASK = {"completed", "partial_failed", "failed", "conflict"}
TOKEN_HEADER_DEFAULT = "X-Admin-Token"
STEP_ORDER = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10]
# Synchronised fields stored in crm_product_sync_state.remote_snapshot.
SYNC_FIELDS = ["name", "images", "price", "stock", "status", "skus"]
# Raw vdian.item.get fields ADR-041 §9 row 3 asks about; only the log names them.
LOG_FIELDS = [
    "crossedPrice",
    "weight",
    "skus",
    "attrList",
    "cate_ids",
    "itemDeliveryDTOs",
    "itemTemplateInfo",
]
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


class TaskConflict(VerifyError):
    """A sync task entered the conflict state; stop editing until it is resolved."""

    def __init__(self, label, task):
        self.task = task or {}
        self.task_id = self.task.get("id")
        super().__init__(
            f"{label} 同步任务进入冲突状态 status=conflict（冲突任务 id={self.task_id}），"
            "停止该商品后续编辑；需先处理冲突（sync-conflict/resolutions）"
        )


def utcnow():
    return datetime.now(timezone.utc)


def iso(value):
    return value.isoformat(timespec="seconds")


def parse_time(value):
    if not value:
        return None
    try:
        return datetime.fromisoformat(str(value))
    except ValueError:
        return None


def money(value):
    """Normalise a money value to two decimals without float rounding."""
    if value is None:
        return None
    try:
        return format(Decimal(str(value)).quantize(Decimal("0.01")), "f")
    except Exception:
        return str(value)


def id_text(value):
    """DB rows decode ids as int; the product API returns them as str."""
    return None if value is None else str(value)


def same_money(left, right):
    return money(left) == money(right)


def same_rate(left, right):
    """The rate is four decimals; compare the decoded values instead of rounding them."""
    return (None if left in (None, "") else str(left)) == (
        None if right in (None, "") else str(right)
    )


_AES_SBOX = bytes(
    (
        0x63, 0x7C, 0x77, 0x7B, 0xF2, 0x6B, 0x6F, 0xC5, 0x30, 0x01, 0x67, 0x2B, 0xFE, 0xD7, 0xAB, 0x76,
        0xCA, 0x82, 0xC9, 0x7D, 0xFA, 0x59, 0x47, 0xF0, 0xAD, 0xD4, 0xA2, 0xAF, 0x9C, 0xA4, 0x72, 0xC0,
        0xB7, 0xFD, 0x93, 0x26, 0x36, 0x3F, 0xF7, 0xCC, 0x34, 0xA5, 0xE5, 0xF1, 0x71, 0xD8, 0x31, 0x15,
        0x04, 0xC7, 0x23, 0xC3, 0x18, 0x96, 0x05, 0x9A, 0x07, 0x12, 0x80, 0xE2, 0xEB, 0x27, 0xB2, 0x75,
        0x09, 0x83, 0x2C, 0x1A, 0x1B, 0x6E, 0x5A, 0xA0, 0x52, 0x3B, 0xD6, 0xB3, 0x29, 0xE3, 0x2F, 0x84,
        0x53, 0xD1, 0x00, 0xED, 0x20, 0xFC, 0xB1, 0x5B, 0x6A, 0xCB, 0xBE, 0x39, 0x4A, 0x4C, 0x58, 0xCF,
        0xD0, 0xEF, 0xAA, 0xFB, 0x43, 0x4D, 0x33, 0x85, 0x45, 0xF9, 0x02, 0x7F, 0x50, 0x3C, 0x9F, 0xA8,
        0x51, 0xA3, 0x40, 0x8F, 0x92, 0x9D, 0x38, 0xF5, 0xBC, 0xB6, 0xDA, 0x21, 0x10, 0xFF, 0xF3, 0xD2,
        0xCD, 0x0C, 0x13, 0xEC, 0x5F, 0x97, 0x44, 0x17, 0xC4, 0xA7, 0x7E, 0x3D, 0x64, 0x5D, 0x19, 0x73,
        0x60, 0x81, 0x4F, 0xDC, 0x22, 0x2A, 0x90, 0x88, 0x46, 0xEE, 0xB8, 0x14, 0xDE, 0x5E, 0x0B, 0xDB,
        0xE0, 0x32, 0x3A, 0x0A, 0x49, 0x06, 0x24, 0x5C, 0xC2, 0xD3, 0xAC, 0x62, 0x91, 0x95, 0xE4, 0x79,
        0xE7, 0xC8, 0x37, 0x6D, 0x8D, 0xD5, 0x4E, 0xA9, 0x6C, 0x56, 0xF4, 0xEA, 0x65, 0x7A, 0xAE, 0x08,
        0xBA, 0x78, 0x25, 0x2E, 0x1C, 0xA6, 0xB4, 0xC6, 0xE8, 0xDD, 0x74, 0x1F, 0x4B, 0xBD, 0x8B, 0x8A,
        0x70, 0x3E, 0xB5, 0x66, 0x48, 0x03, 0xF6, 0x0E, 0x61, 0x35, 0x57, 0xB9, 0x86, 0xC1, 0x1D, 0x9E,
        0xE1, 0xF8, 0x98, 0x11, 0x69, 0xD9, 0x8E, 0x94, 0x9B, 0x1E, 0x87, 0xE9, 0xCE, 0x55, 0x28, 0xDF,
        0x8C, 0xA1, 0x89, 0x0D, 0xBF, 0xE6, 0x42, 0x68, 0x41, 0x99, 0x2D, 0x0F, 0xB0, 0x54, 0xBB, 0x16,
    )
)


def _aes256_expand_key(key):
    words = [list(key[index : index + 4]) for index in range(0, 32, 4)]
    rcon = 1
    for index in range(8, 60):
        temp = words[index - 1][:]
        if index % 8 == 0:
            temp = [_AES_SBOX[byte] for byte in temp[1:] + temp[:1]]
            temp[0] ^= rcon
            rcon = ((rcon << 1) ^ 0x1B) & 0xFF if rcon & 0x80 else (rcon << 1) & 0xFF
        elif index % 8 == 4:
            temp = [_AES_SBOX[byte] for byte in temp]
        words.append([words[index - 8][pos] ^ temp[pos] for pos in range(4)])
    return words


def _aes256_encrypt_block(key_words, block):
    state = [byte ^ key_words[col][row] for col in range(4) for row, byte in enumerate(block[col * 4 : col * 4 + 4])]
    for round_no in range(1, 15):
        state = [_AES_SBOX[byte] for byte in state]
        shifted = [0] * 16
        for row in range(4):
            for col in range(4):
                shifted[col * 4 + row] = state[((col + row) % 4) * 4 + row]
        state = shifted
        if round_no != 14:
            mixed = [0] * 16
            for col in range(4):
                a = state[col * 4 : col * 4 + 4]
                doubled = [
                    ((value << 1) ^ (0x1B if value & 0x80 else 0)) & 0xFF for value in a
                ]
                mixed[col * 4] = (doubled[0] ^ doubled[1] ^ a[1] ^ a[2] ^ a[3]) & 0xFF
                mixed[col * 4 + 1] = (a[0] ^ doubled[1] ^ doubled[2] ^ a[2] ^ a[3]) & 0xFF
                mixed[col * 4 + 2] = (a[0] ^ a[1] ^ doubled[2] ^ doubled[3] ^ a[3]) & 0xFF
                mixed[col * 4 + 3] = (doubled[0] ^ a[0] ^ a[1] ^ a[2] ^ doubled[3]) & 0xFF
            state = mixed
        for col in range(4):
            for row in range(4):
                state[col * 4 + row] ^= key_words[round_no * 4 + col][row]
    return bytes(state)


def _gf128_mul(left, right):
    result = 0
    value = right
    for bit in range(128):
        if left & (1 << (127 - bit)):
            result ^= value
        value = (value >> 1) ^ (0xE1000000000000000000000000000000 if value & 1 else 0)
    return result


def _aes256_gcm_encrypt(key, nonce, plaintext):
    key_words = _aes256_expand_key(key)
    hash_key = int.from_bytes(_aes256_encrypt_block(key_words, bytes(16)), "big")
    ciphertext = bytearray()
    counter = 2
    for offset in range(0, len(plaintext), 16):
        block = plaintext[offset : offset + 16]
        counter_block = nonce + (counter & 0xFFFFFFFF).to_bytes(4, "big")
        stream = _aes256_encrypt_block(key_words, counter_block)
        ciphertext.extend(left ^ right for left, right in zip(block, stream))
        counter = (counter + 1) & 0xFFFFFFFF
    auth = 0
    for offset in range(0, len(ciphertext), 16):
        block = bytes(ciphertext[offset : offset + 16]).ljust(16, b"\x00")
        auth = _gf128_mul(auth ^ int.from_bytes(block, "big"), hash_key)
    lengths = (0).to_bytes(8, "big") + (len(ciphertext) * 8).to_bytes(8, "big")
    auth = _gf128_mul(auth ^ int.from_bytes(lengths, "big"), hash_key)
    j0 = nonce + b"\x00\x00\x00\x01"
    mask = _aes256_encrypt_block(key_words, j0)
    tag = bytes(left ^ right for left, right in zip(mask, auth.to_bytes(16, "big")))
    return bytes(ciphertext) + tag


def encrypt_secret(encoded_key, plaintext, nonce=None):
    """SecretCipher v1: v1:Base64(nonce || ciphertext || tag), AES-256-GCM."""
    try:
        key = base64.b64decode(encoded_key, validate=True)
    except Exception as exc:
        raise VerifyError("TCRM_SECRET_KEY 不是有效的 Base64") from exc
    if len(key) != 32:
        raise VerifyError("TCRM_SECRET_KEY 必须编码 32 字节")
    chosen = os.urandom(12) if nonce is None else nonce
    if len(chosen) != 12:
        raise VerifyError("GCM nonce 必须是 12 字节")
    packed = chosen + _aes256_gcm_encrypt(key, chosen, plaintext.encode("utf-8"))
    return "v1:" + base64.b64encode(packed).decode("ascii")


URI_ERROR = (
    "--dsn 只接受标准 URI（postgresql://host:port/db）；"
    "key=value 写法无法把密码移出 argv，拒绝执行"
)
CREDENTIAL_ERROR = (
    "--dsn 不能包含口令，请用 PGUSER/PGPASSWORD/PGHOST/PGPORT/PGDATABASE 环境变量"
)


def query_keys(query):
    """Lower-cased, URL-decoded keys of a URI query string."""
    keys = []
    for part in query.split("&"):
        if part:
            keys.append(unquote(part.split("=", 1)[0]).strip().lower())
    return keys


def psql_target(dsn):
    """Turn a credential-free libpq URI into a psql target and a host:port/db label.

    A DSN that carries a password (userinfo or query) or that has more than one
    literal '@' is refused; the message never echoes the value. Usernames are moved
    to PGUSER, and the password, if any, can only come from the caller's PGPASSWORD.
    """
    scheme, separator, remainder = dsn.partition("://")
    if not separator or scheme not in ("postgresql", "postgres"):
        raise VerifyError(URI_ERROR)
    if remainder.count("@") > 1:
        raise VerifyError(CREDENTIAL_ERROR)
    userinfo = ""
    if "@" in remainder:
        userinfo, remainder = remainder.split("@", 1)
        if ":" in unquote(userinfo):
            raise VerifyError(CREDENTIAL_ERROR)
    host_and_db, _, query = remainder.partition("?")
    if query and any("password" in key for key in query_keys(query)):
        raise VerifyError(CREDENTIAL_ERROR)
    hostport, slash, database = host_and_db.partition("/")
    if not slash or not hostport or not database or "/" in database:
        raise VerifyError(URI_ERROR)
    env = dict(os.environ)
    user = unquote(userinfo)
    if user:
        env["PGUSER"] = user
    target = f"postgresql://{hostport}/{database}"
    if query:
        target += "?" + query
    # Only host:port/db is ever printed, logged or put in the report.
    return target, env, f"{hostport}/{database}"


class Db:
    """psql access. ``:name`` is raw substitution, ``:'name'`` quotes.

    Queries are read-only; only the explicit token import uses :meth:`update`.
    """

    def __init__(self, dsn, dry_run):
        self.dry_run = dry_run
        self.target, self.env, self.masked = psql_target(dsn)
        self.queries = 0
        self.writes = 0

    def _redact(self, text):
        # libpq may echo the connection target; only host:port/db is shown.
        return text.replace(self.target, self.masked)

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
            raise VerifyError("psql 失败：" + self._redact(done.stderr.strip())[:400])
        self.queries += 1
        return done.stdout.strip()

    def text(self, sql, **params):
        return self._run(sql, params)
    def update(self, sql, **params):
        """Only called by the explicit --import-token-file path; never in dry-run."""
        if self.dry_run:
            raise VerifyError("dry-run 不执行 SQL")
        command = ["psql", self.target, "-X", "-A", "-t", "-v", "ON_ERROR_STOP=1"]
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
            raise VerifyError("psql 写库失败：" + self._redact(done.stderr.strip())[:400])
        self.writes += 1
        return done.stdout.strip()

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
        except TimeoutError as exc:
            raise VerifyError(f"{method} {path} 超时（120s）：{exc}") from exc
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
        self.no_sku_item = args.item_no_sku
        self.sku_item = args.item_with_sku
        # Step 2 edits the no-sku product when present, otherwise the only product given.
        self.step2_item = args.item_no_sku or args.item_with_sku
        self.item_list = [
            item for item in (args.item_no_sku, args.item_with_sku) if item
        ]
        self.read_only_items = set(args.copy_of_no_sku)
        self.applied = False
        self.applied_items = set()
        self.first_write_at = None
        self.recorded_steps = set()
        self.refresh_calls = 0
        self.step9_info = None
        self.sku_order = args.sku_order
        self.step_titles = dict(STEP_TITLES)
        if self.sku_order == SKU_ORDER_DELETE_FIRST:
            self.step_titles.update(DELETE_FIRST_TITLES)
        self.started_at = utcnow()

    # ---------------------------------------------------------------- guards
    def guard_write(self, item, op):
        if item not in self.item_list:
            raise VerifyError(f"拒绝写非指定商品 item={item}")
        print(f"WRITE item={item} op={op}")

    def pid_of(self, item):
        if item not in self.pid:
            raise VerifyError(f"商品 {item} 未解析到系统 ID")
        return self.pid[item]

    def import_token(self):
        path = self.args.import_token_file
        try:
            info = os.stat(path)
        except OSError as exc:
            raise VerifyError(f"读不到 --import-token-file：{exc.strerror or '文件不可访问'}") from exc
        if stat.S_IMODE(info.st_mode) != 0o600:
            raise VerifyError("--import-token-file 必须是权限 0600 的文件")
        try:
            with open(path, encoding="utf-8") as handle:
                token = handle.read().strip()
        except OSError as exc:
            raise VerifyError(f"读不到 --import-token-file：{exc.strerror or '文件不可访问'}") from exc
        if not token or any(char.isspace() for char in token):
            raise VerifyError("--import-token-file 必须只包含一个明文 access_token")
        encoded_key = os.environ.get("TCRM_SECRET_KEY")
        if not encoded_key:
            raise VerifyError(
                "--import-token-file 需要环境变量 TCRM_SECRET_KEY（预览密钥，Base64 32 字节）"
            )
        cipher = encrypt_secret(encoded_key, token)
        sql = (
            "UPDATE crm_weidian_shop_auth a"
            " SET access_token_cipher = :'cipher', status = 'AUTHORIZED',"
            " last_error = NULL, update_time = now()"
        )
        params = {"cipher": cipher, "shop": self.args.shop_id}
        if self.args.import_token_expires_at:
            sql += ", access_expires_at = :'expires'::timestamptz"
            params["expires"] = self.args.import_token_expires_at
        sql += (
            " WHERE a.shop_id = ("
            " SELECT s.id FROM crm_shop s"
            " WHERE s.weidian_shop_id = :'shop' AND s.is_deleted = false"
            ") AND a.is_deleted = false RETURNING a.id"
        )
        updated = self.db.update(sql, **params)
        if not updated:
            raise VerifyError(
                f"预览库里找不到店铺 {self.args.shop_id} 的 crm_weidian_shop_auth 行，未写入 token"
            )
        print(
            f"[token导入] 已用 TCRM_SECRET_KEY 加密并写入店铺 {self.args.shop_id} 的 token 密文"
            + ("（同时更新 access_expires_at）" if self.args.import_token_expires_at else "")
        )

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

    def active_task(self, product_id):
        return self.db.one(
            "select coalesce(json_agg(t), '[]')::text from ("
            " select id, status from crm_product_sync_task"
            "  where product_id = :product and status in ('pending', 'processing')"
            "  order by id limit 1) t",
            product=product_id,
        )

    def wait_active_tasks_finish(self, product_id, label):
        deadline = time.monotonic() + self.args.wait_seconds
        while True:
            active = self.active_task(product_id)
            if not active:
                return
            if time.monotonic() > deadline:
                raise VerifyError(
                    f"{label} 前有未结束的同步任务（task={active.get('id')} "
                    f"status={active.get('status')}），等待 {self.args.wait_seconds}s 后放弃"
                )
            time.sleep(5)

    def item_for_product(self, product_id):
        for item, pid in self.pid.items():
            if pid == product_id:
                return item
        return None

    def current_conflict_task(self, product_id):
        """Return the conflict task when sync state (or a missing state) shows a conflict."""
        item = self.item_for_product(product_id)
        row = (self.product_row(item) if item else None) or {}
        sync_status = str(row.get("sync_status") or "")
        latest = self.task(product_id)
        if sync_status == "CONFLICT":
            if latest and latest.get("status") == "conflict":
                return latest
            return {"id": row.get("last_task_id"), "status": "conflict"}
        # A conflict task left behind by a resolved conflict is stale once sync_status moved on.
        if not sync_status and latest and latest.get("status") == "conflict":
            return latest
        return None

    def wait_task(self, product_id, since_id, label):
        conflict = self.current_conflict_task(product_id)
        if conflict:
            raise TaskConflict(label, conflict)
        deadline = time.monotonic() + self.args.wait_seconds
        while True:
            row = self.task(product_id)
            if row and row["id"] > since_id and row["status"] in TERMINAL_TASK:
                if row["status"] == "conflict":
                    raise TaskConflict(label, row)
                return row
            if time.monotonic() > deadline:
                last = row or {"id": None, "status": "无任务"}
                if str(last.get("status")) == "conflict":
                    raise TaskConflict(label, last)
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

    def remember_original(self, item, detail, source):
        original = self.original_from(detail)
        original["source"] = source
        self.originals[item] = original

    def ensure_originals(self, item):
        """A write step must know the pre-write values; a failed read refuses the write."""
        if item in self.originals:
            return
        detail = self.get_detail(self.pid_of(item))
        self.remember_original(item, detail, "写前只读补记")
        print(f"[前置] item={item} 没有原值快照，已只读补记当前值（失败恢复用）")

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
            outgoing = []
            for sku in skus:
                if sku.get("id") is not None:
                    outgoing.append(
                        {"id": sku["id"], "price": sku["price"], "stock": sku["stock"]}
                    )
                else:
                    outgoing.append(
                        {
                            "attrValues": [
                                {
                                    "attrTitle": attr.get("attrTitle"),
                                    "attrValue": attr.get("attrValue"),
                                }
                                for attr in (sku.get("attrValues") or [])
                            ],
                            "price": sku["price"],
                            "stock": sku["stock"],
                        }
                    )
            body["skus"] = outgoing
        else:
            body["stock"] = overrides.get("stock", detail.get("stock"))
        if overrides.get("rate") is not None:
            body["rate"] = overrides["rate"]
        return body

    def mark_write_started(self, item):
        # Marked before the request leaves: a timeout or a 5xx may still have committed it.
        self.applied = True
        self.applied_items.add(item)
        if self.first_write_at is None:
            self.first_write_at = utcnow()

    def send_edit(self, item, detail, label, **overrides):
        self.guard_write(item, f"PUT /admin-api/product/products/{detail['id']} {label}")
        body = self.edit_body(detail, **overrides)
        self.mark_write_started(item)
        self.api.put(f"/admin-api/product/products/{detail['id']}", body)
        return body

    def send_status(self, item, detail, status):
        self.guard_write(
            item, f"PUT /admin-api/product/products/{detail['id']}/status status={status}"
        )
        self.mark_write_started(item)
        self.api.put(f"/admin-api/product/products/{detail['id']}/status", {"status": status})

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
                snap_by_key = {id_text(entry.get("attrKey")): entry for entry in snap_skus}
                system_by_key = {id_text(entry.get("attr_key")): entry for entry in sku_rows}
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

    def log_line(self, item):
        pattern = f"Weidian vdian.item.get item={item} "
        found = None
        for line in self.log_lines():
            if pattern in line:
                found = line.rstrip("\n")
        return found

    def read_log_field_names(self, item):
        found = self.log_line(item)
        if not found:
            return None
        match = re.search(r"fields=(\[.*?\])\s+skus=", found)
        if not match:
            return None
        return [
            token.strip().strip("'\"")
            for token in match.group(1).strip("[]").split(",")
            if token.strip()
        ]

    @staticmethod
    def split_list_entries(text):
        """Split '[a, [b, c]]' style entries of one Java list at the top level."""
        entries, depth, current = [], 0, []
        for char in text:
            if char == "[":
                depth += 1
                current.append(char)
            elif char == "]":
                if depth == 0:
                    break
                depth -= 1
                current.append(char)
            elif char == "," and depth == 0:
                entries.append("".join(current))
                current = []
            else:
                current.append(char)
        if current:
            entries.append("".join(current))
        return entries

    def read_log_skus(self, item):
        """Parse ``skus=[900:[1, 2], ...]`` of the last vdian.item.get log line."""
        found = self.log_line(item)
        if not found:
            return None
        marker = "skus=["
        index = found.find(marker)
        if index < 0:
            return None
        text = found[index + len(marker) :]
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

    def update_request_log_line(self):
        found = None
        for line in self.log_lines():
            if "vdian.item.update" in line:
                found = line.rstrip("\n")
        return found

    # ------------------------------------------------------------- lifecycle
    def run(self):
        print(f"微店同步验收（任务 165） 后端={self.args.base_url} 店铺={self.args.shop_id}")
        if self.no_sku_item and self.sku_item:
            print(f"商品：无型号 item={self.no_sku_item} 有型号 item={self.sku_item}")
        elif self.no_sku_item:
            print(f"商品：无型号 item={self.no_sku_item}（未提供有型号商品）")
        else:
            print(f"商品：有型号 item={self.sku_item}（未提供无型号商品）")
        if self.args.copy_of_no_sku:
            print("只读参考副本：" + " ".join(self.args.copy_of_no_sku))
        print("步骤：" + ",".join(str(step) for step in STEP_ORDER if step in self.steps))
        if self.args.dry_run:
            return self.print_plan()
        self.authenticate()
        self.resolve_products()
        if self.args.import_token_file:
            self.import_token()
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
            i1=self.item_list[0],
            i2=self.item_list[-1],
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

    def write_items_for(self, step):
        if step == 2:
            return [self.step2_item]
        if step in (4, 5):
            return list(self.item_list)
        if step in (9, 10):
            return [self.sku_item] if self.sku_item else []
        return []

    def prepare_write(self, step):
        for item in self.write_items_for(step):
            self.ensure_originals(item)

    def fail_step(self, step, message):
        self.recorded_steps.add(step)
        self.results.append(
            self.result(step, self.expected_of(step), f"失败：{message}", "FAIL", [message])
        )
        print(f"第 {step} 步失败：{message}")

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
                scope = self.write_items_for(step) or list(self.item_list)
                print(f"[第 {step} 步] 写入步骤：只对 {', '.join(scope)} 操作")
            try:
                self.prepare_write(step)
                self.run_step(step)
            except VerifyError as exc:
                self.fail_step(step, f"第 {step} 步：{exc}")
                if stopped_at is None:
                    stopped_at = step
                    self.auto_restore(step)
            except Exception as exc:  # a step must never end the run with a traceback
                self.fail_step(step, f"第 {step} 步内部错误 {type(exc).__name__}：{exc}")
                if stopped_at is None:
                    stopped_at = step
                    self.auto_restore(step)
        return self.finish(stopped_at)

    def auto_restore(self, failed_step):
        if failed_step == 8 or not self.applied:
            return
        if not self.originals:
            print("警告：已尝试写入但没有原值快照，无法自动恢复；请人工核对两个测试商品")
            return
        print("检测到已经尝试过写入，自动执行第 8 步恢复系统侧原值")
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
                    8, self.expected_of(8), f"自动恢复内部错误 {type(exc).__name__}：{exc}", "FAIL", [str(exc)]
                )
            )

    def run_step(self, step):
        handler = getattr(self, f"step{step}")
        handler()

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

    def mark_skip(self, step, reason, detail):
        self.recorded_steps.add(step)
        self.results.append(self.result(step, reason, detail, "SKIP", [detail]))

    def record(self, step, expected, actual, status, evidence):
        self.recorded_steps.add(step)
        self.results.append(self.result(step, expected, actual, status, evidence))
        print(f"[第 {step} 步] {status}：{actual}")

    def expected_of(self, step):
        if self.sku_order == SKU_ORDER_DELETE_FIRST:
            return {
                9: "经系统接口删除 --sku-target 指定的现有型号，同步任务源商品与副本成功，微店型号数 -1，"
                "删除后快照保留 attrList 且其余型号带属性名，记录旧 sku_id",
                10: "经同一接口按第 9 步的属性顺序、价格、库存加回该型号，同步任务成功，微店型号数回到原值，"
                "其余型号不变，记录新 sku_id",
            }[step]
        return {
            1: "回查成功，快照含字段且每个型号有 skuId，系统字段与快照一致；缺字段或缺日志即未确认",
            2: "改名与改主图分别同步成功，系统其它字段不变，非同步字段清单给出",
            3: "店铺属性参数名只能给线索；往返一致要有证据，否则未确认",
            4: "下架再上架各同步成功，系统状态与任务明细一致",
            5: "系统侧改库存与型号价格/库存成功；微店侧型号结构与副本 skuId 需人工/第二轮；单商品模式型号子步骤不适用",
            6: "连续保存只处理一次、回声不建任务两条判据都有证据",
            7: "写调用、回查调用与脚本自身请求分开计数并合计",
            8: "第 2/4/5 步改过的系统字段（含 images）恢复为原值",
            9: "系统内新增一个现有属性值组合的型号，同步任务源商品与副本成功，微店型号数 +1 且属性/价格/库存一致",
            10: "删除第 9 步新增型号，同步任务源商品与副本成功，微店型号数回到原值且原有型号不变",
        }[step]

    # ---------------------------------------------------------------- step 1
    def step1(self):
        evidence = []
        failures = []
        unverified = []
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
            self.remember_original(item, detail, "第 1 步回查后")
            snapshot = row.get("remote_snapshot") or {}
            sku_rows = self.sku_rows(product_id)
            log_fields = self.read_log_field_names(item)
            log_skus = self.read_log_skus(item)
            # Any required field missing from the baseline makes this row unconfirmed,
            # even when the log proves Weidian returned it.
            required = ["name", "images", "price", "status", "skus"]
            if not sku_rows:
                required.append("stock")
            missing_required = [key for key in required if key not in snapshot]
            if missing_required:
                readable = [key for key in missing_required if log_fields and key in log_fields]
                hint = f"（日志可读：{readable}）" if readable else ""
                unverified.append(
                    f"item={item} 快照缺必需字段 {missing_required}{hint}，该行记未确认"
                )
            present, missing = self.snapshot_gaps(snapshot, SYNC_FIELDS)
            compared, all_checks = self.compare_system_vs_snapshot(row, sku_rows)
            bad = [check for check in compared if not check[3]]
            if bad:
                failures.append(f"item={item} 系统字段与快照不一致：{bad}")
            if not snapshot:
                failures.append(f"item={item} 回查后 remote_snapshot 为空，无法形成基线")
            if log_fields is None:
                log_note = "未提供 --backend-log：字段名与型号 id 未核对"
                unverified.append(
                    f"item={item} 没有回查日志（--backend-log），§9 第 3 行的字段与型号 id 未核对"
                )
            else:
                found = [name for name in LOG_FIELDS if name in log_fields]
                absent = [name for name in LOG_FIELDS if name not in log_fields]
                log_note = f"回查日志字段：有 {found}；缺 {absent}；全部字段 {log_fields}"
                if absent:
                    unverified.append(
                        f"item={item} 微店回查未返回 {absent}（第 3 行：读不到，不能回传）"
                    )
                if "skus" in log_fields and log_skus is None:
                    unverified.append(
                        f"item={item} 回查日志里的 skus 无法解析，型号 skuId/attrIds 未核对"
                    )
            if log_skus is None:
                if sku_rows:
                    unverified.append(
                        f"item={item} 有 {len(sku_rows)} 个系统型号，但没有日志，型号 skuId/attrIds 未核对"
                    )
            else:
                if any(entry["id"] is None for entry in log_skus):
                    failures.append(f"item={item} 回查日志里有型号没有 skuId：{log_skus}")
                if len(log_skus) != len(sku_rows):
                    failures.append(
                        f"item={item} 日志型号数 {len(log_skus)} 与系统型号行 {len(sku_rows)} 不一致"
                    )
                if "skus" in snapshot and len(snapshot.get("skus") or []) != len(log_skus):
                    failures.append(
                        f"item={item} 快照型号数 {len(snapshot.get('skus') or [])} "
                        f"与日志型号数 {len(log_skus)} 不一致"
                    )
                evidence.append(
                    f"  item={item} 型号 skuId:attrIds = "
                    + (
                        " ".join(
                            f"{entry['id']}:{entry['attrIds']}" for entry in log_skus
                        )
                        or "无"
                    )
                )
            if log_fields is not None and not sku_rows and "stock" not in log_fields:
                unverified.append(f"item={item} 微店回查未返回 stock（无型号商品的库存读不到）")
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
        if unverified:
            evidence.append("未确认原因：" + "；".join(unverified))
            self.record(
                1,
                self.expected_of(1),
                "快照与系统字段一致，但存在未确认项（见证据）：缺字段或没有日志证据",
                "UNVERIFIED",
                evidence,
            )
            return
        self.record(
            1,
            self.expected_of(1),
            f"{len(self.item_list)} 个商品回查任务完成，快照与系统字段一致，"
            "日志字段与型号 skuId 齐全",
            "PASS",
            evidence,
        )

    # ---------------------------------------------------------------- step 2
    def step2(self):
        item = self.step2_item
        original = self.originals[item]
        product_id = self.pid_of(item)
        detail = self.get_detail(product_id)
        if self.no_sku_item and detail.get("skus"):
            raise VerifyError(f"item={item} 是无型号测试商品，但系统里已有型号，请换商品")
        if not detail.get("images"):
            if self.args.new_image_url:
                raise VerifyError(
                    f"item={item} 当前 images 为空且给了 --new-image-url："
                    "改主图后无法恢复为空（编辑接口要求 images 非空），拒绝执行"
                )
            raise VerifyError(f"item={item} 没有图片，编辑接口要求 images 非空")
        if self.args.new_image_url and self.args.new_image_url in detail["images"]:
            raise VerifyError(
                f"item={item} 的图片列表已包含 --new-image-url 指定的地址，"
                "换一张，避免重复主图"
            )
        if detail.get("revision") is None:
            raise VerifyError(f"item={item} 没有同步基线（revision 为空），请先执行第 1 步")
        new_name = (original["name"] or "") + " [T165]"
        if new_name == original["name"]:
            raise VerifyError("新名称与原名相同，无法验证更新")
        name_images = list(detail.get("images") or [])
        since = self.latest_task_id(product_id)
        body = self.send_edit(item, detail, "只改 name", name=new_name, images=name_images)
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
        evidence.append("  微店侧：负责人肉眼核对上述字段与主图是否还在源商品与副本上")
        if problems:
            raise VerifyError("；".join(problems))
        image_reason = self.step2_image(item, product_id, after, evidence)
        unverified = [image_reason] if image_reason else []
        if unverified:
            evidence.append("未确认原因：" + "；".join(unverified))
        self.record(
            2,
            self.expected_of(2),
            "名称推送成功，其余同步字段未变；"
            + ("主图子步骤未确认" if unverified else "主图子步骤完成并回查一致")
            + "；非同步字段待负责人肉眼核对",
            "UNVERIFIED" if unverified else "PASS",
            evidence,
        )

    def step2_image(self, item, product_id, detail, evidence):
        """Change the main image and read it back; return an unverified reason or None."""
        url = self.args.new_image_url
        if not url:
            evidence.append("主图子步骤：跳过（未提供 --new-image-url），记未确认")
            return "未提供 --new-image-url，主图子步骤未验证"
        old = list(detail.get("images") or [])
        target = [url] + old[1:]
        if target != old:
            since = self.latest_task_id(product_id)
            self.send_edit(item, detail, f"主图 -> {url}", images=target)
            task = self.wait_task(product_id, since, f"改主图 item={item}")
            items = self.task_items(task["id"])
            after = self.get_detail(product_id)
            problems = []
            if list(after.get("images") or []) != target:
                problems.append(f"系统图片是 {after.get('images')}，期望 {target}")
            if task.get("status") != "completed":
                problems.append(f"主图任务状态 {task.get('status')}")
            if not self.all_items_success(items):
                problems.append("主图任务明细没有全部成功：" + self.task_summary(task, items))
            evidence.append(
                f"主图子步骤：第一张 {old[0] if old else '无'} -> {url}，"
                f"其余图片保留；images={target}"
            )
            evidence.append("  " + self.task_summary(task, items))
            for line in self.item_evidence(items):
                evidence.append("  " + line)
            if problems:
                raise VerifyError("；".join(problems))
        else:
            evidence.append(f"主图子步骤：新列表与旧列表相同（{target}），跳过写入，直接回查")
        # The refresh is synchronous: the snapshot is committed before the response. It creates
        # a push-back task only when the read differs from the system.
        since = self.latest_task_id(product_id)
        self.api.post(f"/admin-api/product/products/{product_id}/remote-refreshes")
        self.refresh_calls += 1
        latest = self.task(product_id)
        if latest and latest["id"] > since:
            refresh = self.wait_task(product_id, since, f"主图回查 item={item}")
            refresh_items = self.task_items(refresh["id"])
            evidence.append("  主图回查：" + self.task_summary(refresh, refresh_items))
            if refresh.get("status") != "completed" or not self.all_items_success(
                refresh_items
            ):
                evidence.append("  主图回查任务未完成，微店侧未确认")
                return "主图回查任务未完成"
        snapshot = (self.product_row(item) or {}).get("remote_snapshot") or {}
        snapshot_images = list(snapshot.get("images") or [])
        if not snapshot_images:
            evidence.append("  回查快照没有 images，微店侧未确认")
            return "回查快照缺 images"
        if snapshot_images != target:
            evidence.append(f"  回查快照 images={snapshot_images}，与期望 {target} 不一致")
            raise VerifyError(
                f"item={item} 回查快照 images={snapshot_images}，"
                f"与刚推送的 {target} 不一致"
            )
        evidence.append("  回查快照 images 与新主图一致；微店侧仍需负责人肉眼核对")
        return None

    # ---------------------------------------------------------------- step 3
    def step3(self):
        item = self.step2_item
        evidence = []
        fields = self.read_log_field_names(item)
        if fields is None:
            self.record(
                3,
                self.expected_of(3),
                "没有回查日志（--backend-log），店铺属性参数名未确认；需人工或第二轮验证",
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
            "回传请求体日志："
            + ("有 vdian.item.update 行" if update_line else "没有（后端不记录请求体）")
            + (f"，参数名 {sent_name}" if sent_name else "")
        )
        if read_name and sent_name and read_name != sent_name:
            raise VerifyError(
                f"item={item} 回查参数名 {read_name} 与回传参数名 {sent_name} 不一致"
            )
        if not read_name:
            evidence.append("回查没有店铺属性字段：读不到，也就无法判断回传是否生效")
        if not sent_name:
            evidence.append("没有回传请求体证据：后端不记录请求体，脚本无法证明往返一致")
        evidence.append(
            "结论边界：参数名不能证明值往返一致；快照不含店铺属性，"
            "需人工在微店后台核对这两个测试商品的店铺属性是否保留，必要时第二轮验证"
        )
        self.record(
            3,
            self.expected_of(3),
            "参数名证据"
            + (f"（回查={read_name or '无'}，回传={sent_name or '无'}）" if read_name or sent_name else "缺失")
            + "不能证明往返一致；需人工/第二轮，未确认",
            "UNVERIFIED",
            evidence,
        )

    # ---------------------------------------------------------------- step 4
    def step4(self):
        evidence = []
        for item in self.item_list:
            product_id = self.pid_of(item)
            detail = self.get_detail(product_id)
            current = detail.get("status")
            if current not in (0, 1):
                raise VerifyError(
                    f"item={item} 系统状态是 {current}，不是 0/1；先运行第 1 步刷新再试"
                )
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
        self.record(
            4,
            self.expected_of(4),
            f"{len(self.item_list)} 个商品各下架与上架一次，明细全部成功",
            "PASS",
            evidence,
        )

    # ---------------------------------------------------------------- step 5
    def step5(self):
        evidence = []
        unverified = []
        if self.no_sku_item:
            item = self.no_sku_item
            product_id = self.pid_of(item)
            detail = self.get_detail(product_id)
            if detail.get("skus"):
                raise VerifyError(f"item={item} 已有型号，与「无型号测试商品」不符")
            base_stock = detail.get("stock")
            if base_stock is None:
                raise VerifyError(f"item={item} 系统库存为空；先运行第 1 步刷新再试第 5 步")
            new_stock = int(base_stock) + 1
            since = self.latest_task_id(product_id)
            self.send_edit(item, detail, f"库存 {base_stock} -> {new_stock}", stock=new_stock)
            task = self.wait_task(product_id, since, f"改库存 item={item}")
            items = self.task_items(task["id"])
            after = self.get_detail(product_id)
            if after.get("stock") != new_stock:
                raise VerifyError(f"item={item} 库存是 {after.get('stock')}，期望 {new_stock}")
            if not self.all_items_success(items):
                raise VerifyError(
                    f"item={item} 库存明细未全部成功：{self.task_summary(task, items)}"
                )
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
        else:
            evidence.append("无型号子步骤：不适用（未提供无型号商品）")

        if not self.sku_item:
            evidence.append("型号子步骤：不适用（未提供有型号商品）")
            evidence.append("微店侧：负责人肉眼核对库存是否已同步到微店")
            actual = (
                "无型号商品库存推送成功；型号子步骤不适用（未提供有型号商品）；微店侧需人工核对"
                if self.no_sku_item
                else "没有可执行的库存或型号子步骤；微店侧需人工核对"
            )
            self.record(5, self.expected_of(5), actual, "UNVERIFIED", evidence)
            return

        item = self.sku_item
        product_id = self.pid_of(item)
        detail = self.get_detail(product_id)
        skus = detail.get("skus") or []
        if not skus:
            raise VerifyError(f"item={item} 没有型号，与「有型号测试商品」不符")
        for sku in skus:
            if sku.get("price") is None or sku.get("stock") is None:
                raise VerifyError(
                    f"item={item} 型号 id={sku.get('id')} 的价格或库存为空"
                    f"（price={sku.get('price')} stock={sku.get('stock')}）；"
                    "先运行第 1 步刷新，仍为空则按缺陷记录"
                )
        target = skus[0]
        try:
            new_price = money(Decimal(str(target["price"])) + Decimal("0.01"))
        except InvalidOperation as exc:
            raise VerifyError(
                f"item={item} 型号 id={target.get('id')} 的价格无法解析：{target.get('price')!r}"
            ) from exc
        sku_new_stock = int(target["stock"]) + 1
        target_id = id_text(target["id"])
        edited = []
        for sku in skus:
            is_target = id_text(sku["id"]) == target_id
            price = new_price if is_target else sku["price"]
            stock = sku_new_stock if is_target else sku["stock"]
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
            id_text(entry["id"]): entry for entry in self.sku_rows(product_id)
        }
        stored = after_skus.get(target_id)
        if not stored:
            raise VerifyError(f"item={item} 型号 {target_id} 在系统里找不到")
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
        log_skus = self.read_log_skus(item)
        if log_skus:
            if any(entry["id"] is None for entry in log_skus):
                raise VerifyError(
                    f"item={item} 回查日志里有型号没有 skuId：{log_skus}；"
                    "ADR-041 §9 第 4 行无法确认"
                )
            evidence.append(
                "  源商品型号 skuId:attrIds = "
                + " ".join(f"{entry['id']}:{entry['attrIds']}" for entry in log_skus)
            )
        else:
            unverified.append(
                f"item={item} 源商品型号 skuId/attrIds 未核对（缺 --backend-log 或日志行）"
            )
        remarks = [
            line for line in self.item_evidence(items) if "remark=" in line or "error=" in line
        ]
        if remarks:
            evidence.append("  明细备注/失败原因：" + " | ".join(remarks))
            unverified.append("明细备注或失败原因里有型号相关说明，需人工判读")
        evidence.append(
            "  微店侧型号结构（需人工在微店后台操作，脚本不做）：给源商品新增一个型号，"
            "等同步后在系统内改价触发推送，确认副本出现该型号；再删一个型号，确认副本也没有"
        )
        unverified.append(
            "副本侧每个型号的 skuId/attrIds 不在任务明细或日志里，无法由脚本证明；"
            "需人工在微店后台核对或第二轮验证"
        )
        evidence.append("未确认原因：" + "；".join(unverified))
        actual = "系统侧通过；微店侧型号结构与副本 skuId 需人工/第二轮，未确认"
        if not self.no_sku_item:
            actual = (
                "型号价格/库存推送成功；无型号子步骤不适用（未提供无型号商品）；"
                "微店侧型号结构与副本 skuId 需人工/第二轮，未确认"
            )
        self.record(5, self.expected_of(5), actual, "UNVERIFIED", evidence)

    # ---------------------------------------------------------------- step 6
    def step6(self):
        if self.args.push_not_subscribed:
            self.record(
                6,
                self.expected_of(6),
                "负责人确认推送未订阅：第 6 步固定未确认",
                "UNVERIFIED",
                [
                    "--push-not-subscribed：负责人确认本次推送未订阅，"
                    "第 6 步不按收件箱证据判读"
                ],
            )
            return
        rows = self.db.rows(
            "select coalesce(json_agg(t), '[]')::text from ("
            " select seq, msg_type, change_type, status, result_reason, received_at,"
            "        task_id, item_id, attempts, error_message"
            "   from crm_weidian_push_inbox"
            "  where weidian_shop_id = :'shop' and item_id in (:'i1', :'i2')"
            "  order by id) t",
            shop=self.args.shop_id,
            i1=self.item_list[0],
            i2=self.item_list[-1],
        )
        item_ids = "', '".join(self.item_list)
        evidence = [
            "SELECT seq, msg_type, change_type, status, result_reason, received_at"
            " FROM crm_weidian_push_inbox"
            f" WHERE weidian_shop_id = '{self.args.shop_id}'"
            f" AND item_id IN ('{item_ids}') ORDER BY id"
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
        evidence.append(f"合计 {len(rows)} 条")
        unverified = []
        dedupe_ok = []
        for item in self.item_list:
            item_rows = [row for row in rows if str(row.get("item_id")) == str(item)]
            edits = [row for row in item_rows if row.get("change_type") == 2]
            superseded = [row for row in edits if row.get("result_reason") == "SUPERSEDED"]
            done = [row for row in edits if row.get("status") == "done"]
            if len(edits) != 3:
                unverified.append(
                    f"item={item} 编辑消息 {len(edits)} 条，不是连续三次保存的 3 条，未确认"
                )
                continue
            if len(done) == 1 and len(superseded) == 2:
                dedupe_ok.append(item)
                evidence.append(
                    f"item={item} 三次保存产生 3 条编辑消息：done 1 条、SUPERSEDED 2 条，"
                    "「连续保存只处理一次」成立"
                )
            else:
                unverified.append(
                    f"item={item} 三次保存产生 3 条编辑消息，但 done {len(done)} 条、"
                    f"SUPERSEDED {len(superseded)} 条，未达到判据"
                )
        echo_tasks = self.db.rows(
            "select coalesce(json_agg(t), '[]')::text from ("
            " select id, trigger_type, status, create_time"
            "   from crm_product_sync_task"
            "  where trigger_type = 'WEIDIAN_CHANGE' and create_time >= :'since'"
            "    and product_id in (:p1, :p2)"
            "  order by id) t",
            since=self.started_at.isoformat(timespec="seconds"),
            p1=self.pid[self.item_list[0]],
            p2=self.pid[self.item_list[-1]],
        )
        evidence.append(
            "SQL   crm_product_sync_task 中 trigger_type = 'WEIDIAN_CHANGE' 的本轮任务数："
            f"{len(echo_tasks)}（审查意见里的 kind 就是这一列）"
        )
        echo_ok = False
        if self.first_write_at is None:
            unverified.append("本次运行没有写操作，无法判断系统自身写入是否引起推送")
        else:
            window_rows = [
                row
                for row in rows
                if parse_time(row.get("received_at")) is not None
                and parse_time(row.get("received_at")) >= self.first_write_at
            ]
            if not window_rows:
                unverified.append("写入时段没有收到推送消息，回声未确认")
            elif echo_tasks:
                unverified.append(
                    f"写入时段有 {len(echo_tasks)} 个 WEIDIAN_CHANGE 任务，"
                    "需人工区分是系统回声还是微店侧人工修改"
                )
            else:
                echo_ok = True
                evidence.append(
                    f"写入时段收到 {len(window_rows)} 条推送，"
                    "但没有新的 WEIDIAN_CHANGE 任务：「系统自身写入不建新任务」成立"
                )
        if unverified:
            evidence.append("未确认原因：" + "；".join(unverified))
        if dedupe_ok and echo_ok and not unverified:
            self.record(
                6,
                self.expected_of(6),
                "连续保存只处理一次与回声不建任务两条判据均成立",
                "PASS",
                evidence,
            )
            return
        self.record(
            6,
            self.expected_of(6),
            "收件箱有记录，但「连续保存只处理一次」或「回声不建任务」证据不足，未确认",
            "UNVERIFIED",
            evidence,
        )

    # ---------------------------------------------------------------- step 7
    def step7(self):
        evidence = []
        script_calls = len(self.api.log)
        write_calls = 0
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
                # attempts counts every Weidian call the detail made, re-tries included.
                attempts = int(task.get("attempts") or 0)
                write_calls += attempts
                evidence.append(
                    f"item={item} task={task.get('id')} trigger={task.get('trigger_type')} "
                    f"status={task.get('status')} 明细={task.get('items')} "
                    f"成功={task.get('ok')} 写调用（尝试合计）={attempts}"
                )
                errors = task.get("errors") or ""
                if "10004" in errors or "10005" in errors:
                    rate_limited.append(f"task={task.get('id')} {errors[:200]}")
        inbox_rows = self.db.rows(
            "select coalesce(json_agg(t), '[]')::text from ("
            " select seq, status, error_message"
            "   from crm_weidian_push_inbox"
            "  where weidian_shop_id = :'shop' and received_at >= :'since'"
            "  order by id) t",
            shop=self.args.shop_id,
            since=self.started_at.isoformat(timespec="seconds"),
        )
        processed_pushes = len(
            [
                row
                for row in inbox_rows
                if row.get("status") in ("done", "ignored", "failed")
            ]
        )
        for row in inbox_rows:
            error = row.get("error_message") or ""
            if "10004" in error or "10005" in error:
                rate_limited.append(f"inbox seq={row.get('seq')} {error[:200]}")
        evidence.append(
            f"收件箱本轮 {len(inbox_rows)} 条，已处理 {processed_pushes} 条；"
            "已扫 error_message 的 10004/10005"
        )
        read_calls = self.refresh_calls + processed_pushes
        total_weidian = write_calls + read_calls
        evidence.append(
            "口径：写调用 = crm_product_sync_task_item.attempts 合计，每次明细尝试算一次微店请求"
            "（推送前是否另有一次回查无法从明细区分，所以这是上限）；"
        )
        evidence.append(
            f"口径：回查调用 = 本次「从微店刷新」{self.refresh_calls} 次 + 已处理推送 "
            f"{processed_pushes} 条各一次回查；脚本自身发出的管理端请求 {script_calls} 次，"
            "不是微店调用，单列不计入合计"
        )
        evidence.append(
            f"写调用 {write_calls} + 回查调用 {read_calls} = 微店调用合计约 {total_weidian} 次；"
            "ADR-041 估算一轮约为「副本数 × 2 + 3」"
        )
        if rate_limited:
            evidence.append("频次上限证据：" + " | ".join(rate_limited))
            actual = "发现 10004/10005 频次上限证据"
        else:
            evidence.append("没有 10004/10005；上限记为「未确认」")
            actual = f"写调用 {write_calls} + 回查 {read_calls} 约 {total_weidian} 次，未出现频次上限"
        status = "PASS" if total_weidian else "UNVERIFIED"
        if not total_weidian:
            evidence.append("本轮没有可计数的调用记录，调用量未确认")
        self.record(7, self.expected_of(7), actual, status, evidence)

    # ------------------------------------------------------------ steps 9-10
    @staticmethod
    def attr_key(attr_values):
        pairs = []
        for attr in attr_values or []:
            title = str(attr.get("attrTitle") or "").strip()
            value = str(attr.get("attrValue") or "").strip()
            if not title or not value:
                raise VerifyError(f"型号属性名或值为空：{attr!r}")
            pairs.append((title, value))
        return ";".join(f"{title}:{value}" for title, value in sorted(pairs))

    @staticmethod
    def normalize_attr_values(attr_values):
        return [
            {
                "attrTitle": str(attr.get("attrTitle") or "").strip(),
                "attrValue": str(attr.get("attrValue") or "").strip(),
            }
            for attr in (attr_values or [])
        ]

    def select_new_combination(self, item, detail):
        skus = detail.get("skus") or []
        if not skus:
            raise VerifyError(f"item={item} 没有现有型号，无法执行系统内型号增删")
        categories = None
        values_by_category = {}
        existing_keys = set()
        for sku in skus:
            attr_values = self.normalize_attr_values(sku.get("attrValues") or [])
            if any(not attr["attrTitle"] or not attr["attrValue"] for attr in attr_values):
                raise VerifyError(f"item={item} 型号属性名为空：{sku.get('attrValues')!r}")
            titles = [attr["attrTitle"] for attr in attr_values]
            if len(titles) != len(set(titles)):
                raise VerifyError(f"item={item} 型号属性分类重复：{titles}")
            if categories is None:
                categories = titles
            elif set(titles) != set(categories):
                raise VerifyError(f"item={item} 各型号属性分类不一致：{titles} vs {categories}")
            for attr in attr_values:
                values = values_by_category.setdefault(attr["attrTitle"], [])
                if attr["attrValue"] not in values:
                    values.append(attr["attrValue"])
            existing_keys.add(self.attr_key(attr_values))
        if not categories or len(categories) < 2:
            raise VerifyError(
                f"item={item} 的属性分类数为 {len(categories or [])}，不是多级型号，无法新增多级组合"
            )
        for combination in itertools.product(*(values_by_category[t] for t in categories)):
            attr_values = [
                {"attrTitle": title, "attrValue": value}
                for title, value in zip(categories, combination)
            ]
            key = self.attr_key(attr_values)
            if key not in existing_keys:
                return attr_values, key
        raise VerifyError(f"item={item} 的现有属性值组合已全部被型号占用，找不到可新增的组合")

    def target_attr_values(self, item, skus, pairs):
        """Order --sku-target pairs by the baseline model's attribute order."""
        order = []
        for sku in skus:
            for attr in sku.get("attrValues") or []:
                title = str(attr.get("attrTitle") or "").strip()
                if title and title not in order:
                    order.append(title)
        given = {attr["attrTitle"]: attr["attrValue"] for attr in pairs}
        if set(given) != set(order):
            raise VerifyError(
                f"item={item} --sku-target 的属性分类 {sorted(given)} 与基线 {order} 不一致"
            )
        return [{"attrTitle": title, "attrValue": given[title]} for title in order]

    def target_model(self, item, skus):
        """Find the single model matching --sku-target, ignoring attribute order."""
        wanted = {
            attr["attrTitle"]: attr["attrValue"]
            for attr in self.args.sku_target_values
        }
        matches = []
        for sku in skus:
            actual = {
                str(attr.get("attrTitle") or "").strip(): str(
                    attr.get("attrValue") or ""
                ).strip()
                for attr in (sku.get("attrValues") or [])
            }
            if actual == wanted:
                matches.append(sku)
        if len(matches) != 1:
            raise VerifyError(
                f"item={item} 用 --sku-target 找到 {len(matches)} 个型号，期望 1 个："
                f"{sorted(wanted.items())}"
            )
        return matches[0]

    @staticmethod
    def minimum_sku_price(item, skus):
        prices = []
        for sku in skus:
            try:
                prices.append(Decimal(str(sku.get("price"))))
            except (InvalidOperation, ValueError) as exc:
                raise VerifyError(
                    f"item={item} 型号 id={sku.get('id')} 价格无法解析：{sku.get('price')!r}"
                ) from exc
        if not prices:
            raise VerifyError(f"item={item} 没有可用型号价格")
        return money(min(prices))

    @staticmethod
    def start_models(skus):
        models = []
        for sku in skus:
            attr_values = [
                {
                    "attrTitle": str(attr.get("attrTitle") or "").strip(),
                    "attrValue": str(attr.get("attrValue") or "").strip(),
                }
                for attr in (sku.get("attrValues") or [])
            ]
            models.append(
                {
                    "attrValues": attr_values,
                    "attrKey": Runner.attr_key(attr_values),
                    "price": sku.get("price"),
                    "stock": sku.get("stock"),
                }
            )
        return models

    def source_detail_evidence(self, items):
        source = [entry for entry in (items or []) if entry.get("target_type") == "SOURCE"]
        if not source:
            return ["源商品明细：未找到 SOURCE 明细"]
        lines = []
        for entry in source:
            lines.append(
                "源商品明细 "
                f"item={entry.get('weidian_item_id')} status={entry.get('status')} "
                f"attempts={entry.get('attempts')} pushed_revision={entry.get('pushed_revision')} "
                f"error={entry.get('error_message') or '无'} remark={entry.get('remark') or '无'}"
            )
        return lines

    def refresh_item_readback(self, item, product_id, label, evidence):
        since = self.latest_task_id(product_id)
        self.api.post(f"/admin-api/product/products/{product_id}/remote-refreshes")
        self.refresh_calls += 1
        latest = self.task(product_id)
        if latest and latest["id"] > since:
            refresh = self.wait_task(product_id, since, f"{label} 回查 item={item}")
            refresh_items = self.task_items(refresh["id"])
            evidence.append("  回查任务：" + self.task_summary(refresh, refresh_items))
            if refresh.get("status") != "completed" or not self.all_items_success(refresh_items):
                raise VerifyError(
                    f"item={item} {label} 回查任务未成功：{self.task_summary(refresh, refresh_items)}"
                )
        row = self.product_row(item)
        if not row:
            raise VerifyError(f"item={item} {label} 回查后找不到源商品")
        return row, self.read_log_skus(item)

    @staticmethod
    def remote_skus_from_row(row, item, label):
        snapshot = (row or {}).get("remote_snapshot") or {}
        skus = snapshot.get("skus")
        if not isinstance(skus, list):
            raise VerifyError(f"item={item} {label} remote_snapshot 缺少 skus")
        return skus

    def checked_snapshot(self, item, expected_count, label):
        """Read remote_snapshot through product_row (a dict), never as a raw text row."""
        row = self.product_row(item)
        if not row:
            raise VerifyError(f"item={item} {label} 找不到源商品，读不到基线快照")
        snapshot = row.get("remote_snapshot") or {}
        skus = snapshot.get("skus")
        if not isinstance(skus, list):
            raise VerifyError(f"item={item} {label} 快照缺少 skus")
        if len(skus) != expected_count:
            raise VerifyError(
                f"item={item} {label} 快照型号数 {len(skus)}，期望 {expected_count}"
            )
        if not all(entry.get("attrKey") for entry in skus):
            raise VerifyError(f"item={item} {label} 快照型号缺属性名（attrList 未沿用）")
        if not snapshot.get("attrList"):
            raise VerifyError(f"item={item} {label} 快照缺 attrList（基线沿用未生效）")
        return snapshot

    @staticmethod
    def match_remote_sku(remote_skus, attr_key):
        matches = [
            entry
            for entry in remote_skus
            if entry.get("attrKey") == attr_key
            or Runner.attr_key(entry.get("attrValues") or []) == attr_key
        ]
        if len(matches) != 1:
            return None, len(matches)
        return matches[0], 1

    def sku_log_id_for(self, remote_skus, log_skus, attr_key, item, label):
        """Return (sku_id, attr_ids, unverified_reason) from the matching vdian.item.get log."""
        if log_skus is None:
            return None, None, f"item={item} {label} 缺少 --backend-log 或 vdian.item.get 日志，未记录微店 sku_id"
        if len(log_skus) != len(remote_skus):
            raise VerifyError(
                f"item={item} {label} 日志型号数 {len(log_skus)} 与回读快照 {len(remote_skus)} 不一致"
            )
        target_index = None
        for index, entry in enumerate(remote_skus):
            key = entry.get("attrKey") or self.attr_key(entry.get("attrValues") or [])
            if key == attr_key:
                target_index = index
                break
        if target_index is None:
            raise VerifyError(f"item={item} {label} 回读快照里找不到目标型号 {attr_key}")
        logged = log_skus[target_index]
        if not logged.get("id"):
            raise VerifyError(f"item={item} {label} 回读日志里目标型号没有 sku_id")
        return logged["id"], logged.get("attrIds"), None

    def verify_remote_models_equal(
        self, item, label, remote_skus, expected_models, expected_count
    ):
        if len(remote_skus) != expected_count:
            raise VerifyError(
                f"item={item} {label} 微店型号数 {len(remote_skus)}，期望 {expected_count}"
            )
        by_key = {}
        for entry in remote_skus:
            key = entry.get("attrKey") or self.attr_key(entry.get("attrValues") or [])
            by_key[key] = entry
        if set(by_key) != {model["attrKey"] for model in expected_models}:
            raise VerifyError(
                f"item={item} {label} 微店型号属性组合与预期不一致："
                f"实际 {sorted(by_key)} 期望 {sorted(model['attrKey'] for model in expected_models)}"
            )
        for model in expected_models:
            actual = by_key[model["attrKey"]]
            if self.normalize_attr_values(actual.get("attrValues") or []) != model["attrValues"]:
                raise VerifyError(f"item={item} {label} 型号 {model['attrKey']} 属性不一致")
            if not same_money(actual.get("price"), model["price"]):
                raise VerifyError(
                    f"item={item} {label} 型号 {model['attrKey']} 价格 {actual.get('price')} "
                    f"期望 {model['price']}"
                )
            if actual.get("stock") != model["stock"]:
                raise VerifyError(
                    f"item={item} {label} 型号 {model['attrKey']} 库存 {actual.get('stock')} "
                    f"期望 {model['stock']}"
                )

    def step9(self):
        item = self.sku_item
        if not item:
            raise VerifyError("第 9 步需要 --item-with-sku（有多级型号的测试源商品）")
        if self.sku_order == SKU_ORDER_DELETE_FIRST:
            self.step9_delete_first()
            return
        product_id = self.pid_of(item)
        detail = self.get_detail(product_id)
        skus = detail.get("skus") or []
        if self.args.sku_target_values:
            attr_values = self.target_attr_values(item, skus, self.args.sku_target_values)
            attr_key = self.attr_key(attr_values)
            if attr_key in {self.attr_key(sku.get("attrValues") or []) for sku in skus}:
                raise VerifyError(
                    f"item={item} --sku-target 的组合 {attr_key} 已被型号占用；"
                    "要删除再加回请加 --sku-order delete-first"
                )
        else:
            attr_values, attr_key = self.select_new_combination(item, detail)
        start_models = self.start_models(skus)
        new_price = self.minimum_sku_price(item, skus)
        target = [
            {"id": sku["id"], "price": sku["price"], "stock": sku["stock"]} for sku in skus
        ]
        target.append({"attrValues": attr_values, "price": new_price, "stock": 0})
        since = self.latest_task_id(product_id)
        self.send_edit(
            item,
            detail,
            f"新增型号 {attr_key} price={new_price} stock=0",
            skus=target,
        )
        task = self.wait_task(product_id, since, f"新增型号 item={item}")
        items = self.task_items(task["id"])
        evidence = [
            f"item={item} product={product_id} 新增属性组合 {attr_key} "
            f"attrValues={attr_values} price={new_price} stock=0",
            "  " + self.task_summary(task, items),
        ]
        for line in self.item_evidence(items):
            evidence.append("  " + line)
        evidence.extend("  " + line for line in self.source_detail_evidence(items))
        if task.get("status") != "completed" or not self.all_items_success(items):
            raise VerifyError(
                f"item={item} 新增型号同步未全部成功：{self.task_summary(task, items)}"
            )
        system_rows = self.sku_rows(product_id)
        if len(system_rows) != len(skus) + 1:
            raise VerifyError(
                f"item={item} 新增后系统型号数 {len(system_rows)}，期望 {len(skus) + 1}"
            )
        stored = next(
            (row for row in system_rows if str(row.get("attr_key")) == attr_key), None
        )
        if not stored:
            raise VerifyError(f"item={item} 新增后系统里找不到型号 {attr_key}")
        if not same_money(stored.get("price"), new_price) or stored.get("stock") != 0:
            raise VerifyError(
                f"item={item} 新增型号系统价格/库存为 {stored.get('price')}/{stored.get('stock')}，"
                f"期望 {new_price}/0"
            )
        row, log_skus = self.refresh_item_readback(item, product_id, "新增后", evidence)
        remote_skus = self.remote_skus_from_row(row, item, "新增后")
        expected_new = {
            "attrValues": attr_values,
            "attrKey": attr_key,
            "price": new_price,
            "stock": 0,
        }
        self.verify_remote_models_equal(
            item,
            "新增后",
            remote_skus,
            start_models + [expected_new],
            len(skus) + 1,
        )
        sku_id, attr_ids, unverified = self.sku_log_id_for(
            remote_skus, log_skus, attr_key, item, "新增后"
        )
        self.step9_info = {
            "item": item,
            "product_id": product_id,
            "attr_values": attr_values,
            "attr_key": attr_key,
            "system_id": stored.get("id"),
            "price": new_price,
            "stock": 0,
            "sku_id": sku_id,
            "attr_ids": attr_ids,
            "start_models": start_models,
            "start_count": len(skus),
        }
        evidence.append(
            f"新增型号系统 id={stored.get('id')} 微店 sku_id={sku_id or '未取得'}"
            + (f" attr_ids={attr_ids}" if attr_ids else "")
        )
        evidence.append(
            f"微店回读型号数 {len(skus)} -> {len(remote_skus)}，属性/价格/库存与系统一致"
        )
        if unverified:
            evidence.append("未确认原因：" + unverified)
        actual = (
            f"系统内新增型号成功，微店型号数 +1"
            if not unverified
            else "系统内新增型号成功，微店回读一致，但未记录微店 sku_id（缺日志）"
        )
        self.record(9, self.expected_of(9), actual, "UNVERIFIED" if unverified else "PASS", evidence)

    def step10(self):
        info = self.step9_info
        if not info:
            raise VerifyError("第 10 步需要先在同一轮运行第 9 步")
        if self.sku_order == SKU_ORDER_DELETE_FIRST:
            self.step10_add_back()
            return
        item = info["item"]
        product_id = info["product_id"]
        attr_key = info["attr_key"]
        detail = self.get_detail(product_id)
        skus = detail.get("skus") or []
        if len(skus) != info["start_count"] + 1:
            raise VerifyError(
                f"item={item} 删除前系统型号数 {len(skus)}，期望 {info['start_count'] + 1}"
            )
        target = []
        removed = 0
        for sku in skus:
            key = self.attr_key(sku.get("attrValues") or [])
            if key == attr_key:
                removed += 1
                continue
            target.append({"id": sku["id"], "price": sku["price"], "stock": sku["stock"]})
        if removed != 1:
            raise VerifyError(f"item={item} 删除前系统里找到 {removed} 个目标型号 {attr_key}")
        if not target:
            raise VerifyError(f"item={item} 删除后会没有型号，拒绝执行")
        since = self.latest_task_id(product_id)
        self.send_edit(item, detail, f"删除型号 {attr_key}", skus=target)
        task = self.wait_task(product_id, since, f"删除型号 item={item}")
        items = self.task_items(task["id"])
        evidence = [
            f"item={item} product={product_id} 删除第 9 步新增型号 {attr_key}",
            "  " + self.task_summary(task, items),
        ]
        for line in self.item_evidence(items):
            evidence.append("  " + line)
        evidence.extend("  " + line for line in self.source_detail_evidence(items))
        if task.get("status") != "completed" or not self.all_items_success(items):
            raise VerifyError(
                f"item={item} 删除型号同步未全部成功：{self.task_summary(task, items)}"
            )
        system_rows = self.sku_rows(product_id)
        if len(system_rows) != info["start_count"]:
            raise VerifyError(
                f"item={item} 删除后系统型号数 {len(system_rows)}，期望 {info['start_count']}"
            )
        if any(str(row.get("attr_key")) == attr_key for row in system_rows):
            raise VerifyError(f"item={item} 删除后系统里仍有型号 {attr_key}")
        for model in info["start_models"]:
            stored = next(
                (row for row in system_rows if str(row.get("attr_key")) == model["attrKey"]),
                None,
            )
            if not stored:
                raise VerifyError(f"item={item} 删除后原有型号 {model['attrKey']} 不见了")
            if not same_money(stored.get("price"), model["price"]) or stored.get(
                "stock"
            ) != model["stock"]:
                raise VerifyError(f"item={item} 删除后原有型号 {model['attrKey']} 价格/库存改变")
        row, log_skus = self.refresh_item_readback(item, product_id, "删除后", evidence)
        remote_skus = self.remote_skus_from_row(row, item, "删除后")
        self.verify_remote_models_equal(
            item, "删除后", remote_skus, info["start_models"], info["start_count"]
        )
        unverified = None
        if log_skus is None:
            unverified = f"item={item} 删除后缺少 --backend-log 或 vdian.item.get 日志，未核对微店 sku_id"
        elif len(log_skus) != len(remote_skus):
            raise VerifyError(
                f"item={item} 删除后日志型号数 {len(log_skus)} 与回读快照 {len(remote_skus)} 不一致"
            )
        evidence.append(
            f"微店回读型号数 {info['start_count'] + 1} -> {len(remote_skus)}，与开始前型号数一致"
        )
        evidence.append(
            "第 10 步删除第 9 步新增型号；原有型号未删除也未加回，原有 sku_id 不变。"
            "若过程中原型号被删除后再加回，微店会分配新 sku_id（本流程未发生）"
        )
        if unverified:
            evidence.append("未确认原因：" + unverified)
        actual = (
            "系统内删除新增型号成功，微店型号数回到原值，原有型号一致"
            if not unverified
            else "系统内删除新增型号成功，微店型号数回到原值，但缺日志未核对 sku_id"
        )
        self.record(10, self.expected_of(10), actual, "UNVERIFIED" if unverified else "PASS", evidence)

    # -------------------------------------------------- delete-first (9 删 10 加)
    def step9_delete_first(self):
        item = self.sku_item
        product_id = self.pid_of(item)
        detail = self.get_detail(product_id)
        skus = detail.get("skus") or []
        if not skus:
            raise VerifyError(f"item={item} 没有现有型号，无法执行系统内型号删除")
        for sku in skus:
            if not self.normalize_attr_values(sku.get("attrValues") or []):
                raise VerifyError(f"item={item} 型号 id={sku.get('id')} 没有属性值")
        evidence = []
        # Refresh first so the pre-delete sku_id comes from a read of the current remote state.
        row, log_skus = self.refresh_item_readback(item, product_id, "删除前", evidence)
        # Refresh bumps revision; re-read detail so the delete sends the new expectedRevision.
        detail = self.get_detail(product_id)
        skus = detail.get("skus") or []
        remote_before = self.remote_skus_from_row(row, item, "删除前")
        target = self.target_model(item, skus)
        attr_values = self.normalize_attr_values(target.get("attrValues"))
        attr_key = self.attr_key(attr_values)
        start_models = self.start_models(skus)
        start_count = len(skus)
        price, stock = target.get("price"), target.get("stock")
        if log_skus is None:
            old_sku_id, old_attr_ids, id_note = (
                None,
                None,
                f"item={item} 删除前缺少 --backend-log 或 vdian.item.get 日志，未记录旧 sku_id",
            )
        else:
            old_sku_id, old_attr_ids, id_note = self.sku_log_id_for(
                remote_before, log_skus, attr_key, item, "删除前"
            )
        remaining = [
            {"id": sku["id"], "price": sku["price"], "stock": sku["stock"]}
            for sku in skus
            if sku["id"] != target["id"]
        ]
        if not remaining:
            raise VerifyError(f"item={item} 删除 {attr_key} 后会没有型号，拒绝执行")
        since = self.latest_task_id(product_id)
        self.send_edit(item, detail, f"删除型号 {attr_key}", skus=remaining)
        task = self.wait_task(product_id, since, f"删除型号 item={item}")
        items = self.task_items(task["id"])
        evidence.append(
            f"item={item} product={product_id} 按 --sku-target 删除型号 {attr_key}"
            f"（系统 id={target.get('id')}，price={price} stock={stock}）"
        )
        evidence.append("  " + self.task_summary(task, items))
        for line in self.item_evidence(items):
            evidence.append("  " + line)
        evidence.extend("  " + line for line in self.source_detail_evidence(items))
        if task.get("status") != "completed" or not self.all_items_success(items):
            raise VerifyError(
                f"item={item} 删除型号同步未全部成功：{self.task_summary(task, items)}"
            )
        system_rows = self.sku_rows(product_id)
        if len(system_rows) != start_count - 1:
            raise VerifyError(
                f"item={item} 删除后系统型号数 {len(system_rows)}，期望 {start_count - 1}"
            )
        if any(str(row.get("attr_key")) == attr_key for row in system_rows):
            raise VerifyError(f"item={item} 删除后系统里仍有型号 {attr_key}")
        for model in start_models:
            if model["attrKey"] == attr_key:
                continue
            stored = next(
                (row for row in system_rows if str(row.get("attr_key")) == model["attrKey"]),
                None,
            )
            if not stored:
                raise VerifyError(f"item={item} 删除后原有型号 {model['attrKey']} 不见了")
            if not same_money(stored.get("price"), model["price"]) or stored.get(
                "stock"
            ) != model["stock"]:
                raise VerifyError(f"item={item} 删除后原有型号 {model['attrKey']} 价格/库存改变")
        row, log_skus_after = self.refresh_item_readback(item, product_id, "删除后", evidence)
        remote_after = self.remote_skus_from_row(row, item, "删除后")
        remaining_models = [model for model in start_models if model["attrKey"] != attr_key]
        self.verify_remote_models_equal(
            item, "删除后", remote_after, remaining_models, start_count - 1
        )
        snapshot = self.checked_snapshot(item, start_count - 1, "删除后")
        evidence.append(
            f" 删除后快照型号数 {len(snapshot['skus'])}、均带属性名；"
            f"attrList {len(snapshot.get('attrList') or [])} 组沿用"
        )
        if old_sku_id:
            evidence.append(
                f"删除的微店旧 sku_id={old_sku_id} attr_ids={old_attr_ids}，删除后不再出现"
            )
        self.step9_info = {
            "order": SKU_ORDER_DELETE_FIRST,
            "item": item,
            "product_id": product_id,
            "attr_values": attr_values,
            "attr_key": attr_key,
            "price": price,
            "stock": stock,
            "old_sku_id": old_sku_id,
            "old_attr_ids": old_attr_ids,
            "start_models": start_models,
            "start_count": start_count,
        }
        evidence.append(
            f"微店回读型号数 {start_count} -> {len(remote_after)}，目标组合不存在，其余型号一致"
        )
        if id_note:
            evidence.append("未确认原因：" + id_note)
        actual = (
            f"系统内删除型号成功，微店型号数 -1，旧 sku_id={old_sku_id}"
            if old_sku_id
            else "系统内删除型号成功，微店型号数 -1，但缺日志未记录旧 sku_id"
        )
        self.record(
            9,
            self.expected_of(9),
            actual,
            "PASS" if old_sku_id else "UNVERIFIED",
            evidence,
        )

    def step10_add_back(self):
        info = self.step9_info
        if not info or info.get("order") != SKU_ORDER_DELETE_FIRST:
            raise VerifyError("第 10 步（delete-first）需要先在同一轮运行第 9 步")
        item = info["item"]
        product_id = info["product_id"]
        attr_key = info["attr_key"]
        detail = self.get_detail(product_id)
        skus = detail.get("skus") or []
        if len(skus) != info["start_count"] - 1:
            raise VerifyError(
                f"item={item} 加回前系统型号数 {len(skus)}，期望 {info['start_count'] - 1}"
            )
        if any(self.attr_key(sku.get("attrValues") or []) == attr_key for sku in skus):
            raise VerifyError(f"item={item} 加回前系统里已有型号 {attr_key}")
        add = [{"id": sku["id"], "price": sku["price"], "stock": sku["stock"]} for sku in skus]
        add.append(
            {
                "attrValues": info["attr_values"],
                "price": info["price"],
                "stock": info["stock"],
            }
        )
        since = self.latest_task_id(product_id)
        self.send_edit(item, detail, f"加回型号 {attr_key}", skus=add)
        task = self.wait_task(product_id, since, f"加回型号 item={item}")
        items = self.task_items(task["id"])
        evidence = [
            f"item={item} product={product_id} 按第 9 步记录的属性顺序/价格/库存加回型号 {attr_key}"
            f"（attrValues={info['attr_values']}，price={info['price']} stock={info['stock']}）",
            "  " + self.task_summary(task, items),
        ]
        for line in self.item_evidence(items):
            evidence.append("  " + line)
        evidence.extend("  " + line for line in self.source_detail_evidence(items))
        if task.get("status") != "completed" or not self.all_items_success(items):
            raise VerifyError(
                f"item={item} 加回型号同步未全部成功：{self.task_summary(task, items)}"
            )
        system_rows = self.sku_rows(product_id)
        if len(system_rows) != info["start_count"]:
            raise VerifyError(
                f"item={item} 加回后系统型号数 {len(system_rows)}，期望 {info['start_count']}"
            )
        stored = next(
            (row for row in system_rows if str(row.get("attr_key")) == attr_key), None
        )
        if not stored:
            raise VerifyError(f"item={item} 加回后系统里找不到型号 {attr_key}")
        if not same_money(stored.get("price"), info["price"]) or stored.get(
            "stock"
        ) != info["stock"]:
            raise VerifyError(
                f"item={item} 加回型号系统价格/库存为 {stored.get('price')}/{stored.get('stock')}，"
                f"期望 {info['price']}/{info['stock']}"
            )
        row, log_skus = self.refresh_item_readback(item, product_id, "加回后", evidence)
        remote_skus = self.remote_skus_from_row(row, item, "加回后")
        self.verify_remote_models_equal(
            item, "加回后", remote_skus, info["start_models"], info["start_count"]
        )
        snapshot = self.checked_snapshot(item, info["start_count"], "加回后")
        evidence.append(
            f" 加回后快照型号数 {len(snapshot['skus'])}、均带属性名；"
            f"attrList {len(snapshot.get('attrList') or [])} 组"
        )
        if log_skus is None:
            new_sku_id, new_attr_ids, unverified = (
                None,
                None,
                f"item={item} 加回后缺少 --backend-log 或 vdian.item.get 日志，未记录新 sku_id",
            )
        else:
            new_sku_id, new_attr_ids, unverified = self.sku_log_id_for(
                remote_skus, log_skus, attr_key, item, "加回后"
            )
        evidence.append(
            f"微店回读型号数 {info['start_count'] - 1} -> {len(remote_skus)}，与开始前型号数一致"
        )
        if new_sku_id:
            evidence.append(
                f"旧 sku_id={info['old_sku_id'] or '未记录'} -> 新 sku_id={new_sku_id}"
                f" attr_ids={new_attr_ids}（微店删后加回分配新 id，其余型号 sku_id 不变）"
            )
        if unverified:
            evidence.append("未确认原因：" + unverified)
        actual = (
            "系统内加回型号成功，微店型号数回到原值，属性/价格/库存一致"
            if new_sku_id
            else "系统内加回型号成功，微店型号数回到原值，但缺日志未核对新 sku_id"
        )
        self.record(
            10,
            self.expected_of(10),
            actual,
            "PASS" if new_sku_id else "UNVERIFIED",
            evidence,
        )

    # ---------------------------------------------------------------- step 8
    def resolve_restore_conflict(self, item, product_id, conflict, evidence):
        """Resolve a conflict with SYSTEM so the restored system values are pushed back."""
        conflict_id = conflict.get("id") if conflict else None
        since = self.latest_task_id(product_id)
        self.guard_write(
            item,
            f"POST /admin-api/product/products/{product_id}/sync-conflict/resolutions "
            "decision=SYSTEM（第 8 步冲突收尾恢复）",
        )
        self.mark_write_started(item)
        self.api.post(
            f"/admin-api/product/products/{product_id}/sync-conflict/resolutions",
            {"decision": "SYSTEM"},
        )
        latest = self.task(product_id)
        if not latest or latest["id"] <= since:
            raise VerifyError(
                f"item={item} 冲突收尾恢复：调用 sync-conflict/resolutions SYSTEM 后未创建新的"
                f"推送任务（冲突任务 id={conflict_id}，最新任务 id="
                f"{latest.get('id') if latest else None}）；商品仍处于冲突或异常状态，需人工核对"
            )
        task = self.wait_task(product_id, since, f"冲突收尾恢复 item={item}")
        items = self.task_items(task["id"])
        evidence.append(
            f"item={item} 冲突处理 SYSTEM（冲突任务 id={conflict_id}）："
            + self.task_summary(task, items)
        )
        for line in self.item_evidence(items):
            evidence.append("  " + line)
        if task.get("trigger_type") not in (None, "MANUAL"):
            raise VerifyError(
                f"item={item} 冲突收尾恢复任务 trigger_type={task.get('trigger_type')}，"
                f"期望 MANUAL（任务 id={task.get('id')}）"
            )
        if task.get("status") != "completed" or not self.all_items_success(items):
            raise VerifyError(
                f"item={item} 冲突收尾恢复推送任务未全部成功（任务 id={task.get('id')}）："
                f"{self.task_summary(task, items)}"
            )
        row = self.product_row(item) or {}
        if str(row.get("sync_status") or "") == "CONFLICT":
            raise VerifyError(
                f"item={item} 冲突收尾恢复后 sync_status 仍为 CONFLICT（任务 id={task.get('id')}）"
            )
        evidence.append(
            f"item={item} 冲突已清除，恢复后的系统值已由任务 {task.get('id')} 推送"
        )
        return task

    def step8(self):
        evidence = []
        if not self.originals:
            self.record(
                8,
                self.expected_of(8),
                "本次运行没有原值快照，无需恢复",
                "SKIP",
                ["没有第 1 步或写前只读补记的原值"],
            )
            return
        unverified = []
        for item in self.item_list:
            product_id = self.pid_of(item)
            original = self.originals.get(item)
            if original is None:
                if item in self.applied_items:
                    unverified.append(f"item={item} 已尝试写入但没有原值快照，无法恢复；需人工")
                continue
            self.wait_active_tasks_finish(product_id, f"恢复 item={item}")
            detail = self.get_detail(product_id)
            conflict = self.current_conflict_task(product_id)
            changes = []
            if detail.get("name") != original["name"]:
                changes.append(f"name {detail.get('name')} -> {original['name']}")
            if list(detail.get("images") or []) != list(original["images"]):
                changes.append(
                    f"images {len(detail.get('images') or [])} 张 -> 原 {len(original['images'])} 张"
                )
            if not same_money(detail.get("price"), original["price"]):
                changes.append(f"price {detail.get('price')} -> {original['price']}")
            if (detail.get("category") or None) != (original["category"] or None):
                changes.append(f"category {detail.get('category')} -> {original['category']}")
            if not same_rate(detail.get("rate"), original["rate"]):
                changes.append(f"rate {detail.get('rate')} -> {original['rate']}")
            if not original["skus"] and detail.get("stock") != original["stock"]:
                changes.append(f"stock {detail.get('stock')} -> {original['stock']}")
            current_skus = {id_text(sku["id"]): sku for sku in (detail.get("skus") or [])}
            original_by_id = {id_text(sku["id"]): sku for sku in original["skus"]}
            missing_models = [
                sku_id for sku_id in original_by_id if sku_id not in current_skus
            ]
            extra_models = [
                sku_id for sku_id in current_skus if sku_id not in original_by_id
            ]
            if missing_models:
                unverified.append(
                    f"item={item} 型号 {missing_models} 已不在系统里（微店侧删除），结构恢复需人工"
                )
            if extra_models:
                unverified.append(
                    f"item={item} 新增型号 {extra_models}（微店侧新增），保留当前价格/库存，"
                    "结构属微店侧变更"
                )
            restores = []
            sku_changed = False
            for sku_id, current in current_skus.items():
                wanted = original_by_id.get(sku_id)
                if wanted is None:
                    restores.append(
                        {"id": sku_id, "price": current["price"], "stock": current["stock"]}
                    )
                else:
                    restores.append(
                        {"id": sku_id, "price": wanted["price"], "stock": wanted["stock"]}
                    )
                    if not same_money(current.get("price"), wanted["price"]) or current.get(
                        "stock"
                    ) != wanted["stock"]:
                        sku_changed = True
            if sku_changed:
                changes.append("skus 价格/库存恢复为原值")
            can_edit = bool(detail.get("skus")) or not original["skus"]
            if changes and not can_edit:
                unverified.append(
                    f"item={item} 系统里已没有型号，编辑接口要求无型号商品有库存，"
                    "无法恢复；需人工"
                )
            if changes and can_edit:
                overrides = {
                    "name": original["name"],
                    "category": original["category"],
                    "rate": original["rate"],
                    "images": original["images"],
                    "price": original["price"],
                    "skus": restores,
                }
                if not detail.get("skus"):
                    overrides["stock"] = original["stock"]
                if conflict:
                    self.send_edit(
                        item,
                        detail,
                        "冲突态恢复系统侧原值（冲突任务 "
                        f"id={conflict.get('id')}）：" + "；".join(changes),
                        **overrides,
                    )
                    evidence.append(
                        f"item={item} 冲突态恢复系统侧原值：" + "；".join(changes)
                        + f"（冲突任务 id={conflict.get('id')}，系统字段已恢复，"
                        "随后调用冲突处理 SYSTEM 推送）"
                    )
                    detail = self.get_detail(product_id)
                else:
                    since = self.latest_task_id(product_id)
                    self.send_edit(
                        item, detail, "恢复系统侧原值：" + "；".join(changes), **overrides
                    )
                    task = self.wait_task(product_id, since, f"恢复 item={item}")
                    items = self.task_items(task["id"])
                    evidence.append(f"item={item} 恢复：" + "；".join(changes))
                    evidence.append("  " + self.task_summary(task, items))
                    for line in self.item_evidence(items):
                        evidence.append("  " + line)
                    detail = self.get_detail(product_id)
            if detail.get("status") != original["status"]:
                if conflict:
                    self.send_status(item, detail, original["status"])
                    evidence.append(
                        f"item={item} 冲突态恢复 status {detail.get('status')} -> "
                        f"{original['status']}（冲突任务 id={conflict.get('id')}，"
                        "随后调用冲突处理 SYSTEM 推送）"
                    )
                    detail = self.get_detail(product_id)
                else:
                    self.wait_active_tasks_finish(product_id, f"恢复状态 item={item}")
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
            if conflict:
                self.resolve_restore_conflict(item, product_id, conflict, evidence)
            final = self.get_detail(product_id)
            problems = []
            if final.get("name") != original["name"]:
                problems.append(f"name={final.get('name')} 期望 {original['name']}")
            if list(final.get("images") or []) != list(original["images"]):
                problems.append("images 未恢复")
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
            final_skus = {id_text(sku["id"]): sku for sku in (final.get("skus") or [])}
            for sku in original["skus"]:
                current = final_skus.get(id_text(sku["id"]))
                if current is None:
                    continue  # recorded as a missing model above; structure is the owner's call
                if not same_money(current.get("price"), sku["price"]) or current.get(
                    "stock"
                ) != sku["stock"]:
                    problems.append(f"型号 {sku['id']} 未恢复")
            if problems:
                raise VerifyError(f"item={item} 恢复后仍有差异：{problems}")
            evidence.append(
                f"item={item} 恢复校验通过（name/images/price/category/rate/status/skus）"
            )
        if unverified:
            evidence.append("未确认原因：" + "；".join(unverified))
        status = "UNVERIFIED" if unverified else "PASS"
        actual = (
            "系统侧字段已恢复为第 1 步记录的原值"
            if not unverified
            else "可恢复的字段已恢复；型号结构差异需人工"
        )
        self.record(8, self.expected_of(8), actual, status, evidence)

    # --------------------------------------------------------------- dry run
    def print_plan(self):
        items = self.item_list
        print("\n安全约束：")
        print("  - 写请求发出前先标记已写：超时或 5xx 也按「可能已落库」走恢复")
        print("  - 写步骤执行前先确保每个测试商品的原值快照；缺则只读补记，读取失败则拒绝写入")
        print("  - 失败即停，没有 --continue-on-fail；已尝试写入时自动执行第 8 步恢复")
        if self.args.import_token_file:
            print(
                "  - token 导入：真实运行时从 0600 文件读取 access_token，"
                "用环境变量 TCRM_SECRET_KEY 加密后写入预览库 crm_weidian_shop_auth；"
                "dry-run 不读取文件、不写库、不输出 token"
            )
        for step in STEP_ORDER:
            if step not in self.steps:
                continue
            kind = "写入" if step in WRITE_STEPS else "只读"
            print(f"\n=== 第 {step} 步 {self.step_titles[step]}（{kind}）")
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
        print(
            f"接口请求 {len(self.api.log)} 次；数据库只读查询 {self.db.queries} 次；"
            f"数据库写库 {self.db.writes} 次"
        )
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
            f"- 预览库（host:port/db）：{self.db.masked}",
            f"- 店铺：{self.args.shop_id}",
            "- 商品："
            + "；".join(
                part
                for part in (
                    f"无型号 {self.no_sku_item}" if self.no_sku_item else "",
                    f"有型号 {self.sku_item}" if self.sku_item else "",
                )
                if part
            ),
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
        lines.append(f"| 数据库写库 | {self.db.writes} |")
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
                    f"| {item} | {_cell(original.get('source') or '未记录')} | "
                    f"{_cell(_shown(original['name']))} | {_shown(original['price'])} | "
                    f"{_shown(original['stock'])} | {_shown(original['status'])} | "
                    f"{len(original['images'])} 张 | {_cell(skus) or '无'} |"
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


def _shown(value):
    return "—" if value is None or value == "" else value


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
            "判定  快照缺字段或缺 --backend-log（含型号 skuId）→ 未确认；",
            "      日志有字段但快照没有、或型号数与日志不一致 → 失败",
            "记录  第 1 步原值快照（第 8 步恢复用）",
        ]
    return lines


def _plan_step2(runner, items):
    item = items[0]
    lines = [
        f"前置  确保 item={item} 的原值快照已记录：缺则 GET 详情只读补记；读取失败则拒绝写入",
        f"GET   /admin-api/product/products/<product-id of {item}>",
        "PUT   /admin-api/product/products/<product-id>",
        "      请求体 {name: 原名称 + ' [T165]', category/rate 原值回传, images: 当前图片列表,"
        " price: 当前价格, stock: 当前库存, expectedRevision: 当前 revision}",
        f"WRITE item={item} op=PUT /admin-api/product/products/<id> 只改 name"
        "（真实运行前先以 --steps 2 --dry-run 核对）",
        "SQL   轮询 crm_product_sync_task 至终态，再读 crm_product_sync_task_item",
        "SQL   select name, images, price, stock, status from crm_product where id = <product-id>",
    ]
    if runner.args.new_image_url:
        lines += [
            "预检  当前 images 为空 → 拒绝（无法恢复为空）；新地址已在列表里 → 拒绝（避免重复）",
            f"PUT   /admin-api/product/products/<product-id>"
            f" {{images: [{runner.args.new_image_url}] + 当前列表[1:],"
            " 其余字段当前值回传, expectedRevision: 当前 revision}",
            f"WRITE item={item} op=PUT /admin-api/product/products/<id> 改主图（只替换第一张）",
            "判定  新列表 == 旧列表则跳过写入；其余图片保留",
            "SQL   轮询任务终态，核对 crm_product.images 与任务明细全部成功",
            "POST  /admin-api/product/products/<product-id>/remote-refreshes 回查",
            "比对  remote_snapshot.images 与新列表一致；微店侧仍需负责人肉眼核对",
        ]
    else:
        lines.append("主图子步骤：未提供 --new-image-url，跳过并记未确认")
    return lines


def _plan_step3(runner, items):
    item = items[0]
    return [
        f"日志  grep 'Weidian vdian.item.get item={item}' 取 fields=，检查 shopPropertyDOS / shopProperties",
        "日志  grep 'vdian.item.update' 取回传请求体（后端目前不记录请求体）",
        "判定  参数名不一致 → 失败；参数名一致或缺失都不给 PASS：",
        "      快照不含店铺属性，往返一致无法证明，输出「需人工 / 需第二轮」",
    ]


def _plan_step4(runner, items):
    lines = []
    for item in items:
        lines += [
            f"前置  确保 item={item} 的原值快照已记录：缺则 GET 详情只读补记；读取失败则拒绝写入",
            f"GET   /admin-api/product/products/<product-id of {item}> 读当前 status"
            "（不是 0/1 则停止）",
            f"PUT   /admin-api/product/products/<product-id of {item}>/status {{status: 0 或 1}}"
            "（先切相反的，再切回当前）",
            f"WRITE item={item} op=PUT /admin-api/product/products/<id>/status",
            "SQL   每个动作轮询任务终态并读 crm_product_sync_task_item",
            "校验  crm_product.status 与明细状态",
        ]
    return lines


def _plan_step5(runner, items):
    lines = [
        "前置  确保 " + " 与 ".join(f"item={item}" for item in items)
        + " 的原值快照已记录；读取失败则拒绝写入",
    ]
    if runner.args.item_no_sku:
        no_sku = runner.args.item_no_sku
        lines += [
            f"无型号 {no_sku}：PUT /admin-api/product/products/<product-id>"
            " {name, images, price, stock: 当前库存+1, expectedRevision}",
            f"WRITE item={no_sku} op=PUT /admin-api/product/products/<id> 库存 +1",
            "SQL   读 crm_product_sync_task_item 核对 SOURCE 与 COPY 明细；"
            "副本 ID 与 --copy-of-no-sku 比较",
        ]
    else:
        lines.append("无型号子步骤：不适用（未提供无型号商品）")
    if runner.args.item_with_sku:
        with_sku = runner.args.item_with_sku
        lines += [
            f"有型号 {with_sku}：PUT /admin-api/product/products/<product-id>"
            " {name, images, price, skus: [{id, price: 首个型号+0.01, stock: 首个型号+1}, 其余原值],"
            " expectedRevision}",
            f"WRITE item={with_sku} op=PUT /admin-api/product/products/<id> 型号价格与库存",
            "SQL   select id, attr_key, price, stock from crm_product_sku where product_id = <product-id>",
            "日志  源商品型号 skuId:attrIds 取自 vdian.item.get 行；任一型号没有 skuId → 失败",
            "人工  微店侧型号结构脚本不做：新增一个型号 → 等同步 → 系统内改价触发 → 副本出现；",
            "      再删一个型号 → 副本也没有。副本每个型号的 skuId/attrIds 无日志与明细证据，需人工核对",
            "判定  系统侧通过只记 UNVERIFIED，微店侧结构变化不冒充已验收",
        ]
    else:
        lines.append("型号子步骤：不适用（未提供有型号商品），不记 PASS")
    return lines


def _plan_step6(runner, items):
    if runner.args.push_not_subscribed:
        return [
            "本次 --push-not-subscribed：负责人确认推送未订阅，第 6 步固定未确认，不查收件箱"
        ]
    item_ids = "', '".join(items)
    return [
        "SQL   SELECT seq, msg_type, change_type, status, result_reason, received_at, task_id"
        " FROM crm_weidian_push_inbox"
        f" WHERE weidian_shop_id = '<shop>' AND item_id IN ('{item_ids}')"
        " ORDER BY id",
        "判据  连续三次保存只处理一次：同一 item_id 的编辑消息恰好 3 条、done 恰好 1 条、"
        "其余 SUPERSEDED；",
        "      否则未确认（脚本不替负责人判定）",
        "SQL   crm_product_sync_task 按 trigger_type = 'WEIDIAN_CHANGE' 统计写入时段的新任务；",
        "      写入时段收到推送且没有新任务 → 回声不建任务成立；有任务或无推送 → 未确认",
        "人工  负责人在微店后台依次做：人工修改、系统修改、下单扣库存",
    ]


def _plan_step7(runner, items):
    return [
        "SQL   按本轮起始时间取 crm_product_sync_task 与 crm_product_sync_task_item 的 attempts",
        "计数  写调用 = 明细 attempts 合计（重试累加；是否含推送前回查无法区分，按上限计）",
        "计数  回查调用 = 本次刷新次数 + 已处理推送条数（每条一次回查）",
        "单列  脚本自身发出的管理端请求次数，不是微店调用，不计入合计",
        "合计  写调用 + 回查调用，并标注估算口径；一轮参考值为「副本数 × 2 + 3」",
        "扫描  明细 error_message 中的 10004 / 10005，作为每日上限证据",
    ]


def _plan_step8(runner, items):
    lines = []
    for item in items:
        lines += [
            f"GET   /admin-api/product/products/<product-id of {item}> 与第 1 步原值比较",
            "SQL   先等未结束的同步任务收尾，避免和失败的推送抢任务",
            f"PUT   /admin-api/product/products/<product-id of {item}>"
            " {name, images, price, stock 或 skus, expectedRevision}（只补差异项）",
            f"WRITE item={item} op=PUT /admin-api/product/products/<id> 恢复原值",
            f"PUT   /admin-api/product/products/<product-id of {item}>/status {{status: 原状态}}",
            "SQL   任务终态与明细，再读一次详情检查 name/images/price/category/rate/status/skus",
            "边界  微店侧新增/删除的型号按当前结构保留；型号结构恢复需人工，结果记未确认",
        ]
    return lines


def _plan_step9(runner, items):
    item = runner.args.item_with_sku
    if runner.args.sku_order == SKU_ORDER_DELETE_FIRST:
        return [
            f"前置  需要 --item-with-sku（当前 {item or '未提供'}）与 --sku-target "
            "（属性名=值，按基线顺序发送）；原值快照已记录",
            "POST  /admin-api/product/products/<product-id of "
            f"{item}>/remote-refreshes 先读一次当前型号与 sku_id",
            f"GET   /admin-api/product/products/<product-id of {item}> 回查后读当前型号与最新 revision，"
            "定位 --sku-target",
            f"PUT   /admin-api/product/products/<product-id of {item}>"
            " {name, images, price, skus: 全部现有型号去掉目标组合, expectedRevision}",
            f"WRITE item={item} op=PUT /admin-api/product/products/<id> 删除型号",
            "SQL   轮询 crm_product_sync_task 至终态，读明细（源商品明细状态与原因写入报告）",
            f"POST  /admin-api/product/products/<product-id of {item}>/remote-refreshes",
            "SQL   核对快照型号数 -1、目标组合不存在、其余型号属性/价格/库存一致；"
            "快照 attrList 保留且型号带属性名；删除前日志有目标 sku_id",
            "判定  一致且记录旧 sku_id → PASS；缺日志 → UNVERIFIED；不一致 → FAIL",
        ]
    return [
        f"前置  需要 --item-with-sku（当前 {item or '未提供'}）且为多级型号商品；"
        "原值快照已记录",
        f"GET   /admin-api/product/products/<product-id of {item}> 读当前型号与属性值",
        "选择  从 detail.skus[].attrValues 汇总每个属性分类的现有值，取一个未被任何型号占用的组合",
        f"PUT   /admin-api/product/products/<product-id of {item}>"
        " {name, images, price, skus: 全部现有型号 {id, price, stock} + 新行"
        " {attrValues, price: 现有最低价, stock: 0}, expectedRevision}",
        f"WRITE item={item} op=PUT /admin-api/product/products/<id> 新增型号",
        "SQL   轮询 crm_product_sync_task 至终态，读 crm_product_sync_task_item 的 SOURCE/COPY 明细"
        "（源商品明细状态与原因写入报告）",
        f"POST  /admin-api/product/products/<product-id of {item}>/remote-refreshes"
        "（复用 vdian.item.get 回读）",
        "SQL   核对 remote_snapshot.skus 型号数 +1、新组合的属性/价格/库存与系统一致；"
        "从 vdian.item.get 日志取新 sku_id（缺 --backend-log 记未确认）",
        "判定  系统与微店一致且日志有 sku_id → PASS；缺日志 → UNVERIFIED；不一致 → FAIL",
    ]


def _plan_step10(runner, items):
    item = runner.args.item_with_sku
    if runner.args.sku_order == SKU_ORDER_DELETE_FIRST:
        return [
            f"前置  需要同一轮先执行第 9 步（delete-first）；当前 item={item or '未提供'}",
            f"GET   /admin-api/product/products/<product-id of {item}> 读删除后的型号",
            f"PUT   /admin-api/product/products/<product-id of {item}>"
            " {name, images, price, skus: 全部现有型号 + 目标组合 "
            "{attrValues: 第 9 步基线顺序, price/stock: 删除前的值}, expectedRevision}",
            f"WRITE item={item} op=PUT /admin-api/product/products/<id> 加回型号",
            "SQL   轮询 crm_product_sync_task 至终态，读明细（源商品明细状态与原因写入报告）",
            f"POST  /admin-api/product/products/<product-id of {item}>/remote-refreshes",
            "比对  型号数回到原值、目标组合属性/价格/库存一致、其余型号 sku_id 不变；"
            "记录旧 sku_id 与新 sku_id（微店删后加回会分配新 id）",
            "判定  一致且记录新 sku_id → PASS；缺 --backend-log → UNVERIFIED；不一致 → FAIL",
        ]
    return [
        f"前置  需要同一轮先执行第 9 步；当前 item={item or '未提供'}",
        f"GET   /admin-api/product/products/<product-id of {item}> 读当前型号",
        f"PUT   /admin-api/product/products/<product-id of {item}>"
        " {name, images, price, skus: 省略第 9 步新增型号后的其余型号, expectedRevision}",
        f"WRITE item={item} op=PUT /admin-api/product/products/<id> 删除新增型号",
        "SQL   轮询 crm_product_sync_task 至终态，读明细（源商品明细状态与原因写入报告）",
        f"POST  /admin-api/product/products/<product-id of {item}>/remote-refreshes",
        "比对  remote_snapshot.skus 型号数回到原值、原有型号属性/价格/库存一致；"
        "第 10 步删除第 9 步新增型号，原有 sku_id 不变",
        "判定  一致 → PASS；缺 --backend-log 未核对 sku_id → UNVERIFIED；不一致 → FAIL",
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
    9: _plan_step9,
    10: _plan_step10,
}


# ------------------------------------------------------------------- args
def parse_args(argv):
    parser = argparse.ArgumentParser(
        description="ADR-041 §9 微店源商品同步验收脚本（任务 165）。不执行真实调用时加 --dry-run。",
        epilog=(
            "预览环境前置：后端以 TCRM_PRODUCT_SYNC_ENABLED=true 启动；"
            "TCRM_WEIDIAN_WRITE_ALLOWLIST 包含本次商品 id；"
            "预览库 crm_weidian_shop_auth 有该店铺的有效 token（可用 --import-token-file 导入）。"
        ),
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument("--base-url", required=True, help="预览环境后端地址，如 http://127.0.0.1:8890")
    parser.add_argument(
        "--dsn",
        required=True,
        help="预览库 DSN，只接受不带口令的 URI：postgresql://host:port/db；用户名与口令用 PGUSER/PGPASSWORD",
    )
    parser.add_argument("--shop-id", required=True, help="微店店铺 ID（crm_shop.weidian_shop_id）")
    parser.add_argument(
        "--item-no-sku",
        help="无型号测试商品的微店 item id；与 --item-with-sku 至少提供一个",
    )
    parser.add_argument(
        "--item-with-sku",
        help="有型号测试商品的微店 item id；只给这一个时第 5 步只走型号分支",
    )
    parser.add_argument(
        "--new-image-url",
        help="第 2 步改主图用的 https 图片地址（只替换列表第一张）；不提供则跳过主图子步骤并记未确认",
    )
    parser.add_argument(
        "--import-token-file",
        metavar="PATH",
        help=(
            "可选：0600 文件，内容是微店 access_token 明文；真实运行时用环境变量 TCRM_SECRET_KEY"
            "（预览密钥，Base64 32 字节）加密后写入预览库 crm_weidian_shop_auth，"
            "不输出 token 或密钥；dry-run 不读取"
        ),
    )
    parser.add_argument(
        "--import-token-expires-at",
        metavar="ISO8601",
        help="可选：与 --import-token-file 一起设置 access_expires_at（UTC，如 2026-12-17T00:00:00Z）；不提供保留原值",
    )
    parser.add_argument(
        "--push-not-subscribed",
        action="store_true",
        help="负责人确认本次推送未订阅：第 6 步固定未确认，不按收件箱证据判读",
    )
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
        help=(
            "选做步骤，逗号分隔，可取值 1～10，默认 1,2,3,4,5,6,7,8；"
            "第 9/10 步走系统内型号增删，需要 --item-with-sku；第 10 步需要同时选第 9 步"
        ),
    )
    parser.add_argument(
        "--sku-order",
        choices=[SKU_ORDER_ADD_FIRST, SKU_ORDER_DELETE_FIRST],
        default=SKU_ORDER_ADD_FIRST,
        help=(
            "第 9/10 步的顺序：add-first（默认）先加一个未占用组合再删；"
            "delete-first 先删 --sku-target 指定的现有型号再加回，适用于属性组合已占满的商品"
        ),
    )
    parser.add_argument(
        "--sku-target",
        metavar="ATTR=VALUE[,ATTR=VALUE...]",
        help=(
            "delete-first 必填：目标型号的属性名=属性值，逗号分隔；"
            "属性名与值按基线型号的顺序发送，参数顺序不限"
        ),
    )
    parser.add_argument("--dry-run", action="store_true", help="只打印计划，不联网、不连库")
    parser.add_argument(
        "--confirm-write",
        action="store_true",
        help="负责人已授权本次真实写入（仅命令行列出的测试商品）；非 --dry-run 选择写步骤时必填",
    )
    parser.add_argument("--report", help="markdown 报告输出路径")
    parser.add_argument(
        "--backend-log",
        help="从预览环境导出的后端日志文件；第 1 步取字段名，第 3 步取回传参数名，第 9/10 步取 vdian.item.get 的 skuId",
    )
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
    for name in ("item_no_sku", "item_with_sku"):
        value = getattr(args, name)
        if value is not None and not re.fullmatch(r"[0-9]{1,32}", value):
            fail(f"--{name.replace('_', '-')} 必须是数字字符串：{value!r}")
    for item in args.copy_of_no_sku:
        if not re.fullmatch(r"[0-9]{1,32}", item):
            fail(f"--copy-of-no-sku 必须是数字字符串：{item!r}")
    if args.copy_of_no_sku and not args.item_no_sku:
        fail("--copy-of-no-sku 需要同时提供 --item-no-sku（副本只对无型号商品有意义）")
    all_ids = [item for item in (args.item_no_sku, args.item_with_sku) if item]
    all_ids += list(args.copy_of_no_sku)
    if len(set(all_ids)) != len(all_ids):
        fail("商品 ID 必须互不相同，避免对同一个商品重复写入")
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
                "--new-image-url 必须是 https://host/path，"
                "不能带 query、fragment、@、用户名或口令"
            )
    try:
        steps = [int(part) for part in args.steps.split(",") if part.strip()]
    except ValueError:
        fail("--steps 必须是逗号分隔的数字")
    if not steps or any(step not in STEP_ORDER for step in steps):
        fail("--steps 只能取 1～10")
    args.step_set = set(steps)
    if args.step_set & {9, 10} and not args.item_with_sku:
        fail("第 9/10 步需要 --item-with-sku（有多级型号的测试源商品）")
    if 10 in args.step_set and 9 not in args.step_set:
        fail("--steps 10 需要与 9 同时选择（第 10 步删除第 9 步新增的型号）")
    if args.import_token_expires_at and not args.import_token_file:
        fail("--import-token-expires-at 需要同时提供 --import-token-file")
    if args.import_token_expires_at:
        try:
            parsed_expiry = datetime.fromisoformat(
                args.import_token_expires_at.replace("Z", "+00:00")
            )
        except ValueError:
            fail("--import-token-expires-at 必须是 ISO-8601 时间（UTC）")
        if parsed_expiry.tzinfo is None:
            fail("--import-token-expires-at 必须带时区（例如 Z）")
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
        if not {9, 10} <= args.step_set:
            fail("--sku-target 只用于第 9、10 步，需要同时选择这两步")
    if args.sku_order == SKU_ORDER_DELETE_FIRST:
        if not {9, 10} <= args.step_set:
            fail("--sku-order delete-first 需要同时选择第 9、10 步，避免删了不加回")
        if not args.sku_target:
            fail("--sku-order delete-first 需要 --sku-target 指定要删除的现有型号（属性名=值）")
    if not args.dry_run:
        if not args.token and not (args.username and args.password):
            fail("真实运行需要 --token 或 --username 与 --password")
        if args.password and not args.username:
            fail("--password 需要同时给 --username")
        if args.step_set & WRITE_STEPS and not args.confirm_write:
            write_list = ",".join(
                str(step) for step in STEP_ORDER if step in args.step_set & WRITE_STEPS
            )
            fail(
                f"选择写步骤 {write_list} 需要 --confirm-write（负责人已授权对指定测试商品写入）；"
                "默认不执行写操作，可先用 --dry-run 核对计划"
            )
    return args


def main(argv=None):
    args = parse_args(sys.argv[1:] if argv is None else argv)
    try:
        return Runner(args).run()
    except VerifyError as exc:
        print(f"错误：{exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
