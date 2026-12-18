<template>
  <div class="wb-page">
    <!-- ══════════ 中间主区：顶部标题栏 + 舞台 + 输入区 ══════════ -->
    <section class="wb-main">
      <header class="wb-topbar">
        <div class="wb-topbar-id">
          <span class="wb-topbar-avatar">
            <el-icon><MagicStick /></el-icon>
          </span>
          <div class="wb-topbar-text">
            <div class="wb-topbar-name">
              <span class="wb-topbar-name-text">{{ profile.name }}</span>
              <span
                v-if="currentTitle"
                class="wb-topbar-conv-chip"
              >{{ currentTitle }}</span>
            </div>
            <div class="wb-topbar-sub">
              {{ profile.identity }} · {{ modelLabel }}
            </div>
          </div>
        </div>
        <div class="wb-topbar-ops">
          <span
            class="wb-model-chip"
            :title="modelChipTitle"
          >
            <span class="wb-model-dot" />
            <span>{{ modelLabel }}</span>
          </span>
          <button
            class="wb-icon-btn"
            type="button"
            title="历史对话"
            @click="openHistory"
          >
            <el-icon><Clock /></el-icon>
          </button>
          <el-dropdown
            trigger="click"
            @command="onTopCommand"
          >
            <button
              class="wb-icon-btn"
              type="button"
              title="更多操作"
            >
              <el-icon><MoreFilled /></el-icon>
            </button>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item command="new">
                  <el-icon><Plus /></el-icon>开启新话题
                </el-dropdown-item>
                <el-dropdown-item command="chat">
                  <el-icon><ChatDotRound /></el-icon>打开需求对话页
                </el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </header>

      <!-- 舞台：空闲态 / 对话态 -->
      <div
        ref="stageEl"
        class="wb-stage"
      >
        <div
          v-if="isIdle"
          class="wb-idle"
        >
          <div class="wb-idle-icon">
            <el-icon><MagicStick /></el-icon>
          </div>
          <h1 class="wb-idle-title">
            你好，今天想让 AI 帮你做什么？
          </h1>
          <p class="wb-idle-desc">
            描述你想做的事情，或直接向 AI 助手提问——它会解答疑问、帮你梳理思路。
          </p>
          <p class="wb-idle-desc">
            选中对话内容后点「转为任务」，会派生到「新建对话」继续澄清与拆解。
          </p>
          <div class="wb-suggestions">
            <button
              v-for="s in SUGGESTIONS"
              :key="s.title"
              type="button"
              class="wb-suggestion"
              @click="useSuggestion(s.prompt)"
            >
              <span class="wb-suggestion-icon">
                <el-icon><component :is="s.icon" /></el-icon>
              </span>
              <span class="wb-suggestion-title">{{ s.title }}</span>
              <span class="wb-suggestion-desc">{{ s.desc }}</span>
            </button>
          </div>
        </div>

        <div
          v-else
          class="wb-thread"
        >
          <div
            v-if="convertMode"
            class="wb-convert-dock"
          >
            <div class="wb-convert-hint">
              <span class="wb-convert-hint-left">
                <el-icon><Tickets /></el-icon>
                <span>多选模式：勾选左侧消息，可把多轮对话合并为一条任务</span>
              </span>
              <button
                class="wb-convert-hint-exit"
                type="button"
                @click="cancelConvert"
              >
                退出多选
                <el-icon><ArrowUp /></el-icon>
              </button>
            </div>
          </div>
          <article
            v-for="(row, ri) in renderMessages"
            :key="String(row.msg.id)"
            class="wb-msg"
            :class="row.msg.role === 'user' ? 'is-user' : 'is-assistant'"
          >
            <span
              v-if="convertMode"
              class="wb-msg-check"
            >
              <span
                class="wb-check"
                :class="{ 'is-checked': isConvertSelected(row.msg) }"
                role="checkbox"
                :aria-checked="isConvertSelected(row.msg)"
                @click="onConvertCheckboxChange(row.msg, !isConvertSelected(row.msg))"
              >
                <svg
                  v-if="isConvertSelected(row.msg)"
                  width="10"
                  height="10"
                  viewBox="0 0 10 10"
                  aria-hidden="true"
                >
                  <path
                    d="M1.6 5.2 3.9 7.5 8.4 2.5"
                    fill="none"
                    stroke="#FFFFFF"
                    stroke-width="1.8"
                    stroke-linecap="round"
                    stroke-linejoin="round"
                  />
                </svg>
              </span>
            </span>
            <span
              v-if="row.msg.role === 'assistant'"
              class="wb-msg-avatar"
            >
              <el-icon><MagicStick /></el-icon>
            </span>
            <div class="wb-msg-col">
              <!-- 联网搜索查验条（历史消息）：与需求对话同一组件，payload 有 trace 才渲染 -->
              <WebSearchBar
                v-if="row.webSearch"
                :trace="row.webSearch"
              />
              <!-- 历史过程区：思考 + 检索步骤随 payload 落库，默认折叠、可展开回看 -->
              <div
                v-if="row.process && (row.process.thinking || (row.process.steps && row.process.steps.length))"
                class="wb-process"
              >
                <div
                  class="wb-process-head"
                  @click="toggleHistoryProcess(row.msg.id)"
                >
                  <span>{{ historyProcessHeadline(row.process) }}</span>
                  <span class="wb-process-toggle">
                    {{ expandedHistoryProcess === String(row.msg.id) ? '收起' : '展开' }}
                  </span>
                </div>
                <div
                  v-if="expandedHistoryProcess === String(row.msg.id)"
                  class="wb-process-body"
                >
                  <div
                    v-for="(step, si) in row.process.steps || []"
                    :key="`hstep-${si}`"
                    class="wb-process-step"
                  >
                    {{ step }}
                  </div>
                  <div
                    v-if="row.process.thinking"
                    class="wb-process-thinking"
                  >
                    <MarkdownView
                      compact
                      :content="row.process.thinking"
                    />
                  </div>
                </div>
              </div>
              <div
                class="wb-bubble"
                :class="{ 'is-user': row.msg.role === 'user' }"
              >
                <MarkdownView
                  v-if="row.msg.role === 'assistant' && row.msg.content.trim()"
                  :content="row.msg.content"
                />
                <div
                  v-else-if="row.msg.role === 'assistant'"
                  class="wb-msg-empty"
                >
                  助手未返回内容（可能是模型服务繁忙），请重试。
                </div>
                <template v-else>
                  {{ row.msg.content }}
                </template>
              </div>
              <div
                v-if="row.msg.role === 'user'"
                class="wb-msg-meta"
              >
                <span class="wb-msg-time">{{ messageTime(row.msg.createTime) }}</span>
                <span class="wb-msg-me"><el-icon><User /></el-icon></span>
              </div>
              <div
                v-if="row.msg.role === 'assistant'"
                class="wb-msg-actions"
              >
                <button
                  class="wb-act"
                  type="button"
                  @click="copyMessage(row.msg)"
                >
                  <el-icon><CopyDocument /></el-icon>复制
                </button>
                <button
                  class="wb-act"
                  type="button"
                  @click="toTask(row.msg)"
                >
                  <el-icon><Tickets /></el-icon>转为任务
                </button>
                <button
                  v-if="ri === renderMessages.length - 1 && !sending"
                  v-auth="'conversation:regenerate'"
                  class="wb-act"
                  type="button"
                  title="重新生成最后一条回复"
                  @click="regenerateLast"
                >
                  <el-icon><Refresh /></el-icon>重新生成
                </button>
              </div>
            </div>
          </article>
          <!-- 上轮回复失败（最后一条是已落库的 user 消息）：手动重试条 -->
          <article
            v-if="canRetry"
            class="wb-msg is-assistant"
          >
            <span class="wb-msg-avatar">
              <el-icon><MagicStick /></el-icon>
            </span>
            <div class="wb-msg-col">
              <div class="wb-msg-empty wb-retry">
                <span>回复生成失败</span>
                <el-button
                  v-auth="'conversation:send'"
                  size="small"
                  type="primary"
                  plain
                  @click="retryLast"
                >
                  重试
                </el-button>
              </div>
            </div>
          </article>
          <!-- 发送中占位气泡：用户消息在服务端落库前先本地回显，避免等待回复期间"消息消失" -->
          <article
            v-if="sending && pendingUserText"
            class="wb-msg is-user"
          >
            <div class="wb-msg-col">
              <div class="wb-bubble is-user">
                {{ pendingUserText }}
              </div>
            </div>
          </article>
          <article
            v-if="sending"
            class="wb-msg is-assistant"
          >
            <span class="wb-msg-avatar">
              <el-icon><MagicStick /></el-icon>
            </span>
            <div class="wb-msg-col">
              <!-- 过程区：检索步骤 + 推理思考混排；正文开始后自动折叠，可展开回看 -->
              <div
                v-if="processSteps.length || thinkingText"
                class="wb-process"
              >
                <div
                  class="wb-process-head"
                  @click="thinkingExpanded = !thinkingExpanded"
                >
                  <el-icon
                    v-if="isProcessRunning"
                    class="is-loading"
                  >
                    <Loading />
                  </el-icon>
                  <span>{{ processHeadline }}</span>
                  <span class="wb-process-toggle">
                    {{ thinkingExpanded || isProcessRunning ? '收起' : '展开' }}
                  </span>
                </div>
                <div
                  v-if="thinkingExpanded || isProcessRunning"
                  class="wb-process-body"
                >
                  <div
                    v-for="(step, si) in processSteps"
                    :key="`step-${si}`"
                    class="wb-process-step"
                  >
                    {{ step }}
                  </div>
                  <div
                    v-if="thinkingText"
                    class="wb-process-thinking"
                  >
                    <MarkdownView
                      compact
                      :content="thinkingText"
                    />
                  </div>
                </div>
              </div>
              <div
                v-if="streamText"
                class="wb-bubble"
              >
                <MarkdownView :content="streamText" />
              </div>
              <div
                v-else-if="!thinkingText && !processSteps.length"
                class="wb-typing"
              >
                正在思考…
              </div>
            </div>
          </article>
        </div>
      </div>

      <!-- 输入区 -->
      <div class="wb-composer-wrap">
        <!-- G-059：多选操作栏（与输入框同宽，输入框上方） -->
        <div
          v-if="convertMode"
          class="wb-convert-bar"
        >
          <div class="wb-cv-left">
            <span class="wb-cv-icon"><el-icon><Tickets /></el-icon></span>
            <div class="wb-cv-text">
              <div class="wb-cv-line">
                <span class="muted">已选</span>
                <span class="count">{{ convertSelectedIds.length }}</span>
                <span class="muted">条消息</span>
                <span class="tag"><el-icon><CircleCheckFilled /></el-icon>合并为 1 个任务</span>
              </div>
              <div class="wb-cv-sub">
                多轮对话会合并为一条任务描述，派发给空闲 Agent
              </div>
            </div>
          </div>
          <div class="wb-cv-actions">
            <button
              class="wb-cv-btn ghost"
              type="button"
              :disabled="convertMessageList.length === 0 || convertAllSelected"
              @click="convertSelectAll"
            >
              全选
            </button>
            <button
              class="wb-cv-btn plain"
              type="button"
              :disabled="convertSelectionEmpty"
              @click="convertClearAll"
            >
              取消全选
            </button>
            <span class="wb-cv-divider" />
            <button
              class="wb-cv-btn outline"
              type="button"
              @click="cancelConvert"
            >
              取消
            </button>
            <button
              class="wb-cv-btn primary"
              type="button"
              :disabled="convertSelectionEmpty || convertSubmitting"
              @click="confirmConvert"
            >
              <el-icon><TopRight /></el-icon>转为任务
            </button>
          </div>
        </div>
        <div
          class="wb-composer"
          :class="{ 'is-convert-disabled': convertMode }"
        >
          <!-- 技能 / 附件 胶囊条（选技能只挂载不发送；附件上传后即时可见）
               ATT-3：附件胶囊可点击切换「本轮是否参与」，与需求对话页同一份判定 -->
          <div
            v-if="chips.length"
            class="wb-chips"
          >
            <span
              v-for="chip in chips"
              :key="chip.key"
              class="wb-chip"
              :class="[chip.kind, { 'is-excluded': chip.excluded }]"
              :title="chip.title"
              @click="chip.toggle?.()"
            >
              <!-- 参与态：实心勾；未参与回落文件图标（勾只在选中时出现，语义不反） -->
              <el-icon v-if="chip.toggle">
                <CircleCheckFilled v-if="!chip.excluded" />
                <Document v-else />
              </el-icon>
              <el-icon v-else><component :is="chip.icon" /></el-icon>
              <span class="wb-chip-name">{{ chip.name }}</span>
              <span
                v-if="chip.state"
                class="wb-chip-state"
              >{{ chip.state }}</span>
              <button
                v-if="chip.remove"
                class="wb-chip-x"
                type="button"
                title="移除"
                @click.stop="chip.remove()"
              >
                <el-icon><Close /></el-icon>
              </button>
            </span>
          </div>

          <el-input
            v-model="input"
            class="wb-input"
            type="textarea"
            :autosize="{ minRows: 4, maxRows: 8 }"
            resize="none"
            placeholder="描述你想做的事，或向 AI 助手提问；选中对话内容后可转为任务"
            @keydown.enter.exact.prevent="onEnter"
          />
          <div class="wb-toolbar">
            <div class="wb-toolbar-left">
              <!-- 「＋」能力入口最左（对齐 WorkBuddy：附件先于项目分组），一个 + 收纳「技能」与「文件」两组 -->
              <el-popover
                v-model:visible="plusMenuVisible"
                placement="top-start"
                :width="300"
                trigger="click"
                popper-class="wb-plus-popover"
              >
                <template #reference>
                  <button
                    class="wb-plus-btn"
                    type="button"
                    title="技能与文件"
                  >
                    <el-icon><Plus /></el-icon>
                  </button>
                </template>
                <div class="wb-plus-menu">
                  <div class="wb-plus-group-title">
                    技能
                  </div>
                  <button
                    v-for="pkg in packageSkills"
                    :key="pkg.name"
                    type="button"
                    class="wb-plus-item"
                    :class="{ 'is-active': activeSkill === `pkg:${pkg.name}` }"
                    @click="pickSkill(`pkg:${pkg.name}`)"
                  >
                    <span class="wb-plus-icon"><el-icon><Grid /></el-icon></span>
                    <span class="wb-plus-text">
                      <span class="wb-plus-name">{{ pkg.name }}</span>
                      <span class="wb-plus-desc">{{ shortSkillDesc(pkg.description) }}</span>
                    </span>
                    <span
                      v-if="activeSkill === `pkg:${pkg.name}`"
                      class="wb-plus-check"
                    >
                      <el-icon><Check /></el-icon>
                    </span>
                  </button>
                  <div class="wb-plus-group-title">
                    文件
                  </div>
                  <button
                    type="button"
                    class="wb-plus-item"
                    @click="pickFiles"
                  >
                    <span class="wb-plus-icon"><el-icon><Document /></el-icon></span>
                    <span class="wb-plus-text">
                      <span class="wb-plus-name">添加文件</span>
                      <span class="wb-plus-desc">PDF / Word / 文本 / 代码；单文件 20MB，单次 5 个</span>
                    </span>
                  </button>
                </div>
              </el-popover>
              <!-- GT-14-F2：项目分组 chip（＋之后）；下拉面板含搜索 / 不使用分组 / 新建分组占位 -->
              <ProjectPickerDialog
                v-model="projectDialogOpen"
                :mode="projectDialogMode"
                placement="top-start"
                :current-workspace-id="activeId != null ? detail?.conversation?.workspaceId ?? null : draftProject?.workspaceId ?? null"
                :projects="selectableProjects"
                :loading="projectLoading"
                @select="chooseProject"
                @unbind="unbindProject"
              >
                <ProjectContextBar
                  :project="currentProject"
                />
              </ProjectPickerDialog>
              <input
                ref="fileInputRef"
                type="file"
                multiple
                class="wb-file-input"
                :accept="ACCEPT_FILE_TYPES"
                @change="onFileInputChange"
              >

              <!-- 会话级联网搜索开关（新会话与进行中会话都可改） -->
              <div class="wb-web-search">
                <el-tooltip
                  content="开启后每轮先联网检索资料，再把资料作为依据作答"
                  placement="top"
                  :show-after="300"
                >
                  <span class="wb-web-search-label">
                    <el-icon class="wb-web-search-icon"><Connection /></el-icon>
                    <span>联网搜索</span>
                  </span>
                </el-tooltip>
                <el-switch
                  v-model="webSearchEnabled"
                  size="small"
                  inline-prompt
                  active-text="开"
                  inactive-text="关"
                />
              </div>

              <!--
                选模型（2026-11-05 设计稿）：工作台选的是**无角色**的纯 LLM 模型。
                带角色的 Planner 在需求对话页选——两套候选集来源不同，不共用下拉。
                面板结构按设计稿：标题+可用数 / 规则说明 / 两行式条目 / 底部维护指引。
              -->
              <el-popover
                v-model:visible="modelPanelVisible"
                placement="top-start"
                :width="320"
                :offset="8"
                :show-arrow="false"
                trigger="click"
                popper-class="wb-model-popper"
              >
                <template #reference>
                  <button
                    class="wb-tool-btn"
                    type="button"
                    :title="modelChipTitle"
                  >
                    <el-icon><MagicStick /></el-icon>
                    <span>{{ modelLabel }}</span>
                    <span class="wb-tool-tag">LLM</span>
                    <el-icon class="wb-caret">
                      <ArrowDown />
                    </el-icon>
                  </button>
                </template>

                <div class="wb-mp">
                  <div class="wb-mp-head">
                    <span class="wb-mp-title">LLM 模型</span>
                    <span class="wb-mp-count">{{ modelOptions.length }} 个可用</span>
                  </div>
                  <p class="wb-mp-note">
                    只列出「已注册 且 有效」的纯 LLM 模型；不含角色型 Planner，也不含外部 Agent。
                  </p>
                  <div class="wb-mp-list">
                    <!--
                      只有「会话尚未钉住模型」时才给「跟随助理 Agent」项：服务端把空值定义为
                      「本轮不改」而非「取消钉住」，所以已钉住的会话点它会毫无效果——
                      留一个点了没反应的项，比不给更糟。
                    -->
                    <button
                      v-if="!hasPinnedModel"
                      type="button"
                      class="wb-mp-item"
                      :class="{ 'is-active': !currentModelType }"
                      @click="onModelCommand(AUTO_MODEL)"
                    >
                      <span class="wb-mp-mark">
                        <el-icon v-if="!currentModelType"><Check /></el-icon>
                        <span
                          v-else
                          class="wb-mp-dot"
                        />
                      </span>
                      <span class="wb-mp-meta">
                        <span class="wb-mp-name">跟随助理 Agent</span>
                        <span class="wb-mp-desc">未指定时由助理绑定的模型回答</span>
                      </span>
                      <span
                        v-if="!currentModelType"
                        class="wb-mp-badge"
                      >已选</span>
                    </button>
                    <button
                      v-for="m in modelOptions"
                      :key="m.modelType"
                      type="button"
                      class="wb-mp-item"
                      :class="{ 'is-active': m.modelType === currentModelType }"
                      @click="onModelCommand(m.modelType)"
                    >
                      <span class="wb-mp-mark">
                        <el-icon v-if="m.modelType === currentModelType"><Check /></el-icon>
                        <span
                          v-else
                          class="wb-mp-dot"
                        />
                      </span>
                      <span class="wb-mp-meta">
                        <span class="wb-mp-name">{{ m.modelName }}</span>
                        <span class="wb-mp-desc">{{ modelDesc(m) }}</span>
                      </span>
                      <span
                        v-if="m.modelType === currentModelType"
                        class="wb-mp-badge"
                      >已选</span>
                    </button>
                    <div
                      v-if="!modelOptions.length"
                      class="wb-mp-empty"
                    >
                      暂无可用模型，请到「系统设置 › 模型注册」检查供应商密钥
                    </div>
                  </div>
                  <div class="wb-mp-foot">
                    模型与密钥在「系统设置 › 模型注册」维护，禁用/失效即从列表移除
                  </div>
                </div>
              </el-popover>
            </div>

            <div class="wb-toolbar-right">
              <!-- 上下文窗口：点击展开五项明细 + 手动压缩（复用 RequirementChat 的上下文面板与压缩逻辑） -->
              <el-popover
                placement="top-end"
                :width="300"
                trigger="click"
                popper-class="wb-ctx-popover"
                @show="loadContextUsage"
              >
                <template #reference>
                  <button
                    type="button"
                    class="ctx-ring"
                    :class="{ 'is-warn': contextRatioPct >= 80, 'is-empty': !contextUsage }"
                    :title="ctxRingTitle"
                    aria-label="上下文窗口占用"
                  >
                    <svg
                      class="ctx-ring-svg"
                      viewBox="0 0 32 32"
                      aria-hidden="true"
                    >
                      <circle
                        class="ctx-ring-track"
                        cx="16"
                        cy="16"
                        r="13"
                      />
                      <circle
                        class="ctx-ring-fill"
                        cx="16"
                        cy="16"
                        r="13"
                        :stroke-dasharray="ctxRingCircumference"
                        :stroke-dashoffset="ctxRingOffset"
                      />
                    </svg>
                    <el-icon
                      v-if="!contextUsage"
                      class="ctx-ring-icon"
                    >
                      <Histogram />
                    </el-icon>
                    <span
                      v-else
                      class="ctx-ring-label"
                    >{{ contextRatioPct }}%</span>
                  </button>
                </template>
                <div class="ctx-panel">
                  <div class="ctx-head">
                    <span>上下文窗口</span>
                    <span class="ctx-ratio">{{ contextUsage ? contextRatioPct : 0 }}%</span>
                  </div>
                  <div
                    v-if="contextUsage"
                    class="ctx-bar"
                  >
                    <div
                      class="ctx-bar-fill"
                      :style="{ width: contextRatioPct + '%' }"
                    />
                  </div>
                  <template v-if="contextUsage">
                    <div class="ctx-row">
                      <span>系统提示词</span><span>{{ contextUsage.systemPromptTokens }}</span>
                    </div>
                    <div class="ctx-row">
                      <span>系统工具</span><span>{{ contextUsage.toolTokens }}</span>
                    </div>
                    <div class="ctx-row">
                      <span>Skill</span><span>{{ contextUsage.skillTokens }}</span>
                    </div>
                    <div class="ctx-row">
                      <span>消息</span><span>{{ contextUsage.messageTokens }}</span>
                    </div>
                    <div class="ctx-row">
                      <span>其他</span><span>{{ contextUsage.otherTokens }}</span>
                    </div>
                    <div class="ctx-row ctx-total">
                      <span>合计 / 窗口</span><span>{{ contextUsage.totalTokens }} / {{ contextUsage.contextSize }}</span>
                    </div>
                    <div class="ctx-meta">
                      已压缩到 seq {{ contextUsage.compactedUntilSeq }} · 摘要 v{{ contextUsage.summaryVersion }}
                    </div>
                  </template>
                  <div
                    v-else
                    class="ctx-empty"
                  >
                    打开会话后可查看占用
                  </div>
                  <el-button
                    size="small"
                    type="primary"
                    plain
                    class="ctx-compact-btn"
                    :loading="compacting"
                    :disabled="activeId == null"
                    @click="compactContext"
                  >
                    压缩上下文
                  </el-button>
                </div>
              </el-popover>

              <!-- 优化输出：把当前输入改写为更清晰的结构化表达（回填输入框，不自动发送） -->
              <button
                class="wb-tool-btn is-icon is-optimize"
                type="button"
                title="优化输出"
                :disabled="!input.trim() || sending || enhancing"
                @click="optimizeInput"
              >
                <el-icon :class="{ 'is-loading': enhancing }">
                  <MagicStick />
                </el-icon>
              </button>

              <!-- 语音输入：暂未开放，先置灰 -->
              <button
                class="wb-mic-btn"
                :class="{ 'is-recording': recording }"
                type="button"
                :title="micTitle"
                disabled
                @click="toggleMic"
              >
                <el-icon><Microphone /></el-icon>
              </button>

              <button
                class="wb-send-btn"
                :class="{ 'is-stop': sending }"
                type="button"
                :title="sending ? '停止生成，当前回复将不会保存' : '发送'"
                :disabled="!sending && !input.trim()"
                @click="sending ? stopGenerating() : send()"
              >
                <el-icon><component :is="sending ? CircleClose : ArrowUp" /></el-icon>
              </button>
            </div>
          </div>
        </div>
        <!-- 页脚：与 Kimi / DeepSeek 网页版同口径，输入框正下方居中一行 -->
        <p class="wb-disclaimer">
          内容由 AI 生成，请仔细甄别
        </p>
      </div>
    </section>

    <!-- ══════════ 右侧信息栏 ══════════ -->
    <aside class="wb-panel">
      <header class="wb-panel-head">
        <div class="wb-panel-title">
          <el-icon class="wb-panel-icon">
            <Grid />
          </el-icon>
          <span>工作台</span>
          <span class="wb-scope-chip">个人</span>
        </div>
        <!-- MSG-5 / G-026 两个可停靠入口：停靠于此；拖出变悬浮，拖回即复原。
             额度浮球由 QuotaFloatWidget 自行 Teleport 进 data-quota-dock 坑位；
             两者都由各自闸门（notif.visible / quotaDockVisible）决定是否出现。 -->
        <div
          v-if="notif.visible || quotaDockVisible"
          class="wb-panel-ops"
        >
          <div
            v-if="quotaDockVisible"
            :ref="setQuotaDockHost"
            class="wb-quota-dock"
            data-quota-dock
          />
          <el-badge
            v-if="notif.visible && notif.bellMode === 'docked'"
            :value="notif.unreadCount"
            :hidden="notif.unreadCount === 0"
            :max="99"
          >
            <button
              class="wb-icon-btn"
              type="button"
              title="站内消息（可拖出为悬浮铃铛）"
              data-notif-dock
              @pointerdown="onDockPointerDown"
              @click="onDockBellClick"
            >
              <el-icon><Bell /></el-icon>
            </button>
          </el-badge>
          <div
            v-else-if="notif.visible"
            class="wb-dock-ghost"
            title="悬浮铃铛拖回此处停靠"
            data-notif-dock
          >
            <el-icon><Bell /></el-icon>
          </div>
        </div>
      </header>

      <div class="wb-panel-body">
        <!-- 助理状态卡（空闲态与对话态常驻） -->
        <div class="wb-status-card">
          <div class="wb-status-head">
            <div class="wb-status-id">
              <span class="wb-status-avatar"><el-icon><MagicStick /></el-icon></span>
              <div class="wb-status-text">
                <div class="wb-status-name">
                  {{ profile.name }}
                </div>
                <div class="wb-status-model">
                  {{ modelLabel }}
                </div>
              </div>
            </div>
            <span class="wb-ready-pill">
              <span class="wb-ready-dot" />{{ assistantReadyText }}
            </span>
          </div>
          <div class="wb-status-metric">
            <div class="wb-metric-row">
              <span class="wb-metric-label">可用余额</span>
              <span class="wb-metric-value">{{ balanceText }}</span>
            </div>
            <div
              v-if="activeId != null"
              class="wb-metric-row"
            >
              <span class="wb-metric-label">上下文</span>
              <span class="wb-metric-value">
                <template v-if="contextUsage">
                  {{ contextUsage.totalTokens }} / {{ contextUsage.contextSize }}
                  <span class="wb-metric-unit">tokens（{{ Math.round(contextUsage.ratio * 100) }}%）</span>
                </template>
                <template v-else>加载中…</template>
              </span>
            </div>
          </div>
        </div>

        <!-- 任务概况 -->
        <section class="wb-section wb-section--overview">
          <div class="wb-section-head">
            <h3 class="wb-section-title">
              任务概况
            </h3>
          </div>
          <div class="wb-stat-grid">
            <div
              v-for="s in statCards"
              :key="s.label"
              class="wb-stat"
            >
              <div class="wb-stat-label">
                {{ s.label }}
              </div>
              <div class="wb-stat-value">
                {{ s.value }}
              </div>
              <div class="wb-stat-hint">
                <span
                  class="wb-stat-dot"
                  :style="{ background: s.color }"
                />{{ s.hint }}
              </div>
            </div>
          </div>
        </section>

        <!-- 活跃 Agent（内部 LLM 常驻在线 + 外部 Agent 心跳在线者） -->
        <section class="wb-section wb-section--agents">
          <div class="wb-section-head">
            <h3
              class="wb-section-title"
              :title="AGENT_ROSTER_RULE"
            >
              活跃 Agent
            </h3>
            <span class="wb-section-count">{{ activeAgents.length }}</span>
            <!--
              隐藏条数必须显式展示：直接藏掉离线的外部 Agent 会让用户以为「这台不在平台上」，
              而不是「它离线了」（判据「不静默失败」）。
            -->
            <span
              v-if="hiddenOfflineAgents > 0"
              class="wb-section-note"
              :title="hiddenAgentHint"
            >
              隐藏 {{ hiddenOfflineAgents }}
            </span>
            <span
              class="wb-section-link"
              @click="router.push('/agents')"
            >管理</span>
          </div>
          <div
            v-if="!activeAgents.length"
            class="wb-empty"
          >
            暂无可用 Agent
          </div>
          <div
            v-else
            class="wb-agent-list"
          >
            <div
              v-for="a in visibleAgents"
              :key="String(a.agentId)"
              class="wb-agent"
              :title="agentTitle(a)"
            >
              <span
                class="wb-agent-avatar"
                :class="agentRoleClass(a)"
              >
                <el-icon><component :is="agentIcon(a)" /></el-icon>
              </span>
              <span class="wb-agent-name">{{ a.name }}</span>
              <span
                class="wb-agent-status"
                :class="agentStatusClass(a)"
              >
                <span class="wb-agent-dot" />{{ agentStatusLabel(a.status) }}
              </span>
            </div>
          </div>
        </section>

        <!-- 最近任务 -->
        <section class="wb-section wb-section--tasks">
          <div class="wb-section-head">
            <h3 class="wb-section-title">
              最近任务
            </h3>
            <span class="wb-section-count">{{ recentTasks.length }}</span>
            <span
              class="wb-section-link"
              @click="router.push('/tasks')"
            >查看全部</span>
          </div>
          <div
            v-if="!recentTasks.length"
            class="wb-empty"
          >
            暂无进行中的任务
          </div>
          <div
            v-for="t in visibleTasks"
            :key="String(t.id)"
            class="wb-task-item"
          >
            <span
              class="wb-task-dot"
              :style="{ background: taskStatusColor(t.status) }"
            />
            <div class="wb-task-body">
              <div class="wb-task-title">
                {{ t.title }}
              </div>
              <div class="wb-task-meta">
                <span
                  class="wb-task-tag"
                  :style="taskTagStyle(t.status)"
                >{{ taskStatusLabel(t.status) }}</span>
                <span class="wb-task-time">{{ fmtTime(t.createTime) }}</span>
              </div>
            </div>
            <!-- GT-14：持有租约 ⟺ status=IN_PROGRESS（admitAndAdvance 的 target 判定）⇒ 只在该态出现，
                 否则对 DONE / 无 workspace 的存量任务点必被打回「任务未持有工作区租约」 -->
            <button
              v-if="t.status === 'IN_PROGRESS'"
              class="wb-task-release"
              type="button"
              title="人工释放工作区租约"
              :disabled="releasingTaskId === String(t.id)"
              @click.stop="confirmReleaseLease(t)"
            >
              <el-icon v-if="releasingTaskId === String(t.id)">
                <Loading />
              </el-icon>
              <span v-else>释放</span>
            </button>
          </div>
        </section>

        <!-- 最近产物 -->
        <section class="wb-section wb-section--artifacts">
          <div class="wb-section-head">
            <h3 class="wb-section-title">
              最近产物
            </h3>
            <span class="wb-section-count">{{ artifacts.length }}</span>
            <span
              class="wb-section-link"
              @click="router.push('/attachments')"
            >更多</span>
          </div>
          <div
            v-if="!artifacts.length"
            class="wb-empty"
          >
            暂无产物
          </div>
          <div
            v-for="a in visibleArtifacts"
            :key="a.source + '-' + String(a.id)"
            class="wb-artifact"
          >
            <span class="wb-artifact-icon"><el-icon><Document /></el-icon></span>
            <div class="wb-artifact-body">
              <div class="wb-artifact-name">
                {{ a.fileName }}
              </div>
              <div class="wb-artifact-sub">
                {{ sizeLabel(a.fileSize) }}<template v-if="a.contextTitle">
                  · {{ a.contextTitle }}
                </template>
              </div>
            </div>
            <button
              class="wb-icon-btn"
              type="button"
              title="下载"
              @click="downloadArtifact(a)"
            >
              <el-icon><Download /></el-icon>
            </button>
          </div>
        </section>
      </div>
    </aside>

    <!-- PA-18：历史对话弹窗（检索 + 游标翻页 + 行内删除） -->
    <el-dialog
      v-model="historyOpen"
      class="wb-history-dialog"
      title="历史对话"
      width="960px"
      append-to-body
      @opened="historySearchRef?.focus()"
    >
      <div class="wb-history">
        <el-input
          ref="historySearchRef"
          v-model="historyQuery"
          class="wb-history-search"
          placeholder="搜索标题或对话内容"
          clearable
          @input="onHistoryInput"
        >
          <template #prefix>
            <el-icon><Search /></el-icon>
          </template>
        </el-input>
        <div
          ref="historyListEl"
          class="wb-history-list"
          @scroll="onHistoryScroll"
        >
          <div
            v-if="historyLoading && !historyItems.length"
            class="wb-history-state"
          >
            加载中…
          </div>
          <div
            v-for="item in historyItems"
            :key="String(item.id)"
            class="wb-history-row"
            :class="{ 'is-active': String(item.id) === String(activeId) }"
            role="button"
            tabindex="0"
            @click="openHistoryItem(item)"
            @keydown.enter.prevent="openHistoryItem(item)"
          >
            <div class="wb-history-main">
              <div class="wb-history-title">
                {{ displayTitle(item.title) || '未命名对话' }}
              </div>
              <div class="wb-history-snippet">
                {{ item.snippet || '暂无内容' }}
              </div>
            </div>
            <span class="wb-history-time">{{ fmtTime(item.updateTime) }}</span>
            <button
              class="wb-history-del"
              type="button"
              aria-label="删除对话"
              :disabled="deletingHistoryId === String(item.id)"
              @click.stop="confirmDeleteHistory(item)"
              @keydown.enter.stop.prevent="confirmDeleteHistory(item)"
            >
              <el-icon v-if="deletingHistoryId === String(item.id)">
                <Loading />
              </el-icon>
              <el-icon v-else>
                <Delete />
              </el-icon>
            </button>
          </div>
          <div
            v-if="!historyLoading && !historyItems.length"
            class="wb-history-state"
          >
            {{ historyQuery.trim() ? '没有匹配的对话' : '暂无历史对话' }}
          </div>
          <div
            v-if="historyItems.length && historyLoading"
            class="wb-history-state"
          >
            加载中…
          </div>
          <div
            v-if="historyItems.length && !historyLoading && !historyHasMore"
            class="wb-history-state wb-history-end"
          >
            已经到底了
          </div>
        </div>
      </div>
    </el-dialog>

    <!-- GT-14-F2：独立项目弹窗已改为 composer 内下拉（见工具条），此处不再挂载 -->
  </div>
</template>

<script setup lang="ts">
/**
 * 个人工作台（PA-4 / PA-11 / PA-12）。
 *
 * <p>独立页面（不再复用需求对话页）：中间是「助理对话」——空闲态给建议入口，
 * 有内容后是消息流；右侧是聚合面板（助理状态 / 任务概况 / 活跃 Agent / 最近任务 / 最近产物）。
 * 布局与配色按 Calicat 设计稿「HelloAI 个人工作台」，色值收敛在本页的 --wb-* 变量里，
 * 不污染全局设计令牌。</p>
 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  ArrowDown, ArrowUp, Bell, ChatDotRound, Check, CircleCheckFilled, CircleClose, Clock, Close, Connection,
  CopyDocument, Delete, Document, Download, EditPen, Grid, Histogram, Loading, MagicStick, Microphone,
  MoreFilled, Plus, Refresh, Search, Stamp, Tickets, Tools, User
} from '@element-plus/icons-vue'
import MarkdownView from '@/components/MarkdownView.vue'
import ProjectContextBar from '@/components/project/ProjectContextBar.vue'
import ProjectPickerDialog from '@/components/project/ProjectPickerDialog.vue'
import WebSearchBar from '@/views/requirement/WebSearchBar.vue'
import { clarifyApi } from '@/api/clarify'
import { projectApi } from '@/api/projects'
import { taskApi } from '@/api/task'
import { streamAssistantCreate, streamAssistantSend, streamAssistantRegenerate, type ChatStreamHandlers } from '@/api/chatStream'
import { skillApi, type ChatSkillOption } from '@/api/skill'
import { quotaApi, type QuotaSnapshot } from '@/api/quota'
import { promptEnhanceApi } from '@/api/promptEnhance'
import { streamWorkbenchEvents } from '@/api/workbenchStream'
import { useAuthStore } from '@/stores/auth'
import { useNotificationStore } from '@/stores/notification'
import { quotaDockHost, quotaDockVisible } from '@/composables/quotaDock'
import { usePointerDrag } from '@/composables/usePointerDrag'
import { saveBlobResponse } from '@/utils/download'
import { readPref, writePref } from '@/utils/prefs'
import { sameId } from '@/utils/id'
import { fmtTime, splitDateTime } from '@/utils/tableConfig'
import type {
  ArtifactItem, AssistantConversationHit, ChatAttachmentItem, ClarifyAssistantPayload,
  ClarifyConversationDetail, ContextUsage, LlmModelOption, LongId, RequirementConversation,
  RequirementMessage, RoundProcessTrace, SelectableProject, WebSearchTrace, Workbench, WorkbenchActiveAgent,
  WorkbenchRecentTask
} from '@/types'

const router = useRouter()
const auth = useAuthStore()
// MSG-5 站内消息：与全局铃铛共享 store（全局铃铛负责 start/建连，此处只读未读 + 开抽屉）
const notif = useNotificationStore()

// ── 铃铛停靠 / 悬浮（二选一）：拖出工作台铃铛 → 悬浮件出现在原坑位并跟手；拖回坑位即复原 ──
// 拖拽壳与阈值判定走公用 usePointerDrag（与悬浮铃铛、额度胶囊同一套），锚点快照留在本组件
let dockStart = { right: 0, top: 0 }

const { onPointerDown: onDockPointerDown, consumeClick: consumeDockClick } = usePointerDrag({
  onPress: (e) => {
    const rect = (e.currentTarget as HTMLElement).getBoundingClientRect()
    dockStart = { right: window.innerWidth - rect.right, top: rect.top }
  },
  onDrag: (dx, dy) => {
    // 越过阈值才切成悬浮（与原先「首次拖动即切换」一致）
    if (notif.bellMode !== 'floating') notif.setBellMode('floating')
    notif.setBellPos({ right: dockStart.right - dx, top: dockStart.top + dy })
  }
})

function onDockBellClick() {
  // 拖拽结束补发的 click 拦截一次，避免误开抽屉
  if (consumeDockClick()) return
  // 开合切换：抽屉已打开时再点铃铛即收回（与点遮罩关闭同效）
  if (notif.drawerOpen) notif.closeDrawer()
  else notif.openDrawer()
}

/** 额度浮球停靠宿主：浮球 Teleport 胶囊进来；宿主卸载时置空，浮球自动回落悬浮。 */
function setQuotaDockHost(el: unknown) {
  quotaDockHost.value = (el as HTMLElement | null) ?? null
}

// ── 静态文案与快捷入口 ──
/** 模型下拉的「自动」哨兵值：选中它 = 不钉模型，沿用助理 Agent 绑定的模型。 */
const AUTO_MODEL = '__auto__'
/** 活跃 Agent 的可见性规则说明（悬停可见；右栏高度固定，规则做提示而非正文）。 */
const AGENT_ROSTER_RULE = '内部 LLM 常驻在线；外部 Agent 需心跳在线才计入'
const SUGGESTIONS = [
  { title: '总结讨论', desc: '提炼要点与结论', icon: Tickets, prompt: '帮我总结刚才讨论的要点与结论。' },
  { title: '梳理思路', desc: '分析问题与可行方向', icon: Document, prompt: '帮我梳理一下这个问题，有哪些可行方向与关键取舍。' },
  { title: '整理文稿', desc: '对话内整理成文（不建任务）', icon: Tickets, prompt: '请基于我们的讨论整理一份文档文本，只在对话里输出。' }
]

// ── 「＋」面板：技能与文件 ──
/** 「＋」面板展开态（点技能项后先收起，光标回到输入框）。 */
const plusMenuVisible = ref(false)
/** 已挂载的技能：仅 `pkg:<技能包名>`；发送时随本轮一起提交。 */
const activeSkill = ref<string | null>(null)
/** 可选的产出型技能包（来自 /api/skills/chat-options，失败静默降级为空）。 */
const packageSkills = ref<ChatSkillOption[]>([])
let packageSkillsLoading = false

async function loadPackageSkills(): Promise<void> {
  if (packageSkillsLoading) return
  packageSkillsLoading = true
  try {
    packageSkills.value = await skillApi.chatOptions()
  } catch {
    // 静默降级：菜单只剩产出型技能，不打断对话
  } finally {
    packageSkillsLoading = false
  }
}

watch(plusMenuVisible, (visible) => {
  if (visible) void loadPackageSkills()
})

function shortSkillDesc(desc: string | null | undefined): string {
  const text = (desc ?? '').trim()
  return text.length > 46 ? `${text.slice(0, 46)}…` : text
}

const activePackageName = computed(() => (activeSkill.value?.startsWith('pkg:')
  ? activeSkill.value.slice(4) : null))

const activeSkillLabel = computed(() => (activePackageName.value ?? ''))
const activeSkillHint = computed(() => (activePackageName.value
  ? `${activePackageName.value}：按该技能当场生成文件`
  : ''))

function pickSkill(kind: string) {
  plusMenuVisible.value = false
  activeSkill.value = kind
}

/** 移除已挂载的技能（胶囊上的 ×）。 */
function clearSkill() {
  activeSkill.value = null
}

// ── 会话附件（「＋→文件」）──
const attachments = ref<ChatAttachmentItem[]>([])
const uploading = ref(false)
const fileInputRef = ref<HTMLInputElement | null>(null)
/** 新会话首句前的附件临时归属（前端 UUID），建会时由后端按 token 认领。 */
const clientToken = ref<string | null>(null)
let parsePollTimer: number | null = null

const MAX_FILES_PER_UPLOAD = 5
const MAX_FILE_SIZE_BYTES = 20 * 1024 * 1024

/**
 * 文件选择器的类型过滤（`VU-9` 起补图片）。
 *
 * <p>为什么只写扩展名、不写 `image/*`：`image/*` 会一并放进 `tiff` / `heic` / `avif` 等
 * 部分 provider 不收的格式，而这里的选择器只需覆盖 `llm_provider_model.capabilities`
 * 实际支持的 `text/image` 子集。后端不认的格式会在上传时按
 * `ContentKind.UNSUPPORTED` 明确拒收（400 带可读原因），不会静默存成坏附件。</p>
 *
 * <p>**与需求对话页的区别**：需求对话页 `RequirementChat.vue` 的 `accept` 本轮**故意不改**。
 * 那一页的附件同时被两条链消费——澄清/问答走 `VU-9`（本项）可用，但「执行期看图」还依赖
 * `VU-8`（task 域 `attachment`，与 planner 域 `chat_attachment` 两表无桥）。先放行上传、
 * 执行阶段却毫无效果，比选不上更糟（计划 §4 步 6 原话）。</p>
 */
const ACCEPT_FILE_TYPES = '.pdf,.doc,.docx,.ppt,.pptx,.xls,.xlsx,.txt,.md,.csv,.json,.log,.html,.htm,'
    + '.png,.jpg,.jpeg,.gif,.webp,.bmp'

/** 只展示用户上传的附件；平台产物进右侧「最近产物」。 */
const userAttachments = computed(() =>
  attachments.value.filter(a => a.source !== 'platform'))

/**
 * `G-049` / ATT-3：本轮「不参与」的附件 id 集合（默认空 = 全部参与）。
 *
 * <p><b>只收集排除项，不收集选中项</b>：空集合天然表示「用户没动过」，此时请求<b>不带</b>
 * {@code attachmentIds}（= {@code null}，未指定），让后端按模型判定收窄。若改成收集选中项，
 * 「全选」与「没动过」会塌成同一个非空集合，{@code null} 这一态就永远发不出去，
 * 模型判定通道被前端静默关掉。</p>
 *
 * <p><b>与需求对话页同一份语义</b>（{@code RequirementChat.vue} 的 {@code excludedAttachmentIds}）：
 * 交互不必一模一样（需求对话偏「挑选」，工作台偏「上传即用」），但<b>判定必须同一份</b>——
 * 三态 {@code null} / {@code []} / 非空 的含义由后端 {@code ChatAttachmentPromptRenderer#resolveScope}
 * 唯一定义，前端只负责把用户意图如实表达成这三态之一。</p>
 */
const excludedAttachmentIds = ref<Set<string>>(new Set())

function isAttachmentExcluded(item: ChatAttachmentItem): boolean {
  return excludedAttachmentIds.value.has(String(item.id))
}

/** 点击胶囊切换「本轮是否参与」：传新 Set 而非 mutate，Vue 才能追踪到变化。 */
function toggleAttachmentParticipation(item: ChatAttachmentItem): void {
  const key = String(item.id)
  const next = new Set(excludedAttachmentIds.value)
  if (next.has(key)) next.delete(key)
  else next.add(key)
  excludedAttachmentIds.value = next
}

/**
 * `G-049`：附件相关状态的整体重置——<b>切会话 / 新建会话只调这一处</b>。
 *
 * <p>三份状态（清单 / 临时批次 token / 排除集合）属于同一个语义「当前这一轮的附件上下文」。
 * 分散各清一半必然漏：原实现只清前两个，{@code excludedAttachmentIds} 从不清，切会话后
 * 上一会话的排除项还留着。单看是脏数据，但「空集」在 {@code G-045} 之后是
 * <b>「明确一个都不要」的有效意图</b>，残留集合会把新会话的附件误判成排除态。</p>
 */
function resetAttachmentState() {
  clientToken.value = null
  attachments.value = []
  excludedAttachmentIds.value = new Set()
}

function ensureClientToken(): string {
  if (clientToken.value) return clientToken.value
  const cryptoObj = window.crypto as Crypto | undefined
  clientToken.value = cryptoObj?.randomUUID
    ? cryptoObj.randomUUID()
    : `ct-${Date.now()}-${Math.random().toString(16).slice(2, 10)}`
  return clientToken.value
}

function pickFiles() {
  plusMenuVisible.value = false
  fileInputRef.value?.click()
}

function onFileInputChange(e: Event) {
  const target = e.target as HTMLInputElement
  const files = Array.from(target.files ?? [])
  target.value = ''
  void uploadFiles(files)
}

/** 上传：前端先做「单文件 20MB / 单次 5 个」预校验（后端仍会再校验一遍）。 */
async function uploadFiles(files: File[]) {
  if (!files.length || uploading.value) return
  if (files.length > MAX_FILES_PER_UPLOAD) {
    ElMessage.warning(`单次最多 ${MAX_FILES_PER_UPLOAD} 个文件，本次已忽略多余的 ${files.length - MAX_FILES_PER_UPLOAD} 个`)
    files = files.slice(0, MAX_FILES_PER_UPLOAD)
  }
  const tooBig = files.find(f => f.size > MAX_FILE_SIZE_BYTES)
  if (tooBig) {
    ElMessage.error(`「${tooBig.name}」超过 20MB 上限`)
    return
  }
  const form = new FormData()
  files.forEach(f => form.append('files', f))
  if (activeId.value != null) {
    form.append('conversationId', String(activeId.value))
  } else {
    form.append('clientToken', ensureClientToken())
  }
  uploading.value = true
  try {
    const saved = await clarifyApi.uploadAttachments(form)
    const known = new Set(userAttachments.value.map(a => String(a.id)))
    saved.forEach(item => {
      if (!known.has(String(item.id))) attachments.value.push(item)
    })
    scheduleParsePoll()
  } catch {
    // 拦截器已弹错（400 会带可读原因：超限 / 不支持的类型）
  } finally {
    uploading.value = false
  }
}

/** 移除附件（软删；后端幂等，前端先摘胶囊保证手感）。 */
async function removeAttachment(id: LongId) {
  const before = attachments.value
  attachments.value = attachments.value.filter(a => String(a.id) !== String(id))
  try {
    await clarifyApi.deleteAttachment(id)
  } catch {
    attachments.value = before
  }
}

/** 轮询解析状态：附件从 PENDING/PARSING 到 READY 通常 1~3s。 */
function scheduleParsePoll() {
  if (parsePollTimer != null) return
  let attempts = 0
  parsePollTimer = window.setInterval(async () => {
    attempts += 1
    await refreshAttachments()
    const pending = userAttachments.value.some(a => a.parseStatus === 'PENDING' || a.parseStatus === 'PARSING')
    if (!pending || attempts >= 15) {
      if (parsePollTimer != null) {
        window.clearInterval(parsePollTimer)
        parsePollTimer = null
      }
    }
  }, 2000)
}

async function refreshAttachments() {
  if (activeId.value == null && !clientToken.value) {
    attachments.value = []
    return
  }
  try {
    attachments.value = await clarifyApi.listAttachments(activeId.value, clientToken.value)
  } catch {
    // 清单拉取失败不打断对话：保留现有胶囊，下一轮再试
  }
}

/**
 * 本轮参与的附件 id：<b>三态</b>，与需求对话页同一份口径。
 *
 * <ul>
 *   <li>无排除项 ⇒ {@code null} = <b>未指定</b>，后端按模型判定（{@code attachment_targets}）
 *       收窄，再回落全量；</li>
 *   <li>有排除项且全被排除 ⇒ {@code []} = <b>用户明确一个都不要</b>，后端零注入、不回落；</li>
 *   <li>有排除项但有剩余 ⇒ 剩余 id 列表 = 用户显式指定，优先于模型判定。</li>
 * </ul>
 *
 * <p><b>原实现 {@code ids.length ? ids : null} 是两态</b>：全排除时下发的是 {@code []}，
 * 但只要用户排除了一部分，下发的是「剩余列表」——恰好都对；问题在于「全排除」这一态
 * 当时被下游当成了「未指定」而回落全量（{@code G-045}）。现在下游按 {@code != null} 判分支，
 * 本函数才能如实表达第三种意图。</p>
 */
function effectiveAttachmentIds(): string[] | null {
  if (!excludedAttachmentIds.value.size) return null
  return userAttachments.value
    .filter(a => !excludedAttachmentIds.value.has(String(a.id)))
    .map(a => String(a.id))
}

/**
 * 附件胶囊的状态文案（SKIPPED 必须显式，不能画成加载中）。
 *
 * <p><b>`VU-9` 起图片的 SKIPPED 不再是「未识别」</b>：图片本来就没有文本正文
 * （`ChatAttachmentParseWorker` 对 `ContentKind.MEDIA` 一律 `markSkipped`，那是设计如此，
 * 不是失败）。对图片说「未识别」会让用户以为平台看不了图，而实际上图像内容
 * 已另经图像通道送进模型——这也是计划判据③「清单文案须三态」的前端口径。</p>
 *
 * <p>音视频仍是「未识别」：它们确实没有可用通道（provider 的
 * `capabilities.input` 只含 `text/image`），必须如实告知。</p>
 */
function attachmentStateText(item: ChatAttachmentItem): string {
  switch (item.parseStatus) {
    case 'READY':
      return item.extractedChars ? `${item.extractedChars} 字` : '可读'
    case 'PENDING':
    case 'PARSING':
      return '解析中'
    case 'FAILED':
      return '解析失败'
    case 'SKIPPED':
      return isImageAttachment(item) ? '图片' : '未识别'
    default:
      return ''
  }
}

/**
 * 是否图片附件：`mimeType` 前缀优先，缺失 / octet-stream 时按扩展名兜底。
 *
 * <p>与后端 `ChatAttachmentPromptRenderer#isImageAttachment` 同一判据、同一扩展名集
 * （`AttachmentContentPolicy` 媒体族里的图片子集），只做前端展示用——
 * <b>不参与「能不能送图」的判定</b>（那条判定唯一属于 `AgentChatClientService`，
 * 不变量 I-2：能力位必须按本次实际调用的模型在请求装配层解析，前端判会复刻
 * OpenCode `#60736`）。</p>
 */
function isImageAttachment(item: ChatAttachmentItem): boolean {
  const mime = (item.mimeType ?? '').toLowerCase()
  if (mime && mime !== 'application/octet-stream') return mime.startsWith('image/')
  const name = item.fileName ?? ''
  const dot = name.lastIndexOf('.')
  if (dot < 0 || dot === name.length - 1) return false
  return IMAGE_EXTENSIONS.has(name.slice(dot + 1).toLowerCase())
}

/** 图片扩展名集（仅前端展示判定用；与后端 `IMAGE_EXTENSIONS` 同步）。 */
const IMAGE_EXTENSIONS: ReadonlySet<string> = new Set(['png', 'jpg', 'jpeg', 'gif', 'webp', 'bmp'])

/** 输入框上方的胶囊（技能 + 附件）。 */
const chips = computed(() => {
  const list: Array<{
    key: string
    kind: string
    icon: unknown
    name: string
    state: string
    title: string
    remove?: () => void
    /** ATT-3：附件是否「本轮不参与」；技能胶囊恒 undefined（技能没有参与概念）。 */
    excluded?: boolean
    /** 点击胶囊切换参与态；只有附件胶囊有。 */
    toggle?: () => void
  }> = []
  if (activeSkill.value) {
    list.push({
      key: 'skill',
      kind: 'is-skill',
      icon: activePackageName.value ? Grid : EditPen,
      name: activeSkillLabel.value,
      state: '',
      title: activeSkillHint.value,
      remove: clearSkill
    })
  }
  for (const a of userAttachments.value) {
    const excluded = isAttachmentExcluded(a)
    list.push({
      key: `att-${String(a.id)}`,
      kind: 'is-file',
      icon: Document,
      name: a.fileName,
      state: attachmentStateText(a),
      title: `${a.fileName}${a.parseError ? ' · ' + a.parseError : ''}`
        + ` · ${excluded ? '本轮不参与（点击恢复）' : '本轮参与（点击取消）'}`,
      remove: () => { void removeAttachment(a.id) },
      excluded,
      toggle: () => toggleAttachmentParticipation(a)
    })
  }
  if (uploading.value) {
    list.push({
      key: 'uploading',
      kind: 'is-file',
      icon: Document,
      name: '上传中…',
      state: '',
      title: '附件上传中'
    })
  }
  return list
})

// ── 数据状态 ──
const workbench = ref<Workbench | null>(null)
const detail = ref<ClarifyConversationDetail | null>(null)
const activeId = ref<LongId | null>(null)
const conversations = ref<RequirementConversation[]>([])
// ── GT-14-F2：项目选择 / 人工释放工作区租约 ──
const projectDialogOpen = ref(false)
const projectLoading = ref(false)
const projectBinding = ref(false)
const selectableProjects = ref<SelectableProject[]>([])
const selectableLoaded = ref(false)
const draftProject = ref<SelectableProject | null>(null)
/** 弹层模式随会话态派生：无 activeId = 新会话草稿态 */
const projectDialogMode = computed<'new' | 'existing'>(() => activeId.value == null ? 'new' : 'existing')
const releasingTaskId = ref<string | null>(null)
// ── PA-18 历史对话弹窗（检索 / 游标翻页 / 删除）──
const historyOpen = ref(false)
const historyQuery = ref('')
const historyItems = ref<AssistantConversationHit[]>([])
const historyCursor = ref<string | null>(null)
const historyHasMore = ref(false)
const historyLoading = ref(false)
/** 正在删除的行 id（同一时间只允许一个删除在途，行内显示 loading）。 */
const deletingHistoryId = ref<string | null>(null)
const historyListEl = ref<HTMLElement | null>(null)
const historySearchRef = ref<{ focus: () => void } | null>(null)
/** 请求序号：防抖/翻页并发时丢弃过期响应。 */
let historySeq = 0
let historyTimer: number | undefined
/**
 * Composer「选模型」候选（当前**可用**的纯 LLM 模型）。
 *
 * <p>与 Planner 下拉是两套候选集：工作台选**无角色**模型，需求对话页选**带角色** Planner。
 * 不可用的（无 API Key / 供应商已下架 / 模型停用）由服务端滤掉、不下发——列表底部
 * 的维护指引统一回答「为什么少了某个模型」。</p>
 */
const modelOptions = ref<LlmModelOption[]>([])
/** 模型面板展开态（自定义面板内容，需手动关闭）。 */
const modelPanelVisible = ref(false)
/** 本轮选中的模型（`provider:model`）；null / AUTO_MODEL = 跟随助理 Agent 绑定模型。 */
const selectedModelType = ref<string | null>(null)

// ── 用户偏好（跨刷新/重登保留）──
// 上次所在会话 + 上次手选模型：只影响「新会话」的初始值；已有会话仍以会话钉住的模型为准，
// 避免把 A 会话的选择带到 B 会话（该口径见 selectConversation 的注释）。
const LAST_CONVERSATION_KEY = 'helloai.workbench.lastConversationId'
const LAST_MODEL_KEY = 'helloai.workbench.lastModelType'
// 项目记忆键与需求对话页共用：工作台选过项目，进需求页新建会话也默认它。
const LAST_PROJECT_KEY = 'helloai.workbench.lastProjectId'
/** 上次手选模型（已做可用性校验）；null = 跟随助理 Agent 绑定模型。 */
const preferredModelType = ref<string | null>(readPref(LAST_MODEL_KEY))
const contextUsage = ref<ContextUsage | null>(null)
const quota = ref<QuotaSnapshot[]>([])

const input = ref('')
const sending = ref(false)
/** 发送中的用户消息本地占位文本：流式期间 messages 仍是服务端快照（未含本轮 user），
 *  需本地回显，否则输入框清空后整段等待期间看不到自己刚发的话。收尾重拉 detail 后清空。 */
const pendingUserText = ref('')
const enhancing = ref(false)
const compacting = ref(false)
const stageEl = ref<HTMLElement | null>(null)
/** 会话级联网搜索开关（新会话与进行中会话都可改；助理侧默认关闭，与设计图一致）。 */
const webSearchEnabled = ref(false)
/** 语音输入进行中。 */
const recording = ref(false)

// ── SSE 流式状态（PA-11）：与需求对话同一事件协议 ──
/** 已刷入界面的正文（60ms 节流后累加，避免高频帧打爆渲染）。 */
const streamText = ref('')
/** 思考过程全文（reasoning 帧，80ms 节流）。 */
const thinkingText = ref('')
const thinkingExpanded = ref(true)
/** 思考阶段标记：正文首帧到达即置 false，用于过程区的转圈与强制展开。 */
const reasoningActive = ref(false)
/** 平台动作步骤（progress 帧：检索发起 / 检索结果）。 */
const processSteps = ref<string[]>([])
let streamBuffer = ''
let reasoningBuffer = ''
let streamFlushTimer: number | null = null
let reasoningFlushTimer: number | null = null
/** 当前流式对话的 AbortController（「停止生成」/ 切换会话时中断）。 */
let chatStreamAbort: AbortController | null = null
/** 本轮流式回复所属会话（首帧 session 后确定）；用于收尾时只在仍停留该会话时回写详情。 */
let settlingConversationId: string | null = null

// ── 派生数据 ──
const profile = computed(() => workbench.value?.profile ?? {
  name: 'AI 助手',
  identity: '你的个人助理',
  model: '—',
  skillIds: [],
  greeting: ''
})

const messages = computed(() => detail.value?.messages ?? [])
/** 空闲态 = 没有会话或会话内没有任何消息（设计稿的空态区）。 */
const isIdle = computed(() => messages.value.length === 0)

/** 上轮回复失败后手动重试：ACTIVE 会话且最后一条是已落库的 user 消息（数据驱动，刷新后仍可重试）。 */
const canRetry = computed(() => {
  if (sending.value || activeId.value == null) return false
  if (detail.value?.conversation?.status !== 'ACTIVE') return false
  const list = messages.value
  if (!list.length) return false
  const last = list[list.length - 1]
  return last.role === 'user' && !!last.content?.trim()
})

/** assistant 消息 payload（webSearch / process 过程数据）；非 assistant 或解析失败返回 null。 */
function assistantPayloadOf(msg: RequirementMessage): ClarifyAssistantPayload | null {
  if (msg.role !== 'assistant' || !msg.payload) return null
  try {
    const parsed = JSON.parse(msg.payload)
    return parsed && typeof parsed === 'object' ? parsed as ClarifyAssistantPayload : null
  } catch { return null }
}

/** 消息流渲染行：历史消息的联网搜索 trace 与过程数据从 payload 重建。 */
const renderMessages = computed(() => messages.value.map((msg) => {
  const payload = assistantPayloadOf(msg)
  const webSearch: WebSearchTrace | null = payload?.webSearch ?? null
  const process: RoundProcessTrace | null = payload?.process ?? null
  return { msg, webSearch, process }
}))

/** 历史过程区展开态（同一时间只展开一条）。 */
const expandedHistoryProcess = ref('')
function historyProcessHeadline(process: RoundProcessTrace): string {
  const steps = process.steps?.length ?? 0
  const hasThinking = !!process.thinking
  if (steps > 0 && hasThinking) return `思考与检索过程（${steps} 步）`
  if (steps > 0) return `检索过程（${steps} 步）`
  return '思考过程'
}
function toggleHistoryProcess(id: LongId) {
  const key = String(id)
  expandedHistoryProcess.value = expandedHistoryProcess.value === key ? '' : key
}

/** 过程区是否仍在进行（正文未开始且仍有思考/步骤）——决定转圈图标与是否强制展开。 */
const isProcessRunning = computed(() =>
  !streamText.value && (reasoningActive.value || processSteps.value.length > 0))
/** 过程区标题：进行中显示已执行步数，结束后显示可回看的过程摘要。 */
const processHeadline = computed(() => {
  const stepCount = processSteps.value.length
  if (isProcessRunning.value) {
    return stepCount > 0 ? `思考中…（已 ${stepCount} 步）` : '思考中…'
  }
  return stepCount > 0 ? `思考与检索过程（${stepCount} 步）` : '思考过程'
})
const currentTitle = computed(() => {
  const t = detail.value?.conversation?.title
  return t ? displayTitle(t) : ''
})

const taskOverview = computed(() => workbench.value?.taskOverview ?? {
  inProgressTasks: 0,
  queuedTasks: 0,
  pendingDispatch: 0,
  pendingReview: 0,
  pendingManual: 0
})
const activeAgents = computed(() => workbench.value?.activeAgents ?? [])
/** 被隐藏的外部 Agent 条数（心跳离线，不进候选；内部 LLM 常驻在线不计入）。 */
const hiddenOfflineAgents = computed(() => workbench.value?.hiddenOfflineAgents ?? 0)
const hiddenAgentHint = computed(() =>
  `已隐藏 ${hiddenOfflineAgents.value} 个外部 Agent：心跳离线，不进候选`)
const recentTasks = computed(() => workbench.value?.recentTasks ?? [])
const artifacts = computed(() => workbench.value?.artifacts ?? [])

// ── GT-14-F2：当前项目回显（已有会话以服务端 detail 为准；新会话用草稿项目）──
// 已绑会话按 workspaceProjectId / workspaceProjectName / conversation.workspaceId 解析，
// 不再用「项目默认 workspace」反查；分支按可选列表命中行的 defaultBranch 只读展示。
const currentProject = computed<{ name: string; baseBranch?: string; retired?: boolean } | null>(() => {
  if (activeId.value != null) {
    const wsId = detail.value?.conversation?.workspaceId ?? null
    const pid = detail.value?.workspaceProjectId ?? null
    if (wsId == null && pid == null) return null
    const hit = selectableProjects.value.find(p =>
      (wsId != null && p.workspaceId != null && sameId(p.workspaceId, wsId))
      || (pid != null && sameId(p.id, pid)))
    // create/send 同步返回的 detail 不带 workspace 回显字段：按可选列表回退解析，
    // 解析不到且列表已加载完成才判「已下架」（F15，与需求页同口径）。
    const name = detail.value?.workspaceProjectName || hit?.name || ''
    if (!name) {
      if (!selectableLoaded.value) return null
      return { name: '所属项目已下架，点击重新选择', retired: true }
    }
    return { name, baseBranch: hit?.defaultBranch ?? undefined }
  }
  return draftProject.value
    ? { name: draftProject.value.name, baseBranch: draftProject.value.defaultBranch ?? undefined }
    : null
})

// 右栏各模块固定高度，只展示设计稿约定的条数，其余走「管理 / 查看全部 / 更多」
const visibleAgents = computed(() => activeAgents.value.slice(0, 3))
const visibleTasks = computed(() => recentTasks.value.slice(0, 3))
const visibleArtifacts = computed(() => artifacts.value.slice(0, 2))

/** 任务概况 2×2 计数卡（设计稿：标题 + 数值 + 状态点说明）。 */
const statCards = computed(() => [
  { label: '总任务', value: taskOverview.value.inProgressTasks, hint: `执行中 · 排队中 ${taskOverview.value.queuedTasks}`, color: '#7C5CFC' },
  { label: '待分配', value: taskOverview.value.pendingDispatch, hint: '等待分配', color: '#F59E0B' },
  { label: '待审查', value: taskOverview.value.pendingReview, hint: '等待复核', color: '#0EA5E9' },
  { label: '待人工', value: taskOverview.value.pendingManual, hint: '你的确认', color: '#EF4444' }
])

const canViewQuota = computed(() => auth.hasPermission('quota:view'))
/** 余额 = 金额型供应商求和（额度型百分比不掺入金额）。 */
const totalAmount = computed(() => {
  let sum = 0
  for (const p of quota.value) {
    if (p.available && p.quotaPercent == null && p.amount != null) sum += Number(p.amount)
  }
  return sum
})
const balanceText = computed(() => {
  if (!canViewQuota.value) return '—'
  if (!quota.value.length) return '—'
  if (totalAmount.value === 0) {
    return quota.value.some(p => p.available) ? '已连接' : '—'
  }
  return '¥ ' + totalAmount.value.toLocaleString('zh-CN', { maximumFractionDigits: 2 })
})
/** 助理状态徽标：空闲「已就绪」，一轮对话在跑时「进行中」。 */
const assistantReadyText = computed(() => sending.value ? '进行中' : '已就绪')

/**
 * 当前生效的模型标识（`provider:model`）。
 *
 * <p>优先级：本轮手选 > 会话已钉住的模型 > null（沿用助理 Agent 绑定模型）。
 * 换会话时清掉手选值，避免把 A 会话选的模型带到 B 会话——那会让「chip 显示 X、
 * 实际用 Y 回答」成为可能。</p>
 */
const currentModelType = computed<string | null>(() =>
  selectedModelType.value ?? detail.value?.conversation?.modelType ?? null)

/** chip 文案：命中候选集用模型名，未命中（已下线的历史模型）退回标识尾部。 */
const modelLabel = computed(() => {
  const type = currentModelType.value
  if (!type) return profile.value.model
  const hit = modelOptions.value.find(m => m.modelType === type)
  if (hit) return hit.modelName
  return type.includes(':') ? type.slice(type.indexOf(':') + 1) : type
})

/**
 * chip 悬停说明。未钉模型时 chip 显示助理身份的默认模型（`assistant_profile.model`），
 * 而**实际执行模型由派中的 Planner Agent 决定**——两者当前取值一致（默认 Planner 即绑
 * deepseek-flash），故提示语只讲「默认」，不承诺「本轮一定用它」。
 */
const modelChipTitle = computed(() => currentModelType.value
  ? `本轮模型：${currentModelType.value}（点击切换）`
  : `默认模型：${profile.value.model}（点击切换）`)

/** 当前会话是否已钉住模型（决定下拉里是否还有「自动」项，见模板注释）。 */
const hasPinnedModel = computed(() => !!detail.value?.conversation?.modelType)

/** 上下文占用百分比（0-100），用于输入区上下文按钮与其浮层。 */
const contextRatioPct = computed(() => {
  const ratio = contextUsage.value?.ratio ?? 0
  return Math.min(100, Math.max(0, Math.round(ratio * 100)))
})
// 输入框内圆形占用环：r=13 的周长，按占用比例做 stroke-dashoffset（与需求对话页同口径）
const ctxRingCircumference = 2 * Math.PI * 13
const ctxRingOffset = computed(() => ctxRingCircumference * (1 - contextRatioPct.value / 100))
const ctxRingTitle = computed(() => contextUsage.value
  ? `上下文窗口：已用 ${contextRatioPct.value}%（点击查看明细 / 手动压缩）`
  : '上下文窗口：打开会话后可查看')

// ── 加载 ──
async function loadWorkbench() {
  try {
    workbench.value = await clarifyApi.workbench()
  } catch { /* 拦截器已弹错 */ }
}

async function loadQuota() {
  if (!canViewQuota.value) return
  try {
    quota.value = await quotaApi.overview()
  } catch { /* 拦截器已弹错 */ }
}

/**
 * 拉取「选模型」候选（已注册的纯 LLM 模型）。
 *
 * <p>与 Planner 候选分开拉：工作台选模型、需求对话页选 Planner。接口失败静默降级为
 * 空列表——此时下拉只剩「自动」，用户仍可用助理 Agent 绑定的模型，不阻塞对话。</p>
 */
async function loadModelOptions() {
  try {
    modelOptions.value = await clarifyApi.llmModelOptions()
    // 上次手选的模型可能已停用/下架：清掉记忆，避免 chip 显示一个无法调用的模型
    if (preferredModelType.value && !modelOptions.value.some(m => m.modelType === preferredModelType.value)) {
      preferredModelType.value = null
      writePref(LAST_MODEL_KEY, null)
      if (selectedModelType.value != null) selectedModelType.value = null
    }
  } catch { /* 拦截器已弹错 */ }
}

// ── GT-14-F2：项目选择 ──
function resolveDraftProject() {
  // 列表未成功加载时不解析也不清记忆（避免首屏竞态把上次项目误清）
  if (!selectableLoaded.value) return
  const remembered = readPref(LAST_PROJECT_KEY)
  const hit = remembered
    ? selectableProjects.value.find(p => p.workspaceId != null && sameId(p.workspaceId, remembered)) ?? null
    : null
  draftProject.value = hit
  if (remembered && !hit) writePref(LAST_PROJECT_KEY, null)
}

async function loadSelectableProjects() {
  projectLoading.value = true
  try {
    selectableProjects.value = await projectApi.selectable()
    selectableLoaded.value = true
    resolveDraftProject()
  } catch { /* 拦截器已弹错 */ } finally {
    projectLoading.value = false
  }
}

async function unbindProject() {
  /** 取消分组：新会话清草稿与记忆（纯前端，立即生效）；已有会话调绑定端点传 null（批 1 A1 落地后生效） */
  if (activeId.value == null) {
    draftProject.value = null
    writePref(LAST_PROJECT_KEY, null)
    projectDialogOpen.value = false
    ElMessage.success('已取消项目分组')
    return
  }
  const convId = activeId.value
  projectBinding.value = true
  try {
    await clarifyApi.bindWorkspace(convId, null)
    detail.value = await clarifyApi.detail(convId)
    draftProject.value = null
    writePref(LAST_PROJECT_KEY, null)
    ElMessage.success('已取消项目分组')
    projectDialogOpen.value = false
  } catch { /* 拦截器已弹错：保持原绑定与回显 */ } finally {
    projectBinding.value = false
  }
}

async function chooseProject(project: SelectableProject) {
  if (projectBinding.value) return
  if (project.workspaceId == null) {
    ElMessage.warning('该项目暂无可用工作区，请先派发任务创建后再试')
    return
  }
  if (activeId.value == null) {
    // 新会话：只设草稿 + 写记忆，不发请求（首条消息随建会话落库）
    draftProject.value = project
    writePref(LAST_PROJECT_KEY, String(project.workspaceId))
    projectDialogOpen.value = false
    ElMessage.success(`已选择项目：${project.name}`)
    return
  }
  const convId = activeId.value
  projectBinding.value = true
  try {
    await clarifyApi.bindWorkspace(convId, project.workspaceId)
    detail.value = await clarifyApi.detail(convId)
    draftProject.value = project
    writePref(LAST_PROJECT_KEY, String(project.workspaceId))
    ElMessage.success(`已选择项目：${project.name}`)
    projectDialogOpen.value = false
  } catch { /* 拦截器已弹错：保持原绑定与回显 */ } finally {
    projectBinding.value = false
  }
}

// ── GT-14-F2：人工释放工作区租约（确认弹窗 + 原因必填）──
async function confirmReleaseLease(task: WorkbenchRecentTask) {
  if (releasingTaskId.value) return
  let reason = ''
  try {
    const res = await ElMessageBox.prompt(
      `确认释放任务「${task.title}」占用的工作区租约？释放后将按队列让位给下一个等待任务。`,
      '人工释放工作区租约',
      {
        type: 'warning',
        confirmButtonText: '确认释放',
        cancelButtonText: '取消',
        inputPlaceholder: '释放原因（必填）',
        inputValidator: (value: string) => (value?.trim() ? true : '释放原因不能为空')
      }
    )
    reason = (res.value || '').trim()
  } catch {
    return
  }
  if (!reason) {
    ElMessage.warning('释放原因不能为空')
    return
  }
  releasingTaskId.value = String(task.id)
  try {
    await taskApi.releaseWorkspaceLease(task.id, reason)
    ElMessage.success('工作区租约已释放')
    await loadWorkbench()
  } catch { /* 拦截器已弹错 */ } finally {
    releasingTaskId.value = null
  }
}

async function loadConversations() {
  try {
    conversations.value = await clarifyApi.list('ASSISTANT')
  } catch { /* 拦截器已弹错 */ }
  if (activeId.value != null) return
  if (!conversations.value.length) {
    // 没有任何会话：chip 沿用上次手选模型（无记录即跟随助理 Agent）
    selectedModelType.value = preferredModelType.value
    return
  }
  // 优先回到「上次所在的会话」；它已不存在（被删）时回落最新，并清掉过期指针
  const remembered = readPref(LAST_CONVERSATION_KEY)
  const rememberedHit = remembered == null ? undefined
    : conversations.value.find(c => String(c.id) === remembered)
  const latest = [...conversations.value].sort((a, b) => {
    const ta = a.createTime ? Date.parse(a.createTime) : 0
    const tb = b.createTime ? Date.parse(b.createTime) : 0
    return tb - ta
  })[0]
  const target = rememberedHit ?? latest
  if (!rememberedHit && remembered != null) writePref(LAST_CONVERSATION_KEY, null)
  if (target) void selectConversation(target.id)
}

async function selectConversation(id: LongId) {
  // 切走前中断在跑的流（后端未完成回复不落库；收尾读到新会话时不会覆盖详情）
  chatStreamAbort?.abort()
  activeId.value = id
  writePref(LAST_CONVERSATION_KEY, String(id))
  contextUsage.value = null
  try {
    detail.value = await clarifyApi.detail(id)
    // 会话级状态回填：联网搜索开关取会话原值；技能胶囊按会话重置
    webSearchEnabled.value = detail.value.conversation?.webSearchEnabled === true
    // 模型是会话级钉住值：切会话即清掉【本轮手选】，回落到该会话自己的 modelType。
    // 不清会把 A 会话选的模型带到 B 会话，出现「chip 显示 X、实际用 Y 回答」。
    selectedModelType.value = null
    activeSkill.value = null
    // `G-049`：切会话即重置附件上下文（清单 / 临时批次 / 排除集合三份一起），
    // 否则上一会话「不参与」的附件会把新会话的附件误判成排除态。
    // 清单清空不冲突：下面 refreshAttachments 会按新会话重拉。
    resetAttachmentState()
    await scrollToBottom()
    void loadContextUsage()
    void refreshAttachments()
  } catch { /* 拦截器已弹错 */ }
}

function startNew() {
  // GT-14-F2 A6（口径开关 ③）：当前会话已绑有效项目 ⇒ 新会话沿用当前项目；
  // 未绑项目（通用对话）或本就是新会话态 ⇒ 沿用现有草稿项目/记忆，不清空。
  if (activeId.value != null) {
    const boundWs = detail.value?.conversation?.workspaceId ?? null
    const pid = detail.value?.workspaceProjectId ?? null
    if (boundWs != null && selectableLoaded.value) {
      const hit = selectableProjects.value.find(p =>
        p.workspaceId != null && sameId(p.workspaceId, boundWs))
        ?? selectableProjects.value.find(p =>
          p.workspaceId != null && pid != null && sameId(p.id, pid))
        ?? null
      draftProject.value = hit
      writePref(LAST_PROJECT_KEY, hit?.workspaceId != null ? String(hit.workspaceId) : null)
    }
  }
  chatStreamAbort?.abort()
  activeId.value = null
  detail.value = null
  contextUsage.value = null
  input.value = ''
  // 联网搜索是会话级开关：新会话无历史值，回到默认关闭（与设计稿、与后端
  // assistantCreate 的默认值一致），避免沿用上个会话的开关造成语义漂移
  webSearchEnabled.value = false
  // 新会话没有已钉模型：回到「上次手选模型」（无记录则跟随助理 Agent 绑定模型）
  writePref(LAST_CONVERSATION_KEY, null)
  selectedModelType.value = preferredModelType.value
  activeSkill.value = null
  // `G-049`：新会话从零开始，附件清单 / 临时批次 / 排除集合一并清空
  resetAttachmentState()
}

async function loadContextUsage() {
  if (activeId.value == null) return
  try {
    contextUsage.value = await clarifyApi.contextWindow(activeId.value)
  } catch { /* 拦截器已弹错 */ }
}

// ── 发送（SSE 流式，与需求对话同一事件协议）──
function onEnter() {
  void send()
}

async function send() {
  const text = input.value.trim()
  if (!text || sending.value) return
  const existing = activeId.value
  const webSearch = webSearchEnabled.value
  const skill = activeSkill.value
  const attachmentIds = effectiveAttachmentIds()
  // 本轮钉住的模型：只有【用户显式选过】才下发。传 null = 由服务端沿用会话已钉模型
  // 或助理 Agent 绑定模型——两者口径不同，不能在前端把 null 折成"默认值"再发。
  const modelType = selectedModelType.value
  sending.value = true
  pendingUserText.value = text
  input.value = ''
  resetStreamState()
  // 收尾落点：已有会话立即可知；新会话等首帧 session 再确定
  settlingConversationId = existing != null ? String(existing) : null
  const abort = new AbortController()
  chatStreamAbort = abort
  // done/error/abort 后的详情收尾是异步的：在 finally 里等它完成再撤占位，避免闪一下空白
  let settleTask: Promise<void> = Promise.resolve()
  let failureMessage: string | null = null
  const handlers: ChatStreamHandlers = {
    onSession: (id) => {
      // 新会话首帧：确定会话 id，后续停止/收尾都落到它；附件批次已被后端认领
      activeId.value = id
      writePref(LAST_CONVERSATION_KEY, String(id))
      settlingConversationId = id
      clientToken.value = null
    },
    onToken: (token) => appendStreamToken(token),
    onReasoning: (text) => appendStreamReasoning(text),
    onProgress: (text) => appendProcessStep(text),
    onDone: () => { settleTask = settleStream(true) },
    onError: (message) => {
      failureMessage = message
      ElMessage.error(message)
      settleTask = settleStream(false)
    },
    onAbort: () => { settleTask = settleStream(false) }
  }
  try {
    if (existing != null) {
      await streamAssistantSend(existing, text, webSearch, skill,
        handlers, abort.signal, attachmentIds, modelType)
    } else {
      // 工作台不选 Planner（那是需求对话页的职责），plannerAgentId 一律 null = 系统自动挑助理
      await streamAssistantCreate(text, null, webSearch, skill,
        handlers, abort.signal, clientToken.value, attachmentIds, modelType,
        draftProject.value?.workspaceId ?? null)
    }
  } finally {
    await settleTask
    // 用户消息未落库（建会/发消息前就失败）时把原文还回输入框，避免丢失
    if (failureMessage != null && !input.value) {
      const last = messages.value[messages.value.length - 1]
      const persisted = activeId.value != null
        && !!last && last.role === 'user'
        && (last.content ?? '').trim() === text
      if (!persisted) input.value = text
    }
    chatStreamAbort = null
    cleanupStreamTimers()
    pendingUserText.value = ''
    sending.value = false
  }
}

/** 手动重试上轮失败：复用最后一条 user 消息续跑（后端 prepareRound 幂等，不重复落 user）。 */
async function retryLast() {
  const id = activeId.value
  if (id == null || sending.value) return
  const last = messages.value[messages.value.length - 1]
  if (!last || last.role !== 'user') return
  const text = (last.content ?? '').trim()
  if (!text) return
  const webSearch = webSearchEnabled.value
  const skill = activeSkill.value
  const attachmentIds = effectiveAttachmentIds()
  const modelType = selectedModelType.value
  sending.value = true
  resetStreamState()
  settlingConversationId = String(id)
  const abort = new AbortController()
  chatStreamAbort = abort
  let settleTask: Promise<void> = Promise.resolve()
  const handlers: ChatStreamHandlers = {
    onToken: (token) => appendStreamToken(token),
    onReasoning: (reasoning) => appendStreamReasoning(reasoning),
    onProgress: (step) => appendProcessStep(step),
    onDone: () => { settleTask = settleStream(true) },
    onError: (message) => {
      ElMessage.error(message)
      settleTask = settleStream(false)
    },
    onAbort: () => { settleTask = settleStream(false) }
  }
  try {
    await streamAssistantSend(id, text, webSearch, skill,
      handlers, abort.signal, attachmentIds, modelType)
  } finally {
    await settleTask
    chatStreamAbort = null
    cleanupStreamTimers()
    pendingUserText.value = ''
    sending.value = false
  }
}

/**
 * 重新生成最后一条助手回复（`PA-16`）：不新增 user 消息，后端替换原回复；
 * 前端复用同一套流式帧与收尾逻辑（done 后重拉详情，旧回复已被逻辑删除）。
 */
async function regenerateLast() {
  const id = activeId.value
  if (id == null || sending.value) return
  sending.value = true
  resetStreamState()
  settlingConversationId = String(id)
  const abort = new AbortController()
  chatStreamAbort = abort
  let settleTask: Promise<void> = Promise.resolve()
  const handlers: ChatStreamHandlers = {
    onToken: (token) => appendStreamToken(token),
    onReasoning: (text) => appendStreamReasoning(text),
    onProgress: (text) => appendProcessStep(text),
    onDone: () => { settleTask = settleStream(true) },
    onError: (message) => {
      ElMessage.error(message)
      settleTask = settleStream(false)
    },
    onAbort: () => { settleTask = settleStream(false) }
  }
  try {
    await streamAssistantRegenerate(id, webSearchEnabled.value, handlers, abort.signal)
  } finally {
    await settleTask
    chatStreamAbort = null
    cleanupStreamTimers()
    sending.value = false
  }
}

/** 流收尾：冲残留缓冲 → 拉详情对齐落库全文（含过程 payload）→ 刷新侧栏统计。 */
async function settleStream(ok: boolean) {
  flushStreamText()
  flushReasoningText()
  const id = settlingConversationId
  settlingConversationId = null
  if (id != null) {
    try {
      const fresh = await clarifyApi.detail(id)
      // 切换会话后旧流的收尾不得覆盖新会话详情
      if (String(activeId.value ?? '') === id) {
        detail.value = fresh
        webSearchEnabled.value = fresh.conversation?.webSearchEnabled === true
      }
      void loadConversations()
      void loadContextUsage()
      void refreshAttachments()
    } catch {
      // 拦截器已弹错；成功语义下额外提示，避免用户以为回复丢失
      if (ok) ElMessage.warning('回复已生成，但详情刷新失败，请重新进入会话查看')
    }
  }
  resetStreamState()
  await scrollToBottom()
}

/** 正文增量：思考阶段结束即自动折叠过程区；60ms 节流后刷入界面。 */
function appendStreamToken(token: string) {
  if (reasoningActive.value) {
    reasoningActive.value = false
    thinkingExpanded.value = false
  }
  streamBuffer += token
  if (streamFlushTimer == null) {
    streamFlushTimer = window.setTimeout(() => {
      streamFlushTimer = null
      flushStreamText()
      void scrollToBottom()
    }, 60)
  }
}

function flushStreamText() {
  if (streamFlushTimer != null) {
    window.clearTimeout(streamFlushTimer)
    streamFlushTimer = null
  }
  if (streamBuffer) {
    streamText.value += streamBuffer
    streamBuffer = ''
  }
}

/** 思考增量：独立缓冲 + 更短节流（高频小帧，用户要看到「在动」）。 */
function appendStreamReasoning(text: string) {
  reasoningActive.value = true
  reasoningBuffer += text
  if (reasoningFlushTimer == null) {
    reasoningFlushTimer = window.setTimeout(() => {
      reasoningFlushTimer = null
      flushReasoningText()
      void scrollToBottom()
    }, 80)
  }
}

function flushReasoningText() {
  if (reasoningFlushTimer != null) {
    window.clearTimeout(reasoningFlushTimer)
    reasoningFlushTimer = null
  }
  if (reasoningBuffer) {
    thinkingText.value += reasoningBuffer
    reasoningBuffer = ''
  }
}

/** 过程步骤（progress 帧）：一行一条，按到达顺序追加。 */
function appendProcessStep(text: string) {
  if (!text) return
  processSteps.value = [...processSteps.value, text]
  void scrollToBottom()
}

/** 流式状态复位（正文/思考/步骤/缓冲/定时器）。 */
function resetStreamState() {
  streamText.value = ''
  thinkingText.value = ''
  thinkingExpanded.value = true
  reasoningActive.value = false
  processSteps.value = []
  streamBuffer = ''
  reasoningBuffer = ''
  cleanupStreamTimers()
}

function cleanupStreamTimers() {
  if (streamFlushTimer != null) {
    window.clearTimeout(streamFlushTimer)
    streamFlushTimer = null
  }
  if (reasoningFlushTimer != null) {
    window.clearTimeout(reasoningFlushTimer)
    reasoningFlushTimer = null
  }
}

/** 停止生成：中断 SSE → 后端 dispose LLM 订阅，未完成回复不落库；收尾拉详情保留已落库的 user 消息。 */
function stopGenerating() {
  if (!chatStreamAbort) return
  chatStreamAbort.abort()
  ElMessage.info('已停止生成')
}

async function scrollToBottom() {
  await nextTick()
  if (stageEl.value) stageEl.value.scrollTop = stageEl.value.scrollHeight
}

function useSuggestion(prompt: string) {
  input.value = prompt
}

// ── 消息操作 ──
async function copyMessage(m: RequirementMessage) {
  try {
    await navigator.clipboard.writeText(m.content)
    ElMessage.success('已复制')
  } catch {
    ElMessage.warning('复制失败，请手动选择文本')
  }
}

// ── G-059：工作台「转任务」消息勾选（默认不选；全选/取消全选互斥置灰）──────────
const convertMode = ref(false)
const convertForkedMessageId = ref<LongId | null>(null)
const convertSelectedIds = ref<string[]>([])
const convertSubmitting = ref(false)
const convertMessageList = computed<RequirementMessage[]>(() => messages.value)
const convertSelectionEmpty = computed(() => convertSelectedIds.value.length === 0)
const convertAllSelected = computed(() => convertMessageList.value.length > 0
  && convertMessageList.value.every((x) => convertSelectedIds.value.includes(String(x.id))))
const isConvertSelected = (m: RequirementMessage) => convertSelectedIds.value.includes(String(m.id))
const onConvertCheckboxChange = (m: RequirementMessage, value: unknown) => {
  const id = String(m.id)
  const set = new Set(convertSelectedIds.value)
  if (value) set.add(id); else set.delete(id)
  convertSelectedIds.value = [...set]
}
const convertSelectAll = () => {
  convertSelectedIds.value = convertMessageList.value.map((x) => String(x.id))
}
const convertClearAll = () => {
  convertSelectedIds.value = []
}
async function toTask(m: RequirementMessage) {
  if (activeId.value == null) return
  // 微信式行内勾选：进入选择模式（消息左侧出现 checkbox），确认时再创建需求会话
  convertForkedMessageId.value = m.id
  convertSelectedIds.value = []
  convertMode.value = true
}
function cancelConvert() {
  convertMode.value = false
  convertSelectedIds.value = []
}
async function confirmConvert() {
  if (activeId.value == null || convertSubmitting.value || convertSelectionEmpty.value) return
  convertSubmitting.value = true
  try {
    const newId = await clarifyApi.assistantCreateTaskFromContext(
      activeId.value, convertForkedMessageId.value, convertSelectedIds.value)
    convertMode.value = false
    router.push({ path: '/requirement-chat', query: { id: newId } })
  } catch {
    // 拦截器已统一弹错
  } finally {
    convertSubmitting.value = false
  }
}

// ── 工具栏 ──
/**
 * 模型面板选中：`AUTO_MODEL` 清空手选（跟随助理 Agent 绑定模型），否则钉住该模型。
 *
 * <p>只改本地态，不立即落库：真正的「钉住」由下一轮请求带 modelType 触发，
 * 服务端在那一轮把它写到会话上。这样「选了但没发」不会产生一条无意义的会话变更。</p>
 */
function onModelCommand(cmd: string) {
  selectedModelType.value = cmd === AUTO_MODEL ? null : cmd
  // 记住本次手选：下次新会话 / F5 后沿用它；AUTO_MODEL 表示回到「跟随助理 Agent」，清掉记录
  preferredModelType.value = selectedModelType.value
  writePref(LAST_MODEL_KEY, preferredModelType.value)
  modelPanelVisible.value = false
}

/** 面板条目的第二行：供应商 · 状态。状态位取「已启用」，供应商默认模型额外标注。 */
function modelDesc(opt: LlmModelOption) {
  return `${opt.providerName} · 已启用${opt.defaultModel ? ' · 默认' : ''}`
}

async function optimizeInput() {
  const text = input.value.trim()
  if (!text || enhancing.value) return
  enhancing.value = true
  try {
    const r = await promptEnhanceApi.enhance(text)
    input.value = r.optimizedPrompt || text
    ElMessage.success('已优化输入')
  } catch {
    // 拦截器已统一弹错
  } finally {
    enhancing.value = false
  }
}

async function compactContext() {
  if (activeId.value == null || compacting.value) return
  compacting.value = true
  try {
    // 与 RequirementChat 同一口径：区分「已压缩 / 无需压缩」，并回报压缩前后占用比
    const result = await clarifyApi.compact(activeId.value)
    if (result.compacted) {
      ElMessage.success(`已压缩 ${result.evictedMessages} 条（${Math.round(result.beforeRatio * 100)}% → ${Math.round(result.afterRatio * 100)}%）`)
    } else {
      ElMessage.info(`未压缩：${result.reason}`)
    }
    await loadContextUsage()
  } catch {
    // 拦截器已统一弹错
  } finally {
    compacting.value = false
  }
}

// ── 语音输入（设计稿右侧麦克风图标）──
/** 浏览器 Web Speech API 的最小结构（TS 标准库未收录 SpeechRecognition）。 */
interface SpeechRecognitionLike {
  lang: string
  continuous: boolean
  interimResults: boolean
  start(): void
  stop(): void
  onresult: ((e: { results?: ArrayLike<ArrayLike<{ transcript: string }>> }) => void) | null
  onerror: ((e: { error?: string }) => void) | null
  onend: (() => void) | null
}
type SpeechRecognitionCtor = new () => SpeechRecognitionLike

function speechRecognitionCtor(): SpeechRecognitionCtor | null {
  const w = window as unknown as {
    SpeechRecognition?: SpeechRecognitionCtor
    webkitSpeechRecognition?: SpeechRecognitionCtor
  }
  return w.SpeechRecognition ?? w.webkitSpeechRecognition ?? null
}

const micSupported = computed(() => speechRecognitionCtor() !== null)
const micTitle = computed(() => (micSupported.value
  ? '语音输入（暂未开放）'
  : '当前浏览器不支持语音输入'))

let recognition: SpeechRecognitionLike | null = null

function toggleMic() {
  if (recording.value) {
    recognition?.stop()
    return
  }
  const Ctor = speechRecognitionCtor()
  if (!Ctor) {
    ElMessage.warning('当前浏览器不支持语音输入')
    return
  }
  try {
    const r = new Ctor()
    r.lang = 'zh-CN'
    r.continuous = false
    r.interimResults = false
    r.onresult = (e) => {
      const parts: string[] = []
      const results = e.results ?? []
      for (let i = 0; i < results.length; i++) {
        const alt = results[i]?.[0]
        if (alt?.transcript) parts.push(alt.transcript)
      }
      const text = parts.join('').trim()
      if (text) input.value = text
    }
    r.onerror = (e) => {
      ElMessage.warning(`语音识别失败：${e?.error ?? '未知错误'}`)
    }
    r.onend = () => {
      recording.value = false
      recognition = null
    }
    r.start()
    recognition = r
    recording.value = true
  } catch {
    recording.value = false
    recognition = null
    ElMessage.warning('无法启动语音输入，请检查麦克风权限')
  }
}

// ── PA-18 历史对话弹窗 ──
function openHistory() {
  historyOpen.value = true
  historyQuery.value = ''
  historyItems.value = []
  historyCursor.value = null
  historyHasMore.value = false
  historyLoading.value = false
  historySeq++
  window.clearTimeout(historyTimer)
  void loadHistoryPage(true)
}

/** 300ms 防抖：输入变化即清空当前页并重新拉第一页；过期响应按序号丢弃。 */
function onHistoryInput() {
  if (!historyOpen.value) return
  window.clearTimeout(historyTimer)
  historyTimer = window.setTimeout(() => {
    historyItems.value = []
    historyCursor.value = null
    historyHasMore.value = false
    void loadHistoryPage(true)
  }, 300)
}

async function loadHistoryPage(reset: boolean) {
  if (!reset && (historyLoading.value || !historyHasMore.value)) return
  const seq = ++historySeq
  historyLoading.value = true
  try {
    const page = await clarifyApi.assistantSearch({
      q: historyQuery.value.trim() || undefined,
      cursor: reset ? null : historyCursor.value,
      limit: 20
    })
    if (seq !== historySeq) return
    historyItems.value = reset ? page.items : [...historyItems.value, ...page.items]
    historyCursor.value = page.nextCursor
    historyHasMore.value = page.hasMore
  } catch {
    // 拦截器已统一弹错
  } finally {
    if (seq === historySeq) historyLoading.value = false
  }
}

/** 距底部 80px 内自动翻页。 */
function onHistoryScroll() {
  const el = historyListEl.value
  if (!el || historyLoading.value || !historyHasMore.value) return
  if (el.scrollHeight - el.scrollTop - el.clientHeight < 80) {
    void loadHistoryPage(false)
  }
}

/** 点行打开：已是当前会话只关闭弹窗；否则切会话。 */
function openHistoryItem(item: AssistantConversationHit) {
  historyOpen.value = false
  if (String(item.id) !== String(activeId.value)) void selectConversation(item.id)
}

/**
 * 删除历史对话：确认文案必须区分「会话从历史移除」与「附件/解析内容永久删除」；
 * 当前会话生成中禁用；删除当前会话则中断流并回到新话题空闲态。
 */
async function confirmDeleteHistory(item: AssistantConversationHit) {
  if (deletingHistoryId.value) return
  if (sending.value && String(activeId.value) === String(item.id)) {
    ElMessage.warning('生成中，请稍后再删除')
    return
  }
  try {
    await ElMessageBox.confirm(
      '删除后，该对话将从历史中移除，附件文件及其解析内容将被永久删除。'
      + '若该对话曾用于创建任务，任务本身不受影响，但来源消息追溯可能丢失。',
      `删除「${displayTitle(item.title) || '未命名对话'}」？`,
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  const id = String(item.id)
  deletingHistoryId.value = id
  try {
    await clarifyApi.deleteAssistantConversation(item.id)
    historyItems.value = historyItems.value.filter(i => String(i.id) !== id)
    conversations.value = conversations.value.filter(c => String(c.id) !== id)
    if (String(activeId.value) === id) {
      chatStreamAbort?.abort()
      startNew()
      writePref(LAST_CONVERSATION_KEY, null)
    }
    ElMessage.success('已删除对话')
    // 删掉一页末尾行后补拉，避免列表已到底却仍显示「加载中/可继续滚动」的错觉
    if (historyHasMore.value && historyItems.value.length < 10) void loadHistoryPage(false)
  } catch {
    // 拦截器已统一弹错（活跃技能 409 会显示后端文案）
  } finally {
    deletingHistoryId.value = null
  }
}

// ── 顶栏 / 右栏菜单 ──
function onTopCommand(cmd: string) {
  if (cmd === 'new') startNew()
  else if (cmd === 'chat') router.push('/requirement-chat')
}

// ── 产物 ──
function sizeLabel(bytes?: number | null): string {
  if (!bytes || bytes <= 0) return '—'
  if (bytes >= 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`
  return `${Math.max(1, Math.round(bytes / 1024))} KB`
}

async function downloadArtifact(item: ArtifactItem) {
  try {
    const resp = item.source === 'execution'
      ? await clarifyApi.executionArtifactDownloadBlob(item.id)
      : await clarifyApi.attachmentDownloadBlob(item.id)
    saveBlobResponse(resp, item.fileName || 'artifact')
  } catch {
    // 拦截器已统一弹错
  }
}

// ── 展示辅助 ──
/** 剥掉会话标题里的内部技能前缀（展示层剥离，库里不动）。 */
function displayTitle(title: string | null | undefined): string {
  const raw = (title ?? '').trim()
  const stripped = raw.replace(/^\[skill:[A-Za-z0-9][A-Za-z0-9._-]*]\s*/i, '').trim()
  return stripped || raw
}

/** 消息气泡下的时间只取时分（设计稿 "13:12"）。 */
function messageTime(createTime: string): string {
  return splitDateTime(createTime)?.time.slice(0, 5) ?? ''
}

const TASK_STATUS_COLOR: Record<string, string> = {
  PENDING: '#94A3B8',
  PLANNING: '#F59E0B',
  // 待确认草案：同一暖色系但更浅，与「正在跑」区分开
  AWAITING_PLAN_CONFIRM: '#FBBF24',
  QUEUED: '#A78BFA',
  IN_PROGRESS: '#0EA5E9',
  DONE: '#10B981',
  CANCELLED: '#CBD5E1'
}
function taskStatusColor(status: string | null): string {
  return TASK_STATUS_COLOR[status ?? ''] ?? '#94A3B8'
}
function taskStatusLabel(status: string | null): string {
  const map: Record<string, string> = {
    PENDING: '待规划',
    PLANNING: '拆解中',
    AWAITING_PLAN_CONFIRM: '待确认草案',
    QUEUED: '排队中',
    IN_PROGRESS: '进行中',
    DONE: '已完成',
    CANCELLED: '已取消'
  }
  return map[status ?? ''] ?? '进行中'
}
function taskTagStyle(status: string | null) {
  const color = taskStatusColor(status)
  return { color, background: color + '1A' }
}
function agentStatusLabel(status: string | null | undefined): string {
  switch (status) {
    case 'RUNNING': return '运行中'
    case 'REVIEWING': return '审核中'
    default: return '待命中'
  }
}
/** 状态配色：运行中=主色紫、审核中=橙、待命中=灰（与任务概况卡片的语义色一致）。 */
function agentStatusClass(a: WorkbenchActiveAgent): string {
  switch (a.status) {
    case 'RUNNING': return 'is-running'
    case 'REVIEWING': return 'is-reviewing'
    default: return 'is-standby'
  }
}
function agentRoleClass(a: WorkbenchActiveAgent): string {
  return a.role === 'REVIEWER' ? 'is-reviewer' : 'is-executor'
}
function agentIcon(a: WorkbenchActiveAgent) {
  return a.role === 'REVIEWER' ? Stamp : Tools
}
/** 行悬浮说明：角色 + 接入类型 + 当前状态与负载。 */
function agentTitle(a: WorkbenchActiveAgent): string {
  const role = a.role === 'REVIEWER' ? '复核 Agent' : '执行 Agent'
  const access = a.internal ? '平台内 LLM' : '外部 Agent'
  const load = a.runningCount > 0 ? `，${a.runningCount} 个子任务在跑` : ''
  return `${role} · ${access} · ${agentStatusLabel(a.status)}${load}`
}

// ── SSE：任务状态变化即刷新右侧聚合 ──
let streamAbort: AbortController | null = null
let reconnectTimer: ReturnType<typeof setTimeout> | null = null

function startStream() {
  streamAbort?.abort()
  const ctrl = new AbortController()
  streamAbort = ctrl
  void streamWorkbenchEvents({
    onTaskChange: () => { void loadWorkbench() },
    // HRD-11：401 已由 streamWorkbenchEvents 触发登出；停止重连（不每 5 秒无限刷）
    onUnauthorized: () => {
      if (reconnectTimer) {
        clearTimeout(reconnectTimer)
        reconnectTimer = null
      }
      ctrl.abort()
    },
    onClosed: () => {
      if (ctrl.signal.aborted) return
      reconnectTimer = setTimeout(startStream, 5000)
    }
  }, ctrl.signal)
}

onMounted(() => {
  void loadWorkbench()
  void loadQuota()
  void loadModelOptions()
  void loadSelectableProjects()
  void loadConversations()
  startStream()
})

onBeforeUnmount(() => {
  streamAbort?.abort()
  chatStreamAbort?.abort()
  if (reconnectTimer) clearTimeout(reconnectTimer)
  if (parsePollTimer != null) window.clearInterval(parsePollTimer)
  recognition?.stop()
})
</script>

<style scoped>
/* ── 工作台配色令牌（Calicat 设计稿「HelloAI 个人工作台」）
   浅色取设计稿原值，暗色给等价暗色版本；仅本页作用域生效。 ── */
.wb-page {
  --wb-main-bg: #FFFFFF;
  --wb-panel-bg: #FAFAFD;
  --wb-card-border: #EEEDF4;
  --wb-divider: #ECEBF3;
  --wb-tint: #F5F2FF;
  --wb-tint-border: #EDE7FF;
  --wb-chip: #F0EFF6;
  --wb-chip-soft: #F7F6FB;
  --wb-ink: #2B2836;
  --wb-ink-strong: #1F1D2B;
  --wb-ink-sub: #8A8798;
  --wb-ink-faint: #B0ADBE;
  --wb-primary: #7C5CFC;
  --wb-primary-text: #6D4AFF;
  --wb-shadow-card: 0 2px 8px rgba(31, 29, 43, 0.03);
  --wb-input-border: #E9E8F2;
  --wb-shadow-input: 0 8px 24px rgba(31, 29, 43, 0.06);
  --wb-dot-purple: #7C5CFC;
  --wb-dot-amber: #F59E0B;
  --wb-dot-sky: #0EA5E9;
  --wb-dot-red: #EF4444;
  --wb-dot-gray: #94A3B8;
  /* 主内容列宽：设计稿只定了 1440 基准（消息列表 744 + 左右 36 内边距 = 816），
     大屏由文件末尾「大屏列宽」媒体查询逐档放宽，避免 1920 下单侧留白 249px。 */
  --wb-col: 816px;

  display: flex;
  align-items: stretch;
  height: calc(100dvh - clamp(16px, 2vw, 32px) * 2);
  min-height: 0;
  overflow: hidden;
  background: var(--wb-main-bg);
  border: 1px solid var(--wb-card-border);
  border-radius: 16px;
}

html.dark .wb-page {
  --wb-main-bg: #121828;
  --wb-panel-bg: #0F1420;
  --wb-card-border: #242D47;
  --wb-divider: #1C2438;
  --wb-tint: rgba(124, 92, 252, 0.16);
  --wb-tint-border: rgba(124, 92, 252, 0.30);
  --wb-chip: rgba(255, 255, 255, 0.08);
  --wb-chip-soft: rgba(255, 255, 255, 0.06);
  --wb-ink: #EEF2F8;
  --wb-ink-strong: #F5F7FB;
  --wb-ink-sub: #A9B4C7;
  --wb-ink-faint: #7C8AA0;
  --wb-primary: #8B6BFF;
  --wb-primary-text: #A78BFA;
  --wb-shadow-card: 0 2px 8px rgba(0, 0, 0, 0.30);
  --wb-input-border: rgba(124, 92, 252, 0.35);
  --wb-shadow-input: 0 8px 24px rgba(0, 0, 0, 0.36);
}

/* ══════════ 中间主区 ══════════ */
.wb-main {
  flex: 1 1 auto;
  min-width: 0;
  min-height: 0;
  display: flex;
  flex-direction: column;
  background: var(--wb-main-bg);
}

/* ── 顶部标题栏（68px） ── */
.wb-topbar {
  height: 68px;
  flex-shrink: 0;
  padding: 0 36px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
}
.wb-topbar-id {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
}
.wb-topbar-avatar {
  width: 36px;
  height: 36px;
  flex-shrink: 0;
  border-radius: 12px;
  background: var(--wb-tint);
  border: 1px solid var(--wb-tint-border);
  color: var(--wb-primary);
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 17px;
}
.wb-topbar-text {
  min-width: 0;
}
.wb-topbar-name {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 15px;
  font-weight: 600;
  color: var(--wb-ink-strong);
}
.wb-topbar-name-text {
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.wb-topbar-conv-chip {
  max-width: 220px;
  padding: 1px 8px;
  border-radius: 5px;
  background: var(--wb-tint);
  color: var(--wb-primary-text);
  font-size: 11px;
  font-weight: 500;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.wb-topbar-sub {
  margin-top: 2px;
  font-size: 11px;
  color: var(--wb-ink-sub);
}
.wb-topbar-ops {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}
.wb-model-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 32px;
  padding: 0 10px;
  border-radius: 8px;
  border: 1px solid var(--wb-card-border);
  background: var(--wb-main-bg);
  color: var(--wb-ink);
  font-size: 12px;
}
.wb-model-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: #10B981;
}
.wb-icon-btn {
  width: 32px;
  height: 32px;
  border: none;
  border-radius: 8px;
  background: var(--wb-chip-soft);
  color: var(--wb-ink-sub);
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 15px;
  transition: background 0.15s, color 0.15s;
}
.wb-icon-btn:hover {
  background: var(--wb-chip);
  color: var(--wb-ink-strong);
}

/* ── 舞台 ── */
.wb-stage {
  flex: 1 1 auto;
  min-height: 0;
  overflow-y: auto;
}

/* ── 空闲态 ── */
.wb-idle {
  min-height: 100%;
  padding: 40px 36px;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
}
.wb-idle-icon {
  width: 60px;
  height: 60px;
  border-radius: 18px;
  background: var(--wb-tint);
  border: 1px solid var(--wb-tint-border);
  box-shadow: 0 6px 18px rgba(124, 92, 252, 0.10);
  color: var(--wb-primary);
  font-size: 26px;
  display: flex;
  align-items: center;
  justify-content: center;
}
.wb-idle-title {
  margin: 20px 0 0;
  font-size: 22px;
  font-weight: 600;
  color: var(--wb-ink-strong);
}
.wb-idle-desc {
  margin: 10px 0 0;
  font-size: 13px;
  line-height: 1.6;
  color: var(--wb-ink-sub);
  text-align: center;
  max-width: 560px;
}
.wb-suggestions {
  margin-top: 32px;
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
  width: 100%;
  max-width: 760px;
}
.wb-suggestion {
  text-align: left;
  padding: 14px;
  border-radius: 12px;
  border: 1px solid var(--wb-card-border);
  background: var(--wb-main-bg);
  box-shadow: var(--wb-shadow-card);
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 6px;
  transition: border-color 0.15s, transform 0.15s;
}
.wb-suggestion:hover {
  border-color: var(--wb-primary);
  transform: translateY(-1px);
}
.wb-suggestion-icon {
  width: 28px;
  height: 28px;
  border-radius: 9px;
  background: var(--wb-tint);
  color: var(--wb-primary);
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 15px;
}
.wb-suggestion-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--wb-ink-strong);
}
.wb-suggestion-desc {
  font-size: 11px;
  color: var(--wb-ink-sub);
}

/* ── 对话态（设计稿：消息列表 744 宽 + 区域左右 36 内边距 + 条目间距 20） ── */
.wb-thread {
  width: 100%;
  max-width: var(--wb-col);
  margin: 0 auto;
  padding: 28px 36px;
  display: flex;
  flex-direction: column;
  gap: 20px;
  min-width: 0;
}
.wb-msg {
  display: flex;
  gap: 12px;
  align-items: flex-start;
  min-width: 0;
}
.wb-msg.is-user {
  justify-content: flex-end;
}
.wb-msg-avatar {
  width: 28px;
  height: 28px;
  flex-shrink: 0;
  border-radius: 8px;
  background: var(--wb-tint);
  color: var(--wb-primary);
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 14px;
}
.wb-msg-col {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
/* 助手消息占满头像右侧（设计稿 704 = 744 - 28 头像 - 12 间距） */
.wb-msg.is-assistant .wb-msg-col {
  flex: 1 1 auto;
  gap: 12px;
}
.wb-msg.is-user .wb-msg-col {
  flex: 0 1 auto;
  align-items: flex-end;
}
.wb-bubble {
  max-width: 100%;
  color: var(--wb-ink);
  font-size: 14px;
  line-height: 1.7;
  word-break: break-word;
  overflow-wrap: anywhere;
}
.wb-bubble.is-user {
  background: var(--wb-tint);
  border-radius: 14px 4px 14px 14px;
  padding: 12px 16px;
  white-space: pre-wrap;
  max-width: 520px;
}
/* 用户消息元信息（设计稿：气泡下方右侧，时间 + 20px 圆形头像） */
.wb-msg-meta {
  display: flex;
  align-items: center;
  gap: 6px;
}
.wb-msg-time {
  font-size: 10px;
  color: var(--wb-ink-faint);
}
.wb-msg-me {
  width: 20px;
  height: 20px;
  border-radius: 9999px;
  background: var(--wb-tint);
  color: var(--wb-primary);
  display: grid;
  place-items: center;
  font-size: 10px;
}
/* 助手空回复（模型侧失败返回空内容）：给出可读提示，避免渲染成空白气泡 */
.wb-msg-empty {
  padding: 10px 14px;
  border: 1px dashed var(--wb-card-border);
  border-radius: 10px;
  color: var(--wb-ink-sub);
  font-size: 13px;
}
.wb-retry {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  align-self: flex-start;
}
.wb-msg-actions {
  display: flex;
  align-items: center;
  gap: 4px;
}
.wb-act {
  height: 28px;
  border: none;
  background: transparent;
  color: var(--wb-ink-sub);
  font-size: 12px;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 0 8px;
  border-radius: 8px;
}
.wb-act:hover {
  color: var(--wb-ink-strong);
  background: var(--wb-chip-soft);
}
.wb-typing {
  color: var(--wb-ink-sub);
  font-size: 13px;
}

/* ── 过程区（思考 + 检索步骤）：流式进行中与历史消息共用折叠样式 ── */
.wb-process {
  border: 1px solid var(--wb-card-border);
  border-radius: 10px;
  background: var(--wb-panel-bg);
  overflow: hidden;
}
.wb-process-head {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 12px;
  cursor: pointer;
  user-select: none;
  font-size: 12px;
  color: var(--wb-ink-sub);
  transition: background 0.15s;
}
.wb-process-head:hover { background: var(--wb-chip-soft); }
.wb-process-toggle { margin-left: auto; color: var(--wb-ink-faint); }
.wb-process-body {
  border-top: 1px solid var(--wb-divider);
  padding: 8px 12px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.wb-process-step { font-size: 12px; color: var(--wb-ink-sub); line-height: 1.6; }
.wb-process-thinking {
  font-size: 12px;
  color: var(--wb-ink-sub);
  line-height: 1.7;
  border-left: 2px solid var(--wb-tint-border);
  padding-left: 10px;
}

/* ── 输入区（设计稿：输入区宽 872、左右 36 内边距、底部 12）
      872 由列宽派生（+56），保证输入框比消息区两侧各宽 28，任意档位都成立 ── */
.wb-composer-wrap {
  flex-shrink: 0;
  width: 100%;
  max-width: calc(var(--wb-col) + 56px);
  margin: 0 auto;
  padding: 0 36px 12px;
}
.wb-composer {
  border: 1px solid var(--wb-input-border);
  border-radius: 16px;
  background: var(--wb-main-bg);
  box-shadow: var(--wb-shadow-input);
  padding: 14px 16px 12px;
}
/* 免责声明：输入框正下方居中一行，弱化成最浅一档墨色，不与工具栏抢视线
   max-width 必须显式解除：design-system.css:587 给全站 p 加了 `max-width: 65ch`
   的可读性宽度，会把本行盒子压成约 435px 并靠左停住，text-align: center 只在
   这个窄盒子里生效，于是文字整体偏左（RequirementChat 的同款页脚用 div 故不受影响） */
.wb-disclaimer {
  max-width: none;
  margin: 8px 0 0;
  text-align: center;
  font-size: 12px;
  line-height: 1.5;
  color: var(--wb-ink-faint);
}
.wb-input :deep(.el-textarea__inner) {
  box-shadow: none;
  border: none;
  padding: 0 4px 8px;
  background: transparent;
  color: var(--wb-ink);
  font-size: 14px;
  line-height: 1.6;
  font-family: inherit;
}
.wb-input :deep(.el-textarea__inner:focus) {
  box-shadow: none;
}
.wb-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding-top: 10px;
}
.wb-toolbar-left,
.wb-toolbar-right {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}
/* 右侧工具栏按设计稿收紧为 6px（左侧维持 8px） */
.wb-toolbar-right {
  gap: 6px;
}
.wb-tool-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 28px;
  padding: 0 10px;
  border-radius: 9999px;
  border: 1px solid var(--wb-card-border);
  background: var(--wb-chip-soft);
  color: var(--wb-ink-sub);
  font-size: 12px;
  cursor: pointer;
  transition: color 0.15s, border-color 0.15s;
}
.wb-tool-btn:hover:not(:disabled) {
  color: var(--wb-ink-strong);
  border-color: var(--wb-primary);
}
.wb-tool-btn.is-icon {
  width: 28px;
  padding: 0;
  justify-content: center;
}
.wb-tool-btn.is-static {
  cursor: default;
  color: var(--wb-ink-faint);
}
.wb-tool-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}
/* 模型 chip 的「LLM」小标（设计稿：区分"模型"与"带角色的 Planner"，一眼看出这里选的是无角色模型） */
.wb-tool-tag {
  padding: 0 5px;
  border-radius: 4px;
  font-size: 9px;
  line-height: 14px;
  letter-spacing: 0.04em;
  color: var(--wb-primary);
  background: rgba(124, 92, 252, 0.12);
}
/* 置顶态：紫色描边 + 紫色图标 */
.wb-tool-btn.is-on {
  color: var(--wb-primary);
  border-color: var(--wb-primary);
}
/* 右侧图标按钮（Calicat 设计稿：优化输出，无边框 28×28 圆角 8） */
.wb-tool-btn.is-optimize {
  width: 28px;
  height: 28px;
  padding: 0;
  justify-content: center;
  border: none;
  border-radius: 8px;
  background: transparent;
  font-size: 15px;
  color: var(--wb-ink-sub);
}
.wb-tool-btn.is-optimize:hover:not(:disabled) {
  background: var(--wb-chip-soft);
  border: none;
  color: var(--wb-ink-strong);
}
/* 上下文占用环（与需求对话页 RequirementChat 同款；点击展开明细 / 压缩） */
.ctx-ring {
  position: relative;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: 0 0 auto;
  width: 28px;
  height: 28px;
  padding: 0;
  border: 0;
  border-radius: 50%;
  background: transparent;
  color: var(--wb-ink-sub);
  cursor: pointer;
}
.ctx-ring:hover { background: var(--wb-chip-soft); }
.ctx-ring-svg {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  transform: rotate(-90deg);
}
.ctx-ring-track {
  fill: none;
  stroke: var(--wb-input-border);
  stroke-width: 2.5;
}
.ctx-ring-fill {
  fill: none;
  stroke: var(--wb-primary);
  stroke-width: 2.5;
  stroke-linecap: round;
  transition: stroke-dashoffset 0.18s ease, stroke 0.18s ease;
}
.ctx-ring.is-warn .ctx-ring-fill { stroke: var(--wb-dot-amber); }
.ctx-ring.is-warn .ctx-ring-label { color: var(--wb-dot-amber); }
.ctx-ring-label {
  position: relative;
  font-size: 9px;
  font-weight: 600;
  line-height: 1;
  font-variant-numeric: tabular-nums;
  color: var(--wb-ink-sub);
}
.ctx-ring-icon {
  position: relative;
  font-size: 13px;
  color: var(--wb-ink-sub);
}
.wb-caret {
  font-size: 11px;
}
.wb-send-btn {
  width: 28px;
  height: 28px;
  border: none;
  border-radius: 10px;
  background: var(--wb-primary);
  color: #fff;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 16px;
  box-shadow: 0 4px 12px rgba(124, 92, 252, 0.28);
  transition: opacity 0.15s;
}
.wb-send-btn:disabled {
  opacity: 0.45;
  box-shadow: none;
  cursor: not-allowed;
}
.wb-send-btn.is-stop {
  background: var(--el-color-danger, #F56C6C);
  box-shadow: 0 4px 12px rgba(245, 108, 108, 0.28);
}

/* ── 「＋」按钮（圆形）── */
.wb-plus-btn {
  width: 28px;
  height: 28px;
  flex-shrink: 0;
  border-radius: 50%;
  border: 1px solid var(--wb-card-border);
  background: var(--wb-main-bg);
  color: var(--wb-ink-sub);
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 15px;
  transition: color 0.15s, border-color 0.15s;
}
.wb-plus-btn:hover {
  color: var(--wb-ink-strong);
  border-color: var(--wb-primary);
}
.wb-file-input {
  display: none;
}

/* ── 联网搜索开关 ── */
.wb-web-search {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 28px;
  padding: 0 8px 0 10px;
  border-radius: 9999px;
  border: 1px solid var(--wb-card-border);
  background: var(--wb-chip-soft);
  color: var(--wb-ink-sub);
  font-size: 12px;
}
.wb-web-search-label {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  cursor: default;
}
.wb-web-search-icon {
  color: var(--wb-primary);
  font-size: 13px;
}

/* ── 语音输入（设计稿右侧 28×28；暂未开放，维持置灰）── */
.wb-mic-btn {
  width: 28px;
  height: 28px;
  flex-shrink: 0;
  border-radius: 8px;
  border: none;
  background: var(--wb-chip-soft);
  color: var(--wb-ink-sub);
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 14px;
  transition: color 0.15s, background 0.15s;
}
.wb-mic-btn:hover:not(:disabled) {
  color: var(--wb-ink-strong);
}
.wb-mic-btn.is-recording {
  background: #EF4444;
  color: #fff;
}
.wb-mic-btn:disabled {
  opacity: 1;
  color: var(--wb-ink-faint);
  cursor: not-allowed;
}

/* ── 技能 / 附件 胶囊条 ── */
.wb-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  padding-bottom: 8px;
}
.wb-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  max-width: 240px;
  height: 26px;
  padding: 0 4px 0 8px;
  border-radius: 8px;
  border: 1px solid var(--wb-card-border);
  background: var(--wb-chip-soft);
  color: var(--wb-ink-sub);
  font-size: 12px;
}
.wb-chip.is-skill {
  border-color: var(--wb-tint-border);
  background: var(--wb-tint);
  color: var(--wb-primary-text);
}
/* ATT-3：附件胶囊可点选切换「本轮是否参与」（与需求对话页同一份判定、不同视觉语言）。
   未参与只做「降级」——灰字 + 去掉底色，不用删除线/虚线：那会被读成「文件已删除」。 */
.wb-chip.is-file {
  cursor: pointer;
  user-select: none;
  transition: background 0.15s, border-color 0.15s, color 0.15s;
}
.wb-chip.is-file:hover {
  border-color: var(--wb-primary);
}
.wb-chip.is-file.is-excluded {
  background: transparent;
}
.wb-chip.is-file.is-excluded .wb-chip-name {
  color: var(--wb-ink-faint);
  font-weight: 400;
}
.wb-chip.is-file.is-excluded .el-icon {
  color: var(--wb-ink-faint);
}
.wb-chip-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.wb-chip-state {
  color: var(--wb-ink-faint);
  font-size: 11px;
  flex-shrink: 0;
}
.wb-chip-x {
  border: none;
  background: transparent;
  color: inherit;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  border-radius: 5px;
  font-size: 11px;
  flex-shrink: 0;
}
.wb-chip-x:hover {
  background: var(--wb-chip);
  color: var(--wb-ink-strong);
}

/* ── 上下文浮层（popover 挂在 body 上，须走 :global 并补一份本页令牌）── */
/* ── 模型选择面板（设计稿）
   popover 被 teleport 到 body，scoped 选择器与 --wb-* 都不继承，
   故用 :global 并把本面板用到的配色令牌就地重声明。 ── */
:global(.wb-model-popper) {
  --wb-ink: #2B2836;
  --wb-ink-strong: #1F1D2B;
  --wb-ink-sub: #8A8798;
  --wb-ink-faint: #B0ADBE;
  --wb-primary: #7C5CFC;
  --wb-primary-text: #6D4AFF;
  --wb-tint: #F5F2FF;
  --wb-divider: #ECEBF3;
  --wb-card-border: #EEEDF4;
  --wb-panel-bg: #FFFFFF;

  padding: 0 !important;
  border: 1px solid var(--wb-card-border) !important;
  border-radius: 14px !important;
  background: var(--wb-panel-bg) !important;
  box-shadow: 0 12px 32px rgba(31, 29, 43, 0.14) !important;
  overflow: hidden;
}

:global(html.dark .wb-model-popper) {
  --wb-ink: #EEF2F8;
  --wb-ink-strong: #F5F7FB;
  --wb-ink-sub: #A9B4C7;
  --wb-ink-faint: #6C7A94;
  --wb-primary: #8B6BFF;
  --wb-primary-text: #A78BFF;
  --wb-tint: rgba(124, 92, 252, 0.16);
  --wb-divider: #1C2438;
  --wb-card-border: #242D47;
  --wb-panel-bg: #161D2E;

  box-shadow: 0 12px 32px rgba(0, 0, 0, 0.45) !important;
}

:global(.wb-mp) {
  display: flex;
  flex-direction: column;
}

:global(.wb-mp-head) {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  padding: 13px 14px 8px;
}

:global(.wb-mp-title) {
  font-size: 13px;
  font-weight: 600;
  color: var(--wb-ink-strong);
}

:global(.wb-mp-count) {
  font-size: 11.5px;
  color: var(--wb-ink-sub);
}

:global(.wb-mp-note) {
  margin: 0;
  padding: 0 14px 10px;
  font-size: 11.5px;
  line-height: 1.6;
  color: var(--wb-ink-sub);
}

:global(.wb-mp-list) {
  max-height: 264px;
  overflow-y: auto;
  padding: 4px 6px 6px;
  border-top: 1px solid var(--wb-divider);
}

:global(.wb-mp-item) {
  display: flex;
  align-items: center;
  gap: 9px;
  width: 100%;
  margin: 0;
  padding: 8px;
  border: none;
  border-radius: 9px;
  background: transparent;
  font: inherit;
  text-align: left;
  cursor: pointer;
  transition: background 0.12s ease;
}

:global(.wb-mp-item:hover),
:global(.wb-mp-item.is-active) {
  background: var(--wb-tint);
}

:global(.wb-mp-mark) {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
  width: 16px;
  height: 16px;
  font-size: 13px;
  color: var(--wb-primary-text);
}

:global(.wb-mp-dot) {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--wb-ink-faint);
}

:global(.wb-mp-meta) {
  display: flex;
  flex: 1;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

:global(.wb-mp-name) {
  font-size: 12.5px;
  font-weight: 500;
  color: var(--wb-ink);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

:global(.wb-mp-item.is-active .wb-mp-name) {
  font-weight: 600;
  color: var(--wb-primary-text);
}

:global(.wb-mp-desc) {
  font-size: 11px;
  color: var(--wb-ink-sub);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

:global(.wb-mp-badge) {
  flex: none;
  padding: 3px 6px;
  border-radius: 5px;
  font-size: 10.5px;
  line-height: 1;
  color: var(--wb-primary-text);
  background: var(--wb-tint);
}

:global(.wb-mp-empty) {
  padding: 14px 8px;
  font-size: 11.5px;
  text-align: center;
  color: var(--wb-ink-sub);
}

:global(.wb-mp-foot) {
  padding: 9px 14px;
  border-top: 1px solid var(--wb-divider);
  font-size: 11px;
  line-height: 1.5;
  color: var(--wb-ink-faint);
}

:global(.wb-ctx-popover) {
  --wb-ink: #2B2836;
  --wb-ink-sub: #8A8798;
  --wb-chip-soft: #F7F6FB;
  --wb-primary: #7C5CFC;
  --wb-card-border: #EEEDF4;
}
:global(html.dark .wb-ctx-popover) {
  --wb-ink: #EEF2F8;
  --wb-ink-sub: #A9B4C7;
  --wb-chip-soft: rgba(255, 255, 255, 0.06);
  --wb-primary: #8B6BFF;
  --wb-card-border: #242D47;
}
:global(.wb-ctx-popover .ctx-panel) {
  display: flex;
  flex-direction: column;
  gap: 8px;
  font-size: 12px;
  color: var(--wb-ink);
}
:global(.wb-ctx-popover .ctx-head) {
  display: flex;
  justify-content: space-between;
  font-weight: 600;
}
:global(.wb-ctx-popover .ctx-ratio) { color: var(--wb-ink-sub); }
:global(.wb-ctx-popover .ctx-bar) {
  height: 6px;
  border-radius: 3px;
  background: var(--wb-chip-soft);
  overflow: hidden;
}
:global(.wb-ctx-popover .ctx-bar-fill) {
  height: 100%;
  background: var(--wb-primary);
  transition: width 0.15s ease;
}
:global(.wb-ctx-popover .ctx-row) {
  display: flex;
  justify-content: space-between;
  color: var(--wb-ink-sub);
}
:global(.wb-ctx-popover .ctx-total) {
  color: var(--wb-ink);
  border-top: 1px solid var(--wb-card-border);
  padding-top: 6px;
}
:global(.wb-ctx-popover .ctx-meta) {
  color: var(--wb-ink-sub);
  font-size: 11px;
}
:global(.wb-ctx-popover .ctx-empty) { color: var(--wb-ink-sub); }
:global(.wb-ctx-popover .ctx-compact-btn) { width: 100%; }

/* ── 「＋」面板（popover 挂在 body 上，样式须走 :global）──
   popover 不在 .wb-page 内，拿不到本页的 --wb-* 变量，故在面板自身补一份同值令牌。 */
:global(.wb-plus-popover) {
  padding: 6px !important;
  --wb-tint: #F5F2FF;
  --wb-ink: #2B2836;
  --wb-ink-sub: #8A8798;
  --wb-chip-soft: #F7F6FB;
  --wb-primary: #7C5CFC;
}
:global(html.dark .wb-plus-popover) {
  --wb-tint: rgba(124, 92, 252, 0.16);
  --wb-ink: #EEF2F8;
  --wb-ink-sub: #A9B4C7;
  --wb-chip-soft: rgba(255, 255, 255, 0.06);
  --wb-primary: #8B6BFF;
}
:global(.wb-plus-popover .wb-plus-menu) {
  max-height: min(60vh, 520px);
  overflow-y: auto;
}
:global(.wb-plus-popover .wb-plus-group-title) {
  padding: 4px 8px 6px;
  font-size: 12px;
  color: var(--wb-ink-sub);
  letter-spacing: 0.5px;
}
:global(.wb-plus-popover .wb-plus-item) {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  width: 100%;
  padding: 8px;
  border: none;
  border-radius: 8px;
  background: transparent;
  text-align: left;
  cursor: pointer;
}
:global(.wb-plus-popover .wb-plus-item:hover) {
  background: var(--wb-chip-soft);
}
:global(.wb-plus-popover .wb-plus-icon) {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: 0 0 24px;
  height: 24px;
  border-radius: 6px;
  background: var(--wb-tint);
  color: var(--wb-primary);
  font-size: 14px;
}
:global(.wb-plus-popover .wb-plus-text) {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-width: 0;
}
:global(.wb-plus-popover .wb-plus-name) {
  font-size: 13px;
  color: var(--wb-ink);
  line-height: 1.4;
  word-break: break-word;
}
:global(.wb-plus-popover .wb-plus-desc) {
  font-size: 12px;
  color: var(--wb-ink-sub);
  line-height: 1.4;
}
:global(.wb-plus-popover .wb-plus-item.is-active) {
  background: var(--wb-tint);
}
:global(.wb-plus-popover .wb-plus-item.is-active .wb-plus-name) {
  color: var(--wb-primary);
  font-weight: 600;
}
:global(.wb-plus-popover .wb-plus-check) {
  display: inline-flex;
  align-items: center;
  flex: 0 0 auto;
  margin-left: auto;
  color: var(--wb-primary);
  font-size: 13px;
}

/* ── 状态卡里的上下文行 ── */
.wb-metric-unit {
  color: var(--wb-ink-faint);
  font-weight: 400;
  font-size: 11px;
}

/* ══════════ 右侧信息栏（320px） ══════════ */
.wb-panel {
  width: 320px;
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  background: var(--wb-panel-bg);
  border-left: 1px solid var(--wb-divider);
  min-height: 0;
}
.wb-panel-head {
  height: 68px;
  flex-shrink: 0;
  padding: 0 20px;
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.wb-panel-title {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 14px;
  font-weight: 600;
  color: var(--wb-ink-strong);
}
.wb-panel-icon {
  color: var(--wb-primary);
  font-size: 15px;
}
.wb-scope-chip {
  height: 18px;
  padding: 0 6px;
  border-radius: 5px;
  background: var(--wb-tint);
  color: var(--wb-primary-text);
  font-size: 11px;
  font-weight: 500;
  display: inline-flex;
  align-items: center;
}
.wb-panel-ops {
  display: flex;
  align-items: center;
  gap: 4px;
}
/* 额度浮球的停靠坑位：胶囊由 QuotaFloatWidget Teleport 进来，拖出后留虚线占位 */
.wb-quota-dock {
  display: inline-flex;
  align-items: center;
}
/* 铃铛拖出为悬浮后的停靠坑位（拖回此处即复原工作台铃铛） */
.wb-dock-ghost {
  width: 32px;
  height: 32px;
  border-radius: 8px;
  border: 1px dashed var(--wb-chip);
  color: var(--wb-ink-sub);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 15px;
  opacity: 0.5;
  user-select: none;
}
.wb-panel-body {
  flex: 1 1 auto;
  min-height: 0;
  overflow-y: auto;
  padding: 0 20px 20px;
  display: flex;
  flex-direction: column;
  gap: 20px;
}

/* ── 助理状态卡 ── */
.wb-status-card {
  border: 1px solid var(--wb-tint-border);
  background: var(--wb-tint);
  border-radius: 16px;
  padding: 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.wb-status-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.wb-status-id {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}
.wb-status-avatar {
  width: 30px;
  height: 30px;
  flex-shrink: 0;
  border-radius: 10px;
  background: var(--wb-main-bg);
  color: var(--wb-primary);
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 15px;
}
.wb-status-text {
  min-width: 0;
}
.wb-status-name {
  font-size: 13px;
  font-weight: 600;
  color: var(--wb-ink-strong);
}
.wb-status-model {
  font-size: 11px;
  color: var(--wb-ink-sub);
}
.wb-ready-pill {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 20px;
  padding: 0 8px;
  border-radius: 9999px;
  background: var(--wb-main-bg);
  color: #10B981;
  font-size: 11px;
  flex-shrink: 0;
}
.wb-ready-dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: currentColor;
}
.wb-status-metric {
  background: var(--wb-main-bg);
  border-radius: 12px;
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.wb-metric-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
}
.wb-metric-label {
  color: var(--wb-ink-sub);
}
.wb-metric-value {
  color: var(--wb-ink-strong);
  font-weight: 600;
}

/* ── 分段（设计稿：每个模块固定高度，尺寸不随数据量抖动） ── */
.wb-section {
  flex: 0 0 auto;
  display: flex;
  flex-direction: column;
  gap: 10px;
  min-height: 0;
  overflow: hidden;
}
.wb-section--overview { height: 212px; gap: 12px; }
.wb-section--agents { height: 216px; }
.wb-section--tasks { height: 282px; }
.wb-section--artifacts { height: 142px; }
.wb-section-head {
  flex: 0 0 auto;
  height: 18px;
  display: flex;
  align-items: center;
  gap: 8px;
}
.wb-section-title {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
  color: var(--wb-ink-strong);
}
.wb-section-count {
  min-width: 16px;
  height: 16px;
  padding: 0 5px;
  border-radius: 9999px;
  background: var(--wb-chip);
  color: var(--wb-ink-sub);
  font-size: 10px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}
/* 被隐藏条数的弱化提示（活跃 Agent 区块）：显式说明「藏了 N 个」而不是静默隐藏 */
.wb-section-note {
  font-size: 10px;
  color: var(--wb-ink-faint);
  white-space: nowrap;
  cursor: help;
}
.wb-section-link {
  margin-left: auto;
  font-size: 11px;
  color: var(--wb-primary-text);
  cursor: pointer;
}
.wb-section-link:hover {
  text-decoration: underline;
}
.wb-empty {
  font-size: 12px;
  color: var(--wb-ink-faint);
  padding: 4px 0;
}

/* ── 任务概况 2×2 ── */
.wb-stat-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}
.wb-stat {
  height: 85px;
  padding: 12px;
  border-radius: 12px;
  border: 1px solid var(--wb-card-border);
  background: var(--wb-main-bg);
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.wb-stat-label {
  font-size: 11px;
  color: var(--wb-ink-sub);
}
.wb-stat-value {
  font-size: 20px;
  font-weight: 600;
  color: var(--wb-ink-strong);
  line-height: 1.1;
}
.wb-stat-hint {
  display: flex;
  align-items: center;
  gap: 5px;
  font-size: 10px;
  color: var(--wb-ink-faint);
}
.wb-stat-dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
}

/* ── 活跃 Agent（设计稿：56 高浅紫卡，3 条） ── */
.wb-agent-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
  min-height: 0;
}
.wb-agent {
  flex: 0 0 56px;
  height: 56px;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 0 16px;
  border-radius: 16px;
  border: 1px solid var(--wb-tint-border);
  background: var(--wb-tint);
}
.wb-agent-avatar {
  width: 28px;
  height: 28px;
  flex-shrink: 0;
  border-radius: 8px;
  background: var(--wb-main-bg);
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 13px;
}
.wb-agent-avatar.is-executor {
  color: #6366f1;
}
.wb-agent-avatar.is-reviewer {
  color: #10b981;
}
.wb-agent-name {
  flex: 1 1 auto;
  min-width: 0;
  font-size: 12px;
  color: var(--wb-ink);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
/* 状态徽标：白底胶囊 + 彩色圆点 + 文案（设计稿右侧形态） */
.wb-agent-status {
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 20px;
  padding: 0 6px;
  border-radius: 9999px;
  background: var(--wb-main-bg);
  font-size: 10px;
  color: var(--wb-ink-sub);
}
.wb-agent-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: #94a3b8;
}
.wb-agent-status.is-running {
  color: #7c5cfc;
}
.wb-agent-status.is-running .wb-agent-dot {
  background: #7c5cfc;
}
.wb-agent-status.is-reviewing {
  color: #f59e0b;
}
.wb-agent-status.is-reviewing .wb-agent-dot {
  background: #f59e0b;
}

/* ── 最近任务（设计稿：78 高白卡，3 条） ── */
.wb-task-item {
  flex: 0 0 78px;
  height: 78px;
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 10px 12px;
  border-radius: 12px;
  border: 1px solid var(--wb-card-border);
  background: var(--wb-main-bg);
  overflow: hidden;
}
.wb-task-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  margin-top: 6px;
  flex-shrink: 0;
}
.wb-task-body {
  min-width: 0;
  flex: 1 1 auto;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.wb-task-title {
  font-size: 12px;
  color: var(--wb-ink-strong);
  line-height: 17px;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
.wb-task-meta {
  display: flex;
  align-items: center;
  gap: 6px;
}
.wb-task-tag {
  height: 18px;
  padding: 0 6px;
  border-radius: 5px;
  font-size: 10px;
  display: inline-flex;
  align-items: center;
}
.wb-task-time {
  font-size: 10px;
  color: var(--wb-ink-faint);
}
.wb-task-release {
  flex: 0 0 auto;
  height: 22px;
  padding: 0 8px;
  border: 1px solid var(--wb-card-border);
  border-radius: 6px;
  background: var(--wb-chip-soft);
  color: var(--wb-ink-sub);
  font-size: 10px;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  transition: background 0.15s, color 0.15s;
}
.wb-task-release:hover {
  background: var(--wb-chip);
  color: var(--wb-ink-strong);
}
.wb-task-release:disabled {
  cursor: wait;
  opacity: 0.6;
}

/* ── 最近产物（设计稿：52 高白卡，2 条） ── */
.wb-artifact {
  flex: 0 0 52px;
  height: 52px;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 12px;
  border-radius: 12px;
  border: 1px solid var(--wb-card-border);
  background: var(--wb-main-bg);
  overflow: hidden;
}
.wb-artifact-icon {
  width: 32px;
  height: 32px;
  flex-shrink: 0;
  border-radius: 8px;
  background: var(--wb-tint);
  color: var(--wb-primary);
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 15px;
}
.wb-artifact-body {
  flex: 1 1 auto;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 0;
}
.wb-artifact-name {
  font-size: 12px;
  line-height: 17px;
  color: var(--wb-ink-strong);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.wb-artifact-sub {
  font-size: 10px;
  line-height: 14px;
  color: var(--wb-ink-faint);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

/* ── 高度不足时的右栏降级：先隐藏助理状态卡，再依次收起最近产物 / 活跃 Agent，
      保证 4 个模块固定尺寸时整体不出滚动条 ── */
@media (min-width: 1181px) and (max-height: 1239px) {
  .wb-status-card {
    display: none;
  }
}
@media (min-width: 1181px) and (max-height: 1069px) {
  .wb-panel-body {
    gap: 16px;
    padding-bottom: 16px;
  }
  /* 产物只留 1 条 */
  .wb-section--artifacts {
    height: 80px;
  }
  .wb-artifact:nth-child(n+3) {
    display: none;
  }
}
@media (min-width: 1181px) and (max-height: 949px) {
  /* Agent / 任务各留 2 条 */
  .wb-section--agents {
    height: 150px;
  }
  .wb-agent:nth-child(n+3) {
    display: none;
  }
  .wb-section--tasks {
    height: 194px;
  }
  .wb-task-item:nth-child(n+4) {
    display: none;
  }
}
@media (min-width: 1181px) and (max-height: 839px) {
  /* 再压低模块间距与任务条数，保证「最近产物」至少能用 1 条的形式留在首屏 */
  .wb-panel-body {
    gap: 12px;
    padding-bottom: 12px;
  }
  .wb-section--tasks {
    height: 106px;
  }
  .wb-task-item:nth-child(n+3) {
    display: none;
  }
}

/* ── 大屏列宽：设计稿只覆盖 1440 基准（816），以下三档为向大屏的扩展。
      收敛依据是「单行汉字数」（14px 字号，内容区 = 列宽 - 72）：
      816→744 约 53 字/行，900→828 约 59，1000→928 约 66（常读上限）。
      2160 以上超宽屏给 1080（约 72 字/行），属刻意的放宽档，再宽也不继续加。 ── */
@media (min-width: 1560px) {
  .wb-page { --wb-col: 900px; }
}
@media (min-width: 1800px) {
  .wb-page { --wb-col: 1000px; }
}
@media (min-width: 2160px) {
  .wb-page { --wb-col: 1080px; }
}

/* ── 窄屏：右栏落到下方，避免挤压对话区 ── */
@media (max-width: 1180px) {
  .wb-page {
    flex-direction: column;
    height: auto;
    min-height: calc(100dvh - clamp(16px, 2vw, 32px) * 2);
  }
  .wb-main {
    min-height: 60vh;
  }
  .wb-panel {
    width: 100%;
    border-left: none;
    border-top: 1px solid var(--wb-divider);
  }
  /* 窄屏右栏落到下方：模块按可用宽度自动分列，页面整体滚动 */
  .wb-panel-body {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(260px, 1fr));
    align-items: start;
    gap: 20px;
    overflow: visible;
  }
  .wb-status-card {
    grid-column: 1 / -1;
  }
  .wb-suggestions {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

.convert-select { display: flex; flex-direction: column; gap: 12px; }
.convert-select-toolbar { display: flex; align-items: center; justify-content: space-between; color: var(--el-text-color-secondary); font-size: 13px; }
.convert-select-actions { display: flex; gap: 8px; }
.convert-select-list { max-height: 320px; overflow-y: auto; border: 1px solid var(--el-border-color-lighter); border-radius: 6px; padding: 8px; display: flex; flex-direction: column; gap: 6px; }
.convert-select-item { display: flex; align-items: flex-start; gap: 8px; padding: 6px 4px; border-radius: 4px; cursor: pointer; }
.convert-select-item:hover { background: var(--el-fill-color-light); }
.convert-select-item .role { flex: 0 0 auto; font-size: 12px; color: var(--el-text-color-secondary); line-height: 20px; }
.convert-select-item .text { font-size: 13px; line-height: 20px; word-break: break-all; }

/* Calicat 设计稿（file 2092105334468685824 / node e55-2 + e15-2）*/
/* sticky 载体必须自带不透明底色：暗色主题的 --wb-tint 是 rgba(124,92,252,0.16)，
   直接铺在提示条上，滚到条下方的消息文字会透出来，看着像半透明重影。 */
.wb-convert-dock {
  position: sticky;
  top: 0;
  z-index: 4;
  margin: 0 -36px;
  padding: 0 36px;
  background: var(--wb-main-bg);
}
.wb-convert-hint {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 11px 15px;
  margin-bottom: 8px;
  background: var(--wb-tint);
  border-radius: 12px;
}
.wb-convert-hint-left { display: flex; align-items: center; gap: 8px; color: var(--wb-primary-text); font-size: 11.5px; }
.wb-convert-hint-left .el-icon { font-size: 14px; color: var(--wb-primary); }
.wb-convert-hint-exit {
  display: inline-flex; align-items: center; gap: 4px;
  padding: 0; border: none; background: transparent;
  color: var(--wb-ink-sub); font-size: 11px; cursor: pointer;
}
.wb-convert-hint-exit:hover { color: var(--wb-primary-text); }
.wb-convert-hint-exit .el-icon { font-size: 13px; color: var(--wb-ink-faint); }

.wb-convert-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 13px 17px;
  margin: 0 0 10px;
  background: var(--wb-main-bg);
  border: 1px solid var(--wb-tint-border);
  border-radius: 16px;
  box-shadow: var(--wb-shadow-input);
}
.wb-cv-left { display: flex; align-items: center; gap: 12px; min-width: 0; }
.wb-cv-icon {
  width: 32px; height: 32px; flex: 0 0 auto;
  display: flex; align-items: center; justify-content: center;
  background: var(--wb-tint); border-radius: 10px; color: var(--wb-primary); font-size: 16px;
}
.wb-cv-text { display: flex; flex-direction: column; gap: 3px; min-width: 0; }
.wb-cv-line { display: flex; align-items: center; gap: 6px; font-size: 12px; color: var(--wb-ink-sub); }
.wb-cv-line .count { font-size: 14px; font-weight: 700; color: var(--wb-primary-text); line-height: 1.29; }
.wb-cv-line .tag {
  display: inline-flex; align-items: center; gap: 4px;
  height: 18px; padding: 0 6px; margin-left: 4px;
  background: var(--wb-tint); border-radius: 5px;
  color: var(--wb-primary-text); font-size: 10px; font-weight: 500;
}
.wb-cv-line .tag .el-icon { font-size: 10px; color: var(--wb-primary); }
.wb-cv-sub { font-size: 11px; color: var(--wb-ink-faint); line-height: 1.36; }
.wb-cv-actions { display: flex; align-items: center; gap: 8px; flex: 0 0 auto; }
.wb-cv-btn {
  display: inline-flex; align-items: center; justify-content: center; gap: 6px;
  cursor: pointer; font-family: inherit;
}
.wb-cv-btn:disabled { cursor: not-allowed; }
.wb-cv-btn.ghost {
  height: 28px; padding: 0 10px; border: none; border-radius: 8px;
  background: var(--wb-chip-soft); color: var(--wb-ink-sub); font-size: 11.5px;
}
.wb-cv-btn.ghost:disabled { color: var(--wb-ink-faint); }
.wb-cv-btn.plain {
  height: 28px; padding: 0 10px; border: none; background: transparent;
  color: var(--wb-ink-sub); font-size: 11.5px;
}
.wb-cv-btn.plain:disabled { color: var(--wb-ink-faint); }
.wb-cv-divider { width: 1px; height: 20px; background: var(--wb-card-border); margin: 0 4px; }
.wb-cv-btn.outline {
  height: 32px; padding: 1px 15px; border: 1px solid var(--wb-card-border); border-radius: 10px;
  background: var(--wb-main-bg); color: var(--wb-ink-sub); font-size: 12px;
}
.wb-cv-btn.outline:hover { border-color: var(--wb-primary); }
.wb-cv-btn.primary {
  height: 32px; padding: 0 16px; border: none; border-radius: 10px;
  background: var(--wb-primary); color: #FFFFFF; font-size: 12px; font-weight: 600;
  box-shadow: 0 6px 16px rgba(124, 92, 252, 0.28);
}
.wb-cv-btn.primary .el-icon { font-size: 13px; }
.wb-cv-btn.primary:disabled { background: var(--el-color-primary-light-5); box-shadow: none; }
.wb-composer.is-convert-disabled { pointer-events: none; opacity: 0.55; }
.wb-msg-check {
  flex: 0 0 auto;
  display: flex;
  align-items: flex-start;
  padding-top: 0;
  /* 与消息行/气泡顶线平齐；气泡自身 padding 会形成视觉内缩，这里不再额外下移 */
  margin-top: 1px;
}
.wb-msg.is-user .wb-msg-check { margin-right: auto; }
.wb-check {
  width: 18px;
  height: 18px;
  flex: 0 0 auto;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  background: var(--wb-main-bg);
  border: 1px solid var(--wb-card-border);
  border-radius: 6px;
  cursor: pointer;
  transition: background 0.15s ease, border-color 0.15s ease;
}
.wb-check:hover { border-color: var(--wb-primary); }
.wb-check.is-checked { background: var(--wb-primary); border-color: var(--wb-primary); }
.wb-check svg { display: block; }

/* ── PA-18 历史对话弹窗 ── */
.wb-history {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.wb-history-search :deep(.el-input__wrapper) {
  border-radius: 10px;
}
.wb-history-list {
  max-height: 52vh;
  min-height: 180px;
  overflow-y: auto;
  border: 1px solid var(--wb-card-border);
  border-radius: 12px;
  background: var(--wb-main-bg);
}
.wb-history-row {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 10px 12px;
  border-bottom: 1px solid var(--wb-card-border);
  cursor: pointer;
  transition: background 0.15s;
}
.wb-history-row:last-child {
  border-bottom: none;
}
.wb-history-row:hover {
  background: var(--wb-chip-soft);
}
.wb-history-row.is-active {
  background: var(--wb-tint);
}
.wb-history-main {
  flex: 1 1 auto;
  min-width: 0;
}
.wb-history-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--wb-ink-strong);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.wb-history-snippet {
  margin-top: 2px;
  font-size: 12px;
  color: var(--wb-ink-sub);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.wb-history-time {
  flex: 0 0 auto;
  font-size: 11px;
  color: var(--wb-ink-sub);
  white-space: nowrap;
}
.wb-history-del {
  flex: 0 0 auto;
  width: 26px;
  height: 26px;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--wb-ink-sub);
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  opacity: 0;
  transition: opacity 0.15s, background 0.15s, color 0.15s;
}
.wb-history-row:hover .wb-history-del,
.wb-history-row.is-active .wb-history-del,
.wb-history-del:focus-visible {
  opacity: 1;
}
.wb-history-del:hover {
  background: var(--wb-card-border);
  color: var(--wb-danger, #EF4444);
}
.wb-history-del:disabled {
  cursor: wait;
  opacity: 1;
}
.wb-history-state {
  padding: 24px 0;
  text-align: center;
  font-size: 12px;
  color: var(--wb-ink-sub);
}
.wb-history-end {
  padding: 12px 0;
}
</style>
