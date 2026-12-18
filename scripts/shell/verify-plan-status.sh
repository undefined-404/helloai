#!/usr/bin/env bash
# ============================================================
# 计划文档「逐项完成状态」守卫（增量式）
#
# 目的：让 plan/ 里的任务条目能被人与 AI agent 直接扫描出「还差哪些」，
#       与《差距表》§1 矩阵的状态列同一套九态口径。
#
# 两种承载形态都支持：
#   表格式   | PC-1 | 借什么 | ... | 状态 | 剩余动作 |
#   章节式   ### ATT-1 ... 紧跟一行  > **状态**：已完成 ｜ **剩余动作**：—
#
# 增量策略：只校验「已改造白名单」内的文件——存量计划未补状态列时不报红，
#           改造一份纳入一份，避免一次性全量阻断。
#
# 判据：
#   ① 状态值 ∈ 九态（待开始/设计中/实现中/验证中/已完成/部分完成/阻塞/暂缓/明确不做）
#   ② 状态 = 已完成 ⇒ 剩余动作必须是「—」
#   ③ 状态 ≠ 已完成 ⇒ 剩余动作不得为空、不得为「—」
# ============================================================
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
PLAN_DIR="$ROOT/doc/plan"

# 已改造白名单（新增一份改造完成就追加一行）
FILES=(
  "HelloAI Paperclip 借鉴落地计划（2026-10-21）.md"
  "HelloAI 需求对话附件实施计划（2026-10-22）.md"
  "HelloAI 任务拆解领域无关化实施计划（2026-10-24）.md"
  "HelloAI 技能执行面接入实施计划（2026-10-26）.md"
  "HelloAI 个人助理工作台实施计划（2026-11-02）.md"
  "HelloAI 核验双域改造实施计划（2026-11-04）.md"
  "HelloAI 借鉴落地实施计划.md"
  "HelloAI 站内消息与置顶公告实施计划（2026-11-15）.md"
  "HelloAI MA-1 执行结果结构化契约实施计划（2026-11-18）.md"
  "HelloAI MA-4 交付物登记闸实施计划（2026-11-19）.md"
  "HelloAI MA-5 工具面按需加载实施计划（2026-11-19）.md"
  "HelloAI MA-8 安全扫描只记不拦实施计划（2026-11-20）.md"
  "HelloAI MA-10 执行链超时治理实施计划（2026-11-20）.md"
  "HelloAI git 能力集成实施计划（2026-11-24）.md"
  "HelloAI 项目级工作区与串行交付实施计划（2026-12-13）.md"
  "HelloAI 任务约束类型化试点实施计划（2026-11-23）.md"
  "HelloAI 拆解并发 fencing 实施计划（2026-11-26）.md"
  "HelloAI superpowers 规划链借鉴落地实施计划（2026-12-02）.md"
  "HelloAI 平台 API Key 额度记账实施计划（2026-12-10）.md"
  "HelloAI 工作台云项目上下文施工单草案（2026-12-15）.md"
  "HelloAI 需求转任务实施计划（2026-12-16）.md"
  "HelloAI 交付可视化与执行可靠性修复实施计划（2026-12-17）.md"
  "HelloAI 安全与可靠性整改实施计划（2026-12-18）.md"
)

# Windows 的 Store 存根 `python3` 存在但不可用（rc≠0、无输出），先验证再采用。
_py_ok() { [ -n "$1" ] && [ "$("$1" -I -c 'print(1)' 2>/dev/null)" = "1" ]; }
PY=""
for c in python3 python py; do
  if command -v "$c" >/dev/null 2>&1 && _py_ok "$(command -v "$c")"; then PY="$c"; break; fi
done
if [ -z "$PY" ]; then
  echo "[verify-plan-status] 跳过：未找到 python"
  exit 0
fi

printf '== 计划文档逐项状态守卫 ==\n'
for f in "${FILES[@]}"; do
  if [ ! -f "$PLAN_DIR/$f" ]; then
    printf '  [SKIP] %s（白名单文件不存在）\n' "$f"
    continue
  fi
  out=$("$PY" -I - "$PLAN_DIR/$f" <<'PY'
import io, re, sys
sys.stdout.reconfigure(encoding="utf-8", errors="replace")
S = ["待开始","设计中","实现中","验证中","已完成","部分完成","阻塞","暂缓","明确不做"]
# 号段两段式：`X-\d+`（连字符**必选**）+ 独立的 `L\d+`。
#
# `CT`（任务约束类型化试点）2026-11-26 扩入第一段；`SP`（superpowers 规划链借鉴落地）2026-12-02 扩入；
# `CR`（对话链路收敛）2026-12-02 扩入；`LP`（Provider 模型标准化）/`AC`（API Key 额度记账）2026-12-10 扩入；
# `PK`（平台 Key 单行覆盖轮换）2026-12-12 扩入。
#
# ★`L\d+` 为什么单独一段、且不能靠把连字符写成可选来解决：一旦写成 `S-?\d+`，
# 「任务拆解领域无关化」计划里规划期的单章号 `S2`/`S3`/`S4`（讲的是 CODE_STYLE 章节，
# 不是任务编号）会被当成 S 号段任务行解析，末两列按状态读必然误判——本轮实测立即红三行。
# 连字符是号段身份的一部分：任务编号恒带 `-`，章节号恒不带。`L1`~`L4`（拆解并发 fencing
# 的分层号）是唯一无连字符的**真任务编号**，故单列一条分支精确匹配 `L` + 数字。
# `A\d+`（2026-12-15 扩入）仅用于 `HelloAI 工作台云项目上下文施工单草案（2026-12-15）.md` 的
# 施工单内部子项 `A1`~`A7`；该施工单是 `GT-14-F2` 补强的内部施工序，不进入差距表号段。
# `RT`（2026-12-16 扩入）用于 `HelloAI 需求转任务实施计划（2026-12-16）.md` 的 `RT-1`~`RT-10`；
# `FIX`（2026-12-17 扩入）用于 `HelloAI 交付可视化与执行可靠性修复实施计划（2026-12-17）.md` 的 `FIX-1`~`FIX-10`；
# 带连字符、非可选，避免把正文中的 `RT` 文本/章节误读成任务行。
# 扩入前已全量 grep 19 份在册计划：无 `^#{2,4} A\d+` 标题冲突。
ID = re.compile(r"^\| [*`]{0,2}((?:SKX|MSG|SL|RV|SR|PA|PC|S|W|ATT|TD|REF|M|MA\d+|GT|DU|Q|VU|CT|SP|CR|LP|AC|PK|RT|FIX|HRD)-\d+|L\d+)[^|]*\|")
SEC = re.compile(r"^#{2,4} [*`]{0,2}((?:SKX|MSG|SL|RV|SR|PA|PC|S|W|ATT|TD|MA\d+|GT|DU|Q|VU|CT|SP|CR|LP|AC|PK|RT|FIX|HRD)-\d+|L\d+|A\d+)")
ls = io.open(sys.argv[1], encoding="utf-8").read().split("\n")
bad, checked = [], 0
header = None
for i, l in enumerate(ls):
    if l.startswith("|"):
        if header is None:
            header = l
    else:
        header = None
    m = ID.match(l)
    if m:
        # 只有「状态 + 剩余动作」表头下的行才按状态行解析；
        # 其它 REF/PC 表格是设计明细，最后两列不是状态，不能误判。
        if header is None or "状态" not in header or "剩余动作" not in header:
            continue
        c = [x.strip() for x in l.split("|")]
        if c and c[-1] == "":
            c = c[:-1]          # 行尾 "|" 会切出一个空段，去掉后再取末两列
        if len(c) < 4:
            continue
        st, act = c[-2], c[-1]
        checked += 1
        if st not in S:
            bad.append("L%d(%s 状态=%r)" % (i+1, m.group(1), st)); continue
        if st == "已完成" and act != "—":
            bad.append("L%d(%s 已完成但剩余动作=%r)" % (i+1, m.group(1), act))
        if st != "已完成" and (not act or act == "—"):
            bad.append("L%d(%s %s 但剩余动作为空)" % (i+1, m.group(1), st))
        continue
    m = SEC.match(l)
    if m:
        checked += 1
        win = "\n".join(ls[i+1:i+6])
        if "**状态**" not in win:
            bad.append("L%d(%s 缺 `> **状态**：` 行)" % (i+1, m.group(1))); continue
        line = [x for x in ls[i+1:i+6] if "**状态**" in x][0]
        # 只解析「状态」段（到 ｜ 为止）与「剩余动作」段，避免剩余动作里的描述文字
        # （如「已完成 V122 迁移」）被误当成状态值——这是解析缺陷，不是文档缺陷。
        state_seg = line.split("**状态**：", 1)[-1].split("｜")[0] if "**状态**：" in line else line
        act_seg = line.split("**剩余动作**：", 1)[-1] if "**剩余动作**：" in line else ""
        hits = [w for w in S if w in state_seg]
        if not hits:
            bad.append("L%d(%s 状态值不在九态内)" % (i+1, m.group(1))); continue
        act_blank = act_seg.strip() in ("", "—")
        if "已完成" in hits and act_seg.strip() != "—":
            bad.append("L%d(%s 已完成但剩余动作非「—」)" % (i+1, m.group(1)))
        if "已完成" not in hits and act_blank:
            bad.append("L%d(%s 非已完成但剩余动作为「—」或空)" % (i+1, m.group(1)))
if checked == 0:
    bad.append("解析出 0 个任务条目（零条目假绿；检查编号是否已登记进本脚本 ID/SEC 正则）")
print("%d|%s" % (checked, " ".join(bad[:10])))
PY
)
  pyrc=$?
  # 解析器零输出 / 非零退出时必须报红：python3 被 Microsoft Store 存根接管（退出码 49、
  # 无 stdout）时，原逻辑会因 out="" 而误判为「状态齐备」——守卫 fail-open，比不跑更危险。
  if [ "$pyrc" -ne 0 ] || [ -z "$out" ]; then
    printf '  [FAIL] %s：解析器未产出结论（python 退出码 %s；检查 python3 是否可用）\n' "${f:0:34}" "$pyrc"
    FAILED=1
    continue
  fi
  n=${out%%|*}
  msg=${out#*|}
  if [ -z "$msg" ]; then
    printf '  [ OK ] %s：%s 个条目状态齐备\n' "${f:0:34}" "$n"
  else
    printf '  [FAIL] %s：%s\n' "${f:0:34}" "$msg"
    FAILED=1
  fi
done

printf '\n'
if [ "${FAILED:-0}" = "0" ]; then
  printf '[verify-plan-status] ✅ 全部通过（在册 %s 份）\n' "${#FILES[@]}"
  exit 0
else
  printf '[verify-plan-status] ❌ 存在未达标文件\n'
  exit 1
fi
