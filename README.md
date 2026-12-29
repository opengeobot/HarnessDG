# HarnessDG V2.3 — AI for Science 基础数据平台

面向 **AI for Science（科学智能）** 的多工作区数据集管理、治理与主数据底座平台。V2.3 在 V2.2 基础上参考「AI 辅助非技术人员实现 ETL 加工」范式重构 AI 治理模块，新增 **4 步引导式 `AI 加工工作台 (ETL)`、6 套快捷配方、14 类多模态算子（表格/文本/图像/音视频/PII 脱敏/AI 打标/MDM 融合）、沙箱试运行与四维质量评分门禁、零拷贝多模态入湖**（Flyway `V5__v23_multimodal_etl.sql`），并同步升级 Python SDK `2.3.0` 与 PRD。

[产品需求（Markdown）](../docs/数据集管理治理系统PRD.md) · [产品需求（PDF）](../docs/数据集管理治理系统PRD.pdf) · [调研报告](../docs/ModelScope数据集管理调研.md)

## 后端多模块 Maven + MVC 分层架构

模块依赖 DAG（严格无环）：`common` ← `auth` ← `dictionary` ← `dataset` ← `ai` ← `app`。

```text
HarnessDG/
├── pom.xml                           # 父聚合 POM (Java 21, Spring Boot 3.5.11, 2.3.0)
├── harnessdg-common/                 # 核心异常/模型/SPI/基础设施/审计/存储/LLM
│   └── io.harnessdg.common.{exception,model,spi,web,repository,service}
├── harnessdg-auth/                   # 账号认证/RBAC 拦截器/工作区管理
│   └── io.harnessdg.auth.{web,repository,service,controller}
├── harnessdg-dictionary/             # 数据字典/字段定义/Schema 模板与快照
│   └── io.harnessdg.dictionary.{repository,service,controller}
├── harnessdg-dataset/                # 数据集目录/版本流转/分块续传与 TAR 入湖
│   └── io.harnessdg.dataset.{repository,service,controller}
├── harnessdg-ai/                     # AI 探索/零代码多模态 ETL/治理任务/MDM/SKILL
│   └── io.harnessdg.ai.{spi,etl,provider,repository,service,controller}
└── harnessdg-app/                    # Spring Boot 启动入口 + Flyway V1–V5 + 打包可执行 Jar
    ├── io.harnessdg.Application
    └── src/main/resources/{application.properties, db/migration/V1..V5}
```

- **严格 MVC 分层**：所有 `*Controller` 仅负责路由、参数校验与响应封装（**零 `JdbcTemplate`**）；业务与事务收敛在 `*Service`；所有 SQL 收敛在 `*Repository`。
- **解耦环依赖**：`AdminService` 通过 `harnessdg-common` 的 `WorkspaceSeedContributor` SPI 自动回调 `DictionaryService` 与 `MasterDataModelService` 完成新工作区预置；`POST /datasets/{did}/revisions/{rid}/generate-readme` 归口 `AiExploreController`（URL 不变），确保 `dataset` 模块零依赖 `ai` 模块。

## Docker Compose 启动（端口 `52023`）

```bash
cd /storage/xy/opengeobot/HarnessDG
./start.sh
```

服务组件：

- `web`（`harnessdg-web:2.1.0`，Nginx + React 19 控制台，监听 `${DG_HOST:-0.0.0.0}:${DG_PORT:-52023}`，反代 `/api/` 并支持 68 MiB 上传与 `Range` 206 下载）
- `backend`（`harnessdg-backend:2.1.0`，Spring Boot / Java 21 + Python 3 解析器，挂载 `./data:/data`）
- `postgres`（`postgres:16-alpine`，持久化卷 `pgdata`，回环暴露 `127.0.0.1:${DG_PG_PORT:-55432}`）

Flyway 迁移链：`V1__catalog.sql` → `V2__v2_platform.sql` → `V3__v21_ai_science.sql`（自动为既有与新建工作区预置 8 套内置扩展字典：`ds_modality`、`ds_category`、`ds_task`、`ds_source`、`ds_license`、`ds_tag`、`ds_kind`、`master_domain`）。

## 权限与职责分离

- V2.0+ **完全停用**旧版 `DG_KEYS` 认证，访问旧 `/api/**` 返回 `401 LEGACY_AUTH_DISABLED`。
- **平台超级管理员**（`is_platform_admin = true`）默认拥有平台全部工作区与业务权限（含账号/工作区管理、全部字典与模板治理、数据集创建/上传/提审/自审发布/撤回/归档、传输任务代管、OAuth/SDK 授权、AI 治理与全量审计查看）。
- 普通工作区角色（`dict_admin`、`editor`、`reviewer`、`reader`）严格遵循 RBAC 隔离与职责分离（`SELF_REVIEW_FORBIDDEN`、`LAST_ADMIN`）。
- 初始平台管理员配置位于私有 `.env`（权限 `600`，`DG_BOOTSTRAP_ADMIN_USER` / `DG_BOOTSTRAP_ADMIN_PASSWORD`），**切勿发到聊天或提交到 Git**。

## V2.1 核心新增能力

1. **数据集目录与字典驱动元数据**：
   - 创建数据集时**唯一标识 `*` 由系统自动生成**（`<workspace>/ds-<YYYYMMDD>-<6hex>`），支持一键重新生成或按需切换自定义。
   - **数据集说明文档（Markdown）**：支持新建/编辑卡片维护、独立「说明文档」页签安全渲染与草稿内联编辑保存。
   - **数据分类与多选标签**：模态、分类、研究任务、数据来源、授权协议、数据集形态、主数据主题域及标签候选全部由工作区数据字典维护，管理员发布新版字典后前端下拉立即扩展。
2. **AI 友好探索与查询接口**：
   - `GET /api/v2/workspaces/{wid}/ai/context`：一次性获取平台上下文、字典、模板、主数据域与查询语法。
   - `GET /api/v2/workspaces/{wid}/ai/catalog`：面向 LLM/Agent 的结构化分页检索。
   - `GET /api/v2/workspaces/{wid}/ai/datasets/{did}/profile`：单次拉取数据集元数据、Markdown 说明、文件清单、列级统计画像（空值率/基数/样本值）、示例行与上下游血缘。
   - `POST /api/v2/workspaces/{wid}/ai/datasets/{did}/query`：参数化结构化过滤（`eq`/`neq`/`in`/`contains`/`gt`/`gte`/`lt`/`lte`/`is_null`/`not_null`）、字段投影、全文检索与分组聚合。
   - `GET /api/v2/workspaces/{wid}/ai/datasets/{did}/lineage`：上下游血缘图。
3. **AI 数据治理双模式扩展架构（SPI）**：
   - **模式一（`DERIVED_DATASET`）**：将 1..N 个源数据集经过 AI 治理/清洗融合后，生成新的派生数据集（`DERIVED`）并自动登记 `DERIVED_FROM` 血缘。
   - **模式二（`MASTER_DATA`）**：将 1..N 个源数据集按实体主键（如受试者 `subject_id`、设备 `device_id`）聚合去重，生成黄金主题主数据集（`MASTER_DATA`）并自动登记 `MASTER_ENTITY_MERGE` 血缘。
   - 预留 `AiGovernanceProvider` SPI 扩展接口，内置 `builtin_merge_clean`、`builtin_master_entity` 与 `external_ai_agent`（排队态 + 回调 `/ai/governance/jobs/{jid}/callback`）。

## Python SDK 与 `hdg` CLI（`2.1.0`）

纯标准库零依赖包：[harnessdg_sdk-2.1.0-py3-none-any.whl](sdk/dist/harnessdg_sdk-2.1.0-py3-none-any.whl)。

```bash
pip install sdk/dist/harnessdg_sdk-2.1.0-py3-none-any.whl
hdg login --server http://127.0.0.1:52023 --workspace default
hdg ai context --workspace default --json
hdg ai search --workspace default --category "主题主数据" --json
hdg ai profile <dataset-slug> --workspace default --json
hdg ai query <dataset-slug> --filters '[{"field":"class_code","op":"eq","value":"WATER"}]' --limit 20 --json
hdg ai lineage <dataset-slug> --workspace default --json
hdg ai governance providers --workspace default
hdg push <dir> --dataset <dataset-slug> --workspace default --split train
hdg pull <dataset-slug> --version v1 --out ./pull_dir
hdg verify ./pull_dir
```

## 自动化验证

```bash
python3 -m unittest discover -s tests -p "test_*.py" -v
mvn test
(cd web && pnpm build)
# 隔离测试实例验收与性能测试
DG_TEST_URL=http://127.0.0.1:18182 DG_ADMIN_USER=... DG_ADMIN_PASSWORD=... python3 tests/v2_acceptance.py
# 线上有头 Playwright E2E
DISPLAY=:1 XAUTHORITY=/root/.Xauthority python3 tests/v2_e2e_ui.py
```
