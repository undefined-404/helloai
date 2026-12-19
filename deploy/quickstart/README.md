# HelloAI Quickstart

**一条命令体验 HelloAI：不需要源码、不需要 JDK / Maven / Node，也不需要在本机构建镜像。**

## 0. 先拿到发布包

两种方式，**优先方式一**（一条命令，不用下大包）。

### 方式一：公开镜像仓库（推荐）

`app` / `web` 两个预构建镜像放在公开 ACR 上，**匿名可拉、不需要登录**：

```
crpi-y0c6x9ls3zo4d4je.cn-beijing.personal.cr.aliyuncs.com/helloai/app:0.3.0
crpi-y0c6x9ls3zo4d4je.cn-beijing.personal.cr.aliyuncs.com/helloai/web:0.3.0
```

仓库地址已写进 `.env.example`，所以只需：

```bash
tar xzf helloai-quickstart-0.3.0.tar.gz
cd helloai-quickstart-0.3.0
./start.sh
```

> 中间件（postgres / redis / rabbitmq / minio）仍来自 Docker Hub。国内建议先配好
> Docker 镜像加速（`/etc/docker/daemon.json` 的 `registry-mirrors`），否则这一步会慢。
>
> 升级到新版本：**重跑一次安装命令即可**（默认固定到最新 release；如需指定版本再传 `HELLOAI_REF`）。
> 0.2.1 起安装器会自动更新 `.env` 里的两个镜像标签、停掉旧栈（保留数据卷）、
> 拉新镜像，不需要手工改任何文件。详见 [§7 升级](#7-升级)。

### 方式二：离线包（断网 / 镜像仓库不可达时用）

> 离线包（core + 清单，共 4 个文件；沙箱包按需另行生成）由**发布说明**提供下载链接。
> 断网 / 镜像仓库不可达时才需要它。

| 文件 | 大小 | 要不要 |
|---|---|---|
| `helloai-quickstart-0.3.0.tar.gz` | ~37 KB | **必须**（脚本 + compose + 本说明） |
| `helloai-offline-core-0.3.0.tar.gz` | 560 MB | **必须**（app + web + 4 个中间件镜像） |
| `helloai-offline-sandbox-0.3.0.tar.gz` | 932 MB（镜像解压后约 1.3 GB） | 可选，仅 `--with-sandbox` 需要（含 python/node/maven、execd/egress 与本地构建的执行镜像；`--skip-sandbox` 发版时**不产这个包**） |
| `IMAGES-0.3.0.txt` | ~2.8 KB | 建议（镜像 ID / digest 清单） |
| `SHA256SUMS-0.3.0.txt` | ~384 B | 建议（校验下载完整性） |

> **Gitee 附件单文件上限 100 MB**，所以 core 包在发行版里是切成 **95 MB 的
> `...-part-001`** 等多片上传的。把这些片和 `rejoin.sh` 下载到**同一目录**后先拼。

```bash
# 0) 若是切片下载：先拼回完整包
./rejoin.sh 0.3.0

# 1) 校验（建议）
sha256sum -c SHA256SUMS-0.3.0.txt

# 2) 解压并启动
tar xzf helloai-quickstart-0.3.0.tar.gz
cd helloai-quickstart-0.3.0
cp ../helloai-offline-core-0.3.0.tar.gz .    # 必须放脚本同目录
./start.sh --offline
```

```powershell
# Windows (PowerShell)，解压后进入目录
.\start.ps1 --offline
```

启动后打开 <http://localhost:8080>，默认管理员 **admin / admin123**。

> ⚠️ **离线包必须和 `start.sh` 同目录**：`--offline` 只在这个目录里找
> `helloai-offline-*.tar.gz`。放到上一层不会被发现——脚本只 warn 一句就继续，
> 直到 `up` 阶段才失败，看起来像"跑通了其实必挂"。

> 🔒 **默认管理员密码是固定的**（`admin / admin123`），设计意图是"下来就能进"。
> **0.3.0 起首次登录会强制要求修改默认口令**（改密前只能改密 / 登出 / 访问自身信息）；
> 部署到别人能访问的机器时，改密后不要把 8080 直接暴露到公网。

> 包内 `RELEASE` 文件记录版本、镜像 tag 与构建时间。与本仓库根目录
> `docker-compose.server.yml` 的区别：那份从源码构建（服务器上有代码树），
> 这份只用预构建镜像，目标机器不构建任何东西。
>
> **不要**在源码目录里直接 `./start.sh` 当作用户路径——那需要你先自己 `docker build`
> 出镜像并改 `.env`，属于维护者自测（见 §6「维护者」）。

---

## 1. 前置条件

| 项 | 要求 |
|---|---|
| Docker | Docker Desktop（Windows/macOS）或 Docker Engine 20.10+ |
| Docker Compose | v2（`docker compose`，不是 `docker-compose`） |
| 内存 | 核心模式 ≥ 3.5 GB 给 Docker；沙箱模式 ≥ 5.5 GB |
| 磁盘 | 核心模式约 3 GB；沙箱模式再加约 1.5 GB（7 个镜像解压后约 1.3 GB，离线归档 932 MB） |
| 平台 | 见文末「支持矩阵」 |

脚本会自己检查这些，不满足时**先报错、再动手**，不会让你等一次几 GB 的拉取之后才失败。

---

## 2. 两种模式

### 核心模式（默认）

```bash
./start.sh
```

启动 PostgreSQL、Redis、RabbitMQ、MinIO、后端、前端。可以完整体验：

- 登录与管理端
- 模型配置（在「系统设置 → 模型配置」里填 LLM API Key）
- 需求澄清 → 任务拆解 → Agent 调度 → 执行时间线 → Reviewer → 报告与交付物

**沙箱能力默认关闭**，`internal_run_in_sandbox` 工具会从模型可见列表中摘除（fail-closed）。
这样不会出现「功能看着在、一调用就超时」的假可用状态。

### 沙箱模式

```bash
./start.sh --with-sandbox
```

在核心模式基础上增加 OpenSandbox（画图、技能执行等需要真实运行时的能力）。
首次会额外准备约 1.5 GB（镜像解压后合计约 1.3 GB，离线归档 932 MB）：`opensandbox/server`、`execd`、`egress`、`python:3.12`、
`node:20-bookworm-slim`、`maven:3.9-eclipse-temurin-17`，以及由 `python:3.12`
**本地构建**的执行镜像 `helloai/sandbox-python:3.12-nogit`（GT-8：沙箱内移除 git，
分支/提交/合并/推送由平台 JGit 负责；该镜像不在任何 registry，脚本会自动构建）。

> ⚠️ **沙箱服务会挂载 `/var/run/docker.sock`**——它必须在宿主机上创建容器。
> 容器内的 root 等价于宿主 root。不认识这个风险就不要开沙箱模式。
> 8090 端口只绑定回环地址，不对外暴露；本机已有服务占用 8090 时，在 `.env` 里改
> `HELLOAI_SANDBOX_PORT=8091`（只换宿主端口，容器内仍是 8090）。
>
> ⚠️ **改端口只能解决「与不带沙箱的栈共存」**：两个 `opensandbox-server` 同时运行会
> 争夺 20000-32000 的沙箱端口段（它们共用同一个 docker.sock），必须只跑一个。

#### 可选：`/workspace` 卷挂载（默认关闭）

沙箱默认每个容器自带一份可写 `/workspace`，执行器和审核器各写各的。开启卷挂载后，
两者从**同一个宿主目录**分别挂 rw / ro（审核器侧为 EROFS），审核就能看到执行器真实写下的文件。

推荐用 `workspace-root`（按任务隔离，GT-2）：每个任务落到独立子目录
`{root}/{kind}-{ownerId}`，并发任务互不覆盖：

```bash
SANDBOX_VOLUME_ENABLED=true
SANDBOX_VOLUME_WORKSPACE_ROOT=/absolute/empty/root   # 已存在的空目录，推荐
```

旧版单目录模式（**所有任务共用一个目录**，只适合单任务试用）：

```bash
SANDBOX_VOLUME_ENABLED=true
SANDBOX_VOLUME_HOST_PATH=/absolute/path/to/workspace
```

两个都空时视同未启用卷。填了 `workspace-root` 就优先用它，不再回落 `host-path`。
改完重新 `./start.sh --with-sandbox`（脚本会自动加载 `docker-compose.volume.yml`，
把同一目录挂进 app 容器，GT-10）。

约束与注意事项：

| 项 | 说明 |
|---|---|
| 默认值 | `false`。关闭时行为与升级前完全一致，无需迁移 |
| 路径要求 | 必须是**绝对路径且目录已存在**；相对路径、不存在的目录、拼写错误的开关值都会被 start.sh 直接拒绝 |
| 前置条件 | 必须配 `--with-sandbox`（没有沙箱服务就没有卷可挂） |
| ✅ **推荐按任务隔离** | 配 `SANDBOX_VOLUME_WORKSPACE_ROOT`，并发任务互不覆盖；只配 `HOST_PATH` 时所有任务共用一个目录，只建议单任务试用 |
| 改路径后 | 必须 `docker compose up -d --force-recreate opensandbox-server`（白名单在启动时读取） |

> 白名单机制：宿主目录必须在 `opensandbox-config` 的 `[storage].allowed_host_paths`
> 里登记，否则沙箱服务拒绝挂载。`HOST_PATH` 与 `WORKSPACE_ROOT` 各自同源登记，不需要改两处。
> 未配置时列表里是一个不存在的占位路径（而非空串），因此「没配置」会安全地被拒绝，
> 不会变成「放行一切」。

#### 可选：Git 交付闭环（默认关闭）

`HELLOAI_GIT_ENABLED=false`。开启后平台负责 clone / 分支 / 代提交 / 合并 / 发布，
执行者在沙箱里只改文件、不执行 git。它不是单开关，必须**同时**满足：

1. `./start.sh --with-sandbox`；
2. `SANDBOX_VOLUME_ENABLED=true`；
3. `SANDBOX_VOLUME_WORKSPACE_ROOT` 指向一个已存在的空目录（平台把仓库 clone 到
   `{root}/{kind}-{ownerId}/repo` 再挂成沙箱的 `/workspace/repo`）；
4. 在「系统设置」页配置仓库白名单与凭证（加密写入 `sys_config`，不写 `.env`/yml）。

缺任何一条都会在**派发阶段** fail-close 并给出明确理由，不会出现「看着开了、派下去才失败」。

---

## 3. 目录与端口

```text
deploy/quickstart/
├── docker-compose.yml        # 只有 image:，没有 build:
├── docker-compose.volume.yml # 可选：/workspace 卷覆盖（开启卷时自动加载）
├── .env.example              # 模板；首次运行时复制为 .env 并自动填密钥
├── start.sh / start.ps1      # 启动（幂等，可重复执行）
├── stop.sh  / stop.ps1       # 停止（默认保留数据；--purge 才删）
├── pull-sandbox-images.sh    # 沙箱镜像校验/拉取/本地构建（被 start 脚本调用）
├── Dockerfile.python-nogit   # 执行镜像源码（python:3.12 去 git）
├── build-sandbox-image.sh    # 从 python:3.12 本地构建执行镜像
├── build-release.sh          # 维护者用：打发布包（用户不需要）
└── README.md                 # 本文件
```

**只有前端端口对宿主机开放**（默认 8080，可用 `HELLOAI_HTTP_PORT` 改）。
中间件（PostgreSQL / Redis / RabbitMQ / MinIO）**一个端口都不发布**：

- 本机 5432 / 6379 经常被占用，发布会直接导致启动失败；
- 发布到 `0.0.0.0` 是不必要的暴露面。

需要连数据库调试时用 `docker compose exec`，不要改 compose 加端口。

```bash
docker compose -f docker-compose.yml exec postgres psql -U postgres -d helloai
docker compose -f docker-compose.yml exec rabbitmq rabbitmqctl list_vhosts
docker compose -f docker-compose.yml exec minio sh -c 'ls /data'
```

---

## 4. 数据与密钥（重要）

| 内容 | 位置 | 说明 |
|---|---|---|
| 业务数据 | Docker 命名卷 `helloai-quickstart_*` | 任务、执行记录、附件元数据 |
| 附件对象 | MinIO 卷 `minio_data` | 桶 `helloai-artifacts` 自动创建 |
| 全部密钥 | `deploy/quickstart/.env`（权限 600） | **必须备份** |

`.env` 在首次运行时自动生成 7 个随机值：PostgreSQL 口令、RabbitMQ 业务口令、
AES 加密密钥、Agent 注册令牌、MinIO 账号与口令、沙箱 API Key。

> 🔴 **`HELLOAI_CREDENTIAL_AES_KEY_BASE64` 一旦生成就不能换。**
> 它加密的是 `credential_vault` 里所有 LLM API Key。换 key（或删掉 `.env`）之后，
> 即使数据库完整恢复，历史密文也**再也解不开**，所有模型凭证需要重新录入。
> 脚本只在值为空时生成，重复运行不会覆盖——但 `stop.sh --purge` 会连 `.env` 一起删。

---

## 5. 常用操作

```bash
./start.sh                 # 启动 / 重启（幂等）
./start.sh --no-pull       # 用本机已有镜像（例如自己 build 的 helloai-app:local）
./start.sh --offline       # 从 ./helloai-offline-*.tar(.gz) 导入镜像，不联网
./start.sh --with-sandbox  # 核心 + 沙箱（先校验 execd/egress/python/node/maven，并本地构建执行镜像）
./stop.sh                  # 停止，保留数据
./stop.sh --purge          # 停止并删除卷 + .env（不可逆，需输入 yes）
```

```powershell
.\start.ps1
.\stop.ps1
.\stop.ps1 --purge
```

查看状态与日志：

```bash
docker compose -f docker-compose.yml ps
docker compose -f docker-compose.yml logs -f app
docker compose -f docker-compose.yml logs rabbitmq | tail
```

---

## 6. 离线安装

适用于内网或镜像仓库不可达的环境。离线包由维护者用 `build-release.sh` 产出，
用户侧只需要下载 + 解压 + `--offline`。

```text
helloai-quickstart-0.3.0/                 # 脚本包解开后的目录
├── start.sh / docker-compose.yml / ...
├── helloai-offline-core-0.3.0.tar.gz     # 必选：app + web + 4 个中间件
└── helloai-offline-sandbox-0.3.0.tar.gz  # 可选：只有 --with-sandbox 才需要
```

> 两个 `helloai-offline-*.tar.gz` **必须放在脚本同一目录**——`--offline` 是在
> `start.sh` 所在目录里找它们的。放到上一层目录不会被发现。

```bash
cd helloai-quickstart-0.3.0
./start.sh --offline                    # 核心模式
./start.sh --offline --with-sandbox     # 需要沙箱时
```

- `--offline` 会自动 `docker load` 目录下所有 `helloai-offline-*.tar` / `*.tar.gz`，
  不需要手动执行十几次 `docker load`（`docker load` 原生支持 gzip，无需先解压）；
- **核心模式会跳过 `*sandbox*` 包**，不会强迫你为没开的功能多等几个 GB；
- 加载后仍会跑完整前置检查（内存/端口/架构）与健康等待，行为与在线模式一致。

### 维护者：产出发布包

一条命令同时完成「打镜像 → 推 ACR → 生成 quickstart 包」：

```bash
# 在发版机执行（有 Docker + bash；Linux / WSL / Git Bash 均可）
cd deploy/quickstart

# 只发「一键安装（推荐）」：镜像推 ACR，不需要离线包
./build-release.sh --version 0.3.0 \
  --push crpi-y0c6x9ls3zo4d4je.cn-beijing.personal.cr.aliyuncs.com/helloai \
  --skip-sandbox

# 完整发布（含离线包，多约 1 GB 归档与十几分钟；沙箱包含 maven 与执行镜像）
./build-release.sh --version 0.3.0 \
  --push crpi-y0c6x9ls3zo4d4je.cn-beijing.personal.cr.aliyuncs.com/helloai
```

**Windows PowerShell 下不能直接执行 `./build-release.sh`**，有两个原因：

1. PowerShell 里 `bash` 命中的是 WSL 启动器 `C:\Windows\system32\bash.exe`，
   不是 Git Bash —— 两者的路径、docker、行尾处理都不一样；
2. `\` 在 PowerShell 里不是续行符（反引号才是），多行命令在解析阶段就断了。

显式调用 Git for Windows 自带的 bash，**一行写完不续行**：

```powershell
# 把 bash 路径换成本机 Git 的安装位置（默认 C:\Program Files\Git\bin\bash.exe）
& "E:\Program Files\Git\bin\bash.exe" -lc "cd /e/yhzx/1027/helloai/deploy/quickstart && ./build-release.sh --version 0.3.0 --push crpi-y0c6x9ls3zo4d4je.cn-beijing.personal.cr.aliyuncs.com/helloai --skip-sandbox"
```

`-lc` 里的 `/e/...` 是 Git Bash 的盘符写法（`E:` → `/e`），不是 Windows 路径。

产物在 `dist/<ver>/`：`helloai-quickstart-<ver>.tar.gz`、
`helloai-offline-core-<ver>.tar.gz`（`--skip-sandbox` 时不产 sandbox 包）、
`IMAGES-<ver>.txt`（镜像 ID 与 digest）、`SHA256SUMS-<ver>.txt`。

**分发时「一键安装」只需要一个文件**：把 `helloai-quickstart-<ver>.tar.gz`
作为**附件**挂到 Gitee 发行版（tag `v<ver>`），文件名必须精确保持
`helloai-quickstart-<ver>.tar.gz`——`deploy/install.sh` 是按
`<repo>/releases/download/v<ver>/helloai-quickstart-<ver>.tar.gz` 这个固定名拼 URL 的，
改名即 404。

Gitee 附件单文件上限 100 MB，离线 core 包必须切片上传：

```bash
split -b 95M -d -a 3 helloai-offline-core-0.3.0.tar.gz helloai-offline-core-0.3.0-part-
# 产出 part-000 … part-006，连同 rejoin.sh 一起挂到发行版
```

**`--push` 的参数是 `<registry>/<namespace>`，不是仓库名全路径。**
脚本会拼成 `<registry>/<namespace>/app:<ver>` 与 `/web:<ver>`（即 `.env.example`
里 advertised 的那两个仓库）。若你的仓库叫别的名字，用 `APP_REPO` / `WEB_REPO` 覆盖。
推之前必须先 `docker login <registry>`。

> **为什么脚本不关心 registry。** 仓库托管在 Gitee，没有现成的 ghcr.io 地址；
> 离线 tar 包本身已给出「可复现、可校验、零基础设施」的分发方式，registry 只是
> 让「一键安装」省掉下载离线包的可选加速项。
>
> **中间件也必须一起打包**，否则 `--offline` 仍然要访问 Docker Hub。
> `build-release.sh` 已经把 4 个中间件放进 core 包。
>
> `minio/minio:latest` 是浮动 tag（全仓 5 份 compose 都这么用，非本目录引入），
> 所以 `IMAGES-<ver>.txt` 额外记录它的 repo digest——那才是让一个离线包可复现的依据。

---

## 7. 升级

**推荐：重跑一次安装命令即可**（默认固定到最新 release；如需指定版本传 `HELLOAI_REF`），其余不用管。

```bash
curl -fsSL https://gitee.com/undefined_404/helloai/raw/master/deploy/install.sh \
  | HELLOAI_REF=v0.3.0 HELLOAI_INSTALL_DIR=/你的原安装目录 bash
```

它按顺序做四件事，都是 0.2.1 起内建的：

1. 覆盖 `start.sh` / `docker-compose.yml` / `.env.example` 等脚本文件；
2. **自动把 `.env` 里的两个镜像标签改到新版本**（只改这两行）；
3. 检测到端口被**自己这一栈**占着 → 自动 `down`（不带 `-v`，数据卷保留），
   被别人占着才报错；
4. 拉新镜像并启动，Flyway 自动补迁移。

> **为什么不自动改 `.env` 的其他行**：`HELLOAI_CREDENTIAL_AES_KEY_BASE64` 是解密
> **全部已存 LLM API Key** 的唯一密钥。换成新生成的密钥，历史凭据永久无法解密
> （只能逐个重录）。所以脚本只动那两个镜像 tag，密钥一行不碰。

> 若 `.env` 里的镜像指向**你自己构建的仓库**（`--no-pull` 场景），脚本会识别出
> 仓库前缀不同并跳过，不会覆盖你的配置。

**手动升级（等价做法）**：

```bash
./stop.sh
# 只改 .env 里的 HELLOAI_APP_IMAGE / HELLOAI_WEB_IMAGE 两行版本号
./start.sh
```

- 数据卷保留，Flyway 在应用启动时自动执行迁移；
- `app` 与 `web` 必须使用**同一个版本号**（同一个发布包内天然一致）；
- 大版本升级前建议先备份：`docker compose -f docker-compose.yml exec postgres pg_dump -U postgres helloai > backup.sql`
  （后端镜像内自带 `pg_dump` 16，与运行时主版本一致）。

> **Flyway 校验和漂移（checksum mismatch）**：应用启动时 `validate-on-migrate=true` 会校验
> 已执行迁移脚本的 checksum。**不要修改已 apply 的迁移文件**（V1… 历史脚本、包括 V167/V168）。
> 若因升级包更换/校验值不一致导致启动报 `Migration checksum mismatch`，先把 `flyway_schema_history`
> 备份（如 `CREATE TABLE flyway_schema_history_backup AS SELECT * FROM flyway_schema_history;`），
> 再用 Flyway `repair()` 对齐 `checksum` 列，然后重启应用并确认 `validate` 通过。
> 本仓库 2026-12-18 实测：本地库 `167→1319452507`、`168→-1034443730` 经 repair 后 validate 通过；
> 其它本地库无这两条记录，不影响。新增增量迁移（如 V173）直接随应用启动自动 apply 即可。

---

## 8. 常见问题

| 现象 | 原因与处理 |
|---|---|
| `port 8080 is already in use` | 在 `.env` 里改 `HELLOAI_HTTP_PORT=8081` 后重跑 |
| `cannot reach the Docker daemon` | Docker Desktop / dockerd 没启动 |
| `could not pull app/web images` | 网络问题，或镜像是本地构建的 → 加 `--no-pull` |
| 启动很慢（> 3 分钟） | 首次启动要跑 Flyway 全量迁移，属正常；日志看 `logs app` |
| `app` 反复重启 | `docker compose -f docker-compose.yml logs app | tail -50` 找 `resolve placeholder` 一类报错，通常是 `.env` 被手工改坏 |
| 技能报 `sandbox unavailable` | 核心模式本来就没开沙箱；用 `--with-sandbox` 重启 |
| 沙箱创建超时 | 宿主缺 `node:20-bookworm-slim`、`python:3.12`、`maven:3.9-eclipse-temurin-17` 或本地执行镜像（沙箱经 docker.sock 只用宿主已有镜像）。`--with-sandbox` 会**提前校验/构建**这些镜像并直接报错，不会再拖到 35 秒后才裸超时 |
| `sandbox images are missing` | 沙箱镜像没就位。联网：去掉 `--no-pull` 让它拉；内网：先 `docker load` 离线沙箱包，或用 `SANDBOX_IMAGE_MIRROR=<镜像站>/library/` 走镜像 |
| 忘记管理员密码 | `docker compose -f docker-compose.yml exec postgres psql -U postgres -d helloai` 后按需重置 `sys_user` |
| 启动报 Flyway `checksum mismatch` | 已 apply 的迁移脚本被改过。先备份 `flyway_schema_history`，用 Flyway `repair()` 对齐 checksum 后重启（不要改历史迁移文件）；见 §7 说明 |
| 登录后收到 403「首次登录必须修改密码」 | HRD-2：默认管理员（仍是 `admin/admin123`）或刚被管理员重置密码的账号，首次登录只允许改密/登出/me；在登录页弹出的强制改密页改密后用新密码重登即可 |

---

## 9. 支持矩阵

| 环境 | 核心模式 | 沙箱模式 |
|---|---|---|
| Linux x86_64 | 正式支持 | 正式支持 |
| Linux ARM64 | 支持 | 未验证（OpenSandbox 镜像多架构待确认） |
| Windows + Docker Desktop（Linux 容器） | 支持 | **单独验证**（docker.sock 转发与路径语义需实测） |
| macOS + Docker Desktop | 支持 | **单独验证**，Apple 芯片尤其 |

> 不承诺「全平台一键沙箱」。核心模式全平台可用；沙箱能力优先保障 Linux x86_64。

---

## 10. 这个目录与本仓库其它部署方式的对应关系

| 方式 | 目标用户 | 需要源码 | 需要工具链 | 入口 |
|---|---|---|---|---|
| **Quickstart（本文）** | 想快速体验的人 | ❌ | ❌ | `./start.sh` |
| 服务器源码部署 | 自建 / 内网 | ✅ | ❌（容器内构建） | `docker compose -f docker-compose.server.yml up -d --build` |
| 高级部署包（jar + dist） | 二次开发 / 特殊环境 | ✅ 构建后 | 构建时需要 | `deploy/app/docker-compose.yml` |
| 本地源码开发 | 改代码 | ✅ | ✅ | 根目录 `README.md` 的「方式 A」 |
