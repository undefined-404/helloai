# 参与贡献

感谢你关注 HelloAI。提交变更前请先阅读仓库内的开发协作规约与代码规范：

- [AI 开发协作规约](doc/HelloAI_AI开发协作规约.md)
- [代码规范](doc/HelloAI_CODE_STYLE.md)
- [文档治理规则](doc/文档体系分类与治理规则.md)
- [实现差距表](doc/HelloAI%20实现差距表.md)

## 本地运行与测试

环境：JDK 17、Maven 3.9+、Node 20+（前端），以及 Docker / Docker Compose v2（中间件与集成测试）。

```bash
# 后端单测（根 POM 默认会执行测试，不再 skipTests）
mvn test

# 只跑核心模块（-pl 必须带 -am，避免用到旧本地仓库构件）
mvn -pl helloai-core -am test -DskipTests=false

# 打包（跳过测试仅用于构建镜像，Dockerfile 内已显式 -DskipTests）
mvn clean package -DskipTests

# 前端
cd helloai-ui
npm ci
npm run type-check
npm run lint:check
npm run build
```

- 后端集成测试（Testcontainers PG/Redis/RabbitMQ）需要可用 Docker；无 Docker 时 `scripts/ci/ci-gate.sh` 会输出 NOT RUN。
- 本地完整门禁：`bash scripts/ci/ci-gate.sh`（全量）或加 `--quick`（跳过 B 级集成）。
- 文档守卫：`bash scripts/shell/verify-plan-status.sh`、`bash scripts/shell/verify-doc-gap-table.sh`、`bash scripts/ci/check-arch-freeze.sh`。
- Maven Wrapper 已提供：`./mvnw test`（Windows：`mvnw.cmd test`），首次运行会下载 Maven 发行包。

## 提交与 PR

1. 从最新 `master` 开分支，保持单次 PR 聚焦一个主题；不要混入无关格式化。
2. 改动前先核对差距表 / 在册计划，避免重复或撞号。
3. 提交前至少跑与本改动相关的定向测试；涉及公共模块 / 运行时语义时跑 `helloai-core` 全量。
4. 提交信息写清「做了什么 + 为什么」；涉及状态或口径变更时同步更新计划状态行、差距表指针与 `doc/log/`（只追加，不改旧日志）。
5. PR 描述附：变更摘要、验证命令与结果（PASS / FAIL / NOT RUN 边界）、已知未验证项。
6. 不提交本地密钥、`.env`、日志或含真实凭据的测试文件。

## 报告问题

请使用 Issue 模板，附复现步骤、版本 / commit 与相关日志（先脱敏）。安全问题请按 [SECURITY.md](SECURITY.md) 的私密渠道报告，不要公开 Issue。

## 行为准则

参与本项目即表示同意遵守 [行为准则](CODE_OF_CONDUCT.md)。
