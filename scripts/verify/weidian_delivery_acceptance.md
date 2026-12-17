# 源商品双向同步交付验收清单与运行说明（不含微店消息订阅推送）

- 适用：ADR-041 源商品双向同步交付验收（链接管理 / 源商品管理）。
- 明确不含：微店消息订阅与推送（`weidian.item.change`）。本轮 `TCRM_WEIDIAN_PUSH_ENABLED` 保持关闭，不验收推送、域名校验、订阅、收件箱、防抖与回声拦截；任务 165 的第 6 步推送判读沿用其原报告，不在本清单重复。
- 执行脚本：`scripts/verify/weidian_delivery_verify.py`（配套任务 165 的 `weidian_sync_verify.py`，复用其 `psql`/HTTP/AES 与同步状态 helper）。
- 环境：只在负责人指定的**预览环境**或经明确授权的**正式环境**执行；默认只读。脚本不修改后端、前端、数据库结构、容器环境或仓库外文件，所有业务写入经后端管理端接口，真实微店写入由后端同步工人发出。

## 1. 运行前负责人授权与准备事项

必须先逐项确认并在验收记录中写明负责人、时间、环境和目标商品：

1. **授权范围**：负责人书面确认本次允许写入的环境（预览或正式）、店铺 `weidian_shop_id`、源商品 item id（`--item-no-sku` / `--item-with-sku`）、无基线缺 `attrList` 测试商品 id（如做第 2 项分支）、经复制流程创建的有效副本 item id（至少 2 个）以及允许的操作：改名、改图、改价格、上下架、改库存、型号价格/库存、增删型号（仅现有属性值组合）、冲突处理、店铺停用演练、`partial_failed` 重试。未列出的商品一律不写。
2. **干净测试店铺/商品**：使用干净测试店铺和测试商品；确认没有真实在用/待发货商品会被改动。测试前保存微店后台快照（标题、图片、价格、上下架、库存、型号属性与 `sku_id`、非同步字段）。副本必须经系统复制流程创建并有效（`crm_kol_item.valid_to IS NULL`），与源商品映射正确；至少 2 个。
3. **后端开关与白名单**：
   - 预览：`TCRM_PRODUCT_SYNC_ENABLED=true`，`TCRM_WEIDIAN_PUSH_ENABLED=false`，`TCRM_WEIDIAN_WRITE_ALLOWLIST` 只列出本轮测试商品 id（含源商品、副本与 `--fresh-no-attrlist-item`；否则副本写入被任务 178 白名单拒绝）。
   - 正式：按 `deploy/README.md`「源商品同步开关」用 `deploy/.env` 开启 `TCRM_PRODUCT_SYNC_ENABLED=true`、保持 `TCRM_WEIDIAN_PUSH_ENABLED=false`，`TCRM_WEIDIAN_WRITE_ALLOWLIST` 保持空（否则正式写会被白名单按预览口径限制）。
   - 运行前用 `deploy/scripts/release.sh status` 核对 `.env` 与 `crm-admin` 容器实际环境变量；脚本不读取容器环境。
4. **授权令牌**：`crm_weidian_shop_auth` 对应店铺为 `AUTHORIZED` 且在有效期内；如需导入，使用 0600 文件 + 环境变量 `TCRM_SECRET_KEY`，参考任务 165 脚本 `--import-token-file`，本轮交付脚本不承担 token 导入。脚本自身用管理端 `--token`（或验证码关闭时的 `--username/--password`）；店铺停用/恢复分支需要 `SUPER_ADMIN` 角色。
5. **后端日志**：导出目标后端 `crm-admin` 日志到本机安全路径（如 `/tmp/<run>/crm-admin.log`），传给 `--backend-log`。脚本从该文件取 `vdian.item.get` 字段/型号、以及后端 `WeidianClient` 每次调用的 `Weidian API method=...` 行。真实运行第 2～7 步没有日志直接拒绝。
6. **无基线缺 `attrList` 商品**（第 2 项分支）：准备一个 CRM 中有源商品行但**没有历史同步基线**、且微店当前 `vdian.item.get` 因删过型号而不返回 `attrList` 的测试商品；该商品会保持 `FAILED`/`incomplete` 状态，验收后按清理清单在预览库处理，绝不在正式库清理。
7. **冲突分支**（第 6 项）：需负责人先在微店后台仅对测试商品制造一次与基线不同的同步字段变化（例如改标题），使系统能检测到 `conflict` 任务；脚本用 `--conflict-decision SYSTEM` 或 `WEIDIAN` 处理。另一个决定需再制造一次冲突后重跑。不要为观察推送调整任何环境。
8. **未授权分支**（第 6 项）：脚本不改授权表。如需实测，只允许在**预览库**对测试店铺临时执行 `UPDATE crm_weidian_shop_auth SET status='EXPIRED' WHERE shop_id = <测试店铺 CRM shop id> AND is_deleted = false`（执行前备份该行原值），随后以 `--steps 6,8` 运行第 6 步观察只读失败反馈，验证后立即恢复原值 `AUTHORIZED`（或原状态）并复核。正式环境禁止执行该 SQL。
9. **部分失败重试**（第 6 项）：需至少一个位于**其它已启用且已授权店铺**的有效副本，且运行账号可停用/恢复该副本店铺；若副本与源商品同店，脚本无法在不影响源商品的前提下制造 `partial_failed`，该项记未确认并需先准备独立店铺副本。
10. **安全**：token、口令、`TCRM_SECRET_KEY`、数据库密码不写入仓库、命令行历史、报告或提交；`--dsn` 不带口令，凭据仅通过 `PGUSER/PGPASSWORD` 与 `TCRM_*`/环境变量传入。`--new-image-url` 只接受无 query/fragment/`@`/空白/凭据的 `https://host/path`。验收报告与原始日志保存在宿主受控临时目录，验收后删除临时 token/日志（仓库只保留不含凭据的结论）。

## 2. 脚本用法与安全约定

```bash
# 1) 只读前置核对（默认 --steps 1，不需要 --confirm-write）
python3 scripts/verify/weidian_delivery_verify.py \
  --base-url http://127.0.0.1:8890 \
  --dsn 'postgresql://127.0.0.1:55432/tcrm' \
  --shop-id <weidian_shop_id> \
  --item-no-sku <itemId> --item-with-sku <itemId> \
  --copy-item <copy1ItemId> --copy-item <copy2ItemId> \
  [--fresh-no-attrlist-item <freshItemId>] \
  [--new-image-url https://.../main.jpg] \
  --token <admin-token> \
  --backend-log /tmp/tdelivery/crm-admin.log

# 2) 先干跑：打印计划，不联网、不连库、不读日志或 token 文件
python3 scripts/verify/weidian_delivery_verify.py \
  --base-url <base-url> --dsn 'postgresql://host:port/db' --shop-id <shop> \
  --item-no-sku <itemId> --item-with-sku <itemId> \
  --copy-item <copy1ItemId> --copy-item <copy2ItemId> \
  [--fresh-no-attrlist-item <freshItemId>] [--new-image-url https://.../main.jpg] \
  --steps 1,2,3,4,5,6,7,8 --dry-run

# 3) 获负责人授权后真实运行（示例；--confirm-write 必填，写步骤必须同时选 8）
PGHOST=127.0.0.1 PGPORT=55432 PGDATABASE=tcrm \
PGUSER=<read-only user> PGPASSWORD=<db password> \
python3 scripts/verify/weidian_delivery_verify.py \
  --base-url http://127.0.0.1:8890 \
  --dsn 'postgresql://127.0.0.1:55432/tcrm' \
  --shop-id <weidian_shop_id> \
  --item-no-sku <itemId> --item-with-sku <itemId> \
  --copy-item <copy1ItemId> --copy-item <copy2ItemId> \
  [--fresh-no-attrlist-item <freshItemId>] \
  [--new-image-url https://.../main.jpg] \
  [--conflict-decision SYSTEM|WEIDIAN] \
  [--sku-order add-first|delete-first] [--sku-target '颜色分类=紫色,尺码=XXL'] \
  --token <admin-token> --backend-log /tmp/tdelivery/crm-admin.log \
  --report /tmp/tdelivery/report.md \
  --steps 1,2,3,4,5,6,7,8 --confirm-write
```

- **默认不执行写操作**：`--steps` 缺省为 `1`；选择写步骤 `2,3,4,5,6,8` 必须显式加 `--confirm-write`，且选择 `2..6` 必须同时选择 `8` 收尾恢复。缺少时参数校验直接拒绝，不发任何请求。
- **失败即停**：没有 `--continue-on-fail`。某步失败后停止，后续步骤记 `SKIP`；已尝试写入时自动执行第 8 步恢复系统字段，第 6 步停用的店铺在同一步 `finally` 中恢复启用。
- **只写指定商品**：只写命令行给出的 `--item-no-sku` / `--item-with-sku` 以及 `--fresh-no-attrlist-item`；副本只读。任何其它 item id 的写请求被拒绝。
- **数据库只读**：所有 SQL 为只读查询（脚本不更新数据库、不改授权表、不改容器）。
- **副本来源**：`--copy-item` 可重复；不传时自动取所选源商品在 `crm_kol_item` 中 `valid_to IS NULL` 的全部有效副本，并要求同一源商品至少 2 个有效副本，第 5 步才放行。
- **`stock.update` 与返回形状**：无型号商品第 3 步改库存后，要求后端日志出现 `Weidian API method=vdian.item.stock.update ... statusCode=0`；后端 `stockCall` 对「成功但无 `result`」做容错（`vdian.item.update`/`sku.add`/`sku.delete` 仍要求结果），日志与任务明细共同作为证据。缺日志记未确认，不假成功。
- **冲突**：第 3～6 步写操作等待同步任务时，若任务为 `conflict` 或商品已处于冲突态，立即停止该商品后续编辑并报告冲突任务 id，不空等新任务。第 6 步检测 `crm_product_sync_task.status='conflict'`；有冲突且给 `--conflict-decision` 时调用 `POST /admin-api/product/products/{id}/sync-conflict/resolutions`。`SYSTEM` 验证系统字段不变、基线刷新并推送成功；`WEIDIAN` 验证系统跟随微店快照、无冲突残留。没有冲突样本记未确认。第 8 步收尾时若商品处于冲突态，先 PUT 恢复系统侧原值，再以 `decision=SYSTEM` 调用同一接口推送并清除冲突，等待随后的 MANUAL 任务 completed；未创建任务时快速失败。
- **退出码**：`0` = 无 FAIL（可能有 UNVERIFIED，需负责人判读）；`1` = 有 FAIL；`2` = 参数/前置/连接错误。UNVERIFIED 不是通过，复核表按「部分满足」记录。

## 3. 交付验收清单（逐条：前置、操作、预期、证据、判定标准）

| # | 验收项 | 前置 | 操作（脚本步骤对应） | 预期 | 证据 | 判定标准 |
|---|---|---|---|---|---|---|
| 1 | 有型号源商品首次接入/刷新（正常含 `attrList`） | 干净测试店铺与有型号测试源商品；后端开启同步、白名单含该商品、token 有效；`--backend-log` 已导出；源商品无未结束任务 | 第 1 步只读核对；第 2 步执行 `POST /products/{id}/remote-refreshes`，等任务终态并读快照/详情/日志 | `item.get` 返回 `attrList`、`skus`；系统建立基线与型号行；显示价取最低型号价；系统字段与快照一致；状态非 FAILED/CONFLICT/SYNCING | 第 2 步报告：商品/店铺/基线；任务摘要；`remote_snapshot` 与 `crm_product`/`crm_product_sku` 比对；日志字段名与每个型号 `skuId:attrIds` | 日志/快照含 `attrList` 且 `skus` 完整、型号数一致 → PASS；缺字段/任务失败/不一致 → FAIL；缺 `--backend-log` 无法核对 → 未确认（真实运行已被参数校验拒绝） |
| 2 | 删型号后 `item.get` 无 `attrList` 的状态：有历史基线继续正常；无历史基线首次导入报错可读且不假成功 | (a) 有历史基线商品：先用第 4 步删除一个型号，观察到真实 `item.get` 字段不含 `attrList`，基线快照仍保留 `attrList`；(b) 无历史基线且当前缺 `attrList` 的测试商品，作为 `--fresh-no-attrlist-item`；无未结束任务 | (a) 第 4 步删型号后自动回读，并继续一次刷新与一次改型号价格同步；第 4 步随后加回型号。(b) 第 2 步对 `--fresh-no-attrlist-item` 调用刷新接口并读状态/详情/日志 | (a) 删除后真实响应缺 `attrList`，后端沿用快照 `attrList`，快照型号仍带属性名；后续刷新/编辑/同步成功，任务 `completed`；(b) 刷新接口返回可读错误，或库中 `sync_status=FAILED`、`last_error` 可读、`incompleteModels=true`、无假成功任务/无 `SYNCED` | (a) 第 4 步证据：删除后日志字段、快照 `attrList`、后续刷新任务与编辑任务明细；(b) 第 2 步证据：刷新返回/状态、`last_error`、`incompleteModels`、任务/接口反馈 | (a) 观察到缺 `attrList` 且后续刷新/编辑/同步成功 → PASS；真实响应仍含 `attrList` 未覆盖该状态 → 未确认（微店行为变化）；快照缺 `attrList` 或后续失败 → FAIL。(b) 报错可读且状态非 `SYNCED` → PASS；`SYNCED` 或假成功 → FAIL |
| 3 | 无型号商品首次接入/刷新、改库存（`vdian.item.stock.update` 真实调用与返回形状确认）、改名/上下架 | 干净无型号测试源商品；`--item-no-sku` 提供；后端开关/白名单/token 就绪；**不得**把有型号商品当作无型号传入 | 第 2 步刷新并校验 `stock`；第 3 步改名、改主图（如给 `--new-image-url`）、改价格、下架与上架、改库存；查更新日志 | 无型号快照含 `stock` 与系统一致、无型号行；库存修改后任务明细成功，日志有 `vdian.item.stock.update` 且 `statusCode=0`；改名/价格/上下架均同步成功；更新日志有对应字段及 before/after | 第 2/3 步证据：快照字段、任务摘要与明细、方法调用计数、`update-logs` 与 `changeValues` 结果、负责人编辑页肉眼核对记录（非同步字段） | 系统字段、任务明细、库存方法调用三者均有证据且一致 → PASS；缺 `vdian.item.stock.update` 日志或无型号子步骤 → 未确认；字段不一致/任务失败/假成功 → FAIL |
| 4 | 系统内改标题、图片、价格、上下架、型号价格/库存、增删型号（已有属性值组合；多属性组合限制确认） | 有型号测试源商品至少有 1 个型号；`--new-image-url` 已准备干净图片地址；若属性组合已占满或选 `delete-first` 需给 `--sku-target`；`--backend-log` 可读 | 第 3 步改标题/图片/价格/上下架/型号价格库存；第 4 步：优先新增一个未被占用的现有属性值组合，成功后再删除它；若组合占满则删除一个指定型号后用相同属性/价格/库存加回；观察删型号后真实 `item.get` 是否缺 `attrList` | 标题/图片/价格/上下架/型号价格库存变更均同步成功；新增型号使用目标已有属性值组合（不新增属性值/分组），源商品与副本都新增并删除成功；多属性商品记录微店是否接受多级组合；若真实拒绝，错误码/原因可读且系统新行被清理；删除现有型号后加回成功，原有型号不变 | 第 3/4 步证据：任务摘要/明细、`crm_product_sku` 与快照比对、回读型号数、`skuId:attrIds`、`vdian.item.sku.add`/`sku.delete` 方法调用、错误消息、更新日志字段、原值快照 | 新增+删除（或删除+加回）全部成功且字段/型号一致、覆盖现有组合 → PASS；单属性商品未覆盖多属性限制、缺日志、未观察到无 `attrList` 状态、或新增被拒但已记录限制并清理 → 未确认；加回失败/微店与系统型号缺失/字段不一致 → FAIL 并提示人工按原属性/价格/库存加回 |
| 5 | 经复制流程创建至少 2 个有效副本，验证副本属性 ID 映射、副本 `sku.add`/`sku.delete`、副本名称/图片/价格/上下架/型号价格库存同步 | 同一源商品在 `crm_kol_item` 至少 2 个 `valid_to IS NULL` 的有效副本（由复制流程创建）；副本与源商品映射正确；副本店铺启用且 `AUTHORIZED`；白名单包含副本 item id；运行前确认副本不在真实业务使用 | 第 1 步核对副本映射；第 3/4 步的改名/图片/价格/上下架/型号价格库存/增删型号任务自动检查每个 COPY 明细；如前面步骤未选，第 5 步对源商品补一次改名校验。收集副本 `item.get` 日志与副本属性 ID | 每个任务包含全部有效副本的 COPY 明细且 `success`；副本名称/图片/价格/上下架/型号价格库存被同步；副本 `sku.add`/`sku.delete` 由第 4 步型号增删任务验证；副本 `item.get` 有自身 `attrList`/`skus`，其 `attrIds` 来自副本自身 `attrList`（可与源不同，解析可用即证明映射） | 第 5 步证据：副本映射（`kol_item_id`/`kol_id`/shop）；各操作任务 COPY 明细；副本日志 `skuId:attrIds` 列表与源商品对比；任务存在 `sku.add`/`sku.delete`；`vdian.item.sku.*` 方法调用计数 | 至少 2 个有效副本、全部覆盖且成功、副本增删型号成功、日志 `attrIds` 完整 → PASS；未同轮执行第 4 步导致副本增删未覆盖、未给 `--new-image-url` 导致图片未覆盖、缺副本日志 → 未确认；副本数不足/映射错误/任一 COPY 明细失败 → FAIL |
| 6 | 失败与异常：真实微店错误码/原因在任务明细与更新日志可读；`partial_failed` 重试不重复提交；冲突（`SYSTEM`/`WEIDIAN`）处理；刷新接口失败反馈与更新日志展示；店铺停用/未授权等可测分支 | 源商品已有基线；`SUPER_ADMIN` token（停用店铺分支）；另一个已启用、已授权店铺的有效副本（`partial_failed` 分支）；如需冲突，负责人已按 §1 第 7 项在微店后台制造差异；未授权分支按 §1 第 8 项在预览库临时置 `EXPIRED` | 第 6 步依次：如有 `conflict` 任务且给 `--conflict-decision`，调用冲突处理并验证；停用源商品店铺 → 刷新应失败可读 → 改名触发失败任务 → 读任务明细错误与更新日志 → 在 `finally` 恢复店铺；停用副本店铺 → 改名触发源成功/副本失败 → 恢复副本店铺 → `POST /sync-tasks/{taskId}/retries` → 验证新任务只含失败副本、无 SOURCE、旧源明细 attempts 不变且重试窗口无源商品 `item.get`；汇总失败样本 | 冲突：`SYSTEM` 保留系统值并推送成功；`WEIDIAN` 系统跟随微店快照、无冲突残留；停用店铺：刷新错误可读（`SHOP_DISABLED`/停用）、来源明细失败原因可读、更新日志含变更字段与 before/after、店铺恢复启用；`partial_failed` 重试仅重发失败副本、不重复提交源商品；真实微店错误码（如拒绝的 SKU 增删）在任务明细可读 | 第 6 步报告：冲突前后任务/状态/详情；刷新错误 envelope；任务明细 `error_message`；`update-logs`/`changeValues`；店铺停用/恢复记录；旧/新任务明细与 attempts、重试窗口日志；失败样本列表；手机/页面更新日志记录（如需要） | 存在并验证相应样本 → PASS；无冲突样本、未授权分支未按 §1 第 8 项执行、缺少独立店铺副本、或本轮没有真实微店错误码样本 → 未确认；任务假成功、旧源商品重复提交、店铺未恢复、错误不可读、冲突残留 → FAIL |
| 7 | 调用量统计（按后端每次 Weidian 方法调用计数）、收尾恢复与清理清单 | `--backend-log` 覆盖本轮；原值快照已记录（第 2 步后）；全部写步骤已选第 8 步 | 第 7 步解析后端日志 `Weidian API method=<method> shopId=... statusCode=...` 行按方法/结果计数，并输出清理清单；第 8 步恢复系统字段（名称/图片/价格/分类/佣金比例/上下架/库存/型号）并回读 | 每方法 `total/ok/failed` 与错误码分布与脚本管理端请求分开；第 8 步恢复后系统字段与首次刷新后原值一致；恢复同步任务 `completed`、无未结束任务；清理清单逐项可执行 | 第 7 步方法计数表与 failure 行摘要（已丢弃 params）；第 8 步原值快照与恢复校验；任务摘要；报告中的清理清单 | 有后端调用日志且恢复校验通过 → PASS；无日志/无调用记录/恢复仍缺字段 → 未确认或 FAIL（恢复后仍有差异为 FAIL）；清理清单未执行仅作为交接项，不把未执行当 PASS |

### 清单对应脚本步骤速查

| 脚本步骤 | 类型 | 对应清单项 | 说明 |
|---|---|---|---|
| 1 | 只读 | 全部（前置） | 商品、副本、店铺、授权、日志与副本数量核对；缺前置在写操作前失败 |
| 2 | 写（`remote-refreshes`） | 1、2(b)、3 | 首次接入/刷新、`attrList` 与 `stock` 字段、无基线缺 `attrList` 报错分支 |
| 3 | 写（PUT 编辑/状态） | 3、4、5（副本） | 改名、主图、价格、上下架、库存/型号价格库存、`stock.update` 与更新日志 |
| 4 | 写（PUT 编辑） | 2(a)、4、5（副本型号增删） | 现有属性值组合增删/删后加回、`attrList` 沿用、多属性限制、副本增删型号 |
| 5 | 写（补操作）/只读校验 | 5 | 至少 2 个有效副本、COPY 明细、副本属性 ID 映射与 `sku.add`/`sku.delete` |
| 6 | 写（冲突/店铺停用/重试） | 6 | 冲突处理、停用分支、刷新失败、更新日志、`partial_failed` 重试、错误可读性 |
| 7 | 只读 | 7 | 按后端方法调用计数与清理清单 |
| 8 | 写（恢复） | 7、全部写后收尾 | 按原值快照恢复并校验；失败自动执行 |

## 4. 清理清单（验收结束后逐项确认）

1. **系统字段恢复**：确认第 8 步为 `PASS` 或 `UNVERIFIED` 中已由负责人确认的项；若第 8 步 `FAIL`，按报告原值快照手工恢复，重新核对源商品名称、图片、价格、分类、佣金比例、上下架、库存与型号属性/价格/库存。
2. **副本核对**：确认源商品恢复任务同步覆盖全部有效副本；若副本任务 failed，按微店后台与快照人工核对恢复。
3. **测试中增删的型号**：确认第 4 步已删除新增型号或已按原属性/价格/库存加回被删除型号；若加回失败，先在微店后台人工加回并核对 `sku_id` 变化，再重跑第 2 步刷新基线。
4. **无基线缺 `attrList` 测试商品**：若本次在**预览库**创建了测试商品/同步状态行，验收后按测试数据清理；正式库禁止手工清理，按负责人决定单独处理。
5. **预览测试环境清理提醒（原任务 165/180 预览验证同口径）**：
   - 恢复 `TCRM_WEIDIAN_WRITE_ALLOWLIST`（置空或恢复运行前值）；
   - 两个开关恢复运行前值（默认 `TCRM_PRODUCT_SYNC_ENABLED=false`、`TCRM_WEIDIAN_PUSH_ENABLED=false`）；
   - 按无 override 的 compose 重建预览 `crm-admin`（`deploy/scripts/preview.sh up` 或 `docker compose ... up -d --no-deps crm-admin`），确认容器里两个开关为 `false`/白名单为空；
   - 清理预览库本轮测试数据（带任务前缀的数据、临时测试商品/型号/任务/授权行），不删除共享中间件容器/数据卷，不执行 `down -v`；
   - 删除 `/tmp` 下的 token 文件、导出的原日志副本和中间报告；不删除负责人原有的 `tcrm-preview` 之外再自建容器（按任务边界清理本任务临时资源）。
6. **正式环境（如经授权在正式执行）**：保持 `TCRM_PRODUCT_SYNC_ENABLED=true`（负责人决定）、`TCRM_WEIDIAN_PUSH_ENABLED=false`、白名单为空；不得把预览白名单/token 带入正式；生产主机旧 `/opt/tcrm/deploy/product-sync.enabled.yml` 由负责人按 `deploy/README.md`「源商品同步开关」核对后清理。正式库不清理测试数据，除非负责人明确指定测试商品并记录。
7. **凭据与日志**：确认报告/提交中无 token、口令、数据库密码、`TCRM_SECRET_KEY`、请求参数原文；临时导出日志按受控方式保存或删除。

## 5. 判定与记录

- 每一步输出 `PASS` / `UNVERIFIED` / `FAIL` / `SKIP`，并写入 markdown 报告（`--report`）。`UNVERIFIED` 不等同于通过，复核表对应行按「部分满足」记录并写明原因。
- 真实微店证据以 `item.get` 字段日志、型号 `skuId:attrIds`、同步任务/明细、`update-logs` 接口、后端 `WeidianClient` 调用日志和负责人微店后台肉眼核对共同构成；模拟/预演不能替代真实验收。
- 本脚本与清单不覆盖微店消息订阅/推送（`weidian.item.change`）、`TCRM_WEIDIAN_PUSH_ENABLED` 开启、推送地址配置与推送触发链路；这些仍为待负责人决定项。
