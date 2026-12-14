# 验收脚本

## 微店源商品同步验收（任务 165）

`weidian_sync_verify.py` 用来在**预览环境**上执行 [ADR-041](../../docs/06-架构决策/ADR-041-源商品双向同步与微店消息推送.md) 第 9 节的验收：通过管理端接口驱动后端真实调用微店，用只读 SQL 读同步任务、同步状态与推送收件箱，逐步记录操作、预期、实际与证据，最后输出控制台表格和 markdown 报告。真实微店只有正式环境具备调用条件，本地开发按 ADR-041 用模拟微店测试，所以这个脚本只在预览环境运行，且**只操作命令行指定的测试商品**。

### 前提

- 预览环境已部署包含任务 166～171、175、178 的后端；写操作白名单 `crm.weidian.write-allowlist` 里只有本次的两个测试商品 id。白名单由任务 178 实现，不在脚本里兜底。
- 一个无型号测试商品、一个有型号测试商品，各自至少两个由本系统复制流程创建的副本；副本只作为只读参考，用 `--copy-of-no-sku` 传入无型号商品的副本 id。
- 管理端令牌。登录接口需要图形验证码，脚本识别不了，实际用 `--token`；`--username --password` 只在验证码关闭时可用（例如预览库单独关掉）。
- 本机有 `psql`（PostgreSQL 客户端）。脚本只用它做只读查询，不写数据库。
- 可选：从预览环境导出的后端日志文件，`--backend-log`。第 1 步靠这条日志回答「`vdian.item.get` 返回了哪些字段」（后端只记字段名，不记值）；第 3 步靠日志里的 `vdian.item.update` 行判断回传参数名。后端目前不记录回传请求体，第 3 步通常只能给出「需第二轮验证」。

### 命令

```bash
python3 scripts/verify/weidian_sync_verify.py \
  --base-url http://127.0.0.1:8890 \
  --dsn 'postgresql://...@127.0.0.1:55432/tcrm_preview' \
  --shop-id <weidian_shop_id> \
  --item-no-sku <itemId> --item-with-sku <itemId> \
  [--copy-of-no-sku <itemId> ...] \
  [--username admin --password ... | --token <jwt>] \
  [--steps 1,2,4] [--dry-run] [--report /tmp/165-report.md] \
  [--backend-log /tmp/crm-admin.log] [--continue-on-fail] [--wait-seconds 180]
```

先跑一次 `--dry-run` 核对每一步的 HTTP 方法、路径、请求体摘要和 SQL。`--dry-run` 不联网、不连库，可以在本机跑。

### 步骤与 ADR-041 第 9 行的对应

| 步骤 | 类型 | ADR-041 §9 行 | 做什么 |
|---|---|---|---|
| 1 | 只读 | 第 3 行 | 对两个测试商品各做一次「从微店刷新」，等任务结束；读 `crm_product_sync_task` / `crm_product_sync_task_item` / `crm_product_sync_state.remote_snapshot`，记 `crossedPrice`、`weight`、`skus`、`attrList`、`cate_ids`、`itemDeliveryDTOs`、`itemTemplateInfo` 在不在；比对系统名称、图片、价格、库存、状态、型号与快照 |
| 2 | 写 | 第 1 行 | 只改无型号测试商品的名称（`PUT /admin-api/product/products/{id}`，回传 `images`、`category`、`rate` 与 `expectedRevision`），等推送完成；输出非同步字段清单，微店侧标注「负责人肉眼核对」 |
| 3 | 只读 | 第 9 行 | 回查字段与回传请求体里的店铺属性参数名（`shopPropertyDOS` / `shopProperties`）是否一致；缺证据输出「需第二轮验证」 |
| 4 | 写 | 第 2 行 | 两个测试商品各下架再上架（`PUT .../status`），核对系统状态、同步状态与任务明细 |
| 5 | 写 | 第 4 行 | 无型号商品改库存；有型号商品改第一个型号的价格与库存；核对源商品与副本的明细结果，副本 id 与 `--copy-of-no-sku` 比较 |
| 6 | 只读 | 第 5～7 行 | 按店铺与商品 id 查 `crm_weidian_push_inbox`，列出 `seq/msg_type/change_type/status/result_reason/received_at`；给出「连续保存被合并」「系统自身写入不建任务」的判断依据 |
| 7 | 只读 | 第 8 行 | 从任务明细的尝试次数、本轮回查次数与收件箱处理数推导本轮微店调用量；`10004/10005` 记为上限证据，没有就写「未确认」 |
| 8 | 写 | 收尾 | 用第 1 步记录的原值恢复第 2/4/5 步改过的系统字段，并逐项校验 |

第 2、4、5、8 步是写操作：每次请求前打印 `WRITE item=<id> op=<...>`。第 8 步自动恢复只在本次运行记录过原值、且 `--steps` 包含 8 时执行；某一步失败后默认停下，写过的字段仍会自动走一遍第 8 步。

### 安全约束

- 只写 `--item-no-sku` 与 `--item-with-sku`；启动时校验 id 非空、为数字且互不相同，任何其它 id 一律拒绝。副本只读。
- 不打印、不写报告：token、口令、数据库密码（DSN 里的密码搬到 `PGPASSWORD`，报告只显示去掉密码的 DSN）。
- 数据库只读。脚本不改状态、不删数据。
- 失败即停（`--continue-on-fail` 可继续），已完成的步骤与证据照常写进报告。

### 输出

- 控制台：步骤 / 类型 / 预期 / 实际 / 结果表，以及每步的证据行。
- `--report`：markdown 报告，包含环境（密码已去掉）、结果表、逐步证据、第 1 步记录的原值（第 8 步据此恢复）、停止原因。

第 3、6 步的结论需要人工判读：脚本给证据，最终口径由负责人和复核表确认。第 1 步的字段清单依赖 `--backend-log`，没提供时第 3 行记「未验证」。
