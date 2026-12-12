# 任务 166：微店商品同步协议扩展

源商品双向同步（[ADR-041](../06-架构决策/ADR-041-源商品双向同步与微店消息推送.md)）要调用四个项目还没有用过的微店接口：更新商品、更新库存、增加型号、删除型号。本任务把这四个接口接进微店客户端，并提供给 `product` 模块一个端口。本任务只做协议这一层，不接业务流程，也不调用真实微店。

任务编号由负责人 2026-12-12 授权本会话按仓库最大号 164 顺延确定。

## 1. 执行环境

- 工作树：`/Users/hh-mini/Public/dev/t-crm/.worktrees/166-weidian-item-sync-protocol`
- 分支：`task/166-weidian-item-sync-protocol`，由负责人从最新的 `main` 创建
- 只改本工作树，不改主目录和其他工作树
- 只改 `backend/`
- 全部用单元测试和模拟的 HTTP 服务验证，不启动后端，不占用端口，不连接共享中间件
- 无迁移
- 前置：任务 165 已完成，实测结论已写进 ADR-041 第 9 节

## 2. 需求原文

这项需求不在进度跟踪表里，是负责人 2026-12-11 新提的，原文记在 ADR-041「背景」一节：

1. 在系统内修改源商品信息。保存成功后，同步修改系统内该源商品关联的全部副本，并主动调用微店接口，更新微店里的源商品和全部副本。
2. 在微店内修改源商品。系统通过订阅微店的消息通知得知变化，修改系统内的源商品，再同步到系统内和微店的副本。

负责人 2026-12-11 已确认的口径：同步名称、图片、价格、上下架、库存和型号；型号的价格和库存可以在系统内改；双向冲突时暂停并让运营选择。

本任务对应 ADR-041 里下面这几处：

- 第 8 节：`integration` 模块负责微店协议，`WeidianBusinessApi` 增加对应的方法和请求 record；`product.api` 定义端口 `WeidianItemSyncApi`，负责回查商品、更新商品、更新库存、增删型号，由 `integration` 实现，复用 `WeidianItemCopyService` 对 `imgs`、`skus`、`attrList` 的解析
- 第 4 节「系统内修改」第 3 步里与接口有关的动作：读微店当前数据，以读到的数据为底把同步字段换成系统值，调 `vdian.item.update`，无型号商品另调 `vdian.item.stock.update`，型号结构有差异时调 `vdian.item.sku.add` 或 `vdian.item.sku.delete`
- 第 9 节：实测结论。参数形状以实测为准，官方文档与实测不一致时按实测

## 3. 范围

改：

- `backend/src/main/java/com/tcrm/admin/integration/api/WeidianBusinessApi.java`：四个接口的请求与响应 record
- `backend/src/main/java/com/tcrm/admin/integration/service/WeidianBusinessApiClient.java`：四个调用方法
- `backend/src/main/java/com/tcrm/admin/integration/service/WeidianBusinessApiParser.java`：响应解析
- `backend/src/main/java/com/tcrm/admin/product/api/WeidianItemSyncApi.java`：新端口
- `backend/src/main/java/com/tcrm/admin/integration/service/WeidianItemSyncService.java`：新类，实现端口
- 上面各项对应的测试
- 设计说明书 §7.1：微店接口表里按实测结论补一句版本或限制，没有要补的就不改
- 本任务执行报告

不做：

- 不建同步任务，不建表，不改 `ProductController`、`ProductService`（任务 168、169）
- 不接消息推送（任务 167、171）
- 不调用真实微店

## 4. 实现要点

**协议层**。四个接口的方法名、版本和文档 ID 如下。字段名、必填项和默认值以 ADR-041 第 9 节的实测结论为准。

| 用途 | 方法 | 版本 | 微店文档 ID |
|---|---|---|---|
| 更新商品 | `vdian.item.update` | 1.5 | 232 |
| 更新库存 | `vdian.item.stock.update` | 1.0 | 108 |
| 增加型号 | `vdian.item.sku.add` | 1.1 | 43 |
| 删除型号 | `vdian.item.sku.delete` | 1.1 | 132 |

**端口**。`WeidianItemSyncApi` 的方法数量和签名由实现决定，但要同时满足下面几条：

- `product` 模块拿到的是类型化的同步字段值，也就是名称、图片列表、价格、状态、库存和型号（属性组合、价格、库存）。微店返回的原始 JSON 不出现在 `product` 模块里，回传用的数据留在 `integration` 内部
- 更新请求以微店当前数据为底，只替换同步字段。四个必传字段都有值，`status` 一律显式传，不依赖微店的默认值
- 其余字段按实测结论处理：会被清空的字段必须回传，读不到的字段不传
- 无型号的商品把库存用 `vdian.item.stock.update` 设置。有型号的商品在更新请求里带全量 `skus`，每个型号带 `skuId`、`price`、`stock`、`attrIds`
- 微店的 `vdian.item.get` 不校验商品归属（任务 137），回查时要比对 `seller_id` 与店铺的微店 ID，做法照 `WeidianItemCopyService` 的 `probe` 和 `sellerConfirmed`
- 一轮同步的微店调用次数以 ADR-041「影响」一节的估算为准，大约是副本数的两倍加三。实现需要多调用时要说明理由

**错误分类**沿用现有的 `WeidianApiException`、`WeidianTransportException` 和「商品不存在」的判断，端口不吞掉微店的错误，由调用方决定重试还是记失败。

**解析复用**。`WeidianItemCopyService` 里读 `imgs`、`skus`、`attrList` 的方法是私有静态方法。两个服务都要用时，把它们移到同包的一个包私有工具类里，不复制粘贴，复制流程的行为不能变。

`product.api` 里的公开接口和 record 写 Javadoc，说明每个方法的调用次数、失败时抛什么。

**测试**至少覆盖：

- 客户端四个方法发出的方法名、版本和请求体，照 `WeidianHttpGatewayTest` 用模拟 HTTP 服务
- 更新请求的构造：必传字段齐全、`status` 显式、会被清空的字段被回传、有型号时 `skus` 是全量且字段齐全、无型号时另发更新库存
- 回查时 `seller_id` 不匹配、微店报错、网络错误三种情况
- 复制流程的现有测试全部照常通过

## 5. 检查与复核

- 检查子代理在工作树中执行：`mvn -q spotless:check`、`mvn -B verify`、`mvn -B verify -Pdocker-it`（JDK 21）
- 复核子代理只读，对照 ADR-041 第 4 节第 3 步、第 8 节和本提示词第 4 节的约束逐条输出复核表，格式按规范 12 第 4 节
- 没有界面改动，不做浏览器验收

## 6. 交付

- 执行报告按《本机任务通用要求》第 5 节写
- 一个 PR，只含 `backend/`、设计说明书和执行报告
- 执行报告的「接口与表结构变更」写明端口每个方法的调用次数

## 7. 禁止事项与停止条件

- 不调用真实微店，不在测试里放从真实店铺取回的未脱敏数据
- 不提前实现任务编排、建任务和冲突判定的业务规则，它们属于任务 169
- 不新增依赖，不新增配置项
- 分支建好后执行 `git branch --unset-upstream`，推送时写明分支名，不用不带参数的 `git push`
- 遇到下面任何一种情况停下来报告，不自行处理：
  - ADR-041 第 9 节的实测结论显示无法安全地「读出来、改同步字段、写回去」，例如有字段读不到却会被更新清空
  - 实测结论与第 4 节的约束冲突，端口无法同时满足
- 其余停止条件见《本机任务通用要求》第 6 节

## 8. 必读

- `AGENTS.md`
- ADR-041 第 1 节（同步字段与边界）、第 4 节（每个目标的处理步骤、型号对应）、第 8 节（模块归属）、第 9 节（实测结论）
- 设计说明书 §4.9a：这些接口在两条流程里怎么用
- `WeidianItemCopyApi` 与 `WeidianItemCopyService`：现有端口和微店协议实现的写法，`probe` 里的卖家确认，`buildAdd` 和三个解析方法
- `WeidianBusinessApiClient` 与 `WeidianBusinessApiParser`：现在怎么定义请求 record、怎么调用、怎么解析
- `docs/04-开发任务/09a-微店接入基础-Codex提示词.md` 第 37 行起：怎么取微店官方文档
- 任务 165 的实测结果文档：参数的真实形状

## 9. 参照实现

- `backend/src/main/java/com/tcrm/admin/product/api/WeidianItemCopyApi.java`：`product.api` 里微店相关端口的现有写法
- `backend/src/main/java/com/tcrm/admin/integration/service/WeidianItemCopyService.java`：微店协议在 `integration` 里的现有实现
- `backend/src/main/java/com/tcrm/admin/integration/service/WeidianBusinessApiClient.java`：调用微店接口的现有写法，例如 `addItem`、`item`
- `backend/src/test/java/com/tcrm/admin/integration/service/WeidianHttpGatewayTest.java`：用模拟 HTTP 服务断言请求的写法
- `backend/src/test/java/com/tcrm/admin/integration/service/WeidianBusinessApiParserTest.java`：解析测试的写法
- `backend/src/main/java/com/tcrm/admin/integration/service/WeidianHttpGateway.java`、`WeidianRateLimiter.java`：请求出口和限流，只需要了解，不修改
