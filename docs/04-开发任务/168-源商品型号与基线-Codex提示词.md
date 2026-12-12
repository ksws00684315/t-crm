# 任务 168：源商品型号与基线

存量源商品只有名称、分类、首图、展示价和状态，没有型号数据，也没有「微店里现在是什么值」的记录。源商品双向同步（[ADR-041](../06-架构决策/ADR-041-源商品双向同步与微店消息推送.md)）的编辑、上下架和冲突检测都要以这份记录为前提。本任务加上型号表、同步状态表和源商品的两个新列，并实现「从微店刷新」。本任务不建同步任务，刷新不为副本建任务的那一步由任务 169 补上。

任务编号由负责人 2026-12-12 授权本会话按仓库最大号 164 顺延确定。

## 1. 执行环境

- 工作树：`/Users/hh-mini/Public/dev/t-crm/.worktrees/168-product-sku-baseline`
- 分支：`task/168-product-sku-baseline`，由负责人从最新的 `main` 创建
- 只改本工作树，不改主目录和其他工作树
- 改 `backend/`、管理端语言包里的错误文案、设计说明书和执行报告
- 后端端口 18168，本机联调时启动后端调接口
- 连接共享中间件（只读主目录的 `deploy/.env.local`）
- 迁移版本号只用 `V202612121100`～`V202612121149`，预计三个脚本
- 测试数据前缀 `t168_`
- 前置：任务 166 已合并，端口 `WeidianItemSyncApi` 可用

## 2. 需求原文

这项需求不在进度跟踪表里，是负责人 2026-12-11 新提的，原文记在 ADR-041「背景」一节：

1. 在系统内修改源商品信息。保存成功后，同步修改系统内该源商品关联的全部副本，并主动调用微店接口，更新微店里的源商品和全部副本。
2. 在微店内修改源商品。系统通过订阅微店的消息通知得知变化，修改系统内的源商品，再同步到系统内和微店的副本。

负责人 2026-12-11 已确认的口径：同步名称、图片、价格、上下架、库存和型号；型号的价格和库存可以在系统内改；双向冲突时暂停并让运营选择。

本任务对应 ADR-041 的这几处，负责人已确认：

- 第 2 节「数据结构」：`crm_product` 加 `images` 和 `stock`；新建 `crm_product_sku` 和 `crm_product_sync_state`；不做存量回填
- 第 7 节「首次接入」和「从微店刷新」：没有基线的商品不能编辑、不能上下架、不能手动同步；刷新把读到的值写入系统，`revision` 加一，`source_synced_revision` 取新修订号，基线取读到的值
- 第 1 节最后一条：Excel 导入和 Google 源表读取照旧，不触发同步

## 3. 范围

改：

- 三个迁移脚本：`crm_product` 加两列、新建 `crm_product_sku`、新建 `crm_product_sync_state`，结构照设计说明书 §5.2
- `product` 模块：型号与同步状态的 DO 和 Mapper，`ProductDO` 增加两个字段，`ProductSyncService`（本任务只有刷新一个方法）
- `ProductController`：新增 `POST /admin-api/product/products/{id}/remote-refreshes`；`GET /admin-api/product/products` 增加 `syncStatus` 筛选和新的返回字段；`GET /admin-api/product/products/{id}` 增加新的返回字段
- 错误码 `PRODUCT_REMOTE_NOT_FOUND`（422），以及管理端两个语言包里对应的 `errors.*` 文案
- 设计说明书 §6.2：刷新接口移进 `api-catalog:admin` 标记内；列表和详情两个接口的说明补上本任务交付的字段
- 测试，以及本任务执行报告

不做：

- 不建同步任务，不建任务表和明细表（任务 169）。刷新前后同步字段有变化时，本任务也不为副本建任务
- 不实现编辑、上下架的同步、手动同步、冲突处理（任务 169）
- 不处理消息推送（任务 167、171）
- 不回填存量源商品的型号和基线

## 4. 实现要点

**迁移**。按 skill `$flyway-migration` 写，一个脚本只做一件事。`crm_product` 加列在 PR 里说明锁表影响。

**刷新**，逐条来自 ADR-041 第 7 节和设计说明书 §4.9a「首次接入」：

1. 商品不属于当前公司或已删除时返回 404 `PRODUCT_NOT_FOUND`。商品所在店铺停用时返回现有的 `SHOP_DISABLED`，未授权时返回现有的 `WEIDIAN_SHOP_NOT_AUTHORIZED`。不新增店铺相关的错误码
2. 经端口 `WeidianItemSyncApi` 回查源商品。微店里找不到时返回 422 `PRODUCT_REMOTE_NOT_FOUND`，其他微店错误返回 502 `WEIDIAN_API_FAILED`
3. 微店调用放在事务之外，拿到结果后再开事务写入
4. 写入名称、`images`、`image_url`（取第一张）、价格、状态和型号。型号行按 `attr_key` 对应后全量替换，`attr_key` 的生成规则照设计说明书 §5.2
5. 无型号的商品把库存写进 `crm_product.stock`。有型号的商品 `stock` 为空，商品价格取不到时取各型号的最低价，口径与 `WeidianItemCopyService` 的 `itemPrice` 相同
6. 同步状态行不存在时创建。`revision` 加一，两个已同步修订号都取新修订号，`remote_snapshot` 取读到的值，`sync_status` 是 `SYNCED`
7. 微店读到的状态与系统里的状态不同时，照 `ProductService.updateStatus` 发布 `ProductStatusChangedEvent`
8. 接口标 `@AuditLog(module = "PRODUCT", action = "Refresh product from Weidian")`，同步执行，返回刷新后的商品详情

**列表和详情**的新增字段照设计说明书 §6.2 的两个示例，字段类型也照示例。补充三点：

- 没有同步状态行的源商品，`syncStatus` 返回 `NOT_TRACKED`，`revision` 返回空
- `images` 为空数组时，接口返回只含 `image_url` 的单元素数组。依据是设计说明书 §5.2 的说明：空数组表示尚未从微店刷新图片列表，这时以 `image_url` 为准
- `copyTotal` 是该源商品当前有效的副本数。列表页对当页的 ID 做一次分组查询，不要逐行查询

按 `syncStatus` 筛选走 `idx_crm_product_sync_state_status`。筛 `NOT_TRACKED` 是「没有状态行」，在 PR 里附这一条和其余几种取值的 `EXPLAIN` 结果。

**现有行为不能变**。Excel 导入、Google 源表读取和 `PUT /admin-api/product/products/{id}` 的现有行为都不变，它们不会生成同步状态行。

**测试**至少覆盖：

- `attr_key` 的生成：属性的顺序不同时得到同一个键
- 有型号和无型号两种商品的刷新：型号行、`stock`、价格的取值，状态变化时发布了事件
- 刷新两次：修订号每次加一，型号行全量替换后没有残留
- 微店里找不到商品、店铺停用、店铺未授权、商品属于另一家公司四种失败
- 没有权限码返回 403，列表筛选的七种取值
- 集成测试命名 `*IT`，标注 `@Tag("docker")`，微店用 `FakeWeidian` 模拟

## 5. 检查与复核

- 检查子代理在工作树中执行：
  - 后端：`mvn -q spotless:check`、`mvn -B verify`、`mvn -B verify -Pdocker-it`（JDK 21）
  - 管理端：只改了语言包，跑 `pnpm install --frozen-lockfile && pnpm lint && pnpm typecheck && pnpm test && pnpm build`
- 改动了 `application.yml`、`deploy/` 下的文件或启动时的初始化逻辑时，按 skill `$preview-verify` 用独立预览启动一次
- 复核子代理只读，对照 ADR-041 第 2 节、第 7 节的「首次接入」和「从微店刷新」，以及设计说明书 §4.9a「首次接入」第一条、§5.2 的三处表结构、§6.2 的刷新接口和两个改动的查询接口逐条输出复核表，格式按规范 12 第 4 节
- 管理端只增加错误文案，没有界面改动，不做浏览器验收

## 6. 交付

- 执行报告按《本机任务通用要求》第 5 节写，列出迁移脚本、新增字段、`EXPLAIN` 结果
- 一个 PR
- 依赖真实微店返回才能确认的字段形状写进执行报告的「待 M0 验证」一节

## 7. 禁止事项与停止条件

- 本机联调只调用微店的读取接口，不调用任何写入接口
- 联调用的源商品自己建，名称以 `t168_` 开头，微店商品 ID 取共享库里已授权店铺中的真实商品。不刷新别人登记的商品，因为刷新会改写那一行的名称、价格和状态
- 不回填存量数据，迁移脚本里不含数据修正
- 不新增依赖，不新增配置项
- 分支建好后执行 `git branch --unset-upstream`，推送时写明分支名，不用不带参数的 `git push`
- 遇到下面任何一种情况停下来报告，不自行处理：
  - 开工时 `main` 上最新的迁移版本已经不早于 `V202612121100`。这时不自行改号，由负责人重新分配区间
  - 联调需要店铺的微店授权，而共享库里这个授权已过期。代理不自行刷新令牌
  - 任务 165 的实测结论让 `crm_product_sku` 或 `remote_snapshot` 的结构不够用
- 其余停止条件见《本机任务通用要求》第 6 节

## 8. 必读

- `AGENTS.md`
- ADR-041 第 1 节（边界，尤其是最后两条）、第 2 节（数据结构）、第 3 节（修订号与两个已同步修订号的含义）、第 7 节（首次接入、从微店刷新）、第 9 节（实测结论）
- 设计说明书 §4.9a「首次接入、手动同步与重试」第一条；§5.2 里 `crm_product` 的新增两列、`crm_product_sku`、`crm_product_sync_state`；§6.2「源商品同步接口（待实现）」里的刷新接口、列表和详情三行
- skill `$flyway-migration`
- `WeidianItemSyncApi`（任务 166 新增）：回查商品的返回里有什么
- `WeidianItemCopyService` 的 `itemPrice`：多型号商品取价格的现有口径

## 9. 参照实现

- `backend/src/main/java/com/tcrm/admin/product/service/ProductService.java`：`update` 和 `updateStatus`，后者是发布 `ProductStatusChangedEvent` 的现有写法
- `backend/src/main/java/com/tcrm/admin/product/controller/ProductController.java`：现有的商品接口，`@AuditLog` 的用法
- `backend/src/main/java/com/tcrm/admin/product/model/ProductDO.java`、`product/mapper/ProductMapper.java`：源商品的 DO 与 Mapper
- `backend/src/main/java/com/tcrm/admin/product/service/CopyJobWorker.java`：`ensureProduct` 里微店调用与事务的先后顺序
- `backend/src/test/java/com/tcrm/admin/product/ProductIT.java`：商品模块集成测试的现有写法
- `backend/src/test/java/com/tcrm/admin/FakeWeidian.java`：HTTP 层模拟微店，回查商品的响应从这里出
- `admin-ui/src/locales/zh-CN.ts`、`en-US.ts`：`errors.*` 的现有写法，两个语言包的键要一致
