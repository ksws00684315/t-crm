# 验收脚本

## 微店源商品同步验收（任务 165）

`weidian_sync_verify.py` 用来在**预览环境**上执行 [ADR-041](../../docs/06-架构决策/ADR-041-源商品双向同步与微店消息推送.md) 第 9 节的验收：通过管理端接口驱动后端真实调用微店，用只读 SQL 读同步任务、同步状态与推送收件箱，逐步记录操作、预期、实际与证据，最后输出控制台表格和 markdown 报告。真实微店只有正式环境具备调用条件，本地开发按 ADR-041 用模拟微店测试，所以这个脚本只在预览环境运行，且**只操作命令行指定的测试商品**。

### 前提

- 预览环境已部署包含任务 166～171、175、178 的后端；写操作白名单 `crm.weidian.write-allowlist` 里只有本次的测试商品 id。白名单由任务 178 实现，不在脚本里兜底。
- 任务 180 的第 9、10 步还要求：预览后端以 `TCRM_PRODUCT_SYNC_ENABLED=true` 启动；`TCRM_WEIDIAN_WRITE_ALLOWLIST` 包含该测试商品 id；预览库 `crm_weidian_shop_auth` 有该店铺的有效 token（可用 `--import-token-file` 显式导入，见下文）。
- 测试商品至少提供一个：无型号用 `--item-no-sku`，有型号用 `--item-with-sku`，可同时给。副本只作为只读参考，用 `--copy-of-no-sku` 传入无型号商品的副本 id，因此必须同时给 `--item-no-sku`。只给一个商品时脚本进入单商品模式（见下文）。
- 管理端令牌。登录接口需要图形验证码，脚本识别不了，实际用 `--token`；`--username --password` 只在验证码关闭时可用（例如预览库单独关掉）。
- 本机有 `psql`（PostgreSQL 客户端）。脚本默认只用它做只读查询；唯一例外是显式传 `--import-token-file` 时写 `crm_weidian_shop_auth` 一行（见「安全边界」），其余不写数据库。
- `--dsn` 只接受标准 URI（`postgresql://user:password@host:port/db`）。密码经 `PGPASSWORD` 传给 psql，不出现在 argv、日志和报告里；`host=...` 这类 key=value 写法会被拒绝。
- 可选：从预览环境导出的后端日志文件，`--backend-log`。第 1 步靠这条日志回答「`vdian.item.get` 返回了哪些字段」，并核对每个型号的 `skuId` 与属性 ID；第 3 步靠日志里的 `vdian.item.update` 行判断回传参数名。后端目前不记录回传请求体，第 3 步通常只能给出「需人工 / 第二轮」。

### 命令

```bash
# 口令只放在环境变量里；--dsn 只写 host:port/db
PGHOST=127.0.0.1 PGPORT=55432 PGDATABASE=tcrm_preview \
PGUSER=<user> PGPASSWORD=<password> \
python3 scripts/verify/weidian_sync_verify.py \
  --base-url http://127.0.0.1:8890 \
  --dsn 'postgresql://127.0.0.1:55432/tcrm_preview' \
  --shop-id <weidian_shop_id> \
  [--item-no-sku <itemId>] [--item-with-sku <itemId>] \
  [--new-image-url https://.../main.jpg] \
  [--copy-of-no-sku <itemId> ...] \
  [--username admin --password ... | --token <jwt>] \
  [--steps 1,2,4] [--sku-order add-first|delete-first] \
  [--sku-target '颜色分类=紫色,尺码=XXL'] \
  [--dry-run] [--report /tmp/165-report.md] \
  [--backend-log /tmp/crm-admin.log] [--wait-seconds 180] \
  [--import-token-file /tmp/weidian-token.txt] [--import-token-expires-at 2026-12-17T00:00:00Z] \
  [--confirm-write]
```

两个 item 至少给一个；只给一个时进入单商品模式，`--dry-run` 也只出现这一个商品。

任务 165 的真实店铺只提供一个有型号商品（店铺 `1846628383`，item `7933077648`，25 个型号），因此实际命令是：

```bash
python3 scripts/verify/weidian_sync_verify.py \
  --base-url http://127.0.0.1:8890 \
  --dsn 'postgresql://127.0.0.1:55432/tcrm_preview' \
  --shop-id 1846628383 --item-with-sku 7933077648 \
  --new-image-url https://.../main.jpg \
  --push-not-subscribed \
  --confirm-write \
  --token <jwt> --report /tmp/165-report.md
```

本次推送未订阅，所以真实运行带 `--push-not-subscribed`：第 6 步固定为「未确认（负责人确认推送未订阅）」，不因收件箱里恰好有记录而判通过。

没有 `--continue-on-fail`：失败即停，已尝试写入时自动执行第 8 步恢复。

非 `--dry-run` 运行只要选择的步骤包含写步骤（2、4、5、8、9、10）就必须加 `--confirm-write`；默认 `--steps` 含写步骤，因此未确认的默认真实运行会被拒绝，不发出任何请求。`--dry-run` 不需要 `--confirm-write`。

先跑一次 `--dry-run` 核对每一步的 HTTP 方法、路径、请求体摘要和 SQL。`--dry-run` 不联网、不连库，可以在本机跑。

### 第 9/10 步的顺序

默认 `--sku-order add-first`：先加一个未被占用的组合，再删掉它。属性组合已全部被型号占用的商品（例如真实测试商品 `7933077648` 的 25 个组合）没有空组合可加，改用：

```bash
--steps 9,10 --sku-order delete-first --sku-target '颜色分类=紫色,尺码=XXL'
```

`--sku-target` 每项 `属性名=值`，逗号分隔，参数顺序不限；脚本用基线型号的 `attrValues` 顺序发送，属性和值都必须与现有型号完全一致。`delete-first` 必须同时选择第 9、10 步，避免删了不加回。第 9 步删除前先做一次 `remote-refreshes`，用 `vdian.item.get` 日志取旧 `sku_id`；第 10 步加回后记录新 `sku_id`。缺 `--backend-log` 时两步仍执行，但记 `UNVERIFIED`。`--sku-target` 也可以用于 `add-first`：该组合必须未被占用，脚本把它作为新增行。

删除后基线快照必须保留 `attrList`（后端沿用规则），快照型号必须带属性名；否则第 9 步判失败，不继续加回。快照一律通过 `product_row` 的字典读取（`db.one` 返回字典），不把查询结果当文本处理。

### 步骤与 ADR-041 第 9 行的对应

| 步骤 | 类型 | ADR-041 §9 行 | 做什么 |
|---|---|---|---|
| 1 | 只读 | 第 3 行 | 对每个测试商品各做一次「从微店刷新」，等任务结束；读 `crm_product_sync_task` / `crm_product_sync_task_item` / `crm_product_sync_state.remote_snapshot`，记 `crossedPrice`、`weight`、`skus`、`attrList`、`cate_ids`、`itemDeliveryDTOs`、`itemTemplateInfo` 在不在；比对系统名称、图片、价格、库存、状态、型号与快照。快照里任一必需字段缺失 → 该行未确认（即使日志证明微店返回了它）；型号没有 `skuId`、型号数与日志不一致 → 失败 |
| 2 | 写 | 第 1 行 | 改第 2 步目标商品的名称（有 `--item-no-sku` 时用它，否则用唯一的有型号商品；`PUT /admin-api/product/products/{id}`，回传 `images`、`category`、`rate` 与 `expectedRevision`），等推送完成；再改主图（`--new-image-url`，未提供则跳过该子步并记未确认）。主图指列表第一张，新列表 = `[new_url] + 旧列表[1:]`，其余图片保留；商品当前图片为空、或新地址已在图片列表里时预检拒绝。核对系统 `crm_product.images`、回查快照 `remote_snapshot.images` 与任务明细；输出非同步字段清单，微店侧标注「负责人肉眼核对」 |
| 3 | 只读 | 第 9 行 | 回查字段与回传请求体里的店铺属性参数名（`shopPropertyDOS` / `shopProperties`）。参数名不一致 → 失败；一致或缺失都不给通过：快照不含店铺属性，往返一致无法证明，输出「需人工 / 第二轮」 |
| 4 | 写 | 第 2 行 | 每个测试商品各下架再上架（`PUT .../status`），核对系统状态、同步状态与任务明细 |
| 5 | 写 | 第 4 行 | 无型号商品改库存；有型号商品改第一个型号的价格与库存；核对源商品与副本的明细结果，副本 id 与 `--copy-of-no-sku` 比较。只给 `--item-no-sku` 时型号子步骤记「不适用（未提供有型号商品）」；只给 `--item-with-sku` 时无型号子步骤记「不适用（未提供无型号商品）」，只走型号分支。微店侧新增/删除型号由人工在微店后台操作；源商品型号 `skuId:attrIds` 从日志核对，副本侧没有证据 → 未确认 |
| 6 | 只读 | 第 5～7 行 | 按店铺与商品 id 查 `crm_weidian_push_inbox`，列出 `seq/msg_type/change_type/status/result_reason/received_at`；断言「连续三次保存产生恰好 3 条编辑消息：done 恰好 1 条、其余 SUPERSEDED」与「写入时段没有新的 `trigger_type='WEIDIAN_CHANGE'` 任务」；证据不足 → 未确认。带 `--push-not-subscribed` 时固定未确认，不查收件箱 |
| 7 | 只读 | 第 8 行 | 写调用（明细 `attempts`）、回查调用（刷新次数 + 已处理推送）、脚本自身管理端请求分开计数；估算口径写在证据里；扫任务明细与收件箱 `error_message` 里的 `10004/10005`，命中记为上限证据，没有就写「未确认」 |
| 8 | 写 | 收尾 | 用第 1 步记录的原值恢复第 2/4/5 步改过的系统字段（name/images/price/category/rate/status/skus），并逐项校验；若商品处于冲突态，恢复系统侧原值后调用 `sync-conflict/resolutions {"decision":"SYSTEM"}` 把系统值推回微店并清除冲突（等待随后的 MANUAL 任务 completed）；任务未创建时快速失败；微店侧新增或删除的型号按当前结构保留，结构恢复需人工 |
| 9 | 写 | 任务 180 补验 | `add-first`（默认）：经 `PUT /admin-api/product/products/{id}` 在有多级型号的 `--item-with-sku` 源商品上新增一个「现有属性值组合」的型号（价格取现有最低价、库存 0），等同步任务终态，再经 `remote-refreshes`（复用 `vdian.item.get` 日志通道）核对微店型号数 +1、属性/价格/库存与系统一致并记录新 `sku_id`。`delete-first`：先刷新取基线，删除 `--sku-target` 指定的现有型号，等任务终态并核对型号数 -1、目标组合不存在、其余型号一致，快照 `attrList` 保留且型号带属性名，记录旧 `sku_id` |
| 10 | 写 | 任务 180 补验 | `add-first`：把第 9 步新增的型号经同一接口删掉，等同步任务终态，再经 `remote-refreshes` 核对型号数回到原值、原有型号属性/价格/库存一致；原有 `sku_id` 不变。`delete-first`：按第 9 步记录的基线属性顺序、价格、库存把该组合加回，等任务终态，核对型号数回到原值、其余型号 `sku_id` 不变，并记录新旧 `sku_id`（微店删后加回会分配新 id） |

第 2、4、5、8、9、10 步是写操作：每次请求前打印 `WRITE item=<id> op=<...>`。写请求发出前先把这次写入标记为「已尝试」：超时或 5xx 也按可能已经落库处理，照样走第 8 步恢复。任何写步骤执行前都会先确保该商品的原值快照存在，缺则只读补记，读不到就拒绝写入。某步失败后停止，已尝试写入时自动执行第 8 步（无论 `--steps` 是否包含 8）。等待同步任务时若返回 `status=conflict`（或商品已处于冲突态），立即停止该商品后续编辑并以冲突任务 id 失败，不空等新任务。

### 安全约束

- 只写命令行给出的 `--item-no-sku` / `--item-with-sku`（至少一个）；启动时校验 id 为数字且互不相同，任何其它 id 一律拒绝。副本只读。
- DSN 不能带口令：userinfo 里的 `user:pass@`、query 里的 `password=`、以及多于一个未转义的 `@` 都会在启动时被拒绝，报错不回显 DSN。用户名移到 `PGUSER`，口令只经 `PGPASSWORD` 环境变量；argv、日志与报告只出现 `host:port/db`。
- `--new-image-url` 只接受 `https://host/path`：带 query、fragment、`@`、用户名/口令或空白的地址在启动时拒绝，避免签名或令牌进入日志与报告。商品当前图片为空时拒绝改主图（改完无法恢复为空，编辑接口要求 images 非空）；新地址已在该商品图片列表里时也拒绝（避免 `[a,n] -> [n,n]` 重复）。
- `--copy-of-no-sku` 必须同时提供 `--item-no-sku`；只给有型号商品时副本参数不适用，脚本报错。
- 不打印、不写报告：token、口令、数据库密码。
- 数据库默认只读。唯一写库路径是显式提供 `--import-token-file` 时：从 0600 文件读取明文 `access_token`，用环境变量 `TCRM_SECRET_KEY` 按 `SecretCipher` v1（AES-256-GCM）加密后更新预览库 `crm_weidian_shop_auth` 的 `access_token_cipher`/`status`（及可选 `access_expires_at`）；不打印 token 或密钥，`--dry-run` 不读取该文件。
- 第 9/10 步只写 `--item-with-sku` 指定的商品；记录微店 `sku_id` 需要 `--backend-log` 读取 `vdian.item.get`（缺日志记未确认）。第 10 步必须与第 9 步同轮执行。 `--sku-order delete-first` 需要 `--sku-target`，且必须与第 9 步同轮选择。
- 失败即停，没有放大型开关；已完成的步骤与证据照常写进报告，已尝试写入的字段自动恢复。
- 写操作必须带 `--confirm-write`（负责人已授权对命令行指定的测试商品写入）；`--dry-run` 和只选只读步骤时不需要。

### 输出

- 控制台：步骤 / 类型 / 预期 / 实际 / 结果表，以及每步的证据行。
- `--report`：markdown 报告，包含环境（预览库只写 `host:port/db`）、结果表、逐步证据、原值快照（第 8 步据此恢复）、停止原因。

### 结果取值

- **PASS**：每一步都在有证据的前提下才会给出；缺字段、缺日志、缺型号 `skuId` 或无法证明往返一致时不给 PASS。
- **FAIL**：系统字段与快照不一致、日志与快照不一致、任务明细失败、恢复后仍有差异。失败后停止并自动收尾。
- **UNVERIFIED（未确认）**：证据不足或需要人工在微店后台确认。第 3 步一定落在这一档，第 5 步的微店侧型号结构、第 6 步的推送判据在缺证据时也落在这一档。
- **SKIP**：本次没有选择该步骤，或因前序失败没有执行。

第 3、6 步的结论需要人工判读：脚本给证据，最终口径由负责人和复核表确认。第 1 步的字段清单与型号 `skuId` 依赖 `--backend-log`，没提供时第 3 行记「未确认」。

数据库行里的型号 id 是整数，商品详情接口返回的是字符串；脚本在第 1、5、8 步比较型号 id 与 `attrKey` 时统一转成字符串，避免类型不一致误判。

### 单商品模式

只给一个商品时，脚本只刷新、只写这一个商品，`--dry-run` 也不会出现第二个商品。允许的操作与负责人 2026-12-14 的授权一致：改名、上架、下架、改库存、改主图。

**只给 `--item-no-sku`（单无型号商品）**

| 步骤 | 结果预期 |
|---|---|
| 1 回查 | 有 `--backend-log` 且必需字段齐全 → PASS；缺日志或快照缺字段 → 未确认 |
| 2 改名 / 改主图 | 提供 `--new-image-url` 且系统、快照、明细都一致 → PASS；未提供 → 未确认；名称或主图不一致 → FAIL |
| 3 店铺属性 | 未确认（需人工 / 第二轮） |
| 4 上下架 | 下架与上架各成功 → PASS |
| 5 库存与型号 | 库存修改成功，但型号子步骤「不适用（未提供有型号商品）」→ 未确认，不记 PASS |
| 6 消息推送 | 加 `--push-not-subscribed` → 固定未确认（负责人确认推送未订阅）；不加时按收件箱证据判读 |
| 7 调用量 | 有调用记录 → PASS；没有可计数记录 → 未确认；命中 `10004/10005` 记上限证据 |
| 8 收尾 | 有写入 → 恢复并校验 name/images/price/category/rate/status/stock → PASS；没有写入 → SKIP |

**只给 `--item-with-sku`（单有型号商品）**

第 2 步的改名与主图作用于该有型号商品。第 5 步只走型号分支：检查该商品有型号、每个型号 `price/stock` 非空（空则提示先运行第 1 步），改第一个型号 `price + 0.01`、`stock + 1`，回读 `crm_product_sku` 断言价格、库存与任务明细成功；无型号子步骤记「不适用（未提供无型号商品）」。`--copy-of-no-sku` 不适用。

| 步骤 | 结果预期 |
|---|---|
| 1 回查 | 有 `--backend-log` 且字段与 25 个型号的 `skuId` 齐全 → PASS；否则未确认 |
| 2 改名 / 改主图 | 同单无型号；主图只替换列表第一张，其余保留 |
| 3 店铺属性 | 未确认（需人工 / 第二轮） |
| 4 上下架 | 下架与上架各成功 → PASS |
| 5 库存与型号 | 型号价格/库存与明细成功，但无型号子步骤「不适用（未提供无型号商品）」，微店侧型号结构需人工 → 未确认，不记 PASS |
| 6 消息推送 | 加 `--push-not-subscribed` → 固定未确认；不加时按收件箱证据判读 |
| 7 调用量 | 有调用记录 → PASS；没有可计数记录 → 未确认；命中 `10004/10005` 记上限证据 |
| 8 收尾 | 有写入 → 恢复并校验 name/images/price/category/rate/status/skus → PASS；没有写入 → SKIP |

改主图的预检（两种单商品模式相同）：商品当前 `images` 为空时拒绝（改完无法恢复为空）；`--new-image-url` 已在该商品图片列表里时拒绝（避免重复）；地址本身不能带 query、fragment、`@`、用户名/口令或空白。

## 源商品同步交付验收（发布开关配合，不含消息推送）

交付验收在任务 165 脚本之外覆盖：有/无型号首次接入、删型号后无 `attrList` 状态（有基线继续同步；无基线首次导入报错可读且不假成功）、无型号 `stock.update` 真实调用、系统内价格/型号增删与多属性限制、至少两个经复制流程创建的有效副本及其属性 ID 映射和 `sku.add`/`sku.delete`、失败/部分失败重试（需外部已有 `partial_failed` 样本）/冲突（`SYSTEM`/`WEIDIAN`）/未授权分支、按后端 `Weidian API method=...` 日志逐方法统计调用量和收尾清理；脚本不改店铺状态。

- 脚本：`weidian_delivery_verify.py`（复用 `weidian_sync_verify.py` 的 `psql`/HTTP/AES/同步状态 helper）。
- 逐条验收清单、负责人授权与准备事项、运行命令、判定标准、清理清单见 [`weidian_delivery_acceptance.md`](weidian_delivery_acceptance.md)。
- 脚本默认只读（`--steps` 缺省为 `1`）；写步骤必须同时选择第 8 步恢复并带 `--confirm-write`，真实运行第 2～7 步需要 `--backend-log`。先跑 `--dry-run` 核对计划；不联网、不调用真实微店。
- 发布开关（`TCRM_PRODUCT_SYNC_ENABLED=true`、`TCRM_WEIDIAN_PUSH_ENABLED=false`）的正式环境设置、核对与回滚见 `deploy/README.md`「源商品同步开关」与 `deploy/RUNBOOK-ALIYUN.md` 第 6.3 节；主机上遗留的 `deploy/product-sync.enabled.yml` 覆盖文件已废弃，清理步骤见同一节。
