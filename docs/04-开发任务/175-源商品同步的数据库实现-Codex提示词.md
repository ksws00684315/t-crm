# 任务 175：源商品同步的数据库实现

源商品双向同步（[ADR-041](../06-架构决策/ADR-041-源商品双向同步与微店消息推送.md)）要用到两个新列和五张新表。负责人 2026-12-12 说明，数据库实现、代码开发、mock 测试和正式环境验证分开进行。本任务只提交五个迁移脚本和迁移的集成测试，先于各功能任务合并，功能任务不再带迁移。

任务编号由负责人 2026-12-12 授权本会话确定，和 165～174 是同一次授权，按仓库最大号顺延取 175。

## 1. 执行环境

- 工作树：`/Users/hh-mini/Public/dev/t-crm/.worktrees/175-product-sync-schema`
- 分支：`task/175-product-sync-schema`，由负责人从最新的 `main` 创建
- 只改本工作树，不改主目录和其他工作树
- 改 `backend/` 里的迁移脚本和迁移集成测试，以及执行报告。设计说明书不用改，表结构已经写好
- 后端端口 18175，只用来对共享库执行一次迁移
- 连接共享中间件（只读主目录的 `deploy/.env.local`）。本任务的迁移会进入共享库
- 迁移版本号只用 `V202612121000`～`V202612121049`，共五个脚本
- 不调用真实微店。本任务不涉及微店接口
- 没有前置任务，文档分支合并之后就可以派发

## 2. 需求原文

这项需求不在进度跟踪表里，是负责人 2026-12-11 新提的，原文记在 ADR-041「背景」一节：

1. 在系统内修改源商品信息。保存成功后，同步修改系统内该源商品关联的全部副本，并主动调用微店接口，更新微店里的源商品和全部副本。
2. 在微店内修改源商品。系统通过订阅微店的消息通知得知变化，修改系统内的源商品，再同步到系统内和微店的副本。

负责人 2026-12-11 已确认的口径：同步名称、图片、价格、上下架、库存和型号；型号的价格和库存可以在系统内改；双向冲突时暂停并让运营选择。

负责人 2026-12-12 说明并确认：真实的微店环境只有正式环境具备调用条件，本地开发不能调用微店接口做实测，所以数据库实现、代码开发、mock 测试和正式环境验证分开进行。

本任务对应 ADR-041 第 2 节「数据结构」和设计说明书 §5.2 的五处表结构。

## 3. 范围

改：

- 五个迁移脚本，一个脚本只做一件事：
  1. `crm_product` 增加 `images` 和 `stock`
  2. 新建 `crm_product_sku`
  3. 新建 `crm_product_sync_state`
  4. 新建 `crm_product_sync_task` 和 `crm_product_sync_task_item`
  5. 新建 `crm_weidian_push_inbox`
- 迁移的集成测试
- 本任务执行报告

不做：

- 不写 DO、Mapper 和业务代码，它们属于任务 167 到 171
- 不回填存量数据
- 不修改已经合并的迁移脚本

## 4. 实现要点

按 skill `$flyway-migration` 写。表结构、列类型、CHECK 和索引名照设计说明书 §5.2。表和字段都要有注释，枚举类字段在注释里列出全部取值。

有三处容易写错：

- `uk_crm_product_sync_task_active` 和 `uk_crm_product_sku_product_key` 是部分唯一索引，条件照设计说明书
- `crm_product_sync_task`、`crm_product_sync_task_item`、`crm_weidian_push_inbox` 由系统写入，只带 `create_time` 与 `update_time`，不做逻辑删除，表注释里写明原因
- 收件箱的 `seq` 全局唯一，唯一索引 `uk_crm_weidian_push_inbox_seq` 不带 `tenant_id`。原因是推送端点写入时还没有公司上下文。这是规范 04 第 3 节「业务唯一性默认在公司内判断」之外的写法，注释里写明原因

`crm_product` 加两列要在 PR 里说明锁表影响。脚本里不含密码、令牌和测试数据。

**验证**分两步：

- 集成测试命名 `*IT`，标注 `@Tag("docker")`，写法照 `ShopCopyPoolMigrationIT`。至少断言下面几项：
  - 表和列存在，NOT NULL 与默认值正确
  - CHECK 生效：不在取值范围内的状态写不进去，`stock` 不能是负数
  - 部分唯一索引的条件生效：同一个源商品不能有两个未结束的任务，已结束的任务不占这个约束
  - 重复的 `seq` 被拒绝
- 本机对共享库跑一遍：启动后端让 Flyway 执行这五个脚本，再用只读查询核对 `information_schema` 与设计说明书一致。核对完停掉后端

## 5. 检查与复核

- 检查子代理在工作树中执行：`mvn -q spotless:check`、`mvn -B verify`、`mvn -B verify -Pdocker-it`（JDK 21）
- 复核子代理只读，对照设计说明书 §5.2 的五处表结构逐列复核，输出复核表，格式按规范 12 第 4 节
- 没有界面改动，不做浏览器验收

## 6. 交付

- 执行报告按《本机任务通用要求》第 5 节写，列出五个脚本和共享库的核对结果
- 一个 PR，只含迁移脚本、集成测试和执行报告

## 7. 禁止事项与停止条件

- 不写 DO、Mapper 和业务代码
- 不回填存量数据，迁移脚本里不含数据修正
- 不修改已经合并的迁移脚本
- 分支建好后执行 `git branch --unset-upstream`，推送时写明分支名，不用不带参数的 `git push`
- 遇到下面任何一种情况停下来报告，不自行处理：
  - 开工时 `main` 上最新的迁移版本已经不早于 `V202612121000`。这时不自行改号，由负责人重新分配区间
  - 设计说明书的表结构有歧义，或者几处写法互相矛盾
  - 规范 04 与设计说明书冲突，例如某个唯一索引要不要带 `tenant_id`
- 其余停止条件见《本机任务通用要求》第 6 节

## 8. 必读

- `AGENTS.md`
- ADR-041 第 2 节（有哪五处结构）、第 3 节（任务和状态的全部取值，决定 CHECK 的内容）、第 5 节「接收」（`seq` 为什么全局唯一）、文末「2026-12-12 修订」第 3 条
- 设计说明书 §5.2 里 `crm_product` 的新增两列、`crm_product_sku`、`crm_product_sync_state`、`crm_product_sync_task` 与明细、`crm_weidian_push_inbox` 五处
- skill `$flyway-migration`
- 规范 04 第 1 节到第 4 节：通用要求已经列了，这里只提醒唯一索引和系统写入表的例外要在注释里写明原因

## 9. 参照实现

- `backend/src/main/resources/db/migration/V202610181401__create_copy_job.sql`：系统写入、只带两个时间字段的表的现有写法
- `backend/src/test/java/com/tcrm/admin/product/ShopCopyPoolMigrationIT.java`、`backend/src/test/java/com/tcrm/admin/system/MultiCompanyMembershipMigrationIT.java`：迁移集成测试的现有写法
- 设计说明书 §5.2 里 `crm_kol_cleanup_item` 的说明：`update_time` 兼作领取租约的现有做法
