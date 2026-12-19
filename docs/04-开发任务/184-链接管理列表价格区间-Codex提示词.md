# 任务 184：链接管理列表价格列显示多型号商品最低价~最高价区间

> **执行环境**：本机独立工作树（分支 `task/184-source-product-price-range`，基线 `origin/main` = `3913645d`）。
> - 连接共享中间件：`deploy/.env.local` 只读（见 [`本机任务通用要求.md`](本机任务通用要求.md) 第 2 节），测试数据前缀 `t184_`；不停止、不重建共享中间件，不动负责人的 `tcrm-preview`。
> - 本机**不运行**集成测试 / Testcontainers / 临时 PG：后端只跑 `mvn -q spotless:check` 与 `mvn -B verify`（JDK 21：`JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home`），不跑 `-Pdocker-it`。
> - 管理端（`admin-ui/`）：`pnpm install --frozen-lockfile && pnpm lint && pnpm typecheck && pnpm test && pnpm build && pnpm notices:check`。
> - **不调用真实微店接口**，不新增依赖，无数据库迁移；不合并 PR，不推送 `main`。
>
> **必读**（通用阅读范围见 [`本机任务通用要求.md`](本机任务通用要求.md) 第 1 节）：
> - `AGENTS.md` 与 [`本机任务通用要求.md`](本机任务通用要求.md)；
> - `docs/03-设计/系统详细设计说明书.md` 中 `/admin-api/product/products` 列表接口条目；
> - 后端 `backend/src/main/java/com/tcrm/admin/product/` 下 `ProductSkuMapper`、`ProductService`、`ProductDTO`、`ProductVO`、`ProductRules` 及既有测试 `ProductControllerTest`；
> - 前端 `admin-ui/src/views/product/links/index.vue`、`admin-ui/src/api/product/source-product.ts`、`admin-ui/src/utils/format.ts` 及既有测试 `format.spec.ts`、`format-price.spec.ts`、`links.spec.ts`。

## 1. 背景与已确认口径

负责人 2026-12-18 在飞书提出：多型号商品，链接管理列表「价格」列要显示为最低价与最高价的区间，类似 `0.01~100`。随后确认：

1. 显示格式：**只有第一个数字前带货币符号，小数按实际**（例如 `¥0.01~100`、`¥12.5~99.9`；不强制两位小数，尾随 0 去掉，整数千分位仍按现有格式分组）；单值保持现有格式（`formatAmountWithCurrency`，两位小数）。
2. **本次只改链接管理列表页**（管理端「商品管理 → 链接管理」的列表 `admin-ui/src/views/product/links/index.vue` 的价格列）。详情页（`SourceProductPage.vue`）顶部价格、复制商品/同步目标/更新日志等其它页面一律不改。
3. 列表上方的「价格区间」筛选（`minPrice` / `maxPrice`）行为保持现状（继续按 `crm_product.price` 过滤），不改排序，不改 `crm_product.price` 的既有含义（有型号商品仍等于最低型号价）。

现状（已核实）：

- 列表接口 `GET /admin-api/product/products` 返回 `ProductVO.from(ProductDTO)`，目前只有单个 `price` 与 `priceCurrency`；`ProductService.page` 已经调用 `ProductSkuMapper.summarize(ids)` 聚合出每个商品 `modelCount`（界面显示「共 N 个型号」）与 `totalStock`，`crm_product_sku` 表有每行的 `price`（BigDecimal）且已排除逻辑删除。
- 前端 `admin-ui/src/views/product/links/index.vue` 第 122 行定义 `price` 列，第 610-612 行 `#cell-price` 目前只调 `formatAmountWithCurrency(asProduct(row).price, asProduct(row).priceCurrency)`。
- 前端金额格式化工具在 `admin-ui/src/utils/format.ts`（`CURRENCY_SYMBOLS` 等），已有 `format-price.spec.ts` / `format.spec.ts`。

## 2. 后端改动要求（backend）

1. 扩展 `ProductSkuMapper.summarize(ids)`：在同一次分页聚合查询中额外返回每个商品的型号最低价与最高价（`MIN(price)` / `MAX(price)`，忽略 NULL；SQL 统计逻辑不变，仍 `is_deleted = FALSE` 且只统计传入的当前页 `ids`）。
2. 列表接口返回值 `ProductVO` 新增字段：
   - `minPrice`：当前商品已保存型号的最低价，2 位小数字符串（复用 `ProductRules.priceText`），无型号或无可用价格时为 `null`；
   - `maxPrice`：当前商品已保存型号的最高价，格式同上，无型号时为 `null`。
   - 不改变 `price`、`priceCurrency`、`modelCount`、`stock` 等已有字段含义与格式；不改 `ProductDetailVO` 结构（详情接口保持原样即可，不要求新增字段）。
3. `ProductService.page` 把 `summaries` 中的最低/最高价填入 `ProductDTO` 再映射到 `ProductVO`；`get(id)` 等详情路径不要求填（保持 null），但不要让既有测试行为意外改变。可按最小改动自行决定在 DTO 中增加的字段名（如 `minPrice` / `maxPrice`）。
4. 只改列表所需代码，不做额外抽象/配置。价格过滤 `ProductQuery.minPrice/maxPrice` 与过滤逻辑不动。
5. 测试（必须）：补单元测试覆盖 `ProductVO.from` 新字段（有型号 min/max 两位小数字符串、无型号 null）以及 `ProductService.page` 从聚合结果传递 min/max（参考 `ProductControllerTest`、`ProductSyncServiceTest`、`ProductIT` 等既有写法；本机只跑单元测试，`*IT` 不用本机跑，但若能在既有 `ProductIT` 里补一条不依赖额外环境的断言也可，注意不破坏它）。

## 3. 前端改动要求（admin-ui）

1. `admin-ui/src/api/product/source-product.ts` 的 `SourceProduct` 增加 `minPrice?: string | null; maxPrice?: string | null;`（或等价类型）。
2. 在 `admin-ui/src/utils/format.ts` 新增区间格式化函数（例如 `formatAmountRangeWithCurrency(min, max, currency)`），要求：
   - 仅当 min、max 都有值且数值不相等时返回区间文本：货币符号（如 `¥`）只在第一个数字前（沿用现有 `CURRENCY_SYMBOLS`；未知币种只出现一次币种码，如 `0.01~100 USD`）；分隔符 `~`；**小数按实际**：去掉小数末尾多余的 0，整数不带小数点（`"0.01"`→`0.01`，`"100.00"`→`100`，`"12.50"`→`12.5`），整数部分千分位仍按 `groupIntegerPart` 规则分组；符号/负号等与现有 `formatAmountWithCurrency` 保持一致。
   - 数值相等或任一缺失的情况由调用方回退到现有单值显示，函数可返回 `null`/空串或由调用方判断（实现清晰即可）。
3. `admin-ui/src/views/product/links/index.vue` 的 `#cell-price`：当商品 `minPrice`、`maxPrice` 都非空且数值不相等时显示区间（如 `¥0.01~100`）；否则保持现有 `formatAmountWithCurrency(price, priceCurrency)` 显示（同型号同价、单型号、无型号都走原逻辑）。
4. 只改链接管理列表页价格列，其它页面（详情页等）与筛选逻辑不动；无新增文案则不改语言包（若新增文案需中英文都加；注意 `residual.spec.ts` 全量中文检查）。
5. 测试（必须）：
   - `format.ts` 新区间函数单测：`¥0.01~100`、`¥12.5~99.9`、千分位（如 `¥1,200~2,500`）、同值/空值回退语义、未知币种等。
   - `admin-ui/src/views/product/links/__tests__/links.spec.ts` 补列表价格列渲染断言：多型号不同价显示 `¥0.01~100`（或等价 fixture）、同价/无型号仍显示单值；更新/补充 mock fixture 时不要破坏既有断言。
6. 涉及界面改动，按通用要求 §4.3 使用 `$browser-acceptance` skill 做浏览器验收并留存截图（截图放 `docs/04-开发任务/assets/task-184/`，列进报告；如本机资源或数据无法启动整条链路，按 skill 与通用要求如实记录已完成与未完成项，不要造假数据）。

## 4. 文档

1. 更新 `docs/03-设计/系统详细设计说明书.md`：在 `/admin-api/product/products` 列表接口说明中补充 `minPrice`、`maxPrice`（有型号商品型号最低/最高价，2 位小数字符串，无型号为 null；仅列表返回），并在文末修订记录追加一条。
2. 写执行报告 `docs/04-开发任务/184-链接管理列表价格区间-执行报告.md`，按通用要求 §5：结论、版本与环境、主要改动、接口与表结构变更、各项检查命令与结果、复核表（逐条对照本提示词，含需求原文来源与实现位置）、浏览器验证截图清单、待 M0 验证、偏离与原因、遗留、收尾清理命令。
3. 同时创建任务提示词存档 `docs/04-开发任务/184-链接管理列表价格区间-Codex提示词.md`。执行报告里只写链接和结论，PR 链接写在完成后的回复里，不写回执行报告。

## 5. 检查、复核与交付

- 按通用要求 §4 派检查子代理跑完整检查（后端 `spotless:check` + `mvn -B verify`；前端 `pnpm install --frozen-lockfile && pnpm lint && pnpm typecheck && pnpm test && pnpm build && pnpm notices:check`），并按 §4.2 做只读复核表。
- 修改若涉及 `docs/04-开发任务/进度表基线偏离清单.md` 冲突口径，按清单现行口径判定；本任务为负责人确认的新需求，不涉及修改清单。
- 提交用 Conventional Commits（英文），推送分支 `task/184-source-product-price-range`，按仓库 PR 模板创建 PR，PR 描述贴检查结果与复核表摘要。拥有该 PR 直到可以合并：盯完检查与审查，有失败或意见自行修复并推送（不削弱测试/不跳过检查）。
- 完成后回复：PR 链接、头提交、`gh pr checks` 结果、主要改动、检查结果、复核表中非「满足」项、待 M0 验证、遗留。

## 6. 任务索引行

原样加到 `docs/04-开发任务/README.md` 表格 181 行之后，不改其它行：

| 184 | 链接管理列表价格列显示多型号商品最低价~最高价区间（负责人 2026-12-18 飞书提出并确认口径）：列表价格列对多型号商品显示最低~最高型号价区间，格式如 `¥0.01~100`（仅第一个数字带货币符号、小数按实际），同价/单型号/无型号保持单值；列表接口 `ProductVO` 新增 `minPrice`/`maxPrice`，由 `ProductSkuMapper.summarize` 聚合 `crm_product_sku` 价格；只改链接管理列表页与列表接口，不改详情页与价格筛选 | 进行中（无前置） | [提示词](184-链接管理列表价格区间-Codex提示词.md)、[执行报告](184-链接管理列表价格区间-执行报告.md) |