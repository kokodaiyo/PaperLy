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
  <a href="#目录结构">目录结构</a>
</p>

---

## 系统介绍

PaperLy 管理高校毕业设计的全流程。学生准备报告、提交审核并预约答辩，老师按指导关系或答辩场次查看报告并评审，管理员维护账号、学校模板、答辩组和场次。系统保留每次正式提交的报告和审核记录，评委在开场后查看本轮锁定的报告版本。

## 核心功能

- **模板排版与预览** — 将基本信息、Excel 课程数据、五部分 Word 材料和工作计划合并到学校模板。生成请求受理后由 RabbitMQ 派给文档工作进程，完成后可预览或下载 Word 和 PDF。 [任务与压测说明](docs/实验报告准备.md#独立工作进程与可靠队列)
- **报告版本与导师审核** — 每次正式提交生成独立版本。学生可在导师给出结论前撤回，收到修改意见后可重新提交。历史文件、审核意见与状态均可追溯。
- **答辩预约与场次管理** — 审核通过的学生可预约开放场次，管理员可代约、改排、延期和导出名单。每场最多 9 人，由 PostgreSQL 事务与唯一约束保护名额。
- **答辩评审与结果发布** — 开场时锁定报告版本和评委名单，评委独立评分，组长统一发布结果。学生按结果完成开题、提交修改稿验收，或由管理员安排下一轮答辩。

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
| 数据与任务 | PostgreSQL 17、Flyway、RabbitMQ 4.1、Redis 7 | 持久化业务与文档任务状态、迁移、任务派发和预约限流 |
| 文档处理 | docx4j、LibreOffice、Apache PDFBox、Apache POI | Word 排版、容器内 PDF 转换与校验、Excel 导入 |
| 文件存储 | 本地私有目录、MinIO（可选） | 存放模板、上传材料和生成文件 |
| 容器运行 | Docker Compose、Nginx | 本地容器编排、静态资源服务与 API 代理 |

## 如何运行

首次启动前，将学校的开题报告 Word 模板命名为 `word模版.docx`，放在项目根目录。系统启动时会自动导入这份本地模板。

### 使用 Docker Compose

安装 Docker 和 Docker Compose，启动 Docker 后在项目根目录执行。

```bash
cp .env.example .env
docker compose --profile app up -d --build
```

启动后打开 <http://127.0.0.1:5173>。文档由 `worker` 容器调用随镜像安装的 LibreOffice 转换，镜像自带 Noto CJK 字体。默认本地演示账号如下。

| 角色 | 账号 | 初始密码 |
| --- | --- | --- |
| 管理员 | `admin` | `123` |
| 学生 | `2026000001` | `123456` |
| 老师 | `T-DEMO` | `123456` |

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
