<h1 align="center">PaperLy</h1>

<p align="center">
  <strong>面向高校的报告与答辩管理系统</strong><br>
  从学校模板排版、导师审核到线上预约与答辩评审，在同一工作台完成开题流程。
</p>


<p align="center">
  <img src="https://img.shields.io/badge/Java-17-E76F00?style=flat-square" alt="Java 17">
  <img src="https://img.shields.io/badge/Spring%20Boot-3.5.13-6DB33F?style=flat-square" alt="Spring Boot 3.5.13">
  <img src="https://img.shields.io/badge/Vue-3-42B883?style=flat-square" alt="Vue 3">
  <img src="https://img.shields.io/badge/PostgreSQL-17-336791?style=flat-square" alt="PostgreSQL 17">
</p>

<p align="center">
  <a href="#系统介绍">系统介绍</a> ·
  <a href="#核心功能">核心功能</a> ·
  <a href="#系统流程">系统流程</a> ·
  <a href="#技术栈">技术栈</a> ·
  <a href="#如何运行">如何运行</a> ·
  <a href="#体验-ai-报告简介">体验 AI 报告简介</a> ·
  <a href="#目录结构">目录结构</a>
</p>

---

## 系统介绍

PaperLy 管理高校毕业设计的全流程。学生准备报告、提交审核并预约答辩，老师按指导关系或答辩场次查看报告并评审，管理员维护账号、学校模板、答辩组和场次。系统保留每次正式提交的报告和审核记录，评委在开场后查看本轮锁定的报告版本。

## 核心功能

- **模板排版与预览** — 将基本信息、Excel 课程数据、五部分 Word 材料和工作计划合并到学校模板。生成请求受理后由 RabbitMQ 派给文档工作进程，完成后可预览或下载 Word 和 PDF。 [任务与压测说明](docs/实验报告准备.md#独立工作进程与可靠队列)
- **报告版本与导师审核** — 每次正式提交生成独立版本。学生可在导师给出结论前撤回，收到修改意见后可重新提交。历史文件、审核意见与状态均可追溯。
- **答辩预约与场次管理** — 审核通过的学生可预约开放场次，管理员可代约、改排、延期和导出名单。每场最多 9 人，由 PostgreSQL 事务与唯一约束保护名额。连接超时后重试同一次预约可取回原记录。 [预约接口契约](docs/openapi.json)
- **答辩评审与结果发布** — 开场时锁定报告版本和评委名单，评委独立评分，组长统一发布结果。学生按结果完成开题、提交修改稿验收，或由管理员安排下一轮答辩。
- **答辩报告 AI 简介（可选）** — 开场后由评委按需生成。系统先展示本轮锁定报告的原文摘录，再展示自动逐句核验的简介。每句附出处，生成失败时仍可看已有摘录、预览 PDF 和评分。
- **AI 修改意见落实检查（可选）** — 导师可在复审或答辩后验收时按需查看新旧报告差异、逐项判断和原文依据。[启用及评测说明](docs/AI修改意见落实检查.md)
- **AI 系统操作助手（可选）** — 在工作台左侧打开「AI 助手」。学生可查审核意见、选场次并确认预约或取消。导师可查待办、提交记录和已有修改检查结果。管理员可查开题进度、学生状态和场次容量。

## 体验 AI 系统操作助手

本机已有 AIHubMix 密钥时，在项目根目录执行 `./scripts/dev.sh --assistant`。此参数仅在使用默认 AIHubMix 地址且没有助手专用密钥时，才把已有密钥用于 API 进程。常规启动默认不启用。使用下方整套服务脚本时可传入 `--ai`。单独启用助手时，在本地 `.env` 中设置 `PAPERLY_ASSISTANT_ENABLED=true` 和 `PAPERLY_ASSISTANT_API_KEY`，再按下方方式构建启动。

用合成账号登录，问「有哪些场次可以预约？」，再问「帮我约第二场」。助手会先显示场次详情，点「确认预约」才办理。首次预约需要审核通过、处于预约开放期且距开场至少 72 小时。关闭抽屉可保留当前对话，刷新页面会新建对话。

助手会向配置的模型服务发送问题、近期对话简记和本角色工具说明。系统会替换常见长学号，手输的姓名等仍可能外发。请使用合成数据，避免输入敏感信息。模型不可用时可直接打开原业务页面。真实模型测试会产生调用费用，`./scripts/test-assistant-live.sh` 检查工具选择，`./scripts/test-assistant-live.sh flow` 使用临时数据库检查预约和取消。

助手选工具的请求默认使用 25 秒预算，可用 `PAPERLY_ASSISTANT_TIMEOUT_SECONDS` 调整。超时和临时网关故障最多再试一次，可能产生额外模型费用。确认预约和取消不会随模型重试。故障期间可直接问「我的审核进度」「可预约场次」「待审核报告」「全校开题进度」或「场次容量」，系统按当前角色直接查询。其他问题可通过结果卡打开原页面。报告简介保留已验证的摘录供手动重试，修改检查沿用后台任务的有限重试。

## 系统流程

```mermaid
flowchart TD
    A["学生填写信息、导入课程、上传分段 Word"] --> B["文档工作进程按学校模板生成 Word 和 PDF"]
    B --> C["学生预览并提交正式报告"]
    C --> D{"导师审核"}
    D -->|待修改| A
    D -->|通过| E["学生预约答辩场次"]
    E --> F["开场时锁定报告版本和评委名单"]
    F --> G["评委独立评分，组长发布结果"]
    G -->|通过无需修改| H["完成开题"]
    G -->|通过需修改| I["学生提交修改稿，导师验收"]
    I -->|验收通过| H
    G -->|不通过| J["学生修改并通过审核，管理员安排后续答辩"]
    J --> F
```

## 技术栈

| 层次 | 技术 | 用途 |
| --- | --- | --- |
| 前端 | Vue 3、TypeScript、Vite | 学生、老师与管理员工作台 |
| 后端 | Java 17、Spring Boot 3.5.13、Spring Security、Spring JDBC | REST API、角色权限与业务事务 |
| AI 简介（可选） | Spring AI、AIHubMix DeepSeek V4.1 Flash | 选取报告证据、生成简介并逐句核验 |
| 数据与任务 | PostgreSQL 17、Flyway、RabbitMQ 4.1、Redis 7 | 持久化业务与文档任务状态、迁移、任务派发和预约限流 |
| 文档处理 | docx4j、LibreOffice、Apache PDFBox、Apache POI | Word 排版、容器内 PDF 转换与校验、Excel 导入 |
| 文件存储 | 本地私有目录、MinIO（可选） | 存放模板、上传材料和生成文件 |
| 容器运行 | Docker Compose、Nginx | 本地容器编排、静态资源服务与 API 代理 |

## 如何运行

首次启动前，准备学校的开题报告 Word 模板，将它命名为 `word模版.docx` 并放在项目根目录。模板由部署者本地提供，系统首次启动时自动导入。

### 整套服务使用 Docker（本机开发环境推荐）

准备 Docker Desktop 或 Docker Engine、支持 additional_contexts 的 Compose、Bash、curl 和项目根目录的 `word模版.docx`。首次使用可以从 `.env.example` 复制一份 `.env`。保留已有的配置、数据库卷和私有文件。

```bash
test -f .env || cp .env.example .env
./scripts/docker.sh up
```

如果已经在 `.env` 配置 `PAPERLY_AIHUBMIX_API_KEY`，运行 `./scripts/docker.sh up --ai` 同时开启助手、报告简介和修改检查。使用默认 AIHubMix 地址且没有助手专用密钥时，脚本允许助手复用已有密钥。只在确认可以向该服务发送问题和相关材料时启用。模型服务仍托管在外部。

前端 Nginx、Spring Boot API、文档工作进程、AI 工作进程、PostgreSQL、Redis 和 RabbitMQ 在容器中运行。只有启用简介或修改检查时才需要 AI 工作进程。文档容器内置 LibreOffice。脚本等到首页、API、数据库正常并且启用的任务队列都有消费者后才报告就绪。默认地址为 <http://127.0.0.1:5173>。

| 操作 | 命令 |
| --- | --- |
| Docker Hub 无法拉取 Maven 构建镜像时，用本机 Java 17 和 Maven 打包再构建镜像 | `./scripts/docker.sh up --ai --local-jar` |
| 复用已经构建的镜像启动 | `./scripts/docker.sh up --ai --no-build` |
| 检查容器、入口和三个任务队列 | `./scripts/docker.sh check --ai` |
| 查看状态或最近日志 | `./scripts/docker.sh ps` 或 `./scripts/docker.sh logs --tail 80` |
| 停止并保留数据 | `./scripts/docker.sh stop` |

此脚本和 `scripts/dev.sh` 共享原来的 PostgreSQL 卷和 `.work/files`（可由 `PAPERLY_STORAGE_DIRECTORY` 指定）。日志保存在 `.work/logs`。不要同时启动两套 API。曾用下方独立命名卷方案存放报告的环境，应继续用原方案，或先核对并迁移文件。两种方案共用数据库时，文件目录必须匹配。备份数据库时一并备份文件。不要用 `down -v` 清理保留数据的环境。

### 使用 Docker Compose 独立命名卷

安装并启动 Docker Desktop，或启动装有 Compose 的 Docker Engine。首次运行时从 `.env.example` 创建本地 `.env`，已有配置会保留。

```bash
test -f .env || cp .env.example .env
docker compose --profile app up -d --build
```

启动后打开 <http://127.0.0.1:5173>。文档由 `worker` 容器调用随镜像安装的 LibreOffice 转换，镜像自带 Noto CJK 字体。默认本地演示账号如下。

| 角色 | 账号 | 初始密码 |
| --- | --- | --- |
| 管理员 | `admin` | `123` |
| 学生 | `2026000001` | `123456` |
| 老师 | `T-DEMO` | `123456` |

预约压测可在项目根目录运行 `./scripts/test-defense-load.sh`。脚本通过隔离的 Docker 测试环境，验证 2000 名已登录学生分散预约、200 人争抢同一场次，以及两层限流和数据库名额约束。日志写入 `.work/defense-load.*`。

用 `./scripts/test-defense-load.sh journey 1` 测试单 API 实例下的集中登录、查场次、预约和查结果。将末尾的 `1` 改为 `2` 可让 Nginx 将请求分发给两个 API 实例，两者共用测试数据库、Redis 和文件卷。每轮使用独立数据和相同的数据库连接池总额度。可设置 `PAPERLY_LOAD_API_CPUS=3`，给每个 API 容器分配同样的 CPU 配额。

用 `./scripts/test-defense-load.sh mixed-control 2` 和 `./scripts/test-defense-load.sh mixed 2` 对比单独预约与 2000 次登录和 2000 次预约同秒提交的情况。两轮均采集容器 CPU，日志写入各自的 `.work/defense-load.*` 目录。

停止容器并保留数据卷。

```bash
docker compose --profile app down
```

### 本机开发

准备 Java 17+、Maven 3.9+、Node.js 22.12+ 和 Docker。在项目根目录执行。

```bash
./scripts/dev.sh
```

脚本在本机启动前端和 API，在 Docker 中启动 PostgreSQL、Redis、RabbitMQ 和文档 worker。**本机无需安装 LibreOffice。** 页面地址为 <http://127.0.0.1:5173>。默认使用原有的 `.work/files` 存储报告文件，API 和 worker 共用该目录。按 `Ctrl+C` 停止本机前后端和 worker，中间件继续运行。

查看容器内的 LibreOffice 版本和文档任务日志。

```bash
docker compose -f compose.yaml -f compose.dev.yaml exec worker soffice --version
docker compose -f compose.yaml -f compose.dev.yaml logs -f worker
```

也可用 `./scripts/demo.sh` 在容器里生成一份示例报告，结果写入项目的 `output/`。如果首次构建镜像时 Ubuntu 软件源连接缓慢，可按 `.env.example` 设置 `PAPERLY_UBUNTU_APT_MIRROR`。学校部署时请用实际模板核对容器生成的 PDF，尤其是学校指定字体、分页和页码。 [本机开发说明](docs/项目骨架与本机开发.md)

## 体验 AI 报告简介

功能默认关闭。本机体验请使用合成样稿。开启后，点击生成会将提取出的报告正文发送给 AIHubMix。

1. 在项目根目录的本地 `.env` 设置 `PAPERLY_SUMMARY_ENABLED=true` 和 `PAPERLY_AIHUBMIX_API_KEY=你的密钥`。保留已有配置与密钥。默认模型为 `deepseek-v4.1-flash-1214`。
2. 在项目根目录启动。使用 Compose 时执行下面的命令，`summary` 配置会额外启动独立摘要进程。本机开发使用 `./scripts/dev.sh`，启用后也会启动摘要进程。

   ```bash
   docker compose --profile app --profile summary up -d --build
   ```

3. 打开 [http://127.0.0.1:5173](http://127.0.0.1:5173)。使用本轮评委账号进入「我的答辩场次 → 查看名单 → 进入评审」，点击「生成 AI 简介」。场次开场后，评审页才使用本轮锁定的报告生成摘要。

### 首次运行时准备演示场次

1. 用演示学生账号填写报告基本信息和工作计划，上传 [五份章节 Word 样稿](examples/sections)。可用下面的命令生成合成课程表，再上传 `.work/report-import-qa/valid.xlsx`。材料齐备后，在「生成与预览」生成 Word 和 PDF，提交指导审核。

   ```bash
   python3 scripts/create-report-import-samples.py
   ```

2. 用 `T-DEMO` 在「指导审核」中将报告审核通过。
3. 用管理员账号创建答辩组，将 `T-DEMO` 设为组长，创建一场即将开场的答辩，并通过「安排学生」代约演示学生。管理员可以在开场前代约，自助预约使用 72 小时时间规则。
4. 场次到达开始时间后，用 `T-DEMO` 刷新场次名单并进入评审。

Compose 的摘要进程日志可用 `docker compose --profile summary logs -f summary-worker` 查看。本机开发的摘要日志位于 `.work/logs/summary.log`。使用两项 Compose 配置启动后，可用 `docker compose --profile app --profile summary down` 停止服务并保留数据。

分批交付实验可设置 `PAPERLY_SUMMARY_DELIVERY=STAGED`，先显示已校验的项目问题原文，再补齐其他类别。默认 `BULK` 保留整批对照。两组均每 2 秒轮询，参见 [分批测量报告](docs/分批交付AI摘录测量.md)。

**当前验收状态。** 真实开发集 24/24 通过。独立测试集 36 份均生成简介，事实复核发现一条陈述自行具体化了原文未指明的对象，因此独立事实验收未通过。当前版本适合本地合成样稿体验。 [实现与评测说明](docs/答辩报告摘要.md)

## 目录结构

```text
PaperLy/
├── frontend/           # Vue 工作台与浏览器测试
├── backend/            # Spring Boot API、业务模块与 Flyway 迁移
├── document-service/   # 模板解析、Word 排版与 PDF 转换
├── examples/           # 合成报告数据及生成示例
├── docs/               # API 契约、本机开发与操作文档
├── scripts/            # 启动、构建与测试脚本
├── deploy/             # 可选 MinIO 镜像构建配置
├── compose.yaml        # 整套应用容器编排
├── compose.dev.yaml    # 本机 API 和容器 worker 的共享配置
├── .env.example        # 本地配置示例
└── word模版.docx       # 本地提供的学校开题报告模板
```
