#!/usr/bin/env bash
# ============================================================
# 前端无引用检查（HRD-11）
#
# 目的：抓「组件/模块已经没有任何 import 引用」的孤文件，避免死代码继续
#       堆积（历史样例：LoginCharacters.vue 长期无人引用却留在仓库）。
#
# 判据：
#   - src/components/**/*.vue、src/composables/**/*.ts、src/utils/**/*.ts：
#     必须至少被一个 .vue/.ts/.sh（排除自身）以 import / import() 提及；
#   - src/views/**/*.vue 不计入：全部由 src/router/views.ts 的
#     import.meta.glob('/src/views/**/*.vue') 统一懒加载（路由可达）。
#
# 只做「无引用」硬失败，不校验导出符号是否被使用（代价高、误报多）。
# 用法：bash scripts/ci/check-ui-orphans.sh
# ============================================================
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
UI="$ROOT/helloai-ui"

if [ ! -d "$UI/src" ]; then
  printf '[ui-orphans] 找不到前端目录: %s\n' "$UI/src"
  exit 1
fi

# 以 helloai-ui 为工作目录：下面 python 收到相对路径 "."（Windows 原生 python 认不得 MSYS /mnt/... 路径）
cd "$UI" || exit 1

# 解析可用 python 解释器（三平台标准件；Git Bash 的 python3 可能是微软商店桩程序，逐个实测）
probe_python() {
  printf 'print("ui-orphans-probe")\n' | "$1" - 2>/dev/null | tr -d '\r'
}
PY=""
for CANDIDATE in "$(command -v python3 2>/dev/null)" "$(command -v python 2>/dev/null)"; do
  if [ -n "$CANDIDATE" ] && [ "$(probe_python "$CANDIDATE")" = "ui-orphans-probe" ]; then
    PY="$CANDIDATE"
    break
  fi
done
if [ -z "$PY" ]; then
  printf '[ui-orphans] FAIL: 未找到可用的 python3 / python（命中桩程序或全部无输出）\n' >&2
  exit 69
fi

# 传相对路径 "."：Windows 原生 python 认不得 MSYS 的 /e/... 绝对路径
"$PY" - . <<'PY'
import os
import re
import sys

ui = sys.argv[1]
src = os.path.join(ui, 'src')
SCAN_EXTS = ('.vue', '.ts')
ALL_EXTS = SCAN_EXTS + ('.sh',)


def rel(p):
    return os.path.relpath(p, ui).replace('\\', '/')


all_files = []
for base, _dirs, files in os.walk(src):
    for f in files:
        if f.endswith(ALL_EXTS):
            all_files.append(os.path.join(base, f))

sources = {}
for p in all_files:
    try:
        with open(p, 'r', encoding='utf-8') as fh:
            sources[p] = fh.read()
    except Exception:
        sources[p] = ''

orphans = []
checked = 0
for p in sorted(all_files):
    if not p.endswith(SCAN_EXTS):
        continue
    r = rel(p)
    if not (r.startswith('src/components/') or r.startswith('src/composables/')
            or r.startswith('src/utils/')):
        continue
    checked += 1
    stem = os.path.basename(p).rsplit('.', 1)[0]
    # import ... from '.../Stem(.vue|.ts)?' 或 import('.../Stem(.vue|.ts)?')
    pat = re.compile(
        r"(?:from\s+|import\s*\(\s*)['\"][^'\"]*?/" + re.escape(stem) + r"(?:\.vue|\.ts)?['\"]")
    found = any(other != p and pat.search(text) for other, text in sources.items())
    if not found:
        orphans.append(r)

if orphans:
    for r in orphans:
        print('  [ORPHAN] %s' % r)
    print('[ui-orphans] FAIL: %d 个无引用文件（已检查 %d 个组件/composable/util）'
          % (len(orphans), checked))
    sys.exit(1)

print('[ui-orphans] ✅ 全部通过（检查 %d 个组件/composable/util；views 由路由 glob 覆盖）'
      % checked)
PY
