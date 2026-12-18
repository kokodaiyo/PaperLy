# MinIO Docker 镜像与启动

2026-12-17 已在本机完成 Docker MinIO 服务启动及真实报告联调。没有找到并验证可用的官方 GitHub Container Registry（GHCR）镜像；本次使用 GitHub 官方 Release 中的 Linux 程序构建本地 Docker 镜像，源码及文件来源是 [官方固定版本](https://github.com/minio/minio/releases/tag/RELEASE.2025-04-22T22-12-26Z)。

## 当前结果

- 镜像：`paperly/minio:RELEASE.2025-04-22T22-12-26Z`，本地构建，没有发布到 Docker Hub。
- 架构：`linux/arm64`，适用于当前 Apple Silicon Mac 的 Docker。
- 容器：`paperly-minio-1`，由项目 Compose 管理，健康检查通过。
- 存储接口：<http://127.0.0.1:59000>。
- 管理页面：<http://127.0.0.1:59001>。
- 数据卷：`paperly_minio_data`，容器正常重建或重启后保留。
- 默认开发用户名 `paperly_local`，密码 `paperly_local_secret`；如根目录 `.env` 中修改过配置，以该文件为准。
- 报告集成测试通过：8 项、零失败、零跳过，实际使用这个 MinIO 服务完成上传、Word/PDF 生成、受保护读取、版本与重试检查。

原项目文件仍使用原来的存储配置。本次没有将原报告从磁盘迁入 MinIO；测试使用隔离数据库和测试桶。不要只修改 `PAPERLY_STORAGE_MODE` 就认为历史文件已迁移。

## 为什么采用本地构建

原来的 Quay 拉取返回 401，Docker Hub 拉取返回仓库不可访问。GitHub 普通下载域名连接超时，但官方发布文件 API 可以访问。本次经 API 下载了官方 ARM64 APK 压缩包，SHA-256 匹配后提取其中的静态 MinIO 程序，再核对程序的独立官方 SHA-256。

程序 SHA-256：

```text
6c2f3142c94240206123177f4ba1e360daa5d1e0a4962e90757ef4f92c3ab57c
```

镜像以固定摘要的 Alpine 3.23.4 为基础，包含官方 MinIO 程序、AGPLv3 许可证和来源标签，以非 root 用户运行，不需要在构建时安装额外软件。Compose 已改为使用本地镜像、禁止自动拉取，健康检查使用 Alpine 自带的 wget。

本次网络单连接较慢，实际下载采用官方资产服务器支持的 Range 分段获取，并在组装后校验完整包和程序；没有使用未知第三方 MinIO 程序。构建脚本使用同一官方 API 和压缩包，缓存通过校验的程序后可以离线重建。

## 日常启动、停止与查看

从项目根目录运行：

```bash
docker compose up -d --wait --pull never minio
docker compose ps minio
docker compose logs --tail=30 minio
```

停止服务但保留数据：

```bash
docker compose stop minio
```

再次启动：

```bash
docker compose start minio
```

健康检查：

```bash
curl -i http://127.0.0.1:59000/minio/health/live
```

预期 HTTP 200。`docker compose down -v` 会删除命名卷，不用于普通停止。

## 重建镜像与离线导入

新增 [构建脚本](../scripts/build-minio-image.sh) 和 [Dockerfile](../deploy/minio/Dockerfile)：

```bash
./scripts/build-minio-image.sh
```

需要 Docker、curl、Python 3。脚本自动选择 Docker 服务器的架构，支持 arm64、amd64；通过官方 GitHub API 下载较小的 APK 包及校验文件，核对包与解压后程序，构建并运行版本检查。基础镜像缺失时仍需要下载 Alpine；本机已经缓存，不依赖 MinIO 的镜像仓库。

`.work/minio-dist` 为下载及构建缓存。本次已导出离线镜像：

```text
.work/minio-dist/paperly-minio-arm64.tar
.work/minio-dist/paperly-minio-arm64.tar.sha256sum
```

在相同架构机器上复制该文件后导入：

```bash
docker load -i paperly-minio-arm64.tar
```

然后在包含本项目 Compose 配置的目录中执行正常启动命令。`docker load` 导入的是 Docker 镜像包，不能把 GitHub 的源码 zip 或 MinIO 单个程序交给它。

当前离线镜像为 ARM64。如果学校服务器是常见 x86_64/amd64，应构建对应版本：

```bash
PAPERLY_MINIO_ARCH=amd64 ./scripts/build-minio-image.sh
```

本次实际运行验证的是 ARM64；AMD64 构建和学校服务器部署仍需在目标环境验证。两种架构使用相同标签时会替换本地标签所指镜像，分别导出、保管对应的镜像包。

## 真实 MinIO 联调复现

MinIO 和 Docker 正常运行、LibreOffice 已安装时：

```bash
PAPERLY_TEST_MINIO_ENDPOINT=http://127.0.0.1:59000 \
./scripts/test-backend.sh \
  -Dtest=ReportPreparationIntegrationTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

使用默认开发凭据；如修改过 `.env`，运行前将对应环境变量加载到终端。测试使用独立的 PostgreSQL 数据库和测试桶，不改正式草稿和文件。结果记录在 `.work/minio-dist/integration-tests.log`。

后续正式切换前，仍需迁移现有私有磁盘中的对象并核对 SHA-256，再让 API 和工作进程统一使用 MinIO 配置。本机 API endpoint 是 `http://127.0.0.1:59000`，Docker Compose 内部进程的 endpoint 是 `http://minio:9000`。
