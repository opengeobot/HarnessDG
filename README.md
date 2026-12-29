# HarnessDG V2.0

轻量级多工作区数据集管理与治理平台。V2.0 采用个人账号与 RBAC 职责分离、数据字典与模板快照、受管本地三层数据湖（`staging/` · `raw/` · `derived/`）、分块续传与小文件 TAR 打包入湖、版本差异与撤回回退治理，以及零依赖 Python SDK / `hdg` CLI。

[产品需求](../docs/数据集管理治理系统PRD.md) · [调研报告](../docs/ModelScope数据集管理调研.md) · [产品评审 PDF](../docs/数据集管理治理系统PRD.pdf)

## Docker Compose 启动

只需安装 Docker 与 Docker Compose v2（`docker compose` 或独立 `docker-compose`）。

```bash
cd /storage/xy/opengeobot/HarnessDG
./start.sh
```

脚本首次运行会生成权限为 600 的 `.env` 并创建 `./data` 数据湖目录；若从 V1 升级，则保留现有 `DG_PASSWORD` 并自动补充 V2 初始平台管理员环境变量，随后通过 Flyway `V2__v2_platform.sql` 无损迁移原有数据集、版本、资产、行记录与审计日志（历史账号标记为 `DISABLED`）。

启动的三个容器：

- `web`（`harnessdg-web:2.0.0`，Nginx + React 19 控制台，监听 `${DG_HOST:-0.0.0.0}:${DG_PORT:-52023}`，将 `/api/` 反向代理到后端并支持 68 MiB 上传与 `Range` 断点下载）
- `backend`（`harnessdg-backend:2.0.0`，Spring Boot / Java 21 + Python 3 解析器，挂载 `./data:/data`）
- `postgres`（`postgres:16-alpine`，数据持久化至命名卷 `pgdata`，宿主机仅回环暴露 `127.0.0.1:${DG_PG_PORT:-55432}`）

等全部服务状态为 `healthy` 后，打开 [本地工作区](http://127.0.0.1:52023)。

```bash
docker-compose ps                     # 查看服务健康状态
docker-compose logs -f backend web    # 查看前后端日志
docker-compose stop                   # 停止服务（保留容器与数据）
docker-compose down                   # 移除容器与网络（保留 pgdata 卷与 ./data 原件）
```

> 说明：如宿主机 `docker buildx` 低于 0.17，请先通过 `docker build --network=host -t harnessdg-backend:2.0.0 -f Dockerfile.backend .` 与 `docker build --network=host -t harnessdg-web:2.0.0 -f Dockerfile.web .` 构建镜像，再执行 `docker-compose up -d --no-build --wait`（`./start.sh` 已内置该回退）。

## 账号初始化与职责分离

- V2.0 **完全停用**旧版 `DG_KEYS` 密钥认证，访问旧 `/api/**` 接口会返回 `401 LEGACY_AUTH_DISABLED`。
- 数据库中没有有效平台管理员时，后端读取 `DG_BOOTSTRAP_ADMIN_USER` 与 `DG_BOOTSTRAP_ADMIN_PASSWORD`（不少于 8 位）自动初始化首个管理员账号。请在本机私下查看 `.env` 获取初始密码，**切勿将密码、Cookie 或一次性邀请/重置令牌发送到聊天或提交到 Git**。
- 平台管理员可在「账号与权限」中创建工作区、创建成员并生成一次性邀请激活链接、解锁账号、签发重置链接及分配工作区角色（`dict_admin`、`editor`、`reviewer`、`reader`）。
- 权限与职责分离规则：
  - **平台超级管理员**（`is_platform_admin = true`）默认拥有平台全部工作区与业务权限（含用户/工作区管理、全部数据字典与模板治理、数据集创建/上传/提审/自审发布/撤回/归档、传输任务代管、OAuth/SDK 客户端授权及全量审计查看）。
  - 普通工作区成员仍严格遵循 RBAC 隔离与职责分离：禁止停用或降级最后一名有效平台管理员（`LAST_ADMIN`）；普通审核员不可审核本人创建、编辑、上传或提审过的版本（`SELF_REVIEW_FORBIDDEN`）。

## 核心功能模块

1. **数据集工作台**：跨版本筛选与卡片编辑（`generation` 乐观锁防并发覆盖）、20 行结构化预览、多模态原件 `Range` 206 下载、版本差异 `diff`、提审阻断项校验、退回/发布、撤回（自动回拨 `default_revision_id`）、从历史发布版本回退派生、归档/恢复（恢复不会重开已撤回版本）。
2. **数据字典与模板**：扁平/树形字典管理、原子化 CSV 批量导入（重码、缺失父节点、环路整批回滚并定位行号）与导出、变更影响分析（精确统计受影响记录/字段/模板/任务）、字段定义（类型、必填、数值范围、绑定字典）与不可变规范快照（`spec_digest`）。
3. **传输中心与本地数据湖**：受管目录分为 `staging/`、`raw/`、`derived/`（兼容只读 `legacy/`），支持 8 MiB 分片乱序断点续传、小文件自动 TAR 打包上传与安全解包（拒绝软硬链接、路径穿越及摘要不符）、异步入湖流水线（含发起人权限复核与 `generation`/`spec_digest` 校验）及数据库与磁盘一致性对账。
4. **审计日志与权限作用域**：按角色隔离可见审计事件，记录操作人、客户端类型（WEB/SDK）、结果与 `request_id`。

## Python SDK 与 `hdg` CLI

SDK 为纯标准库零外部依赖，已打包至 [harnessdg_sdk-2.0.0-py3-none-any.whl](sdk/dist/harnessdg_sdk-2.0.0-py3-none-any.whl)。

```bash
pip install sdk/dist/harnessdg_sdk-2.0.0-py3-none-any.whl
hdg login --server http://127.0.0.1:52023 --workspace default   # OAuth2 PKCE (S256) 登录
hdg push <dataset-slug> ./local_dir --split train               # 500+ 小文件自动 TAR 打包 + 分片续传
hdg pull <dataset-slug> --version v1 --out ./pull_dir           # 下载并生成 .hdg/receipt.json
hdg verify ./pull_dir                                           # 离线 SHA-256 校验与篡改检测
```

## 常用配置项

| 配置 | 默认值或说明 |
|---|---|
| `DG_HOST` / `DG_PORT` | `0.0.0.0` / `52023` |
| `DG_PG_PORT` | `55432`（宿主机仅回环映射） |
| `DG_USER` / `DG_PASSWORD` | `harnessdg` / 随机生成密码 |
| `DG_BOOTSTRAP_ADMIN_USER` | 初始平台管理员用户名（如 `admin`） |
| `DG_BOOTSTRAP_ADMIN_PASSWORD` | 初始平台管理员密码（至少 8 位） |
| `DG_COOKIE_SECURE` | `false`（HTTPS 反代生产部署请设为 `true`） |
| `DG_ROOT` | `./data`（容器内为 `/data`） |

## 自动化验证

```bash
# Python 单元测试（解析器 + SDK）
python3 -m unittest discover -s tests -p "test_*.py" -v

# Java 单元测试
mvn test

# 端到端验收与性能测试（仅在隔离测试实例上运行）
DG_TEST_URL=http://127.0.0.1:18182 DG_ADMIN_USER=... DG_ADMIN_PASSWORD=... python3 tests/v2_acceptance.py

# 浏览器有头 E2E 测试（需 DISPLAY=:1 与 Playwright Chromium）
python3 tests/v2_e2e_ui.py
```
