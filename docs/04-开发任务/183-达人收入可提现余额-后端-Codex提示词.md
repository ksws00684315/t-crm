# 任务 183：达人收入页新增「当前可提现」余额字段（后端）

> **执行环境**：本机。
> - 工作树由架构负责人在派发时创建：`/Users/hh-mini/Public/dev/t-crm/.worktrees/183-kol-income-withdrawable-backend`，分支 `task/183-kol-income-withdrawable-backend`。
> - 端口：后端 `TCRM_ADMIN_PORT=18183`（只在需要本机联调时启动）。
> - 连接共享中间件：`deploy/.env.local` 只读，用法同 [`本机任务通用要求.md`](本机任务通用要求.md) 第 2 节。测试数据前缀 `t183_`。
> - **只改后端 `backend/`、设计说明书和本任务执行报告。不改前端，不新增依赖，无数据库迁移。**
> - 本任务为任务 182（管理端「达人管理 → 达人收入」页新增「当前可提现」列）的后端配套接口。
>
> **必读**（通用阅读范围见 [`本机任务通用要求.md`](本机任务通用要求.md) 第 1 节）：
> - [`金额名词与口径定义.md`](../03-设计/金额名词与口径定义.md) 中「可提现金额」的口径定义；
> - `docs/03-设计/系统详细设计说明书.md` 接口清单中 `/admin-api/stats/creator-income` 条目；
> - `backend/src/main/java/com/tcrm/admin/stats/service/AnalyticsRankingService.java`（重点读 `withCreatorCommissions`、`creatorUnavailable`、`CreatorMoney`）；
> - `backend/src/main/java/com/tcrm/admin/commission/service/CommissionIncomeService.java`（重点读 `loadAggregates` 中 `funding.availableByKol(kolIds, balances, occupied)` 的 L-033 统一可提现计算逻辑）；
> - `backend/src/main/java/com/tcrm/admin/commission/api/CreatorPrepayApi.java`（参考 `commission` 对 `stats` 暴露的跨模块 `api` 接口风格）。

## 1. 背景

管理端「达人管理 → 达人收入」（`GET /admin-api/stats/creator-income`）的「达人明细」表格需要新增一列「当前可提现」，用于直接展示每位达人当前账户的总可提现余额，方便运营和财务在查看达人当期销售与佣金表现的同时，掌握其累计可提现余额。

前端（任务 182，分支 `task/182-kol-income-withdrawable-ui`）已按以下契约完成页面与样式区分设计，本任务负责补齐后端字段返回、权限与单元测试。

## 2. 接口契约与业务口径

### 2.1 接口与字段位置

- **作用接口**：仅 `GET /admin-api/stats/creator-income`（即 `AnalyticsRankingService` 中 `board == Board.CREATOR` 且 `income != null` 的分支）。
- **不影响**：`GET /admin-api/stats/kol-ranking`（「经营分析 → 达人排行」）。在 `income == false` 时不额外查询可提现余额，对应字段返回 `null`。
- **新增字段**：在 `AnalyticsRankingService.CreatorMoney` 记录中新增字段：
  ```java
  public record CreatorMoney(
      BigDecimal estimatedCommission,
      BigDecimal commissionExpense,
      BigDecimal cumulativeCommission,
      BigDecimal paidPrepay,
      BigDecimal withdrawableAmount) {}
  ```
  - JSON 路径：`ranking.items[].creatorMoney.withdrawableAmount`
  - 类型与精度：`BigDecimal`，CNY，保留 2 位小数（按项目统一序列化规则输出为字符串，例如 `"1280.50"`、`"0.00"`）。

### 2.2 口径规则（核心）

1. **实时累计总余额**：`withdrawableAmount` 为该达人当前账户的总可提现余额，**必须复用 `commission` 模块既有权威口径**（即 `CommissionIncomeService` 使用的 `WithdrawalFundingSource.availableByKol(kolIds, balances, occupied)`，L-033，而非直接拿原始钱包余额），保证与达人收入详情抽屉、财务提现页及达人端工作台的可提现余额完全一致。
2. **不受时间段筛选影响**：无论页面上方选择「实时 / 7天 / 30天 / 日 / 月 / 自定义 / 累计」哪个时间范围，`withdrawableAmount` 始终返回该达人**当前实时累计总可提现余额**。
3. **不受店铺筛选影响**：与 `paidPrepay` 不同，即使请求携带了 `shopId` 筛选条件，`withdrawableAmount` 仍正常返回该达人账户级总可提现余额，**不置 `null`**。
4. **缺省值**：当用户有佣金查看权限且该达人尚无钱包流水或可提现余额为 0 时，返回 `0.00`（`BigDecimal.ZERO.setScale(2)`），不要返回 `null`。
5. **数据范围与公司隔离**：只查询当前页 `page.items()` 中的达人 ID（这些行已经过租户隔离及 BD `OWN` 数据范围过滤）；底层查询必须严格带当前 `tenant_id` 隔离，不跨公司读取。

### 2.3 权限与排序

1. **沿用佣金权限（`commission:view`）**：
   - 有 `commission:view` 权限（`overview.canViewCommission() == true`）：返回真实 `withdrawableAmount`。
   - 无 `commission:view` 权限：`withCreatorCommissions` 不执行（`creatorMoney` 为 `null`），且在 `AnalyticsRankingService.creatorUnavailable(false)` 中补充：
     ```java
     new UnavailableDTO("withdrawableAmount", "COMMISSION_FORBIDDEN")
     ```
     前端据此在该列显示「无权限 / No permission」。
2. **不支持排序**：`withdrawableAmount` **不**加入排序白名单，不改动现有排序逻辑。

### 2.4 模块边界（规范 01 / ArchUnit）

- `stats` 模块不得直接依赖 `commission.service` 或 `commission.mapper`。
- 在 `com.tcrm.admin.commission.api` 下新增跨模块只读接口（例如 `CreatorBalanceApi`，或按现有命名风格新建专用接口），声明批量查询方法：
  ```java
  /** Current account-level withdrawable balance in CNY (scale 2) per creator. */
  Map<Long, BigDecimal> withdrawableByCreator(Collection<Long> creatorIds);
  ```
  - 公开接口与方法必须写英文 Javadoc，并注释规则来源（L-033 / task 183）。
  - 实现类放在 `com.tcrm.admin.commission.service`，内部复用 `CommissionFinanceQueryMapper` / `WithdrawalFundingSource.availableByKol`（避免复制一份独立计算公式）。
  - 传入空集合时直接返回空 `Map`，避免空 `IN ()` SQL。

### 2.5 设计文档

- 同步更新 `docs/03-设计/系统详细设计说明书.md` 中 `/admin-api/stats/creator-income` 的说明（补充 `creatorMoney.withdrawableAmount` 口径：达人账户当前总可提现余额，不受时间与店铺筛选影响，受 `commission:view` 权限控制），并在文末修订记录增加一条。

## 3. 不做

- 不修改前端代码（已由任务 182 完成）。
- 不新增数据库迁移、不新增第三方依赖。
- 不改动「经营分析 → 达人排行」（`/admin-api/stats/kol-ranking`）的返回结构与查询逻辑（仅 `CreatorMoney` 记录多一个在 `kol-ranking` 下为 `null` 的字段）。
- 不支持按 `withdrawableAmount` 排序。
- 不修改 `docs/04-开发任务/README.md`（由架构负责人维护）。

## 4. 测试

在 `backend/` 补充单元测试（遵循规范 05）：

1. **`commission` 模块批量可提现查询单测**：
   - 空集合入参返回空 `Map` 且不查库；
   - 有钱包余额、在途提现占用、预付待抵扣等场景下，返回值与 `WithdrawalFundingSource.availableByKol` 一致，保留 2 位小数；
   - 无余额记录的达人不返回负数或异常，由调用方/本方法规范处理。
2. **`AnalyticsRankingService` 单测**：
   - `creator-income` 模式 + 有 `commission:view` 权限：每行 `creatorMoney.withdrawableAmount` 返回当前可提现余额（保留 2 位小数，无记录返回 `0.00`）；
   - **时间筛选不影响**：传入不同 `startDate`/`endDate` 时，仍返回同样的当前可提现余额；
   - **店铺筛选不影响**：传入 `shopId` 时，`paidPrepay` 仍按原逻辑为 `null`，但 `withdrawableAmount` 仍正常返回；
   - **无 `commission:view` 权限**：不调用可提现查询接口，`creatorMoney` 为 `null`，且 `unavailable` 包含 `field = "withdrawableAmount", reason = "COMMISSION_FORBIDDEN"`；
   - **`kol-ranking` 模式（非 `income`）**：不调用可提现查询接口，`withdrawableAmount` 为 `null`。

## 5. 检查与复核（交给子代理）

按 [`本机任务通用要求.md`](本机任务通用要求.md) 第 4 节：

1. **检查子代理**：只改了后端，在工作树的 `backend/` 下执行（JDK 21：`JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home`）：
   - `mvn -q spotless:check`
   - `mvn -B verify`
   - **本机不跑 `-Pdocker-it`，不启动容器**（见 `本机任务通用要求.md` 第 2、4 节）。
2. **复核子代理**（只读）：逐条对照本提示词第 2、3、4 节输出复核表「要求 → 实现位置 → 是否满足 → 差异或说明」。
3. 不涉及前端界面，不做浏览器验收。
4. 交付物：提交遵循 Conventional Commits（英文）并附 `Co-Authored-By`，编写 `docs/04-开发任务/183-达人收入可提现余额-后端-执行报告.md`，推送分支并创建 PR。
