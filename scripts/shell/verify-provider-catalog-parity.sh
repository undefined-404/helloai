#!/usr/bin/env bash
# ============================================================
# verify-provider-catalog-parity.sh —— M-2③ 内置供应商注册信息一致性守卫
# ------------------------------------------------------------
# 目标：防「内置供应商的默认模型 / 端点 / 协议」在多处载体之间漂移
#       （D-a~D-e 陈旧值 ⇒ 密钥验证 404 / Agent 注册被拒 的复发根因）。
#
# 校验源（LP-6 起，唯一 Fact 源 = provider-preset.json）：
#   单源  provider-preset.json（provider 协议 / baseUrl / defaultModel / catalogId / seeded / discoverable）
#   镜像  helloai-ui/src/views/settings/providerCatalog.ts（仅展示元数据 + 同协议规范信息）
#   真值  llm_provider_model.is_default=1（迁移 V49 + V61 + V101 + V108 + V109 + V155 订正）
#   Java  已删 FALLBACK_MODELS / DeepSeek CONST/DEFAULT_MODEL；deepseek 特判已删（走 OPENAI_COMPATIBLE）
#
# 覆盖完整性（★防「新增预置静默不受保护」）：
#   从 provider-preset.json 反解全部 providerCode，凡既不在「有种子集」、也不在
#   「显式无种子白名单」、也不在「发现驱动型白名单」⇒ 判 FAIL。
#   全部预置（含无种子项）另做三个结构性检查：协议枚举合法 / baseUrl 不带 /v1（D-b 类） /
#   catalogId 非空（M-2② 新增维度——models.dev 目录 id 是 defaultModel 的归属锚点）。
#   M-3（V109）后：9 个内置预置全部有种子（NO_SEED 清空）；yml 段仅遗留 4 家保留，
#   故 yml 比对按「有段才比」进行，另加反向检查「yml 段必须 ∈ SEEDED」。
#   LP-6：新增小米 MiMo 属「发现驱动型」预置（seeded=false，无迁移种子，模型经
#   LP-7 填 key → 发现下拉 → 勾选导入落库），故归入 DISCOVERY_DRIVEN，不要求有迁移种子。
#
# 用法：
#   bash scripts/shell/verify-provider-catalog-parity.sh                   # EXIT=0 全部一致
#   bash scripts/shell/verify-provider-catalog-parity.sh --inject-deviation  # 反证①：篡改期望 ⇒ EXIT≠0
#   bash scripts/shell/verify-provider-catalog-parity.sh --inject-catalog    # 反证②：篡改镜像 ⇒ EXIT≠0
#   bash scripts/shell/verify-provider-catalog-parity.sh --inject-missing-catalog-id  # 反证③：抹 catalogId ⇒ EXIT≠0
#
# 【实现约定】**bash 3.2 兼容**（macOS 自带 bash；本仓门禁 3 的真实运行环境之一）：
#   禁用 `declare -A` 等 bash 4+ 语法 —— 该形态在 `set -u` 下会「中止脚本却 EXIT=0」，
#   把「未执行任何断言」伪装成通过（静默假绿）。详见下方真值锚点段注释与
#   `scripts/ci/check-shell-portability.sh`（机械守卫）。
#   **另**：变量插值后紧跟全角标点时一律写 `${VAR}`（`$VAR（` 在 bash 3.2 + UTF-8 locale
#   下会把多字节字符首字节并入变量名 ⇒ 同上「中止却 EXIT=0」），同一守卫覆盖。
# ============================================================
set -uo pipefail
export LANG=zh_CN.UTF-8
export LC_ALL=zh_CN.UTF-8

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
CATALOG="$ROOT/helloai-ui/src/views/settings/providerCatalog.ts"
PRESET="$ROOT/helloai-core/src/main/resources/provider-preset.json"
YML="$ROOT/helloai-start/src/main/resources/application.yml"

# ---------- 真值锚点（唯一事实来源 = llm_provider_model.is_default=1）----------
#   - deepseek : V49:66-73 + V101（'deepseek-chat' → deepseek-v4-flash）
#                + V155（对齐官方《模型细节》文档：'deepseek-v4-flash' 为废弃别名 → deepseek-flash）
#   - moonshot : V49:79-90 + V61（moonshot-v1-*/kimi-k2.5 下线 → kimi-k3）
#   - minimax  : V49:108-116 + V108（M2.5/M2.7 全系列即将下线 → MiniMax-M3）
#   - dashscope: V49:94-104 + V101（'qwen-plus' 目录已无 → qwen3.7-plus）
#   - openai / anthropic / xai / mistral / groq : V109（M-3 目录种子，补 llm_provider 行 + 模型清单）
SEEDED=(deepseek moonshot minimax dashscope openai anthropic xai mistral groq)

# 「无迁移种子」白名单：**M-3（V109）落地后已清空** —— 9 个内置预置全部有种子。
NO_SEED=()

# 「发现驱动型」预置：seeded=false，无迁移种子，模型经「填 key → 发现下拉 → 勾选导入」落库。
# LP-6 仅小米 MiMo（xiaomi）。新增此类预置须在此登记，否则被覆盖完整性判 FAIL。
DISCOVERY_DRIVEN=(xiaomi)

# ---------- bash 3 兼容：真值表与集合判定**不得用关联数组** ----------
SEED_DEFAULT_OVERRIDE_KEY=""
SEED_DEFAULT_OVERRIDE_VAL=""

# 「期望 defaultModel」的唯一取值入口（含反证覆盖，语义与原 `SEED_DEFAULT[$code]` 一致）
expected_default() {
  if [ -n "$SEED_DEFAULT_OVERRIDE_KEY" ] && [ "$1" = "$SEED_DEFAULT_OVERRIDE_KEY" ]; then
    printf '%s\n' "$SEED_DEFAULT_OVERRIDE_VAL"
    return 0
  fi
  case "$1" in
    deepseek)  printf '%s\n' 'deepseek-flash' ;;
    moonshot)  printf '%s\n' 'kimi-k3' ;;
    minimax)   printf '%s\n' 'MiniMax-M3' ;;
    dashscope) printf '%s\n' 'qwen3.7-plus' ;;
    openai)    printf '%s\n' 'gpt-4o' ;;
    anthropic) printf '%s\n' 'claude-sonnet-4-5' ;;
    xai)       printf '%s\n' 'grok-4.7' ;;
    mistral)   printf '%s\n' 'mistral-large-latest' ;;
    groq)      printf '%s\n' 'llama-3.3-70b-versatile' ;;
    *) return 1 ;;
  esac
}

in_list() {
  local needle="$1"
  shift
  local item
  for item in ${1+"$@"}; do
    [ "$item" = "$needle" ] && return 0
  done
  return 1
}
is_seeded()          { in_list "$1" ${SEEDED[@]+"${SEEDED[@]}"}; }
is_no_seed()         { in_list "$1" ${NO_SEED[@]+"${NO_SEED[@]}"}; }
is_discovery_driven() { in_list "$1" ${DISCOVERY_DRIVEN[@]+"${DISCOVERY_DRIVEN[@]}"}; }
is_covered() { is_seeded "$1" || is_no_seed "$1" || is_discovery_driven "$1"; }

# ---------- 反证开关 ----------
INJECT_MODE="${1:-}"
TMP_CATALOG=""
TMP_PRESET=""
cleanup() {
  [[ -n "$TMP_CATALOG" && -f "$TMP_CATALOG" ]] && rm -f "$TMP_CATALOG"
  [[ -n "$TMP_PRESET" && -f "$TMP_PRESET" ]] && rm -f "$TMP_PRESET"
  return 0
}
trap cleanup EXIT
if [[ "$INJECT_MODE" == "--inject-deviation" ]]; then
  # 反证①：篡改「期望值」⇒ 有种子比对链必须报失配
  SEED_DEFAULT_OVERRIDE_KEY="deepseek"
  SEED_DEFAULT_OVERRIDE_VAL="__injected_deviation__"
elif [[ "$INJECT_MODE" == "--inject-catalog" ]]; then
  # 反证②：篡改「前端镜像源」（临时副本）⇒ 镜像比对（ts ≠ preset）必须报失配
  # 副本落 $ROOT/tmp（.gitignore 已忽略）。★不用 mktemp：本机 TMPDIR 是 Windows 绝对路径，
  # 沙箱 safe-delete 会对「盘符前缀」拒删 ⇒ 残留。仓内相对路径可正常清理。
  mkdir -p "$ROOT/tmp"
  TMP_CATALOG="$ROOT/tmp/.provider-catalog-inject.ts"
  sed "s#baseUrl: 'https://api.openai.com'#baseUrl: 'https://api.openai.com/v1'#" "$CATALOG" > "$TMP_CATALOG"
  CATALOG="$TMP_CATALOG"
elif [[ "$INJECT_MODE" == "--inject-missing-catalog-id" ]]; then
  # 反证③：抹掉**单源 preset** 某条的 catalogId ⇒ 检查 6（M-2②）必须报失配
  mkdir -p "$ROOT/tmp"
  TMP_PRESET="$ROOT/tmp/.provider-preset-inject-cid.json"
  sed '/"catalogId"[[:space:]]*:[[:space:]]*"deepseek",/d' "$PRESET" > "$TMP_PRESET"
  PRESET="$TMP_PRESET"
fi

FAILS=0

# ---------- 取值器 ----------
# 前端预置：providerCode:'x' 块内 <field>:'val'
front_field() {
  local code="$1" field="$2"
  awk -v code="$code" -v field="$field" -F"'" '
    /providerCode:/ && $2 == code { found = 1 }
    found && $0 ~ "^[[:space:]]*" field ":" { print $2; exit }
  ' "$CATALOG"
}

# 目录全部 providerCode（前端 ts；断言与「覆盖集」同源）
catalog_codes() {
  grep -oE "providerCode: *'[a-z0-9-]+'" "$CATALOG" | sed -E "s/.*'([a-z0-9-]+)'.*/\1/"
}
CATALOG_CODES="$(catalog_codes)"

# provider-preset.json 单源：按 providerCode 取字段（字符串 / 布尔通用）
#   「providerCode」行：取冒号后的值判 in_block；再对后续行按「field: value」取值。
#   ★不 match 首个引号串：那会抓到 "providerCode" 自身而不是 code 值。
preset_field() {
  local code="$1" field="$2"
  awk -v code="$code" -v field="$field" '
    /"providerCode"[[:space:]]*:[[:space:]]*/ {
      in_block = 0
      line = $0
      if (match(line, /"providerCode"[[:space:]]*:[[:space:]]*"[^"]*"/)) {
        seg = substr(line, RSTART, RLENGTH)
        # 取冒号后引号里的 code 值，而不是第一个引号串 "providerCode"
        sub(/^"[^"]*":[[:space:]]*"/, "", seg)
        sub(/".*$/, "", seg)
        if (seg == code) { in_block = 1 }
      }
      next
    }
    in_block && match($0, "[[:space:]]*\"" field "\"[[:space:]]*:[[:space:]]*") {
      rest = substr($0, RSTART + RLENGTH)
      gsub(/^[[:space:]]*"?/, "", rest)
      gsub(/"?[[:space:]]*,?[[:space:]]*$/, "", rest)
      print rest
      exit
    }
  ' "$PRESET"
}

# preset 全部 providerCode
preset_codes() {
  grep -oE '"providerCode" *: *"[^"]+"' "$PRESET" | sed -E 's/.*"([^"]+)".*/\1/'
}
PRESET_CODES="$(preset_codes)"

# yml：helloai.providers.<code>.default-model（${ENV:fallback} → fallback）
yml_default() {
  local code="$1"
  awk -v code="$code" '
    $1 == code ":" { inblock = 1; next }
    inblock && /default-model:/ { print; exit }
  ' "$YML" | sed -n 's/.*default-model:[[:space:]]*${[A-Z_]*:\([^}]*\)}.*/\1/p'
}

yml_has_block() {
  local code="$1"
  awk -v code="$code" '
    /^  providers:/ { inb = 1; next }
    inb && /^  [a-z]/ { exit }
    inb && $0 ~ "^    " code ":" { found = 1; exit }
    END { exit !found }
  ' "$YML"
}

yml_provider_codes() {
  awk '
    /^  providers:/ { inb = 1; next }
    inb && /^  [a-z]/ { exit }
    inb && /^    [a-z0-9-]+:/ { sub(/^    /, ""); sub(/:.*/, ""); print }
  ' "$YML"
}

# ---------------------------------------------------------------------------
# ★ LP-6 单源化：唯一事实来源 = provider-preset.json。
#   前端 catalog.ts / application.yml 是「镜像载体」，按「有该字段才比」比对，
#   与 yml「有段才比」同策略；Java 已删 FALLBACK_MODELS（检查 3 不再比对它），
#   仅 DeepSeekProviderChatClientFactory.DEFAULT_MODEL（运行时末位兜底）仍须守卫（检查 5）。
# ---------------------------------------------------------------------------
in_preset() {
  local code="$1"
  [ "$(printf '%s\n' "$PRESET_CODES" | grep -cx "$code")" -ne 0 ]
}

# ---------- 检查 0：覆盖集合 ↔ preset.seeded 标志的一致性（防集合登记与 json 脱节）----------
# 全部 preset 预置：seeded:true ⇒ 必须有迁移种子（∈ SEEDED）；seeded:false ⇒ 必须显式
# 登记到 DISCOVERY_DRIVEN 或 NO_SEED（否则新增「无种子预置」静默不受保护）。
while read -r code; do
  [[ -z "$code" ]] && continue
  seeded="$(preset_field "$code" seeded)"
  if [[ "$seeded" == "true" ]]; then
    if ! is_seeded "$code"; then
      echo "[FAIL] preset '$code' seeded=true 但不在 SEEDED ⇒ 有种子集合与 json 脱节"
      FAILS=$((FAILS + 1))
    fi
  elif [[ "$seeded" == "false" ]]; then
    if ! is_discovery_driven "$code" && ! is_no_seed "$code"; then
      echo "[FAIL] preset '$code' seeded=false 但未登记到 DISCOVERY_DRIVEN / NO_SEED ⇒ 不受守卫"
      FAILS=$((FAILS + 1))
    fi
  else
    echo "[FAIL] preset '$code' seeded 取值异常（'$seeded'，应为 true/false）"
    FAILS=$((FAILS + 1))
  fi
done < <(preset_codes)
# 反向：SEEDED / DISCOVERY_DRIVEN 成员必须都存在于 preset 中，否则本案空转。
for code in "${SEEDED[@]}"; do
  if ! in_preset "$code"; then
    echo "[FAIL] 有种子 provider '$code' 不在 provider-preset.json ⇒ 本案空转，请同步"
    FAILS=$((FAILS + 1))
  fi
done
for code in "${DISCOVERY_DRIVEN[@]}"; do
  if ! in_preset "$code"; then
    echo "[FAIL] 发现驱动 provider '$code' 不在 provider-preset.json ⇒ 本案空转，请同步"
    FAILS=$((FAILS + 1))
  fi
done

# ---------- 检查 1：覆盖完整性（目录枚举 ↔ 守卫白名单）----------
covered=0
while read -r code; do
  [[ -z "$code" ]] && continue
  covered=$((covered + 1))
  if ! is_covered "$code"; then
    echo "[FAIL] 预置 '$code' 未纳入守卫：既无迁移种子，也不在 NO_SEED / DISCOVERY_DRIVEN 白名单"
    echo "        ⇒ 其 defaultModel 漂移不会被拦。请归入 SEEDED 或显式登记白名单。"
    FAILS=$((FAILS + 1))
  fi
done < <(catalog_codes)

# 反空转地板：目录解析为 0 条 ⇒ 上述「完整性」与下方结构性检查**恒真**（守卫存在 ≠ 守卫生效）
if [ "$covered" -eq 0 ]; then
  echo "[FAIL] 预置目录解析为 0 条 ⇒ 守卫空转（解析逻辑失配源码形态？）"
  FAILS=$((FAILS + 1))
fi

# 反向：有种子/发现驱动 provider 必须仍在 preset 中，否则本案空转（已在检查 0 反向兜底）。
# ★ ts 预置目录只要求「有种子」provider 全覆盖（它们必须在静态九宫格可见可编辑）；
#   「发现驱动」预置（LP-6 起 xiaomi）由后端 preset 端点渲染，LP-7 前不进 ts 目录，
#   故不进本条「必须在 ts 目录」检查（其完整性由检查 0 / 2 / 3d / 6 以 preset 为源兜底）。
# ★ 判据不得写成 `grep -qx`：`grep -q` 命中即退出 ⇒ 上游 `sed` 收 SIGPIPE（141），
#   `set -o pipefail` 下整条管道判**非零** ⇒ **间歇性假 FAIL**（2026-10-15 实测 270 判误 187 次）；
#   `grep -c` 读全部输入、不早退 ⇒ 0 次。
for code in "${SEEDED[@]}"; do
  if [ "$(printf '%s\n' "$CATALOG_CODES" | grep -cx "$code")" -eq 0 ]; then
    echo "[FAIL] 有种子 provider '$code' 已不在预置目录 ⇒ 本案空转，请同步"
    FAILS=$((FAILS + 1))
  fi
done

# ---------- 检查 2：全部预置的结构性约束（源=preset，覆盖 D-b 类，含无种子项）----------
# 结构性字段（protocolType / baseUrl / catalogId）以 preset 为唯一事实源；前端 catalog 若仍携带
# 同名字段则须与 preset 相等（镜像比对，防 ts 侧复制陈旧）。
while read -r code; do
  [[ -z "$code" ]] && continue
  proto="$(preset_field "$code" protocolType)"
  base="$(preset_field "$code" baseUrl)"
  ok=1
  if [[ "$proto" != "OPENAI_COMPATIBLE" && "$proto" != "ANTHROPIC_COMPATIBLE" ]]; then
    echo "[FAIL] $code preset protocolType='$proto' 不在工厂支持枚举（OPENAI_COMPATIBLE / ANTHROPIC_COMPATIBLE）"
    ok=0
  fi
  # OpenAI/Anthropic 兼容工厂会自动拼 /v1（application.yml:305 注「实际端点 {base-url}/v1/chat/completions」）
  if [[ "$base" == */v1 || "$base" == */v1/ ]]; then
    echo "[FAIL] $code preset baseUrl='$base' 自带 /v1 ⇒ 实际请求会拼成 /v1/v1/...（D-b）"
    ok=0
  fi
  if [[ -z "$base" || "$base" == "null" ]]; then
    echo "[FAIL] $code preset baseUrl 取值失败（preset 解析异常？）"
    ok=0
  fi
  # 前端镜像比对：catalog 仍携带对应字段时，值必须与预设一致
  fc_proto="$(front_field "$code" protocolType)"
  fc_base="$(front_field "$code" baseUrl)"
  if [[ -n "$fc_proto" && "$fc_proto" != "$proto" ]]; then
    echo "[FAIL] $code 前端 catalog protocolType='$fc_proto' ≠ preset '$proto' ⇒ 镜像陈旧"
    ok=0
  fi
  if [[ -n "$fc_base" && "$fc_base" != "$base" ]]; then
    echo "[FAIL] $code 前端 catalog baseUrl='$fc_base' ≠ preset '$base' ⇒ 镜像陈旧"
    ok=0
  fi
  [[ "$ok" == 1 ]] && echo "[ OK ] $code 结构一致 protocolType='$proto' baseUrl='$base'"
  [[ "$ok" == 0 ]] && FAILS=$((FAILS + 1))
done < <(preset_codes)

# ---------- 检查 3：有种子 provider 的一致性（源=preset，镜像=catalog/yml）----------
# 参与比对的载体按「该 provider 实际具备的」取：
#   ① 后端 preset（9 家全部，事实源）② 前端 catalog（仍携带字段才比）③ yml（仅遗留 4 家仍有段）
for code in "${SEEDED[@]}"; do
  expected="$(expected_default "$code")"
  pe="$(preset_field "$code" defaultModel)"
  fe="$(front_field "$code" defaultModel)"
  ym="$(yml_default "$code")"
  ok=1
  if [[ "$pe" != "$expected" ]]; then
    echo "[FAIL] $code preset defaultModel='$pe' ≠ 种子真值 '$expected'"
    ok=0
  fi
  if [[ -n "$fe" && "$fe" != "$pe" && "$fe" != "$expected" ]]; then
    echo "[FAIL] $code 前端 catalog defaultModel='$fe' ≠ preset '$pe'（种子 '$expected'）⇒ 镜像陈旧"
    ok=0
  fi
  if yml_has_block "$code" && [[ "$ym" != "$expected" ]]; then
    echo "[FAIL] $code application.yml default-model='$ym' ≠ 种子真值 '$expected'"
    ok=0
  fi
  yml_flag="$( yml_has_block "$code" && echo '含 yml 段' || echo '无 yml 段' )"
  [[ "$ok" == 1 ]] && echo "[ OK ] $code 一致 defaultModel='$expected'（${yml_flag}）"
  [[ "$ok" == 0 ]] && FAILS=$((FAILS + 1))
done

# ---------- 检查 3d：发现驱动 provider 的自洽性（xiaomi 等，无迁移种子）----------
for code in "${DISCOVERY_DRIVEN[@]}"; do
  pe="$(preset_field "$code" defaultModel)"
  fe="$(front_field "$code" defaultModel)"
  ok=1
  if [[ -z "$pe" || "$pe" == "null" ]]; then
    echo "[FAIL] ${code}（发现驱动）preset 缺 defaultModel ⇒ 填 key→发现下拉 的引导模型缺失"
    ok=0
  fi
  if [[ -n "$fe" && "$fe" != "$pe" ]]; then
    echo "[FAIL] $code 前端 catalog defaultModel='$fe' ≠ preset '$pe' ⇒ 镜像陈旧"
    ok=0
  fi
  [[ "$ok" == 1 ]] && echo "[ OK ] ${code}（发现驱动）默认模型 defaultModel='${pe}' 自洽"
  [[ "$ok" == 0 ]] && FAILS=$((FAILS + 1))
done

# ---------- 检查 3b：yml providers 段不得有「非 SEEDED」野段（反向）----------
# ★yml 是遗留载体（DB 驱动后不再新增段）⇒ 比对按「有段才比」。为避免该条件化
#   造成「yml 载体被整体删除却静默通过」，此处补一道整体缺失兜底（不硬编码条数）。
if [[ -z "$(yml_provider_codes)" ]]; then
  echo "[FAIL] application.yml 的 helloai.providers 段为空或解析失败 ⇒ yml 载体整体缺失，请核查"
  FAILS=$((FAILS + 1))
fi
while read -r code; do
  [[ -z "$code" ]] && continue
  if ! is_seeded "$code"; then
    echo "[FAIL] application.yml helloai.providers.$code 段不在 SEEDED ⇒ yml 与种子集脱节，请同步"
    FAILS=$((FAILS + 1))
  fi
done < <(yml_provider_codes)

# ---------- 检查 4：FALLBACK_MODELS 不得「复活」（LP-6 已删，防回退回归）----------
# LP-6 起 Java 兜底表删除（FALLBACK_MODELS 由 preset 单源替代）。若有人回退带出该常量，
# 会绕开 preset 单源 ⇒ 判 FAIL。命中判据用 `grep -c`（不早退），避免 SIGPIPE 间歇假 FAIL。
JAVA_VERIFY="$ROOT/helloai-core/src/main/java/com/helloai/core/agent/service/impl/LlmProviderKeyVerifyServiceImpl.java"
if [ "$(grep -c 'FALLBACK_MODELS *=' "$JAVA_VERIFY")" -ne 0 ]; then
  echo "[FAIL] LlmProviderKeyVerifyServiceImpl 出现 FALLBACK_MODELS ⇒ Java 兜底表复活，请改用 preset 单源"
  FAILS=$((FAILS + 1))
fi

# ---------- 检查 5：DeepSeek 运行时末位兜底（D-e）----------
# DeepSeekProviderChatClientFactory 仍存在（deepseek 走 OPENAI_COMPATIBLE 前的运行时兜底模型）；
# 该 DEFAULT_MODEL 与种子真值一致才不误导 chat 客户端。仅当工厂仍在时判（防文件移动后误伤）。
JAVA_DEEPSEEK="$ROOT/helloai-core/src/main/java/com/helloai/core/agent/chat/provider/DeepSeekProviderChatClientFactory.java"
if [ -f "$JAVA_DEEPSEEK" ]; then
  jdm="$(grep -oE 'DEFAULT_MODEL = "[^"]+"' "$JAVA_DEEPSEEK" | head -1 | sed -E 's/.*"([^"]+)".*/\1/')"
  deepseek_expected="$(expected_default deepseek)"
  if [[ "$jdm" != "$deepseek_expected" ]]; then
    echo "[FAIL] DeepSeek DEFAULT_MODEL='$jdm' ≠ 种子真值 '$deepseek_expected'（D-e）"
    FAILS=$((FAILS + 1))
  else
    echo "[ OK ] DeepSeek Java 运行时末位兜底 DEFAULT_MODEL='$jdm'"
  fi
fi

# ---------- 检查 6：全部预置的 catalogId 非空（M-2② 新增维度，防静默缺失；源=preset）----------
missing_cid=0
while read -r code; do
  [[ -z "$code" ]] && continue
  cid="$(preset_field "$code" catalogId)"
  if [[ -z "$cid" || "$cid" == "null" ]]; then
    echo "[FAIL] $code 缺 catalogId（models.dev 目录 id）⇒ M-3 种子无从锚定，请补齐"
    FAILS=$((FAILS + 1)); missing_cid=$((missing_cid + 1))
  fi
  fc_cid="$(front_field "$code" catalogId)"
  if [[ -n "$fc_cid" && "$fc_cid" != "$cid" ]]; then
    echo "[FAIL] $code 前端 catalog catalogId='$fc_cid' ≠ preset '$cid' ⇒ 镜像陈旧"
    FAILS=$((FAILS + 1)); missing_cid=$((missing_cid + 1))
  fi
done < <(preset_codes)
[[ "$missing_cid" == 0 ]] && echo "[ OK ] 全部预置 catalogId（models.dev 目录 id）非空且镜像一致"

# ---------- 检查 7：厂商模型文档链接（发现失败后手工录入的兜底入口）----------
missing_docs=0
while read -r code; do
  [[ -z "$code" ]] && continue
  docs="$(preset_field "$code" modelDocsUrl)"
  if [[ "$docs" != https://* ]]; then
    echo "[FAIL] $code preset 缺 https modelDocsUrl ⇒ 自动发现失败时无厂商文档兜底"
    FAILS=$((FAILS + 1)); missing_docs=$((missing_docs + 1))
  fi
  fc_docs="$(front_field "$code" modelDocsUrl)"
  if [[ -n "$fc_docs" && "$fc_docs" != "$docs" ]]; then
    echo "[FAIL] $code 前端 catalog modelDocsUrl='$fc_docs' ≠ preset '$docs' ⇒ 镜像陈旧"
    FAILS=$((FAILS + 1)); missing_docs=$((missing_docs + 1))
  fi
done < <(preset_codes)
[[ "$missing_docs" == 0 ]] && echo "[ OK ] 全部预置 modelDocsUrl 为 https 链接且前端镜像一致"

echo "== verify-provider-catalog-parity: 预置 $covered 条（有种子 ${#SEEDED[@]} + 发现驱动 ${#DISCOVERY_DRIVEN[@]} + 无种子白名单 ${#NO_SEED[@]}）；$([ $FAILS -eq 0 ] && echo 全部通过 || echo "${FAILS} 处失配")"
exit $FAILS
