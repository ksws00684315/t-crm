# 增加 KingGoBuy 平台执行报告（任务 193）

## 结论

- 新增表格脚本 `deploy/sheet-script/SparkTrack-3.0.9.gs`：以 `SparkTrack-3.0.7.gs` 为底，只多编号 32 KingGoBuy 的提示行与模板；版本号按负责人 2027-01-01 要求从 3.0.7 直接递增到 3.0.9，跳过 3.0.8，不生成 3.0.8 文件，3.0.5 / 3.0.6 / 3.0.7 未改。
- 短链白名单默认值 `link.short-url.allowed-hosts` 增加 `kinggobuy.com`（排在 `ossbuy.com` 之后、`vdian.com` 之前），默认域名数 35 → 36（脚本 32 个代购平台域名 + 微店相关域名与 ossbuy 短链域名）；同步 README、设计说明书与单元测试。
- 无 Flyway 迁移，未改已合并的迁移脚本；未连生产库、未改正式环境、未改管理端数据（正式库 `link.short-url.allowed-hosts` 覆盖值与 `crm_link_template` 的 KingGoBuy 行由协调方另行处理）。

## 逐条复核表

| 要求 | 结果 |
|---|---|
| 新增 `SparkTrack-3.0.9.gs`：提示列表追加编号 32 `https://www.kinggobuy.com/` | 已完成；`diff -u SparkTrack-3.0.7.gs SparkTrack-3.0.9.gs` 仅两处：提示列表第 331 行、`getModel` 第 564–566 行 |
| `getModel(32)` 模板固定为 `https://www.kinggobuy.com/product-detail?url=https%3A%2F%2Fweidian.com%2Fitem.html%3FitemID%3D{PRODUCT_ID}&inviteCode={INVITE_CODE}` | 已完成，逐字符与任务给定模板一致 |
| 不改 3.0.5 / 3.0.6 / 3.0.7，不生成 3.0.8 | 已完成，`deploy/sheet-script/` 无 3.0.8，旧版本文件无差异 |
| `deploy/sheet-script/README.md`：文件表加 3.0.9 为当前粘贴脚本、3.0.7 标为上一版保留对照 | 已完成 |
| 安装步骤与「默认接口地址」段的 3.0.7 → 3.0.9，历史段落版本号不改 | 已完成（第 18、24 行）；3.0.7 / 3.0.6 历史段保留 |
| 白名单数量 31 → 32 | 已完成（sheet-script README 第 34 行） |
| 新增「## 3.0.9 相对 3.0.7」段，说明跳过 3.0.8 与编号 32 | 已完成 |
| `SystemConfigDefinition.SHORT_URL_ALLOWED_HOSTS` 默认值加 `kinggobuy.com` | 已完成，位于 `ossbuy.com` 之后、`vdian.com` 之前 |
| `ShortUrlResolverTest` 补 `kinggobuy.com` 与数量断言 | 已完成，测试名 `shouldDefaultToTheThirtySixScriptDomains`，断言 `hasSize(36)` 并包含 `kinggobuy.com` |
| 设计说明书白名单数量与清单改为 32 / 含 `kinggobuy.com` | 已完成，第 1812、2170 行；全文已无「31 个代购平台」残留 |
| `docs/04-开发任务/README.md` 任务索引追加 193 行 | 已完成，原样追加在索引表最后一行（原 `| 192 | 达人清理…` 行）之后，未改其他行 |
| 本报告 | 已完成 |

## 改动文件

| 文件 | 改动 |
|---|---|
| `deploy/sheet-script/SparkTrack-3.0.9.gs` | 新增；3.0.7 副本 + 提示列表编号 32 + `getModel(32)` KingGoBuy 模板 |
| `deploy/sheet-script/README.md` | 文件表、安装步骤、默认接口地址改为 3.0.9；白名单 32 个；新增「3.0.9 相对 3.0.7」 |
| `backend/src/main/java/com/tcrm/admin/system/model/SystemConfigDefinition.java` | `SHORT_URL_ALLOWED_HOSTS` 默认值加 `kinggobuy.com` |
| `backend/src/test/java/com/tcrm/admin/product/service/ShortUrlResolverTest.java` | 默认白名单数量 35 → 36，补 `kinggobuy.com` |
| `docs/03-设计/系统详细设计说明书.md` | 第 1812、2170 行白名单数量 31 → 32，注明含 `kinggobuy.com` |
| `docs/04-开发任务/README.md` | 任务索引追加 193 KingGoBuy 行 |
| `docs/04-开发任务/193-增加KingGoBuy平台-执行报告.md` | 新增本报告 |

## 验证

- `diff -u deploy/sheet-script/SparkTrack-3.0.7.gs deploy/sheet-script/SparkTrack-3.0.9.gs`：仅上述两处 hunk。
- 语法检查：Node v24 的 `node --check` 不识别 `.gs` 扩展名（`ERR_UNKNOWN_FILE_EXTENSION`），按 README 既有做法复制为 `.js` 后 `node --check /tmp/check193.js` 通过（临时文件已删除）。
- 后端（worktree 内，`JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home`）：
  `mvn -o -B spotless:check test -Dtest=ShortUrlResolverTest,SystemConfigValidationTest`
  → BUILD SUCCESS；`ShortUrlResolverTest` 15 项通过，`SystemConfigValidationTest` 5 项通过，共 20 项 0 失败 0 错误 0 跳过；`spotless:check` 通过。
- 未运行 Testcontainers / `-Pdocker-it` 集成测试；未运行前端检查（本次未改前端）。

## 未做的事

- 未连生产库、未改正式环境；正式库 `link.short-url.allowed-hosts` 覆盖值与 `crm_link_template` 的 KingGoBuy 行由协调方另行处理。
- 未在管理端配置 KingGoBuy 链接模板（由协调方处理）。
- 未合并 PR、未发布。
