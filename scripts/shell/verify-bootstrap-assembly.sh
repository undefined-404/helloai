#!/usr/bin/env bash
# ============================================================
# 启动类装配守卫（2026-11-29 建，配合 SharedAssemblyConfig 引入）
#
# 治什么：生产与集成测试两个启动类**都**需要的那套装配
# （@MapperScan 9 包 / @EnableConfigurationProperties 3 类 / @EnableAsync /
#  CGLIB 缓存策略），历史上是两份逐字复制的注解清单。复制即分叉：
#    - 2026-11-04 新增 ContextWindowProperties 只注册到生产主类、测试类漏改
#      ⇒ 40 个 *IT 全 ERROR、CI 门禁 5 红；
#    - 注释里写着「新增此类时必须同时改两处」，靠注释约束等于没有约束（判据 1）。
# 现在这四条收敛到 start.config.SharedAssemblyConfig + CglibCachePolicy，
# 启动类只留「必须差异化」的部分（生产 = @EnableScheduling）。
#
# 本守卫的四件事（缺任一件都会变成「看着有保护」的假绿，判据 32）：
#   ① **共享装配只有一处**：@MapperScan / @EnableConfigurationProperties / @EnableAsync
#      在**全仓 main 源码**中恰各 1 处，且落在 SharedAssemblyConfig 上；
#   ② **启动类不许持有**：两个启动类文件里这三条注解出现次数必须为 0——
#      这是「清单被复制回启动类」的直接检测（去掉 ① 也能独立生效）；
#   ③ **CGLIB 策略只有一处实现**：`cglib.cache.classes` 字面量只允许出现在
#      CglibCachePolicy（唯一来源），启动类只能调 apply()；
#   ④ **反证（判别力自检）**：把某个启动类「假装」成持有 @EnableAsync 的形态，
#      断言 ② 必须失败——没有这一条，规则与语料同时写错时守卫仍全绿。
#
# 为什么用 bash 而非 PowerShell、为什么零外部依赖：见 verify-git-ref-naming.sh 同源理由
# （CI 门禁 3 是静态层，不得引入 docker/JDK/node 依赖）。三平台可跑。
#
# 为什么扫 `git ls-files -co --exclude-standard` 而非只扫 cached：
# 默认只扫已暂存文件 ⇒ 新增的启动类/配置类在 `git add` 之前完全隐身（判据 33 的孪生形态）。
#
# 用法：bash scripts/shell/verify-bootstrap-assembly.sh
# 退出码：0 全部通过 / 1 存在失败项
# ============================================================

set -uo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
SHARED_CONFIG="$REPO_ROOT/helloai-start/src/main/java/com/helloai/start/config/SharedAssemblyConfig.java"
CGLIB_POLICY="$REPO_ROOT/helloai-start/src/main/java/com/helloai/start/config/CglibCachePolicy.java"
PROD_BOOT="$REPO_ROOT/helloai-start/src/main/java/com/helloai/HelloAIApplication.java"
IT_BOOT="$REPO_ROOT/helloai-start/src/test/java/com/helloai/it/ItTestApplication.java"

PASS=0
FAIL=0
ok()  { printf '  [ OK ] %s\n' "$1"; PASS=$((PASS + 1)); }
bad() { printf '  [FAIL] %s\n' "$1"; FAIL=$((FAIL + 1)); }

printf '== 启动类装配守卫（共享装配唯一来源 + 启动类零装配）==\n'

for f in "$SHARED_CONFIG" "$CGLIB_POLICY" "$PROD_BOOT" "$IT_BOOT"; do
  if [ ! -f "$f" ]; then
    bad "缺少文件：${f#"$REPO_ROOT"/}——本守卫的断言前提是该文件已就位"
    printf '\n[verify-bootstrap-assembly] FAIL=%s PASS=%s\n' "$FAIL" "$PASS"
    exit 1
  fi
done

# ── main 源码文件清单（含未跟踪，避免新建文件隐身）─────────────────
MAIN_SOURCES="$(cd "$REPO_ROOT" && git ls-files -co --exclude-standard \
  'helloai-*/src/main/java/**/*.java' 2>/dev/null)"

if [ -z "$MAIN_SOURCES" ]; then
  bad "git ls-files 未返回任何 main 源码——扫描集为空时任何计数断言都会假绿（判据 33）"
  printf '\n[verify-bootstrap-assembly] FAIL=%s PASS=%s\n' "$FAIL" "$PASS"
  exit 1
fi

# 统计某注解在 main 源码（排除指定文件）中命中的文件数。
# ★一次 xargs grep 扫完，不要逐文件起进程：main 源码近千个，逐文件 grep 会跑到超时，
#   而超时后前半段已打印的 [ OK ] 看起来像「部分通过」，比失败更误导。
count_annotation_outside() {
  local ann="$1" exclude="${2:-}"
  local hits
  hits="$(printf '%s\n' "$MAIN_SOURCES" \
    | grep -E '\.java$' \
    | { [ -n "$exclude" ] && grep -vxF "$exclude" || cat; } \
    | xargs -r grep -lE "^[[:space:]]*${ann}\b" 2>/dev/null \
    | wc -l)"
  printf '%s' "$((hits + 0))"
}

SHARED_REL="helloai-start/src/main/java/com/helloai/start/config/SharedAssemblyConfig.java"

# ── 断言 ①：三条共享装配各恰 1 处，且就在 SharedAssemblyConfig ──────
for ann in '@MapperScan' '@EnableConfigurationProperties' '@EnableAsync'; do
  in_shared=$(grep -Ec "^[[:space:]]*${ann}\b" "$SHARED_CONFIG" 2>/dev/null || true)
  outside=$(count_annotation_outside "$ann" "$SHARED_REL")
  if [ "$in_shared" -eq 1 ] && [ "$outside" -eq 0 ]; then
    ok "${ann}：仅在 SharedAssemblyConfig（1 处），其他 main 源码 0 处"
  else
    bad "${ann}：SharedAssemblyConfig 内 ${in_shared} 处（应 1）、其他 main 源码 ${outside} 处（应 0）"
  fi
done

# ── 断言 ②：两个启动类不得持有任何共享装配 ─────────────────────────
for boot in "$PROD_BOOT" "$IT_BOOT"; do
  rel="${boot#"$REPO_ROOT"/}"
  hits=$(grep -Ec "^[[:space:]]*@(MapperScan|EnableConfigurationProperties|EnableAsync)\b" "$boot" 2>/dev/null || true)
  if [ "$hits" -eq 0 ]; then
    ok "${rel}：共享装配 0 处（清单未回流）"
  else
    bad "${rel}：发现 ${hits} 处共享装配——说明注解清单又被复制回启动类，分叉风险已恢复"
  fi
done

# ── 断言 ③：CGLIB 属性名只在 CglibCachePolicy 出现（唯一来源）────────
CGLIB_REL="helloai-start/src/main/java/com/helloai/start/config/CglibCachePolicy.java"
cglib_in_policy=$(grep -c '"cglib\.cache\.classes"' "$CGLIB_POLICY" 2>/dev/null || true)
cglib_outside=$(printf '%s\n' "$MAIN_SOURCES" \
  | grep -E '\.java$' \
  | grep -vxF "$CGLIB_REL" \
  | xargs -r grep -lE '"cglib\.cache\.classes"' 2>/dev/null \
  | wc -l)
cglib_outside=$((cglib_outside + 0))
[ "$cglib_outside" -gt 0 ] && printf '%s\n' "$MAIN_SOURCES" \
  | grep -E '\.java$' | grep -vxF "$CGLIB_REL" \
  | xargs -r grep -lE '"cglib\.cache\.classes"' 2>/dev/null \
  | sed 's/^/         ↳ 外部字面量：/'

if [ "$cglib_in_policy" -ge 1 ] && [ "$cglib_outside" -eq 0 ]; then
  ok "cglib.cache.classes：字面量仅在 CglibCachePolicy，其他 main 源码 0 处"
else
  bad "cglib.cache.classes：CglibCachePolicy 内 ${cglib_in_policy} 处（应≥1）、外部 ${cglib_outside} 处（应 0）"
fi

# 两个启动类都必须真的调用了 apply()（否则策略静默失效）
for boot in "$PROD_BOOT" "$IT_BOOT"; do
  rel="${boot#"$REPO_ROOT"/}"
  if grep -q "CglibCachePolicy\.apply()" "$boot" 2>/dev/null; then
    ok "${rel}：已调用 CglibCachePolicy.apply()"
  else
    bad "${rel}：未调用 CglibCachePolicy.apply()——CGLIB 缓存策略在该入口静默失效"
  fi
done

# ── 断言 ④：反证——把启动类假装成持有 @EnableAsync，② 的判据必须命中 ──
# 纯字符串比较，不落盘：写临时文件会撞上删除保护 shim，且多一处可失败的外部依赖。
probe_hit=$(printf 'package com.probe;\n@EnableAsync\npublic class ProbeBoot {}\n' \
  | grep -Ec '^[[:space:]]*@(MapperScan|EnableConfigurationProperties|EnableAsync)\b' || true)
probe_miss=$(printf 'package com.probe;\npublic class ProbeBoot {}\n' \
  | grep -Ec '^[[:space:]]*@(MapperScan|EnableConfigurationProperties|EnableAsync)\b' || true)
if [ "$probe_hit" -eq 1 ] && [ "$probe_miss" -eq 0 ]; then
  ok "反证生效：带注解的探针命中 1 处、不带注解的探针 0 处——②的判据既非恒真也非恒假（判据 32）"
else
  bad "反证失效：带注解 ${probe_hit} 处（应 1）/ 不带注解 ${probe_miss} 处（应 0）——②的判据判别力不足"
fi

# ── 断言 ⑤：生产启动类必须保留 @EnableScheduling（差异项不能被误删）──
if grep -Eq '^[[:space:]]*@EnableScheduling\b' "$PROD_BOOT"; then
  ok "生产启动类保留 @EnableScheduling（生产/测试的关键差异项）"
else
  bad "生产启动类缺少 @EnableScheduling——调度能力丢失，且测试类失去「排除整类」的意义"
fi

printf '\n[verify-bootstrap-assembly] FAIL=%s PASS=%s\n' "$FAIL" "$PASS"
[ "$FAIL" -eq 0 ] || exit 1