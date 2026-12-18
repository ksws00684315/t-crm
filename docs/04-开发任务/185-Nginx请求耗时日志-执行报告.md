# 185 Nginx 请求耗时日志：执行报告

- 分支：`task/185-nginx-request-timing-log`（基于 `main` `3913645d`）
- 日期：2026-12-18
- 类型：部署配置与文档改动；不改后端、前端、数据库与迁移，不动生产主机

## 1. 结论

生产模板与预览配置新增 `log_format tcrm_timing escape=json` 作为访问日志格式并输出到容器 stdout，字段含 `rt`、`urt`、`uct`、`upstream`、`trace`（`$upstream_http_x_trace_id`，对应后端 `X-Trace-Id` / 日志 `[traceId]`）。本地用临时 nginx 容器实测渲染、`nginx -t`、经上游请求的日志输出与字段解析均通过；默认 combined 行不再输出，`/healthz` 仍不记录。

## 2. 改动

| 文件 | 改动 |
|---|---|
| `deploy/nginx/templates/default.conf.template` | 顶层新增 `log_format tcrm_timing escape=json`；在 7 个 server 块内加 `access_log /dev/stdout tcrm_timing;` |
| `deploy/nginx/preview/preview.conf` | 同步顶层 `log_format tcrm_timing`，在 3 个 server 块内加 `access_log /dev/stdout tcrm_timing;` |
| `deploy/README.md` | 「Nginx 说明」末尾补充字段含义、生产主机按接口查耗时与最慢请求的示例命令、配置变更须手动 `nginx -t` + `nginx -s reload` 的提醒 |
| `docs/04-开发任务/README.md` | 按任务要求原样插入 185 索引行 |
| `docs/04-开发任务/185-Nginx请求耗时日志-执行报告.md` | 本报告 |

**与任务描述的一处实现差异**：任务要求在文件顶层（http 上下文）写 `access_log /dev/stdout tcrm_timing;` 以覆盖默认 combined 格式。实测 `nginx:1.30.5-alpine` 的 `/etc/nginx/nginx.conf` 已在 http 层写 `access_log /var/log/nginx/access.log main;`（该路径软链到 `/dev/stdout`），Nginx 同一层的多条 `access_log` 是累加而不是覆盖：只在模板顶层加，每次请求会同时输出 combined 与 `time=` 两行（下方对照实验有输出）。因此 `log_format` 留在顶层，`access_log /dev/stdout tcrm_timing;` 写进每个 server 块——server 层有 `access_log` 时不再继承 http 层，combined 行才真正被替换；已有 `access_log off;` 的 `/healthz` location 仍优先于 server 层，保持静默。

对照实验（临时容器，仅顶层 `access_log`）：

```
172.17.0.1 - - [18/Dec/2026:12:58:12 +0000] "GET /hello?x=1 HTTP/1.1" 200 3 "-" "curl/8.7.1" "-"
time=2026-12-18T12:58:12+00:00 host=127.0.0.1 method=GET uri="/hello?x=1" status=200 rt=0.000 urt= uct= bytes=3 upstream= trace=
```

## 3. 本地验证

环境：本机 Docker，镜像 `nginx:1.30.5-alpine`；只使用临时容器、临时网络（`t185-net`）与自签临时证书，未动现有 `tcrm-preview` 容器、共享中间件与生产主机。

| 验证项 | 方式 | 结果 |
|---|---|---|
| 预览配置语法 | 临时容器挂载 `deploy/nginx/preview` 与 `snippets`，执行 `nginx -t` | `syntax is ok` / `test is successful` |
| 预览配置日志 | 同临时网络放模拟上游（网络别名 `crm-admin`，响应头 `X-Trace-Id: 0123…`），请求 `/admin-api/product/products?page=1&size=20` 与 `?q=a%22b` | 每条请求只输出一行 `time=…`，`rt/urt/uct/upstream/trace` 均填充，combined 行 0 条 |
| 预览 `/healthz` | 容器内请求 `:8892/healthz` | 日志行数不增加（`access_log off;` 仍生效） |
| 字段可解析 | Python 正则解析输出行并断言 `status=200`、`rt` 为数值、`trace=0123456789abcdef0123456789abcdef` | `parse ok` |
| 生产模板渲染与语法 | 临时容器用镜像 entrypoint 渲染模板（`TCRM_DOMAIN=example.test`、`NGINX_ENVSUBST_FILTER=^TCRM_`），挂临时证书、snippets、空站点目录后 `nginx -t`；检查渲染结果 | 通过；`log_format` 在顶层，`$host` 等 Nginx 变量保持未替换，7 个 server 都有 `access_log /dev/stdout tcrm_timing;`，`/healthz` 仍是 `access_log off;` |
| 生产模板日志（无上游） | 请求 `http://127.0.0.1:18080/foo` | `status=301 rt=0.000 urt= uct= bytes=162 upstream= trace=` |
| 生产模板日志（经上游） | 经 `upload.` 的 HTTPS POST `/admin-api/kol/kols/1/promo-sheet-uploads` 转发到模拟上游 | `status=200 rt=0.004 urt=0.000 uct=0.000 upstream=172.19.0.2:8080 trace=0123456789abcdef0123456789abcdef`；prod 日志中无 combined 行 |
| 既有脚本 `check-prepay-upload.py` | 本工作树与 `main` 各跑一次 | 两者都在预览检查处得到 502（本机 Docker Desktop 默认 bridge 下 `resolver 127.0.0.11` 无法解析 `host.docker.internal`），属本机环境既有现象，与本次改动无关；脚本的 `nginx -t` 步骤通过 |

关键输出：

```
$ docker exec t185-preview nginx -t
nginx: the configuration file /etc/nginx/nginx.conf syntax is ok
nginx: configuration file /etc/nginx/nginx.conf test is successful

$ docker logs t185-preview 2>&1 | grep '^time=' | tail -1
time=2026-12-18T13:01:27+00:00 host=127.0.0.1 client=172.19.0.1 method=GET uri="/admin-api/product/products?q=a%22b" status=200 rt=0.002 urt=0.000 uct=0.000 bytes=32 upstream=172.19.0.2:8080 trace=0123456789abcdef0123456789abcdef
parsed: {'status': '200', 'rt': '0.002', 'urt': '0.000', 'uct': '0.000', 'upstream': '172.19.0.2:8080', 'trace': '0123456789abcdef0123456789abcdef'}
parse ok

$ docker exec t185-prod nginx -t
nginx: the configuration file /etc/nginx/nginx.conf syntax is ok
nginx: configuration file /etc/nginx/nginx.conf test is successful

$ docker logs t185-prod 2>&1 | grep '^time='
time=2026-12-18T12:59:57+00:00 host=127.0.0.1 client=172.19.0.1 method=GET uri="/foo" status=301 rt=0.000 urt= uct= bytes=162 upstream= trace=
time=2026-12-18T13:00:05+00:00 host=upload.example.test client=172.19.0.1 method=POST uri="/admin-api/kol/kols/1/promo-sheet-uploads" status=200 rt=0.004 urt=0.000 uct=0.000 bytes=32 upstream=172.19.0.2:8080 trace=0123456789abcdef0123456789abcdef
```

## 4. 清理

临时容器（`t185-preview`、`t185-prod`、`t185-upstream`）、临时网络 `t185-net`、临时证书与配置目录 `.tmp-185/` 已全部删除；未停止、未删除共享中间件与现有 `tcrm-preview` 容器。

## 5. 上线提示

本次只改仓库内配置；发布后须由负责人在生产主机手动执行 `docker compose -f deploy/docker-compose.aliyun.yml --env-file deploy/.env exec -T nginx nginx -t` 与 `... nginx -s reload` 才生效（任务未操作生产主机）。