#!/usr/bin/env bash
# ============================================================================
# HelloAI CI 门禁 —— 「构建 + 真实单测 + 用例数>0 + 架构漂移冻结 + 前端 + B 级集成」
#
# 设计原则（对应 2026-09-29 审计建议 1/2/3/7/5）：
#   1. 门禁逻辑只写一遍，CI 与本地共用本脚本；平台上只放薄封装。
#   2. 必须显式 -DskipTests=false（2026-12-18 HRD-3 起根 POM 默认不再 skipTests；
#      保留显式参数以便与 Dockerfile / CI 的跳过约定区分）。
#   3. 用例数必须 > 0，否则判失败（把「零用例假绿」变成显式错误）。
#   4. 跨域反向依赖计数只降不升（见 check-arch-freeze.sh）。
#   5. 固定可用 JDK，消除 ms-17.0.19 崩溃类「无法验证」。
#   6. B 级集成（Testcontainers PG/Redis/RabbitMQ）无 Docker 时输出 NOT RUN 而非 FAIL
#      （协作规约 §27 语义：不可用环境不制造假失败，门禁仍对真实回归负责）。
#   7. 时区固定为 Asia/Shanghai（业务口径，与 docker-compose.server.yml 的 TZ 一致）：
#      CI runner 默认 UTC、开发机默认 +08:00，会让「时间语义」用例云端失败、本地通过
#      （2026-10-08 实测）。可用 HELLOAI_CI_TZ 覆盖。
#   8. 失败项在 GitHub Actions 上输出 ::error:: 注解：否则云端只有一句
#      "Process completed with exit code 1"，看不到到底挂了哪一项。
#
# 用法：
#   bash scripts/ci/ci-gate.sh                 # 全量：所有模块 clean test + 前端
#   bash scripts/ci/ci-gate.sh --quick         # 快速：仅 helloai-core 单个测试类（本地自检）
#   bash scripts/ci/ci-gate.sh --skip-ui       # 跳过前端
#   bash scripts/ci/ci-gate.sh --offline       # 追加 mvn -o（无网/依赖已缓存时）
#   bash scripts/ci/ci-gate.sh --no-clean      # 应用在跑时用：跳过 clean，保留各模块 target/classes
#   bash scripts/ci/ci-gate.sh --quick --skip-ui
#
# 【串行化约定】同一工作树同一时刻只允许一个 mvn/门禁进程；并发会互相删
#   target/classes 致 ClassNotFoundException（2026-10-06 实测两次踩踏）。
#
# 退出码：0 全部门禁通过 / 非 0 表示具体门禁失败（见输出 [FAIL] 行）
# ============================================================================

set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
cd "$ROOT" || exit 1

# shellcheck source=lib-jdk.sh
source "$SCRIPT_DIR/lib-jdk.sh"

MODE_FULL=1
SKIP_UI=0
OFFLINE=0
NO_CLEAN=0
for arg in "$@"; do
  case "$arg" in
    --quick)     MODE_FULL=0 ;;
    --skip-ui)   SKIP_UI=1 ;;
    --offline)   OFFLINE=1 ;;
    --no-clean)  NO_CLEAN=1 ;;
    -h|--help)   sed -n '2,26p' "${BASH_SOURCE[0]}"; exit 0 ;;
    *) printf '[ci-gate] 未知参数：%s\n' "$arg" >&2; exit 64 ;;
  esac
done

# --no-clean：应用在跑时用。跳过多模块 `clean`，保留各模块 target/classes。
# 应用的 classpath 指向 */target/classes（见启动脚本），clean 会删掉它们 →
# 正在运行的应用抛 ClassNotFoundException / NoClassDefFoundError。
#
# 【串行化约定】同一工作树同一时刻只允许一个 mvn/门禁进程；并发会互相删
#   target/classes 致 ClassNotFoundException（2026-10-06 实测两次踩踏）。
CLEAN_GOAL="clean"
if [ "$NO_CLEAN" = "1" ]; then
  CLEAN_GOAL=""
  printf '[ci-gate] 已启用 --no-clean：跳过 clean，保留 target/classes\n'
fi

MVN_ARGS=(-B --no-transfer-progress)
[ "$OFFLINE" = "1" ] && MVN_ARGS+=(-o)

# ---------------------------------------------------------------------------
# 时区固定（见头部设计原则 7）
#   业务口径 Asia/Shanghai，与 docker-compose.server.yml 的 TZ 保持一致。
#   这里的 export 覆盖本脚本派生的所有进程（mvn、node、docker CLI...）；
#   测试 JVM 的另一层保险在根 pom 的 surefire <user.timezone>（IDE 直接跑也生效）。
# ---------------------------------------------------------------------------
export TZ="${HELLOAI_CI_TZ:-Asia/Shanghai}"
printf '[ci-gate] 时区固定：TZ=%s（可用 HELLOAI_CI_TZ 覆盖）\n' "$TZ"

FAILURES=0
step() { printf '\n\033[1m== %s ==\033[0m\n' "$1"; }
ok()   { printf '  [ OK ] %s\n' "$1"; }
bad()  {
  FAILURES=$((FAILURES + 1))
  printf '  [FAIL] %s\n' "$1"
  # GitHub Actions：同时输出 ::error:: 注解，云端 Annotations 可直接看到失败项；
  # 本地/其它平台无副作用。% 需转义为 %25，否则注解正文会被 GitHub 误解析。
  if [ "${GITHUB_ACTIONS:-}" = "true" ]; then
    printf '::error title=CI 门禁失败::%s\n' "${1//%/%25}"
  fi
}

# ---------------------------------------------------------------------------
# 门禁 0：解析可用 JDK（消除 ms-17.0.19 崩溃）
# ---------------------------------------------------------------------------
step "门禁 0 / 5：解析可用 JDK"
RESOLVED_JDK="$(helloai_resolve_java_home)"
if [ -z "$RESOLVED_JDK" ]; then
  bad "未能解析出可用 JDK 17"
  helloai_print_jdk_help
  exit 1
fi
export JAVA_HOME="$RESOLVED_JDK"
export PATH="$JAVA_HOME/bin:$PATH"
printf '  JAVA_HOME = %s\n' "$JAVA_HOME"
java -version 2>&1 | sed 's/^/  /'
ok "JDK 已固定（跳过已知崩溃的 ms-17.0.19）"

# ---------------------------------------------------------------------------
# 门禁 1：构建 + 真实单测（显式 -DskipTests=false）
# ---------------------------------------------------------------------------
step "门禁 1 / 5：构建与单元测试（-DskipTests=false）"

# 先清掉历史 surefire 报告：否则「用例数 > 0」断言可能被上一次构建的残留报告
# 误满足（本地实测踩到：上游模块被 SKIPPED，却因 target 残留报告数出 12 个用例）。
STALE=0
while IFS= read -r d; do
  [ -n "$d" ] || continue
  rm -rf "$d" && STALE=$((STALE + 1))
done < <(find "$ROOT" -type d -path '*/target/surefire-reports' 2>/dev/null)
printf '  已清理历史 surefire 报告目录：%s 个\n' "$STALE"

if [ "$MODE_FULL" = "1" ]; then
  if [ "$NO_CLEAN" = "1" ]; then
    printf '  范围：全部模块 test（--no-clean：跳过 clean）\n'
  else
    printf '  范围：全部模块 clean test\n'
  fi
  # shellcheck disable=SC2086  # $CLEAN_GOAL 空串时按词拆分自动省略（实现 --no-clean）
  MVN_CMD=(mvn "${MVN_ARGS[@]}" -DskipTests=false $CLEAN_GOAL test)
else
  printf '  范围：--quick（仅 helloai-core 的 SubTaskStateMachineTest）\n'
  # shellcheck disable=SC2086
  MVN_CMD=(mvn "${MVN_ARGS[@]}" -DskipTests=false -pl helloai-core -am \
            -Dtest=SubTaskStateMachineTest \
            -DfailIfNoSpecifiedTests=false \
            -Dsurefire.failIfNoSpecifiedTests=false \
            $CLEAN_GOAL test)
fi
printf '  命令：%s\n' "${MVN_CMD[*]}"
if "${MVN_CMD[@]}"; then
  ok "构建与单测执行成功"
else
  rc=$?
  bad "构建或单测失败（exit=${rc}）——上游已输出失败明细"
fi

# ---------------------------------------------------------------------------
# 门禁 2：用例数 > 0（杜绝「零用例假绿」）
# ---------------------------------------------------------------------------
step "门禁 2 / 5：用例数 > 0 断言（杜绝零用例假绿）"
# 计数口径：按 surefire XML 内的 <testcase> 元素个数，**不要**读 <testsuite tests="N"> 属性。
# 原因（2026-10-01 实测）：JUnit5 @Nested 用例会被写进外层类的 XML，但该文件的
#   tests 属性仍为 0（实测 AgentProviderResolverTest.xml：tests="0" 而 <testcase> 12 个）。
#   用属性口径汇总，本仓库会漏计约 639 个用例（1144 vs 真实 1783）；按 <testcase> 计
#   才与「实际执行了多少个测试」一致（含 skipped，skipped 同样产出 <testcase>）。
TOTAL_TESTS=0
SUITE_FILES=0
while IFS= read -r f; do
  [ -n "$f" ] || continue
  n="$(grep -o '<testcase' "$f" 2>/dev/null | wc -l | tr -d '[:space:]')"
  [ -n "$n" ] || n=0
  TOTAL_TESTS=$((TOTAL_TESTS + n))
  SUITE_FILES=$((SUITE_FILES + 1))
done < <(find "$ROOT" -path '*/target/surefire-reports/TEST-*.xml' -type f 2>/dev/null)

printf '  surefire 报告文件：%s 个\n' "$SUITE_FILES"
printf '  累计用例数（按 <testcase> 计）：%s\n' "$TOTAL_TESTS"
if [ "$TOTAL_TESTS" -gt 0 ]; then
  ok "用例数 $TOTAL_TESTS > 0"
else
  bad "用例数为 0 —— 检查 -DskipTests 是否被误传为 true / 测试被筛选掉"
fi

# ---------------------------------------------------------------------------
# 门禁 3：静态漂移守卫群（架构冻结 / 交付文档 / 事件码 / 差距表 / 供应商 / 技能能力 / Shell 可移植性）
# ---------------------------------------------------------------------------
# 【统一执行器】静态守卫**只判退出码是不够的**（LOG-20261015-008 实测）：
#   bash 3.2 在「数组赋值下标」（`declare -A X=( [k]=v )` 退化后的算术求值）或
#   「变量名后紧跟多字节字符」（`$VAR（`）处触发 `set -u` 致命错时，会**中止脚本却返回 0**
#   ⇒ 一条断言都没跑，本门禁却记成 `[ OK ]`。故本门禁按三项合一判定，缺一即判未生效：
#     ① rc=0；② 输出含 ≥1 行断言（行首可选空白 + `[`）；③ 输出含**完成标记**
#     （`全部通过` / `全部一致` / `未超冻结基线` / `PASS=N` / `✅`）。
#   方向是 **fail-closed**：守卫若改了输出格式而不再产出完成标记，会**响亮失败**而非静默通过。
#   守卫自身的可移植性由 `check-shell-portability.sh` 兜底（P1~P3）。
run_static_guard() {
  local label="$1" script="$2"
  local rc=0 n_assert=0
  # 路径在函数内解析：函数**自包含**（可整段抽取后 source 做单测，见 LOG-20261015-008 验证节）
  local guard_log="$ROOT/tmp/.ci-gate-guard.log"
  mkdir -p "$ROOT/tmp"
  bash "$script" >"$guard_log" 2>&1 || rc=$?
  cat "$guard_log"
  n_assert="$(grep -cE '^[[:space:]]*\[' "$guard_log" || true)"
  if [ "$rc" -ne 0 ]; then
    bad "$label —— 失败（exit=${rc}，明细见上方输出）"
  elif [ "$n_assert" -eq 0 ]; then
    bad "$label —— 未产出任何断言（exit=0 但输出无断言行）⇒ 按未生效处理（静默假绿同形，见 LOG-20261015-008）"
  elif ! grep -qE '全部通过|全部一致|未超冻结基线|PASS=[0-9]+|✅' "$guard_log"; then
    bad "$label —— 未产出完成标记（可能在断言中途退出）⇒ 按未生效处理"
  else
    ok "$label"
  fi
}

step "门禁 3 / 5：静态一致性校验（架构漂移冻结 / 交付文档 / 事件码 parity / 差距表结构 / 供应商注册 / 技能能力 / Shell 可移植性）"

# 架构漂移冻结（跨域反向依赖只降不升；基线 scripts/ci/arch-baseline.txt）
run_static_guard "跨域反向依赖计数未超冻结基线" "$SCRIPT_DIR/check-arch-freeze.sh"

# 交付文档一致性（外部 Agent 手册 ↔ 内部手册 ↔ 代码常量）：纯文本、零依赖，CI 可跑。
# 与 verify-tool-matrix.ps1（需后端在跑 + 管理员口令）互补；见 scripts/README.md 与 LOG-20261010-012。
run_static_guard "交付文档一致性（工具面三源 / 错误口径黑名单 / 必备口径 / 拼装产物 / 限额常量 / 脚本索引计数）" \
  "$SCRIPT_DIR/../shell/verify-executor-doc-parity.sh"

# 事件码 parity（后端写入码 ↔ EVENT_META ↔ sequenceFlow.LABEL）：静态模式，零外部依赖。
# 地面真值模式（--db，库内 distinct event_type）供本地/运维用，需 PG 容器在跑，故不进 CI；
# 见 scripts/README.md 与 LOG-20261010-013。
run_static_guard "事件码 parity（后端码 ↔ 前端事件字典两处，缺登记即回退裸英文）" \
  "$SCRIPT_DIR/../shell/verify-event-key-parity.sh"

# 《差距表》结构守卫（只记当前状态：表格完整性 / 无转义竖线 / 处置列首词∈九态 / 矩阵无过程信号）：
# 纯文本 + python 正则，零外部依赖，CI 可跑。原为 **zsh 实现**，在无 zsh 的环境（Windows/Git Bash）
# 会 `emulate: command not found` 后落空且仍 EXIT=0 —— 静默假绿，致「状态词漂移」长期累积
# （2026-10-11 实测：本表曾漂移 5 处）。已改 **bash 实现**并**接入本门禁**，见 LOG-20261011-010。
run_static_guard "《差距表》结构守卫（表格完整性 / 矩阵连续性 / 号段行不累加 / 单元格不累加 / 无转义竖线 / 处置列首词∈九态 / 矩阵两列无过程信号）" \
  "$SCRIPT_DIR/../shell/verify-doc-gap-table.sh"

# 供应商注册信息一致性守卫（前端预置 ↔ 迁移种子 is_default=1 ↔ application.yml ↔ Java 兜底常量）：
# 2026-10-13 建（plan §11 M-1/M-2，magpie 借鉴）——防 D-a~D-e 陈旧 defaultModel（404/注册被拒）复发。
# 同日扩全（LOG-20261013-016）：+ 覆盖完整性（目录 providerCode ↔ 守卫白名单同源核对，杜绝新增预置
# 静默不受保护）+ 全预置结构性检查（protocolType 枚举合法 / baseUrl 不带 /v1）+ Java 常量第四方（D-d/D-e）。
# ★ 本守卫在 2026-10-15 之前**从未真正执行过**：`declare -A` 在 bash 3.2 下中止脚本却返回 0，
#   被本门禁记成 `[ OK ]`（LOG-20261015-008，C1）。现已改 bash 3 兼容写法。
run_static_guard "供应商注册信息一致性守卫（预置 ↔ 种子 ↔ yml ↔ Java 兜底 + 覆盖完整性）" \
  "$SCRIPT_DIR/../shell/verify-provider-catalog-parity.sh"

# 技能/能力词表三源一致性 + V52 两列退役守卫（`M-9`）：
# S1 后端 STANDARD_SKILLS ⇔ 前端 AGENT_SKILL_OPTIONS ⇔ REQUIRED 键集；
# S2 V52 两列（模型能力锁定技能 / 可扩展技能白名单）仅允许存在于白名单迁移（防「代码幽灵」）；
# S3 含 INSERT INTO llm_provider_model 的新迁移必须显式写 capabilities（V112 已摘列默认值）。
# 纯文本 + grep/awk/sed，零外部依赖，CI 可跑；反证六连见脚本头部用法。
run_static_guard "技能/能力词表三源一致性 + V52 两列退役守卫（S1 词表 / S2 无回写 / S3 新迁移写谓词 / S4 谓词闭合 / S5 解析器键同步）" \
  "$SCRIPT_DIR/../shell/verify-skill-capability-parity.sh"

# Shell 脚本可移植性守卫（P1 bash4 语法 / P2 变量插值边界 / P3 管道判据）：
# 2026-10-15 建（LOG-20261015-008）——本门禁上三项「守卫自身失真」缺陷的机械兜底：
#   C1/C2 静默假绿（bash 3.2 下中止却 EXIT=0）、C3 间歇假红（管道右端 grep -q + pipefail）。
run_static_guard "Shell 可移植性（bash3 兼容 / 变量插值边界 / 管道右端 grep -q）" \
  "$SCRIPT_DIR/check-shell-portability.sh"

# 前端无引用检查（HRD-11）：components/composables/utils 若有孤文件则失败；views 由路由 glob 覆盖。
run_static_guard "前端无引用检查（components/composables/utils 孤文件；views 由路由 glob 覆盖）" \
  "$SCRIPT_DIR/check-ui-orphans.sh"

# OpenSandbox 集成契约守卫（S-6 验证集·静态模式）：S-1~S-5 契约文件齐全 / openSandbox()
# 诚实五边界不标全 ISOLATED（network/process 保持 PARTIAL）/ ENVIRONMENT_RESOLVED 埋点
# 语义不变（step=7 按事实记录）/ Provider 默认关闭。纯文本 grep，零外部依赖，CI 可跑。
run_static_guard "OpenSandbox 集成契约守卫（契约齐全 / 诚实五边界 / ENVIRONMENT_RESOLVED 语义 / 默认关闭）" \
  "$SCRIPT_DIR/../shell/verify-opensandbox-contract.sh"

# git ref 命名契约守卫（`GT-7`，2026-11-27 建，与远端建分支代码同批交付）：
# A1 规则唯一（含 helloai 的 Pattern.compile 恰 1 处，且在 BranchNaming）/ A2 发布白名单复用
# BranchNaming.isValid / A3 `"helloai/` 字面量零扩散（只允许 PREFIX）/ B 行为断言（语料 7 正例
# 全过 + 19 反例全拒，含 D/F 冲突 helloai/t1/sub 与 `#`）/ C 规格与实现等价（文档同源 + 语料上
# 判定一致）/ D **校验器自检**（放宽规则必须被语料打红）。纯文本 grep + bash 正则，零外部依赖。
# ★D 是这条守卫的关键：没有它，规则与语料同时写错时仍然全绿（判据 32）。
#   实测教训已回写脚本内：第一版语料只有字母嵌套，实现改成允许**数字**嵌套后守卫仍全绿。
run_static_guard "git ref 命名契约守卫（规则唯一 / 字面量零扩散 / 语料 7+19 / 规格等价 / 校验器自检）" \
  "$SCRIPT_DIR/../shell/verify-git-ref-naming.sh"

# 启动类装配守卫（2026-11-29 建，与 `SharedAssemblyConfig` 抽取同批交付）：
# A1 共享装配（@MapperScan / @EnableConfigurationProperties / @EnableAsync）唯一来源
# A2 生产启动类零装配、只留必须差异化的 @EnableScheduling
# A3 测试启动类只留 excludeFilters + CglibCachePolicy.apply()，不再持第二份清单
# A4 cglib.cache.classes 字面量只在 CglibCachePolicy
# ★建这条的直接原因：2026-11-04 新增 ContextWindowProperties 时只注册到生产主类，
#   测试类漏改 ⇒ 40 个 *IT 全 ERROR、CI 门禁 5 红。当时的处置是在类注释里写
#   「新增此类时必须同时改两处」——靠注释约束等于没有约束（判据 1）。
# 守卫自带判别力反证（往启动类塞 @EnableAsync 必须 FAIL=2），见脚本 A5。
run_static_guard "启动类装配守卫（共享装配唯一来源 / 启动类零装配 / cglib 字面量单点 / 判别力反证）" \
  "$SCRIPT_DIR/../shell/verify-bootstrap-assembly.sh"

# 计划文档「逐项完成状态」守卫（plan/ 白名单内条目的九态口径 + 剩余动作空转校验）：
# 纯文本 + python 正则，零外部依赖，CI 可跑；白名单机制保证存量计划未补状态列时不报红，
# 改造一份纳入一份（脚本内 FILES 数组）。与其它静态守卫正交（专守 plan/ 完成度），
# 曾长期游离在门禁外作为独立脚本，2026-12-10 归一到门禁 3 同一入口。
run_static_guard "计划文档逐项完成状态守卫（九态口径 / 已完成⇒剩余动作=「—」 / 非已完成⇒剩余动作非空）" \
  "$SCRIPT_DIR/../shell/verify-plan-status.sh"

# ---------------------------------------------------------------------------
# 门禁 4：前端类型检查 + 构建
# ---------------------------------------------------------------------------
step "门禁 4 / 5：前端 type-check 与 build"
if [ "$SKIP_UI" = "1" ]; then
  printf '  已按 --skip-ui 跳过\n'
elif ! command -v npm >/dev/null 2>&1; then
  bad "未找到 npm，无法执行前端门禁（如需跳过请显式加 --skip-ui）"
else
  UI_DIR="$ROOT/helloai-ui"
  if [ ! -d "$UI_DIR" ]; then
    bad "前端目录不存在：$UI_DIR"
  else
    (
      cd "$UI_DIR" || exit 1
      if [ "${HELLOAI_CI:-0}" = "1" ]; then
        # CI：装 lock 文件锁定的依赖，保证可复现
        npm ci --no-audit --no-fund
      elif [ ! -d node_modules ]; then
        npm install --no-audit --no-fund
      fi
      npm run type-check
      # HRD-11：eslint（lint:check）进 CI —— 0 error 阻断，warning 不阻断
      npm run lint:check
      npm run build
    )
    if [ $? -eq 0 ]; then
      ok "前端 type-check 与 build 通过"
    else
      bad "前端门禁失败"
    fi
  fi
fi

# ---------------------------------------------------------------------------
# 门禁 5：B 级集成测试（Testcontainers PG/Redis/RabbitMQ，无 Docker 则 NOT RUN）
# ---------------------------------------------------------------------------
step "门禁 5 / 5：B 级集成测试（Testcontainers，无 Docker 则 NOT RUN）"
if [ "$MODE_FULL" != "1" ]; then
  printf '  已按 --quick 跳过（B 级集成仅全量模式执行）\n'
elif ! command -v docker >/dev/null 2>&1; then
  printf '  [NOT RUN] 未找到 docker 命令 —— 无容器环境，B 级集成跳过（协作规约 §27）\n'
elif ! docker info >/dev/null 2>&1; then
  printf '  [NOT RUN] docker 守护进程不可用 —— B 级集成跳过（协作规约 §27）\n'
else
  # 只跑 *IT 类：surefire 默认 includes 为 *Test.java 系列（不含 *IT），
  # 单测门禁（1/2）与集成门禁（5）互不污染；-am 确保上游模块就位。
  # 裸 *IT 不带引号传递：bash 数组元素中 glob 无匹配文件时不展开，安全。
  IT_PATTERN='*IT'
  MVN_IT=(mvn "${MVN_ARGS[@]}" -DskipTests=false -pl helloai-start -am \
          "-Dtest=$IT_PATTERN" \
          -Dsurefire.failIfNoSpecifiedTests=false \
          -DfailIfNoSpecifiedTests=false \
          test)
  printf '  命令：%s\n' "${MVN_IT[*]}"
  if "${MVN_IT[@]}"; then
    ok "B 级集成测试全部通过（测试类：helloai-start/src/test/java/com/helloai/it/*IT）"
  else
    bad "B 级集成测试失败（需 Docker 可用环境复现；失败明细见 surefire-reports 与上方输出）"
  fi
fi

# ---------------------------------------------------------------------------
step "门禁汇总"
if [ "$FAILURES" -eq 0 ]; then
  printf '  \033[32m全部通过（0 项失败）\033[0m\n'
  exit 0
fi
printf '  \033[31m%s 项门禁失败\033[0m\n' "$FAILURES"
exit 1
