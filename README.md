# HarnessDG

轻量级数据集管理与治理系统。React 控制台随 Spring Boot JAR 一起发布，PostgreSQL 保存系统数据与结构化行记录，受管本地目录保存原件。导入 CSV、JSON 数组和 JSONL 时按需调用 Python 解析器。

[产品需求](../docs/数据集管理治理系统PRD.md) · [调研报告](../docs/ModelScope数据集管理调研.md) · [产品评审 PDF](../docs/数据集管理治理系统PRD.pdf)

## Docker Compose 启动

只需安装 Docker 与 Docker Compose v2（`docker compose` 或独立 `docker-compose`），无需在宿主机安装 JDK、Maven、Node.js 或 Python。

```bash
cd /storage/xy/opengeobot/HarnessDG
./start.sh
```

脚本首次运行会生成权限为 600 的 `.env` 并创建 `./data` 原件目录，随后通过 Docker Compose 构建并启动三个容器：

- `web`（`harnessdg-web:0.1.0`，Nginx + React 控制台，监听 `${DG_HOST:-0.0.0.0}:${DG_PORT:-52023}`，将 `/api/` 反向代理到后端）
- `backend`（`harnessdg-backend:0.1.0`，Spring Boot / Java 21 + Python 3 解析器，挂载 `./data:/data`）
- `postgres`（`postgres:16-alpine`，数据持久化至命名卷 `pgdata`，宿主机仅回环暴露 `127.0.0.1:${DG_PG_PORT:-55432}`）

等全部服务状态为 `healthy` 后，打开 [本地工作区](http://127.0.0.1:52023)。

也可以直接使用 Compose 命令：

```bash
docker-compose up -d --build --wait   # 重新构建镜像并启动全部服务
docker-compose ps                     # 查看服务健康状态
docker-compose logs -f backend web    # 查看前后端日志
docker-compose stop                   # 停止服务（保留容器与数据）
docker-compose down                   # 移除容器与网络（保留 pgdata 卷与 ./data 原件）
```

在本机私下打开 `.env`，找到 `DG_KEYS`。各项用逗号分隔，格式为 `账号名:角色:密钥`。首次体验可使用 `editor:editor:` 后面的密钥登录。只粘贴该项最后一段。请勿将密钥发到聊天、截图或提交到 Git。访问凭据保存在当前浏览器页签中，左下角退出按钮可清除。

### 五分钟验收路径

1. 编辑登录，创建名称“地表覆盖分类样本”，标识 `survey/land-cover`，主要模态“表格”。填写任务“地物分类”、来源“本地合成数据”、简介“测试导入验证流程”和授权“仅限内部演示”。
2. 在“文件与预览”分别上传 [train.csv](samples/train.csv) 和 [validation.jsonl](samples/validation.jsonl)，子集保持 default，分片分别选 train、validation。
3. 检查 2 个文件、8 条记录、1 条含空值。预览验证分片并提交审核。退出，使用 reviewer 登录。查看质量检查，可先填写原因退回，再让编辑修改并重新提交。
4. 审核员确认发布。切换为 reader，打开 v1 并下载 train.csv。编辑派生 v2 后，读者仍只能看到已发布的 v1。
5. 使用审核员归档并恢复，确认归档后读者不能打开原件，恢复后历史数据可用。查看审计日志。

### 停止与再次启动

在项目目录执行 `docker-compose stop`（或 `docker compose stop`）停止全部服务。再次运行 `./start.sh` 或 `docker-compose up -d --wait` 复用数据。请同时保留 PG 持久卷 `pgdata`、原件目录 `./data` 和私有配置 `.env`。删除数据库卷、只恢复其中一方或随意重置数据库密码都会影响原有数据的使用。

## 配置项

脚本将 `.env` 作为可信 Bash 配置加载。没有填写的可选值使用以下默认值。若当前机器的 Java 和 Maven 未加入 PATH，可在 `.env` 中分别设置 `JAVA_HOME`、`MAVEN_HOME` 为对应安装根目录。在其他主机重新部署时使用该主机的安装路径。

| 配置 | 默认值或说明 |
|---|---|
| DG_HOST | 0.0.0.0（Compose 网页端口绑定地址，设为 `127.0.0.1` 可仅限本机访问） |
| DG_PORT | 52023 |
| DG_PG_PORT | 55432，容器 PG 映射至本机的端口 |
| DG_JDBC | 为空时由脚本启动本地 PG。配置为 `jdbc:postgresql://127.0.0.1:5432/harnessdg` 等连接串后跳过 Compose |
| DG_USER / DG_PASSWORD | 默认账号 harnessdg，首次随机生成密码。外置数据库需事先建库，按实际账号密码配置，账号可执行初始迁移 |
| DG_ROOT | `./data`，可指定单独的持久化磁盘目录，需服务账号可读写 |
| DG_WORKER | `./worker/inspect_file.py`，相对启动目录，生产部署需随 JAR 提供此文件 |
| DG_KEYS | 首次随机生成三个角色的独立密钥，可增设同角色不同账号，账号名和密钥均需唯一 |

账号名支持英文字母、数字、短横线和下划线，最长 48 字符。密钥使用同一字符集，20–128 字符，建议用 `python3 -c 'import secrets; print(secrets.token_hex(24))'` 生成随机值。角色可选 editor、reviewer、reader。更改配置后重启 Java。不要让同一人员持有编辑和审核两种凭据。

## 维护和开发

- [API 与权限](src/main/java/io/harnessdg/Api.java) 和 [身份校验](src/main/java/io/harnessdg/Identity.java) 处理版本、文件和账号访问。
- [Catalog](src/main/java/io/harnessdg/Catalog.java) 实现状态机、准入检查和发布逻辑。[LocalStore](src/main/java/io/harnessdg/LocalStore.java) 管理原件、摘要及解析结果写入。
- [数据库迁移](src/main/resources/db/migration/V1__catalog.sql) 定义实体和视图。已有实例升级时请追加新迁移文件。
- [Python 解析器](worker/inspect_file.py) 只依赖标准库。新增格式时应同步增加类型识别、解析规则、界面预览、验收样本及限额。
- [React 源码](web/src/) 使用 TypeScript。Java 已运行时，可在第二个终端进入 web 执行 `pnpm dev`。Vite 将 /api 转发到本机 DG_PORT。
- 生产构建执行 `(cd web && pnpm install --frozen-lockfile && pnpm build)` 和 `mvn clean package`。已有 PG 且已导出所需配置时，使用 `java -jar target/harnessdg-0.1.0.jar` 启动。

### 自动化验证

以下命令会创建并发布合成数据集，**仅在隔离测试实例**上执行。另开终端，进入该实例项目目录。接口脚本只需 Python 标准库。浏览器脚本另需 Python Playwright 和 Chromium，媒体脚本还需 ffmpeg 和 WebM 编码支持。

```bash
set -a
source .env
set +a
python3 tests/workflow.py
python3 tests/browser.py
python3 tests/media.py
```

若启动时通过环境变量覆盖了 DG_PORT，运行测试也需传入相同值。可设置 DG_SCREENSHOTS 指向已存在的目录以保存浏览器测试截图。

### 使用限制

这是单机、单工作区的内部试用版本。所有编辑可维护同一工作区内的草稿。默认没有敏感数据识别、恶意文件扫描、组织授权和自动备份。单原件最大 64 MiB，结构化文件最大 12 MiB 和 5 万条。移除草稿文件仅解除版本引用，不会自动释放其原件空间。数据与备份策略见 PRD 第 7 节。
