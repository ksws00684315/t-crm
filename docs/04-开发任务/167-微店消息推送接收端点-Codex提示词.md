# 任务 167：微店消息推送接收端点

源商品双向同步的第二条流程（[ADR-041](../06-架构决策/ADR-041-源商品双向同步与微店消息推送.md)）要从微店的消息推送得知源商品被改动。系统现在没有任何接收推送的端点。本任务加一个公开端点，把收到的消息按序列号去重后写进收件箱表。本任务只做接收和落库，收件箱里的消息怎么处理是任务 171。

任务编号由负责人 2026-12-12 授权本会话按仓库最大号 164 顺延确定。

## 1. 执行环境

- 工作树：`/Users/hh-mini/Public/dev/t-crm/.worktrees/167-weidian-push-endpoint`
- 分支：`task/167-weidian-push-endpoint`，由负责人从最新的 `main` 创建
- 只改本工作树，不改主目录和其他工作树
- 改 `backend/`、设计说明书和执行报告
- 后端端口 18167，本机联调时启动后端，用 `curl` 发模拟推送
- 连接共享中间件（只读主目录的 `deploy/.env.local`）
- 迁移版本号只用 `V202612121000`～`V202612121049`，预计一个脚本
- 测试数据前缀 `t167_`。模拟推送的 `seq` 一律以 `t167_` 开头，收尾时按这个前缀删除自己写入的收件箱行
- 与任务 168 互不依赖，可以并行

## 2. 需求原文

这项需求不在进度跟踪表里，是负责人 2026-12-11 新提的，原文记在 ADR-041「背景」一节：

1. 在系统内修改源商品信息。保存成功后，同步修改系统内该源商品关联的全部副本，并主动调用微店接口，更新微店里的源商品和全部副本。
2. 在微店内修改源商品。系统通过订阅微店的消息通知得知变化，修改系统内的源商品，再同步到系统内和微店的副本。

负责人 2026-12-11 已确认的口径：同步名称、图片、价格、上下架、库存和型号；型号的价格和库存可以在系统内改；双向冲突时暂停并让运营选择。

本任务对应 ADR-041 的这几处，负责人已确认：

- 第 5 节「接收」的五条：端点路径与应答、哪些消息落库、按 `seq` 去重、公司从店铺反查、消息只当触发信号
- 第 8 节「公开端点的放行」：推送路径加进 `SecurityConfiguration` 的两处排除清单，以及 `CompanyHeaderInterceptor` 和 `EditionInterceptor` 的排除清单
- 第 9 节第 5～7 行：推送能不能订阅、哪些操作会推送、请求形状与重试间隔。这三行要等端点能被公网访问之后观察，见本提示词第 4 节末尾

## 3. 范围

改：

- 新表 `crm_weidian_push_inbox` 的迁移脚本，结构照设计说明书 §5.2
- `integration` 模块：收件箱的 DO 与 Mapper、`WeidianPushInboxService`、`WeidianPushController`
- `SecurityConfiguration` 两处 `excludePathPatterns`、`CompanyHeaderInterceptor.EXCLUDED`、`EditionInterceptor.EXCLUDED`
- 设计说明书 §6.2：把两条推送接口从「源商品同步接口（待实现）」移进 `api-catalog:admin` 标记内，写进业务说明表和接口清单
- 测试，以及本任务执行报告

不做：

- 不处理收件箱里的消息，不清理收件箱（任务 171）
- 不轮询微店商品列表
- 不实现验签。微店的推送协议没有验签，ADR-041 第 5 节写明所有数据以回查接口为准

## 4. 实现要点

**接收规则**，逐条来自 ADR-041 第 5 节「接收」：

- 端点是 `POST` 和 `GET /admin-api/integration/weidian/push`，公开，不要求登录，读参数 `content`
- `type` 是 `weidian.push.test` 时直接应答成功，不落库
- 消息解析不了，或者 `shopId` 在 `crm_shop.weidian_shop_id` 里找不到时，应答成功，不落库，记一条日志
- 其余消息按 `seq` 写入收件箱。`seq` 重复时忽略，不算失败。唯一索引 `uk_crm_weidian_push_inbox_seq` 负责兜底
- `tenant_id` 由 `crm_shop.weidian_shop_id` 反查。推送端点没有公司上下文，这次查询要绕开多租户自动过滤，按规范 06 第 2 节在代码里写明原因，并在 PR 描述里列出
- `payload` 超过 4000 字符时截断后保存
- 应答固定是 HTTP 200 加 `{"status":"success"}`，不包统一信封。写库失败时返回 500，让微店重试
- `next_attempt_at` 在接收时设为收到时间加防抖窗口。窗口长度写成一个常量，初始值建议 30 秒，在执行报告里标明它是待真实推送观察后确认的假设

**端点声明**。控制器类或方法标 `@PublicEndpoint`，`ArchitectureTest` 要求每个接口声明访问方式。放行清单只加 `/admin-api/integration/weidian/push` 这一个路径，不要用通配符放宽整个 `/admin-api/integration/`。

**日志**。公开端点收到的内容可能被伪造。日志只记消息类型、店铺 ID、商品 ID、`seq` 和 `content` 的长度，不输出 `content` 的原文。

**测试**至少覆盖：

- 四种消息的结果：正常落库、测试消息不落库、不认识的店铺不落库、重复 `seq` 只有一行
- 不带登录态可以访问。同一个控制器之外的其他路径仍然要求登录
- 两家公司各有自己的微店店铺 ID 时，消息落到正确的公司
- 应答的内容和状态码。写库失败时是 500
- 集成测试命名 `*IT`，标注 `@Tag("docker")`

**本机联调**。启动后端后用 `curl` 发模拟推送，逐条核对收件箱里的行和应答。模拟推送用共享库里已有店铺的微店店铺 ID，商品 ID 用 `t167_item`。核对用只读查询，收尾删除 `t167_` 前缀的行。

**上线后的观察**（不在本任务的 PR 里）。ADR-041 第 9 节第 5～7 行要等端点部署到有公网地址的环境之后观察，由负责人安排：

1. 负责人在微店控制台为应用填写推送地址并订阅商品变更事件。前提是域名通过微店的校验，能读到 `weidian_open.json`，根域名的 Nginx 配置见任务 119
2. 用微店控制台的测试推送确认链路通。测试消息不落库，看后端日志
3. 在微店后台依次做三种操作：人工修改一个测试商品、由本系统调接口修改同一个商品、下一单扣库存。每次操作后查收件箱：

   ```sql
   SELECT seq, msg_type, change_type, status, received_at
     FROM crm_weidian_push_inbox
    WHERE weidian_shop_id = :shopId AND item_id = :itemId
    ORDER BY id;
   ```

4. 记录四件事：请求是 POST 表单还是 GET，`content` 在哪个位置；三种操作是不是各有一条推送；`seq` 的形态；应答失败后微店隔多久重试

观察结论写回 ADR-041 第 9 节第 5～7 行。请求形状与本任务的实现不符时，在任务 171 开工前补修。

## 5. 检查与复核

- 检查子代理在工作树中执行：`mvn -q spotless:check`、`mvn -B verify`、`mvn -B verify -Pdocker-it`（JDK 21）。`ApiCatalogConsistencyTest` 在 `mvn verify` 里运行，设计说明书与控制器的路径必须双向一致
- 改动了 `application.yml`、`deploy/` 下的文件或启动时的初始化逻辑时，按 skill `$preview-verify` 用独立预览启动一次，不要动负责人的 `tcrm-preview`
- 复核子代理只读，对照 ADR-041 第 5 节「接收」的五条、设计说明书 §5.2 的收件箱表和 §6.2 的推送接口一行逐条输出复核表，格式按规范 12 第 4 节
- 没有界面改动，不做浏览器验收

## 6. 交付

- 执行报告按《本机任务通用要求》第 5 节写。迁移、绕开多租户过滤的那一处查询、放行清单的改动都要在报告里单独列出
- 一个 PR
- 设计说明书 §6.2 同步完成后，「源商品同步接口（待实现）」一节里不再有推送接口

## 7. 禁止事项与停止条件

- 不实现收件箱的处理逻辑和清理逻辑
- 不放宽 `/admin-api/integration/` 下的其他路径
- 不新增依赖，不新增 `TCRM_` 环境变量，不新增系统配置项
- 仓库里不提交密钥和真实账号，日志里不输出凭证
- 分支建好后执行 `git branch --unset-upstream`，推送时写明分支名，不用不带参数的 `git push`
- 遇到下面任何一种情况停下来报告，不自行处理：
  - 开工时 `main` 上最新的迁移版本已经不早于 `V202612121000`。这时不自行改号，由负责人重新分配区间
  - 端点要能被公网访问就必须修改 `deploy/` 下的 Nginx 或 Compose，而且改动不在已有配置的覆盖范围内
- 其余停止条件见《本机任务通用要求》第 6 节

## 8. 必读

- `AGENTS.md`
- ADR-041 第 5 节「接收」（本任务的全部规则）、第 8 节「公开端点的放行」、第 9 节第 5～7 行（上线后要观察什么）
- 设计说明书 §5.2 的 `crm_weidian_push_inbox`（表结构、枚举取值、索引）、§6.2 末尾「源商品同步接口（待实现）」里的推送接口一行和请求示例
- skill `$flyway-migration`：迁移脚本的写法
- 规范 06 第 2 节：公开接口要显式标注，绕开公司自动过滤要写明原因
- `docs/04-开发任务/119-微店域名验证文件-执行报告.md`：根域名提供 `weidian_open.json` 的现有配置，上线后观察的前提
- 规范 03 第 4 节、第 8 节：错误码登记与接口清单同步（通用要求已列，这里只提醒推送接口的应答不使用统一信封，是 ADR-041 规定的例外）

## 9. 参照实现

- `backend/src/main/java/com/tcrm/admin/integration/controller/WeidianController.java`：`integration` 里现有的公开端点，`@PublicEndpoint` 的用法
- `backend/src/main/java/com/tcrm/admin/product/controller/ShortUrlController.java`：另一个公开端点，只需要了解
- `backend/src/main/java/com/tcrm/admin/security/config/SecurityConfiguration.java`：两处 `excludePathPatterns`
- `backend/src/main/java/com/tcrm/admin/security/config/CompanyHeaderInterceptor.java`、`EditionInterceptor.java`：各自的 `EXCLUDED`
- `backend/src/test/java/com/tcrm/admin/ArchitectureTest.java`：`endpointsDeclareAccess` 规则要求每个接口声明访问方式
- `backend/src/main/resources/db/migration/V202610181401__create_copy_job.sql`：系统写入、只带 `create_time` 与 `update_time` 的表的现有写法
