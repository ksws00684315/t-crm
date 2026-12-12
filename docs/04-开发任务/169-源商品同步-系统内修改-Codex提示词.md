# 任务 169：源商品同步第一条流程，无型号商品

这是源商品双向同步（[ADR-041](../06-架构决策/ADR-041-源商品双向同步与微店消息推送.md)）第一条流程的主体：运营在系统内修改源商品，保存后建一个同步任务，后台工人先把系统值推到微店的源商品，成功后再推到全部有效副本。本任务覆盖无型号商品的全部规则，包括任务、工人、冲突处理、手动同步、重试和查询接口。有型号商品的型号编辑与型号对应是任务 170。负责人 2026-12-12 说明本地不能调用真实微店，所以同步成功的路径只用模拟微店做集成测试。

任务编号由负责人 2026-12-12 授权本会话按仓库最大号 164 顺延确定。

## 1. 执行环境

- 工作树：`/Users/hh-mini/Public/dev/t-crm/.worktrees/169-product-sync-system-edit`
- 分支：`task/169-product-sync-system-edit`，由负责人从最新的 `main` 创建
- 只改本工作树，不改主目录和其他工作树
- 改 `backend/`、管理端语言包里的错误文案、设计说明书和执行报告
- 后端端口 18169，本机联调时启动后端
- 连接共享中间件（只读主目录的 `deploy/.env.local`）
- 无迁移。`crm_product_sync_task` 和 `crm_product_sync_task_item` 由任务 175 建好
- 不调用真实微店。同步成功的路径由集成测试覆盖。本机联调时工人不得对真实店铺调用任何接口
- 测试数据前缀 `t169_`
- 前置：任务 175、168 已合并

## 2. 需求原文

这项需求不在进度跟踪表里，是负责人 2026-12-11 新提的，原文记在 ADR-041「背景」一节：

1. 在系统内修改源商品信息。保存成功后，同步修改系统内该源商品关联的全部副本，并主动调用微店接口，更新微店里的源商品和全部副本。
2. 在微店内修改源商品。系统通过订阅微店的消息通知得知变化，修改系统内的源商品，再同步到系统内和微店的副本。

负责人 2026-12-11 已确认的口径：同步名称、图片、价格、上下架、库存和型号；型号的价格和库存可以在系统内改；双向冲突时暂停并让运营选择。

负责人 2026-12-12 说明并确认：真实的微店环境只有正式环境具备调用条件，本地开发不能调用微店接口做实测，所以数据库实现、代码开发、mock 测试和正式环境验证分开进行。

本任务对应 ADR-041 的这几处，负责人已确认：

- 第 3 节「修订号与任务」的全部规则
- 第 4 节「系统内修改」的四个步骤。「型号对应」一段留给任务 170
- 第 6 节「冲突处理」的触发一和两种决定
- 第 7 节的「手动同步」「重试」，以及「从微店刷新」里「同步字段有变化时为副本建任务」和 409 `PRODUCT_SYNC_RUNNING`
- 第 8 节：新错误码、同步查询接口归 `product` 模块

## 3. 范围

改：

- `product` 模块：任务表和明细表的 DO 与 Mapper（表由任务 175 建），`ProductSyncService` 扩展，新类 `ProductSyncWorker`，任务、明细和冲突对比用的 VO 与请求类
- `ProductController`：`PUT /admin-api/product/products/{id}` 和它的 `status` 接口按 ADR-041 改动
- 新的同步查询 Controller，六个接口：任务历史、任务详情、任务明细、重试、手动同步、冲突决定
- `KolItemController`：按 `sourceItemId` 查询时每行带上副本最近一次同步的状态、时间和失败原因
- `ProductController` 的列表接口：`syncStatus` 补齐 ADR-041 第 3 节的七种取值
- 刷新接口：有未结束的任务时返回 409 `PRODUCT_SYNC_RUNNING`。同步字段有变化时为副本建任务
- 错误码 `PRODUCT_REVISION_CONFLICT`、`PRODUCT_SYNC_RUNNING`、`PRODUCT_SYNC_NOT_IN_CONFLICT`（409）和 `PRODUCT_REMOTE_NOT_LOADED`（422），以及管理端两个语言包里的 `errors.*` 文案
- 设计说明书 §6.2：本任务实现的接口从「源商品同步接口（待实现）」移进 `api-catalog:admin` 标记内
- 测试，以及本任务执行报告

不做：

- 不建表，不写迁移（任务 175）
- 不做型号的编辑、型号对应和型号增删（任务 170）
- 不处理微店消息推送，不清理同步任务记录（任务 171）
- 不做页面（任务 172、173）
- 不改 Excel 导入和 Google 源表读取

## 4. 实现要点

**建任务**，逐条来自 ADR-041 第 3 节：

- 两个已同步修订号中任何一个小于 `revision`，就需要建任务。`source_synced_revision` 落后时任务含微店源商品一条明细，`copy_synced_revision` 落后时任务含每个有效副本一条明细
- 一个源商品同时只有一个未结束的任务，由部分唯一索引 `uk_crm_product_sync_task_active` 保证。任务进行中又有修改时不另建任务
- 任务结束时 `revision` 还有没同步的部分，自动建下一个任务
- 每条明细记下自己处理时读到的修订号 `pushed_revision`。源商品明细成功后，`source_synced_revision` 取它的值。全部副本明细成功或跳过后，`copy_synced_revision` 取副本明细里的最小值，没有副本时取任务的 `based_on_revision`
- 编辑请求与建任务在同一个事务里

**编辑与上下架**，逐条来自 ADR-041 第 4 节第 1、2 步：

- 编辑请求带 `expectedRevision`，与当前修订号不一致返回 409 `PRODUCT_REVISION_CONFLICT`。修订号用条件更新校验，不靠先查后改
- 源商品没有基线返回 422 `PRODUCT_REMOTE_NOT_LOADED`，提示先从微店刷新。上下架接口不要求修订号，但同样要求已有基线
- 请求新增 `images` 和 `stock`，校验规则照设计说明书 §6.2。`image_url` 取 `images` 的第一个
- 只改 `category` 或 `rate` 时不建任务
- `ProductStatusChangedEvent` 照旧发布
- 有型号的商品在本任务里只同步名称、图片和上下架，更新请求里的型号按微店当前值原样回传。编辑请求带了 `skus`，或者改了有型号商品的商品级价格时，返回 400

**工人**，逐条来自 ADR-041 第 4 节第 3 步：

- 领照明细的做法照 `KolCleanupWorker.tryClaim`，条件更新，`update_time` 兼作租约。启动时续跑未结束的明细，租约过期的明细能被重新领取
- 领取时在系统范围内查询，处理时切到明细所属的公司，做法照 `KolCleanupWorker` 和 `CopyJobWorker` 对 `TenantScope.callSystem` 与 `TenantScope.runCompany` 的用法。按设计说明书 §9，工人按公司执行并跳过已停用的公司，判断办法照现有的按公司执行的定时任务
- 先处理源商品明细，成功后才处理副本明细。源商品明细没有成功时，副本明细置为 `skipped`
- 每个目标先读微店当前数据，再以读到的数据为底、把同步字段换成系统值后更新。无型号商品的库存另调更新库存接口。这些由任务 166 的端口完成
- 源商品明细在推送之前做冲突检测，办法是比较微店当前值与基线的同步字段。不一致时任务置为 `conflict`，源商品明细的 `remote_snapshot` 保存微店当前值，其余明细置为 `skipped`
- 源商品明细成功后回读一次，用读到的值刷新基线
- 微店调用放在事务之外
- 源商品所在店铺停用或未授权时，源商品明细失败，副本不处理
- 微店的可重试错误按退避重试，退避间隔照 `LinkIndexSyncJob.backoff`。不可重试的错误直接记失败
- 空闲时每 2 秒轮询一次

**`sync_status`** 在建任务、任务结束和冲突时更新，取值规则照 ADR-041 第 3 节最后一条。任务 168 已交付 `NOT_TRACKED` 和 `SYNCED` 两种，本任务补齐其余五种，并维护 `copy_total`、`copy_failed`、`last_task_id`、`last_synced_at`、`last_error`。

**冲突处理**，逐条来自 ADR-041 第 6 节：

- 冲突期间该商品不再建任务。运营仍然可以在系统内编辑，但不会同步
- 决定为 `SYSTEM` 时，回查微店当前值写入基线，`source_synced_revision` 保持不动，按第 3 节建任务
- 决定为 `WEIDIAN` 时，等同一次从微店刷新
- 当前没有冲突任务时返回 409 `PRODUCT_SYNC_NOT_IN_CONFLICT`
- 任务详情接口在状态为 `conflict` 时带 `conflict`，是系统值与微店值的对比，结构照设计说明书 §6.2 的示例

**手动同步、重试、刷新**，逐条来自 ADR-041 第 7 节：

- 手动同步把系统数据推到源商品和全部有效副本，建任务，返回 202。要求已有基线，没有未结束的任务
- 重试只允许 `partial_failed` 和 `failed` 的任务，返回 202。新任务包含失败和跳过的明细对应的目标。任务结束之后又有新的修改时包含全部目标
- 刷新在有未结束的任务时返回 409 `PRODUCT_SYNC_RUNNING`。同步字段有变化时按第 3 节为副本建任务，触发类型是 `REFRESH`

**查询接口**的路径、权限和返回字段照设计说明书 §6.2 的表和四个示例。按 ID 访问任务时校验它属于当前公司，不属于时返回 404。写操作接口都标 `@AuditLog(module = "PRODUCT", …)`。

**测试**至少覆盖：

- 建任务的规则：两个已同步修订号各自落后时明细的构成，没有副本的商品，任务进行中再次编辑时不另建任务，任务结束时自动续排
- 修订号的记账：`pushed_revision`、两个已同步修订号的推进
- 七种 `sync_status` 之间的流转
- 工人：源商品失败时副本置为 `skipped`，副本部分失败，可重试错误退避，租约过期的明细被重新领取，店铺停用或未授权
- 冲突：检测、冲突期间不建任务、两种决定、没有冲突任务时的 409
- 每个接口的权限码，缺少权限码返回 403
- 集成测试覆盖整条流程，命名 `*IT`，标注 `@Tag("docker")`，微店用任务 166 扩展过的 `FakeWeidian` 模拟，至少包含两家公司的隔离
- 链路测试 `BusinessChainIT`、`GuardChainIT` 涉及商品或对应关系的步骤照常通过，受本任务影响时同步扩展

## 5. 检查与复核

- 检查子代理在工作树中执行：
  - 后端：`mvn -q spotless:check`、`mvn -B verify`（JDK 21；本机不跑 `-Pdocker-it`、不启动容器，集成验证在改动合入 `preview` 分支后由架构负责人在预览库完成）
  - 管理端：只改了语言包，跑 `pnpm install --frozen-lockfile && pnpm lint && pnpm typecheck && pnpm test && pnpm build`
- 改动了 `application.yml`、`deploy/` 下的文件或启动时的初始化逻辑时，按 skill `$preview-verify` 用独立预览启动一次
- 复核子代理只读，对照 ADR-041 第 3、4、6、7 节，以及设计说明书 §4.9a 的「系统内修改」「冲突处理」「首次接入、手动同步与重试」逐条输出复核表，格式按规范 12 第 4 节
- 管理端只增加错误文案，没有界面改动，不做浏览器验收

## 6. 交付

- 执行报告按《本机任务通用要求》第 5 节写，列出新接口、错误码、`sync_status` 的流转和工人的参数
- 执行报告的「待 M0 验证」一节列出：整条流程在真实微店上的表现，例如更新后非同步字段是否保留、源商品和副本是否都更新成功。任务 165 按这一节验证
- 覆盖率比 `main` 低时，在 PR 描述里说明原因
- 一个 PR。改动预计超过 800 行，按规范 08 第 3 节的推荐可以按「模型」「服务与工人」「接口」拆成多个提交，仍然是一个 PR

## 7. 禁止事项与停止条件

- 本地不能调用真实微店。工人不得对真实店铺调用任何接口
- 本机联调只验证接口、建任务和状态流转。联调用的源商品放在共享库里没有微店授权的店铺下，工人在授权检查处失败，不会调用微店
- 联调用的源商品、店铺和达人自己建，名称以 `t169_` 开头。不编辑别人登记的商品
- 不建表，不写迁移
- 不提前实现型号对应、消息推送的处理和页面
- 不新增依赖，不新增 `TCRM_` 环境变量。工人的线程数、租约、退避等参数照现有工人的写法，放在 `application.yml` 时带默认值
- 分支建好后执行 `git branch --unset-upstream`，推送时写明分支名，不用不带参数的 `git push`
- 遇到下面任何一种情况停下来报告，不自行处理：
  - `main` 上还没有任务 175 建的两张表。不要自己补迁移，等任务 175 合并
  - 「一个源商品同时只有一个未结束的任务」这条规则，在续排、重试和冲突决定里有无法同时满足的地方
- 其余停止条件见《本机任务通用要求》第 6 节

## 8. 必读

- `AGENTS.md`
- ADR-041 第 3 节（修订号、两个已同步修订号、`pushed_revision`、`sync_status`）、第 4 节（四个步骤）、第 5 节「处理」第 3 步（有未结束任务时推迟，本任务的工人决定了它挡的是什么）、第 6 节（冲突处理）、第 7 节（手动同步、重试、刷新）、第 8 节（模块归属与错误码）、文末「2026-12-12 修订」
- 设计说明书 §4.9a。§5.2 的 `crm_product_sync_task` 和 `crm_product_sync_task_item`。§6.2「源商品同步接口（待实现）」的全部行和示例。§9 的「源商品同步任务处理」一行
- 任务 168 的执行报告：刷新和同步状态现在已经做到哪一步
- `WeidianItemSyncApi`（任务 166）：回查与更新两个方法的调用次数和失败时抛什么

## 9. 参照实现

- `backend/src/main/java/com/tcrm/admin/product/service/KolCleanupWorker.java`：后台工人的领取、租约、启动续跑
- `backend/src/main/java/com/tcrm/admin/link/service/LinkIndexSyncJob.java`：`backoff` 的退避重试和 2 秒轮询
- `backend/src/main/java/com/tcrm/admin/product/service/CopyJobWorker.java`：微店调用与事务的先后顺序，`lockShopItem` 的行锁用法
- `backend/src/main/java/com/tcrm/admin/product/service/ProductSyncService.java`（任务 168 新增）：本任务在它上面扩展
- `backend/src/main/java/com/tcrm/admin/product/controller/CopyJobController.java`：任务与明细查询接口的现有写法
- `backend/src/main/java/com/tcrm/admin/shared/TransactionalEvents.java`：事务提交后再执行的动作
- `backend/src/test/java/com/tcrm/admin/product/service/KolCleanupWorkerTest.java`、`CopyJobWorkerTest.java`：工人测试的现有写法
- `backend/src/test/java/com/tcrm/admin/product/ProductIT.java`：商品模块集成测试的现有写法
- `backend/src/test/java/com/tcrm/admin/FakeWeidian.java`：HTTP 层模拟微店，任务 166 已经补了更新商品和更新库存的样例
- `backend/src/test/java/com/tcrm/admin/BusinessChainIT.java`、`GuardChainIT.java`：业务链路集成测试
- `admin-ui/src/locales/zh-CN.ts`、`en-US.ts`：`errors.*` 的现有写法
