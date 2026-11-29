#!/usr/bin/env bash
# ============================================================
# helloai git ref 命名契约守卫（GT-7，2026-11-27 建）
#
# 治什么：`helloai/` 命名空间下的分支名**只有一种合法形态**——
#   helloai/t{taskId}                任务汇总层（平台独占写）
#   helloai/t{taskId}-s{subId}-a{n}  执行者尝试层（执行方写 / 平台代写）
# 其余一切形态非法（嵌套 `helloai/t1/sub`、含 `#`、缺段、带字母后缀）。
#
# 为什么非法形态的代价特别高：
#   ① 嵌套 `helloai/t1/sub` 与 `helloai/t1` 是 git ref 目录树的 D/F 冲突——
#      先建成前者则后者永不能建（`cannot lock ref`，RC=128），反向同理；
#   ② `#` 在 URL 里是 fragment 分隔符 ⇒ `repoUrl#branch` 拼接被静默截断；
#   ③ 名字一旦分叉，`ExecutorBranchService` 的序号推导（从 ref 集合反向解析）
#      会算错 `a{n}` ⇒ 重号覆盖他人提交，**且不报错**。
#
# 本守卫的四件事（缺任一件都会变成「看着有保护」的假绿，判据 32）：
#   ① **规则只有一处表达**：全仓带 `helloai` 的 `Pattern.compile` 恰 1 处（BranchNaming）；
#   ② **字面量零扩散**：`"helloai/` 硬编码只允许出现在 BranchNaming.PREFIX；
#   ③ **行为与规格一致**：从源码抽出的正则跑固定语料，正例全过、反例全拒；
#   ④ **校验器自检（反证）**：把规则放宽成 `^helloai/t.*$` 后同一语料必须失败——
#      这一条才是「反证」：没有它，语料与规则同时写错时守卫仍然全绿。
#
# 为什么用 bash 而非 PowerShell、又为什么零外部依赖：见 `verify-event-key-parity.sh` 同源理由
# （CI 门禁 3 是静态层，不得引入 docker/JDK/node 依赖）。三平台可跑：Git Bash / Linux / macOS。
#
# Ref: doc/plan/HelloAI git 能力集成实施计划（2026-11-24）.md §GT-7「★守卫规格」
# 用法：bash scripts/shell/verify-git-ref-naming.sh
# 退出码：0 全部通过 / 1 存在失败项
# ============================================================

set -uo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
BRANCH_NAMING="$REPO_ROOT/helloai-core/src/main/java/com/helloai/core/agent/runtime/git/BranchNaming.java"
PUBLISH_POLICY="$REPO_ROOT/helloai-core/src/main/java/com/helloai/core/agent/runtime/git/GitPublishPolicy.java"
SRC_DIRS=(
  "$REPO_ROOT/helloai-core/src/main"
  "$REPO_ROOT/helloai-api/src/main"
  "$REPO_ROOT/helloai-job/src/main"
  "$REPO_ROOT/helloai-common/src/main"
)

PASS=0
FAIL=0
ok()  { printf '  [ OK ] %s\n' "$1"; PASS=$((PASS + 1)); }
bad() { printf '  [FAIL] %s\n' "$1"; FAIL=$((FAIL + 1)); }
info(){ printf '  [INFO] %s\n' "$1"; }

printf '== git ref 命名契约守卫（helloai/ 命名空间：扁平单段 + 两档形态）==\n'

for f in "$BRANCH_NAMING" "$PUBLISH_POLICY"; do
  if [ ! -f "$f" ]; then
    bad "缺少命名契约文件：${f#"$REPO_ROOT"/}——本守卫的断言前提是 BranchNaming 已就位"
    printf '\n[verify-git-ref-naming] FAIL=%s PASS=%s\n' "$FAIL" "$PASS"
    exit 1
  fi
done

# ── 断言 ①：规则只有一处表达 ─────────────────────────────────────
# 带 `helloai` 的 Pattern.compile 多出第二处 ⇒ 两处迟早分叉，而分叉的症状是
# 「建得出来但发不出去」或「发得出去但解析不认」，两边都不报错。
printf '\n-- 断言 ①：规则只有一处表达（含 helloai 的 Pattern.compile 恰 1 处）--\n'
RULE_FILES="$(grep -rlE 'Pattern\.compile\("[^"]*helloai' --include=*.java "${SRC_DIRS[@]}" 2>/dev/null || true)"
RULE_COUNT="$(printf '%s\n' "$RULE_FILES" | grep -c . || true)"
if [ "$RULE_COUNT" -eq 0 ]; then
  bad "未提取到任何含 helloai 的分支名正则——提取形态与代码失配，断言不能静默失效"
elif [ "$RULE_COUNT" -gt 1 ]; then
  bad "分支名正则出现 ${RULE_COUNT} 处（应恰 1 处，唯一来源是 BranchNaming）：$(printf '%s ' $RULE_FILES)"
else
  case "$RULE_FILES" in
    "$BRANCH_NAMING") ok "分支名正则唯一（${BRANCH_NAMING#"$REPO_ROOT"/}）" ;;
    *) bad "分支名正则不在 BranchNaming 里（在 ${RULE_FILES#"$REPO_ROOT"/}）——规则搬家后守卫会守错对象" ;;
  esac
fi

# 发布侧不得另写一份判据：它必须直接复用 BranchNaming.isValid（GT-7「规则一处表达」）
if grep -qE 'BranchNaming\.isValid' "$PUBLISH_POLICY" 2>/dev/null; then
  ok "发布白名单复用 BranchNaming.isValid（未另写正则）"
else
  bad "GitPublishPolicy 未复用 BranchNaming.isValid —— 发布侧可能已自带一份判据，两处会分叉"
fi

# ── 断言 ②：字面量零扩散 ────────────────────────────────────────
# 除 BranchNaming.PREFIX 之外任何 `"helloai/` 字面量都是「绕过唯一构造函数拼分支名」的入口：
# 它不会经过正则校验，也就不会被本守卫的行为断言覆盖。
printf '\n-- 断言 ②：helloai/ 字面量零扩散（只允许 BranchNaming.PREFIX）--\n'
LITERAL_HITS="$(grep -rn '"helloai/' --include=*.java "${SRC_DIRS[@]}" 2>/dev/null | grep -v "^${BRANCH_NAMING}:" || true)"
if [ -z "$LITERAL_HITS" ]; then
  ok "除 BranchNaming.PREFIX 外无 helloai/ 字面量（分支名只能经唯一构造函数产出）"
else
  bad "检出 $(printf '%s\n' "$LITERAL_HITS" | grep -c .) 处绕过唯一构造函数的 helloai/ 字面量：$(printf '%s\n' "$LITERAL_HITS" | sed "s|^${REPO_ROOT}/||")"
fi

# PREFIX 本身必须还是 "helloai/"：改前缀会让本守卫与 GT-7 规格同时失配
if grep -qE 'PREFIX\s*=\s*"helloai/"' "$BRANCH_NAMING" 2>/dev/null; then
  ok 'BranchNaming.PREFIX = "helloai/"（与 GT-7 规格一致）'
else
  bad 'BranchNaming.PREFIX 不再是 "helloai/" —— 规格与实现失配，须同批改守卫'
fi

# ── 从源码抽出规则（不另写一份，避免守卫与被守对象各写一份后分叉）──────────
NAME_RE_RAW="$(sed -nE 's/.*Pattern\.compile\("([^"]+)"\).*/\1/p' "$BRANCH_NAMING" | head -1)"
if [ -z "$NAME_RE_RAW" ]; then
  bad "未能从 BranchNaming 抽出正则字面量——提取形态失配，后续行为断言无从谈起"
  printf '\n[verify-git-ref-naming] FAIL=%s PASS=%s\n' "$FAIL" "$PASS"
  exit 1
fi
# Java 的 `(?:` 非捕获组在 POSIX ERE 里不存在；语义等价地换成 `(`。
# 这不是「改写规则」：捕获与非捕获只影响分组取值，不影响匹配集合——
# 本守卫只判「整串匹配与否」，故等价。若有人换成 `\d` 这类 PCRE 专属写法，
# 下面的行为断言会立刻变红（POSIX ERE 里 `\d` 是字面量 d），这正是要的。
NAME_RE_POSIX="${NAME_RE_RAW//(?:/(}" 
info "从源码抽出规则：${NAME_RE_RAW}"
info "POSIX ERE 等价形态：${NAME_RE_POSIX}"

# 规格字面量（GT-7 原文，逐字保留；改动须同批改用例与实现）
SPEC_RE='^helloai/t[0-9]+(-s[0-9]+-a[0-9]+)?$'

# ── 语料：正例必须全过、反例必须全拒 ────────────────────────────
# 正例（字符形态合法；`-s0` 是**合法字符形态**——语义下限「attempt 从 1 起」在
# BranchNaming.executor 构造处收口，正则只回答形态，两处刻意不同）
POSITIVE_CASES="helloai/t1
helloai/t123
helloai/t999999
helloai/t1-s2-a1
helloai/t7-s1-a1
helloai/t7-s12-a34
helloai/t1-s0-a0"

# 反例（含计划点名的反证 helloai/t1/sub）
#
# ★语料必须覆盖**每一种放宽方向**，否则守卫的绿灯没有区分力（实测教训）：
#   第一版只有 `helloai/t1/sub` 这种**字母**嵌套，把实现改成允许**数字**嵌套
#   `^helloai/t([0-9]+)(?:/([0-9]+))?...$`（同样非法，同样会被 GT-7 拒绝）后，
#   守卫**仍然全绿**——因为语料里没有一条能落进那条放宽的口子。
#   故这里按「放宽维度」而非「举几个例子」来组织：
#     D/F 冲突 → 字母嵌套 / 数字嵌套 / 多段嵌套 / 尾斜杠
#     缺段或多段 → -s 无 -a / -a 无 -s / 多一段 / 缺数字
#     字符集   → `#` / 空格 / `.` / 字母 / `@{`
#     前缀     → 无 helloai / 主干
NEGATIVE_CASES='helloai/t1/sub
helloai/t1/2
helloai/t1/2/3
helloai/t1-s2-a1/extra
helloai/t1/s2/a1
helloai/t1-s2
helloai/t1-a1
helloai/t1-a
helloai/t
helloai/
helloai/t1-s2-a1-extra
helloai/t1#s2#a1
helloai/t1 s2 a1
helloai/t1-sx-a1
helloai/t1.t2
helloai/t1@{s2
t1
master
helloai'

# 跑语料的函数：不符预期的条目逐条打到 **stderr**，stdout 只回一个数字（不符条数）。
#
# ★诊断必须走 stderr：本函数在管道右侧执行（subshell），stdout 是它的全部返回值。
#   把「某某被接受」混进 stdout，调用方的 `[ -ne 0 ]` 会拿到多行文本并报
#   `integer expected` —— 而更糟的形态是数字恰好被解析成 0，反证断言就此静默通过。
#   （第一版正是这样写错，被自己打红才发现的。）
#
# 用 [[ =~ ]] 而非 `| grep -q`：后者在 pipefail 下会因 SIGPIPE 偶发假红
# （check-shell-portability.sh 的 P3 就是治这个）。
run_corpus() {
  local rule="$1" mode="$2" mismatched=0 case_name
  while IFS= read -r case_name; do
    [ -n "$case_name" ] || continue
    if [[ "$case_name" =~ $rule ]]; then
      if [ "$mode" = "reject" ]; then
        printf '        反例竟被接受：%s\n' "$case_name" >&2
        mismatched=$((mismatched + 1))
      fi
    else
      if [ "$mode" = "accept" ]; then
        printf '        正例竟被拒绝：%s\n' "$case_name" >&2
        mismatched=$((mismatched + 1))
      fi
    fi
  done
  printf '%s' "$mismatched"
}

printf '\n-- 断言 ③：行为与规格一致（正例全过 / 反例全拒）--\n'
pos_bad="$(printf '%s' "$POSITIVE_CASES" | run_corpus "$NAME_RE_POSIX" accept)"
neg_bad="$(printf '%s' "$NEGATIVE_CASES" | run_corpus "$NAME_RE_POSIX" reject)"
pos_count="$(printf '%s\n' "$POSITIVE_CASES" | grep -c . || true)"
neg_count="$(printf '%s\n' "$NEGATIVE_CASES" | grep -c . || true)"

if [ "$pos_count" -eq 0 ] || [ "$neg_count" -eq 0 ]; then
  bad "语料为空（正例=${pos_count} / 反例=${neg_count}）——零条目语料恒绿，是本守卫最危险的失效形态"
elif [ "$pos_bad" -eq 0 ] && [ "$neg_bad" -eq 0 ]; then
  ok "语料 ${pos_count} 正例全过 + ${neg_count} 反例全拒（含嵌套 helloai/t1/sub）"
else
  [ "$pos_bad" -ne 0 ] && bad "${pos_bad} 条正例被源码规则拒绝（规则比规格严，合法分支建不出来）"
  [ "$neg_bad" -ne 0 ] && bad "${neg_bad} 条反例被源码规则接受（规则比规格松，非法分支能建出来）"
fi

# ── 断言 ④：规格与实现对同一批名字给出同一答案 ──────────────────
# ★这里**刻意不做「字符串逐字相等」**：源码正则有捕获组（`parse` 要取出 taskId /
#   subTaskId / attempt），规格表达的是「匹配集合」，两者写成同一个字符串是不可能的，
#   也不是目的。真正要保证的是两件不同的事，分开断言：
#   ④a 规格字面量在**计划文档**里逐字存在（否则下一个人照文档写会与实现分歧）；
#   ④b 规格正则与实现正则在**语料上判定一致**（语义等价；实现被改动时立刻能看出来）。
printf '\n-- 断言 ④：规格与实现等价（文档同源 + 语料上判定一致）--\n'

PLAN_DOC="$REPO_ROOT/doc/plan/HelloAI git 能力集成实施计划（2026-11-24）.md"
if [ ! -f "$PLAN_DOC" ]; then
  bad "缺少规格来源文档：${PLAN_DOC#"$REPO_ROOT"/}"
elif grep -qF '^helloai/t[0-9]+(?:-s[0-9]+-a[0-9]+)?$' "$PLAN_DOC"; then
  ok "GT-7 计划文档中存在规格字面量（文档与实现同源，改动须同批）"
else
  bad "GT-7 计划文档中找不到规格字面量 ^helloai/t[0-9]+(?:-s[0-9]+-a[0-9]+)?\$ —— 规格被改散或挪走，实现失去了可核对的出处"
fi

# 语料上逐条比对：规格说 yes 实现必须也 yes，反之亦然。
# 任一条分歧都说明「文档里的规则」与「代码里的规则」已经不是同一个东西。
spec_vs_impl_diff=0
while IFS= read -r case_name; do
  [ -n "$case_name" ] || continue
  spec_yes=0; impl_yes=0
  [[ "$case_name" =~ $SPEC_RE ]] && spec_yes=1
  [[ "$case_name" =~ $NAME_RE_POSIX ]] && impl_yes=1
  if [ "$spec_yes" -ne "$impl_yes" ]; then
    printf '        规格与实现判定分歧：%s（规格=%s / 实现=%s）\n' \
      "$case_name" "$spec_yes" "$impl_yes" >&2
    spec_vs_impl_diff=$((spec_vs_impl_diff + 1))
  fi
done <<< "$(printf '%s\n%s\n' "$POSITIVE_CASES" "$NEGATIVE_CASES")"

if [ "$spec_vs_impl_diff" -eq 0 ]; then
  ok "规格正则与实现正则在全部 $((pos_count + neg_count)) 条语料上判定一致"
else
  bad "${spec_vs_impl_diff} 条语料上规格与实现判定分歧——文档里的规则已不是代码里的规则"
fi

# ── 断言 ⑤：校验器自检（反证）───────────────────────────────────
# 故意把规则放宽成 `^helloai/t.*$`（会接受 helloai/t1/sub、helloai/t1#s2 等），
# 断言反例语料**必须**能把它打红。若这条也「通过」，说明语料没有区分力，
# 那么断言 ③ 的绿灯毫无意义（规则与语料同时写错时仍然全绿 = 判据 32）。
printf '\n-- 断言 ⑤：校验器自检（放宽规则必须被语料打红）--\n'
LOOSE_RE='^helloai/t.*$'
loose_bad="$(printf '%s' "$NEGATIVE_CASES" | run_corpus "$LOOSE_RE" reject)"
if [ "$loose_bad" -gt 0 ]; then
  ok "反证成立：放宽规则 ${LOOSE_RE} 被 ${loose_bad} 条反例打红（语料有区分力）"
else
  bad "反证失败：放宽规则 ${LOOSE_RE} 竟也全拒反例——语料无区分力，断言 ③ 的绿灯不可信"
fi

printf '\n== 汇总 ==\n'
if [ "$FAIL" -eq 0 ]; then
  printf '[verify-git-ref-naming] 全部通过（PASS=%s）\n' "$PASS"
  exit 0
else
  printf '[verify-git-ref-naming] FAIL=%s / PASS=%s\n' "$FAIL" "$PASS"
  exit 1
fi