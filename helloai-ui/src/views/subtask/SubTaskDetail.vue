<template>
  <div
    v-loading="loading"
    class="page ha-entrance-up"
  >
    <!-- 版本三精简版：头部 = 状态徽标 + 标题 + 元信息 + 依赖标签（替代 el-descriptions 表格） -->
    <el-card
      v-if="item"
      class="head-card full-row"
    >
      <div class="head-top">
        <div class="head-badges">
          <span class="head-crumb">子任务详情</span>
          <el-tag
            :type="getSubTaskStatusMeta(item.status)?.type || 'info'"
            size="small"
          >
            {{ getSubTaskStatusMeta(item.status)?.label || item.status }}
          </el-tag>
          <el-tag
            v-if="item.scoreGrade"
            :type="SCORE_GRADE_MAP[item.scoreGrade]?.type || 'info'"
            size="small"
          >
            评分 {{ SCORE_GRADE_MAP[item.scoreGrade]?.label || item.scoreGrade }}
          </el-tag>
          <!-- 无候选等待可视化：PENDING 且 context.noCandidate.nextDispatchAt 存在时，
               显示「等待执行者 · 约 N 秒后重试」（每秒刷新）；已转人工则优先显示「等待人工介入」 -->
          <el-tag
            v-if="pendingWait"
            size="small"
            :type="pendingWait.kind === 'manual' ? 'warning' : 'info'"
            class="pending-wait-tag"
          >
            <el-icon
              v-if="pendingWait.kind === 'countdown'"
              class="pending-wait-icon"
            >
              <Clock />
            </el-icon>
            {{ pendingWait.text }}
          </el-tag>
        </div>
        <div class="head-actions">
          <el-button
            size="small"
            :icon="Refresh"
            :loading="refreshing"
            @click="refreshDetail"
          >
            刷新
          </el-button>
          <el-button
            size="small"
            @click="goEventStream"
          >
            事件流
          </el-button>
          <el-button
            size="small"
            @click="goBackToList"
          >
            返回列表
          </el-button>
        </div>
      </div>
      <h1 class="head-title">
        <span class="head-title-text">{{ item.title }}</span>
        <!-- 血缘导航（ADR-008）：本子任务是派生出来的 ⇒ 上钻回来源子任务；
             本子任务有派生任务 ⇒ 下钻看那棵子树。两个方向都只做跳转，不改状态。
             上钻 28 / 下钻 24：上钻是「换上下文」（离开详情去父级），比「往下看一层」重。 -->
        <DrillHandle
          v-if="parentSubTaskId"
          class="head-drill"
          direction="up"
          :size="28"
          title="上钻：返回派生拆分出来的那个子任务"
          @click="goParentSubTask"
        />
        <DrillHandle
          v-if="derivedTaskId"
          class="head-drill"
          direction="down"
          :size="24"
          title="下钻：查看二次拆分出的主任务"
          @click="goDerivedTask"
        />
      </h1>
      <div class="head-meta">
        <span>负责人：{{ item.assignedAgentName || resolveAgentName(item.assignedAgent) || '-' }}</span>
        <span>创建时间：{{ fmtTime(item.createTime) }}</span>
      </div>
      <!-- 本任务参与成员（2026-10-18）：来自 task_agent_member（实际参与，加入过即成员）。
           只读展示；当前子任务的负责人高亮，便于看清「这个子任务由谁做、同一任务还有谁参与过」。 -->
      <div
        v-if="taskMembers.length"
        class="member-row"
      >
        <span class="member-row-label">本任务参与成员（{{ taskMembers.length }}）</span>
        <span
          v-for="m in taskMembers"
          :key="String(m.agentId)"
          class="member-chip"
          :class="{ 'is-current': isCurrentExecutor(m) }"
          :title="memberTip(m)"
        >
          <span class="member-name">{{ m.name || shortAgentId(m.agentId) }}</span>
          <span
            v-if="m.role"
            class="member-role"
          >{{ roleLabel(m.role) }}</span>
          <span
            v-if="isCurrentExecutor(m)"
            class="member-current-tag"
          >本子任务</span>
        </span>
      </div>
      <!-- V27 依赖编排可视化：前置依赖（全部 DONE 才会分发本任务）与被依赖（本任务完成后解锁的下游） -->
      <div
        v-if="upstreamItems.length || downstreamItems.length"
        class="dep-row"
      >
        <template v-if="upstreamItems.length">
          <span class="dep-label">前置依赖</span>
          <el-tag
            v-for="dep in upstreamItems"
            :key="dep.id"
            size="small"
            class="dep-tag"
            :type="dep.tagType"
            @click="goSibling(dep.id)"
          >
            {{ dep.text }}
          </el-tag>
        </template>
        <template v-if="downstreamItems.length">
          <span class="dep-label">被依赖</span>
          <el-tag
            v-for="dep in downstreamItems"
            :key="dep.id"
            size="small"
            class="dep-tag"
            :type="dep.tagType"
            @click="goSibling(dep.id)"
          >
            {{ dep.text }}
          </el-tag>
        </template>
      </div>
      <!-- 任务详情：完整展示子任务具体内容而非仅摘要（内容/交付物/验收标准/约束/技能/不确定性），长文本可展开/收缩 -->
      <div
        v-if="hasDetailInfo"
        class="head-summary"
      >
        <div class="head-summary-label">
          任务详情
        </div>
        <!-- 长文本一律走结构化视图：拆解产出在库里是「一段话」，但内含
             `触发条件：…/动作：1) 2) 3)` 这类轻结构，直接插值会糊成一堵墙 -->
        <div
          v-if="item.content"
          class="detail-sec"
        >
          <div class="detail-sec-label">
            内容
          </div>
          <div
            :ref="(el) => bindDetailEl('content', el)"
            class="detail-text"
            :class="{ 'is-collapsed': !detailExpanded['content'] }"
          >
            <StructuredTextView :text="item.content" />
          </div>
          <span
            v-if="detailOverflow['content']"
            class="detail-toggle"
            @click="toggleDetail('content')"
          >
            {{ detailToggleText('content', item.content) }}
          </span>
        </div>
        <div
          v-if="item.deliverable"
          class="detail-sec"
        >
          <div class="detail-sec-label">
            交付物
          </div>
          <div
            :ref="(el) => bindDetailEl('deliverable', el)"
            class="detail-text"
            :class="{ 'is-collapsed': !detailExpanded['deliverable'] }"
          >
            <StructuredTextView :text="item.deliverable" />
          </div>
          <span
            v-if="detailOverflow['deliverable']"
            class="detail-toggle"
            @click="toggleDetail('deliverable')"
          >
            {{ detailToggleText('deliverable', item.deliverable) }}
          </span>
        </div>
        <div
          v-if="item.acceptance"
          class="detail-sec"
        >
          <div class="detail-sec-label">
            验收标准
          </div>
          <div
            :ref="(el) => bindDetailEl('acceptance', el)"
            class="detail-text"
            :class="{ 'is-collapsed': !detailExpanded['acceptance'] }"
          >
            <StructuredTextView :text="item.acceptance" />
          </div>
          <span
            v-if="detailOverflow['acceptance']"
            class="detail-toggle"
            @click="toggleDetail('acceptance')"
          >
            {{ detailToggleText('acceptance', item.acceptance) }}
          </span>
        </div>
        <div
          v-if="item.constraints"
          class="detail-sec"
        >
          <div class="detail-sec-label">
            执行约束
          </div>
          <div
            :ref="(el) => bindDetailEl('constraints', el)"
            class="detail-text"
            :class="{ 'is-collapsed': !detailExpanded['constraints'] }"
          >
            <!-- 约束是逐条禁令，允许按 `；` 拆条目 -->
            <StructuredTextView
              :text="item.constraints"
              split-semicolon
            />
          </div>
          <span
            v-if="detailOverflow['constraints']"
            class="detail-toggle"
            @click="toggleDetail('constraints')"
          >
            {{ detailToggleText('constraints', item.constraints) }}
          </span>
        </div>
        <div
          v-if="item.requiredSkills?.length"
          class="detail-sec"
        >
          <div class="detail-sec-label">
            技能要求
          </div>
          <div class="detail-skills">
            <el-tag
              v-for="s in item.requiredSkills"
              :key="s"
              size="small"
              type="primary"
            >
              {{ skillCatalog.labelOf(s) }}
            </el-tag>
          </div>
        </div>
        <div
          v-if="item.uncertainties?.length"
          class="detail-sec"
        >
          <div class="detail-sec-label">
            不确定性
          </div>
          <div
            v-for="(u, idx) in item.uncertainties"
            :key="idx"
            class="detail-unc-row"
          >
            <el-tag
              size="small"
              :type="u.kind === 'ASSUMPTION' ? 'info' : 'warning'"
            >
              {{ u.kind === 'ASSUMPTION' ? '假设' : '待确认' }}
            </el-tag>
            <span
              class="detail-unc-note"
              v-html="renderInline(u.note)"
            />
          </div>
        </div>
        <!-- MA-1 执行结果结构化契约：按 format 三路选渲染器。
             markdown → MarkdownView；parts → PartListView。正文来自独立只读端点。
             未拿到可渲染正文（老后端 / 未执行 / 请求失败）时本块不渲染，
             老数据仍走「执行对话流」里 sub_task_execute 的既有 Markdown 展示（逐像素不变）。
             executionResult 非 null 即已通过 hasRenderableResult：
             format 恒为 markdown|parts 且正文非空，StructuredTextView 分支仅为防异常兜底。
             有本块时，对话流最后一条执行产出默认收起（同一条产出的原样证据，不重复占屏）。 -->
        <div
          v-if="executionResult"
          class="detail-sec"
        >
          <div class="detail-sec-label">
            执行结果
            <!-- 只呈现「最终内容」：当前 lastExecution 若已被核验驳回且尚未重做，
                 它不是最终结果，而是待返工的草稿。此处明示，避免把驳回稿读成交付。 -->
            <el-tag
              v-if="executionResultSuperseded"
              size="small"
              type="warning"
              class="detail-sec-tag"
            >
              该产出已被驳回，尚未重做
            </el-tag>
            <el-tag
              v-else-if="executionResultRoundLabel"
              size="small"
              type="info"
              class="detail-sec-tag"
            >
              {{ executionResultRoundLabel }}
            </el-tag>
          </div>
          <!-- 默认收起（与「内容 / 交付物 / 验收标准 / 约束」同一套折叠口径）：
               执行产出动辄数千字，默认全展开会把整页挤成一堵墙。 -->
          <div
            :ref="(el) => bindDetailEl('executionResult', el)"
            class="detail-text"
            :class="{ 'is-collapsed': !detailExpanded['executionResult'] }"
          >
            <PartListView
              v-if="executionResult.format === 'parts'"
              :parts="executionResult.parts"
            />
            <MarkdownView
              v-else-if="executionResult.format === 'markdown'"
              :content="executionResult.markdown"
            />
            <StructuredTextView
              v-else
              :text="executionResult.markdown || ''"
            />
          </div>
          <span
            v-if="detailOverflow['executionResult']"
            class="detail-toggle"
            @click="toggleDetail('executionResult')"
          >
            {{ detailToggleText('executionResult', executionResultLength) }}
          </span>
        </div>
      </div>
    </el-card>

    <!-- 版本三第四轮修正：概览统计卡已移除（数字与下方各卡头计数重复）；任务摘要已并入头部卡 -->

    <!-- §6.52 人工介入：返工达上限 / 降级能力不匹配时，用户自主选择 agent 驳回改派或直接通过。
         整卡按 review:add 门控：只读角色（GUEST）既不能驳回改派也不能人工通过，
         保留卡片只会留下一个无法提交的选择器，故整卡不展示。 -->
    <el-card
      v-if="item && needsManualIntervention"
      v-auth="'review:add'"
      class="manual-card full-row"
    >
      <template #header>
        <div class="card-header">
          <span style="color:var(--el-color-warning)">人工介入</span>
          <span style="font-size:12px;color:var(--ha-muted)">自动链路已停止，需人工处置（前端面板 + 后端 review API）</span>
        </div>
      </template>
      <div class="manual-body">
        <div class="manual-reason">
          <el-tag
            type="warning"
            size="small"
          >
            {{ manualReasonText }}
          </el-tag>
          <span class="manual-current">当前负责人：{{ item.assignedAgentName || resolveAgentName(item.assignedAgent) }}</span>
        </div>
        <div
          v-if="manualFindings.length"
          class="manual-findings"
        >
          <div
            v-for="(finding, idx) in manualFindings"
            :key="idx"
            class="manual-finding"
          >
            {{ finding.detail || finding.code }}
          </div>
        </div>
        <div class="manual-actions">
          <div class="manual-row manual-row--note">
            <span class="manual-label">处理说明</span>
            <el-input
              v-model="manualNote"
              type="textarea"
              :rows="3"
              maxlength="4000"
              show-word-limit
              placeholder="驳回时必填：请写明问题与修改要求；直接通过时选填验收备注"
              style="flex: 1"
            />
          </div>
          <div class="manual-row">
            <span class="manual-label">改派给</span>
            <el-select
              v-model="manualTargetAgentId"
              placeholder="选择执行 Agent（外部/内部均可）"
              filterable
              style="width:320px"
            >
              <el-option
                v-for="a in manualCandidates"
                :key="String(a.id)"
                :label="a.name + '（' + accessTypeLabel(a.accessType) + (a.onlineStatus ? ' · ' + a.onlineStatus : '') + '）'"
                :value="String(a.id)"
              />
              <!-- §6.57 原执行者重做：人工驳回=开启新一轮（reworkFresh 重置计数），
                   不换 Agent 亦合法；选择器里用特殊值标记，提交时映射为 reworkAgentId=null -->
              <el-option
                v-if="currentExecutorName"
                :label="'原执行者重做（' + currentExecutorName + '）'"
                :value="KEEP_CURRENT"
              />
            </el-select>
            <el-button
              v-auth="'review:add'"
              type="warning"
              :loading="manualSubmitting"
              :disabled="!manualTargetAgentId || !manualNote.trim()"
              @click="submitManualRework"
            >
              驳回并改派
            </el-button>
          </div>
          <div class="manual-row">
            <span class="manual-label">或</span>
            <el-button
              v-auth="'review:add'"
              type="success"
              :loading="manualSubmitting"
              @click="submitManualApprove"
            >
              直接通过（人工验收）
            </el-button>
          </div>
        </div>
      </div>
    </el-card>

    <!-- V28: 执行对话流（按轮次展示 Agent ↔ LLM 的完整请求/返回）。版本三第二轮：卡内页签含执行时序图，左主栏 -->
    <el-card
      v-if="item"
      id="sec-conv"
      class="main-col conv-card"
    >
      <template #header>
        <div class="card-header">
          <span style="font-size:12px;color:var(--ha-muted)">共 {{ conversation.length }} 条 · {{ convRounds.length }} 轮</span>
        </div>
      </template>
      <!-- 时序图页签从时间线卡迁入：右栏 360px 太窄，对话流卡（左主栏）给足画布 -->
      <el-tabs
        v-model="convView"
        class="conv-tabs"
      >
        <el-tab-pane
          label="执行对话流"
          name="conv"
        >
          <el-empty
            v-if="!conversation.length"
            description="暂无对话消息"
          />
          <div
            v-else
            class="conv-rounds"
          >
            <div
              v-for="(round, rIdx) in convRounds"
              :key="rIdx"
              class="conv-round"
              :class="{ 'is-history': round.superseded && !isRoundOpen(round) }"
            >
              <!-- 设计图轮次头：#N · type 徽标 + Agent 标签 + 状态标签 + 时间右对齐 -->
              <div
                class="round-header"
                :class="{ clickable: round.superseded }"
                @click="round.superseded && toggleRound(round)"
              >
                <span class="round-badges">
                  <el-tag
                    size="small"
                    :type="round.type === 'execute' ? 'primary' : 'warning'"
                  >
                    #{{ round.roundNo }} · {{ round.type }}
                  </el-tag>
                  <!-- 历史版本标记：这一轮已被后续执行取代，正文默认不占屏 -->
                  <el-tag
                    v-if="round.superseded"
                    size="small"
                    type="info"
                    effect="plain"
                  >
                    历史版本
                  </el-tag>
                  <el-tag
                    size="small"
                    type="info"
                  >
                    {{ roundAgentName(round) }}
                  </el-tag>
                  <el-tag
                    size="small"
                    :type="roundMeta(round).blocked ? 'warning' : (roundMeta(round).failed ? 'danger' : 'success')"
                  >
                    {{ roundMeta(round).statusLabel }}
                  </el-tag>
                </span>
                <span class="round-time">
                  {{ roundMeta(round).time }}
                  <el-icon
                    v-if="round.superseded"
                    class="round-caret"
                    :class="{ open: isRoundOpen(round) }"
                  >
                    <ArrowRight />
                  </el-icon>
                </span>
              </div>
              <!-- 历史轮次默认整轮收起：只看最终内容，需要追溯时点轮头展开 -->
              <div
                v-if="!round.superseded || isRoundOpen(round)"
                class="conv-list"
              >
                <div
                  v-for="msg in round.messages"
                  :key="msg.id"
                  class="conv-item"
                  :class="convItemClass(msg)"
                >
                  <!-- 设计图：左侧角色头像（用户主色 / AI 绿 / 核验橙） -->
                  <span
                    class="conv-avatar"
                    :title="convTagLabel(msg.toolName)"
                  >{{ convAvatarText(msg) }}</span>
                  <div class="conv-body">
                    <div
                      class="conv-item-head"
                      :class="{ clickable: isCollapsible(msg) }"
                      @click="isCollapsible(msg) && toggleMsg(msg)"
                    >
                      <el-tag
                        size="small"
                        :type="convTagType(msg.toolName, msg.content)"
                      >
                        {{ convTagLabel(msg.toolName) }}
                      </el-tag>
                      <span class="conv-meta">
                        #{{ msg.seq }} · {{ msg.role }}/{{ msg.senderType }}<template v-if="msg.senderId"> · {{ resolveAgentName(msg.senderId) }}</template>
                        · {{ fmtTime(msg.createTime) }}
                      </span>
                      <!-- 仅“执行产出”保留复制/导出按钮 -->
                      <div
                        v-if="msg.toolName === 'sub_task_execute' && msg.content"
                        class="conv-actions"
                      >
                        <el-button
                          link
                          size="small"
                          @click.stop="copyMessage(msg)"
                        >
                          复制
                        </el-button>
                        <el-button
                          link
                          size="small"
                          type="primary"
                          @click.stop="exportMarkdown(msg)"
                        >
                          导出 .md
                        </el-button>
                      </div>
                      <el-icon
                        v-if="isCollapsible(msg)"
                        class="conv-caret"
                        :class="{ open: isMsgExpanded(msg) }"
                      >
                        <ArrowRight />
                      </el-icon>
                    </div>
                    <!-- 核验结论用结构化视图；可折叠消息默认全部收起（单行摘要预览），点头部展开 -->
                    <template v-if="!isCollapsible(msg) || isMsgExpanded(msg)">
                      <ReviewVerdictView
                        v-if="['subtask_review_verdict', 'subtask_dual_review_verdict', 'subtask_recheck_verdict'].includes(msg.toolName || '')"
                        :content="msg.content"
                      />
                      <MarkdownView
                        v-else
                        :content="convContent(msg)"
                      />
                      <el-button
                        v-if="isUnsubmittedFailure(msg)"
                        link
                        type="primary"
                        size="small"
                        class="conv-timeline-link"
                        @click.stop="jumpToTimeline"
                      >
                        查看时间线（含 blocked 事件）
                      </el-button>
                    </template>
                    <!-- 收起态预览 + 设计图展开全文按钮 -->
                    <template v-else>
                      <div class="conv-preview">
                        {{ msgPreview(msg) }}
                      </div>
                      <span
                        class="conv-toggle"
                        @click.stop="toggleMsg(msg)"
                      >
                        <span>展开全文（{{ msgContentLength(msg) }}字）</span>
                        <el-icon
                          class="toggle-caret"
                          :class="{ open: isMsgExpanded(msg) }"
                        >
                          <ArrowRight />
                        </el-icon>
                      </span>
                    </template>
                  </div>
                </div>
              </div>
            </div>
          </div>
        </el-tab-pane>
        <el-tab-pane
          label="执行时序图"
          name="seq"
        >
          <SubTaskSequenceFlow
            :events="timeline"
            :resolve-agent-name="resolveAgentName"
          />
        </el-tab-pane>
        <!-- Git 交付：仅 Git 任务显示（deliveryState 缺值 fail-close 不显示）；lazy 不点开不请求 -->
        <el-tab-pane
          v-if="subTaskIsGit"
          label="Git 交付"
          name="git"
          lazy
        >
          <TaskGitDeliveryPanel :sub-task-id="item.id" />
        </el-tab-pane>
      </el-tabs>
    </el-card>

    <!-- M4.5: 执行时间线（M5 联调可视化）。版本三第二轮：右栏首卡（与对话流卡顶对齐），纯列表无技术详情 -->
    <el-card
      v-if="item"
      id="sec-tl"
      class="side-card tl-card"
    >
      <template #header>
        <div class="card-header">
          <span>执行时间线</span>
          <span class="tl-head-right">
            <span style="font-size:12px;color:var(--ha-muted)">{{ timelinePolling ? '轮询中（5s，异常退避）' : '已停止' }} · 共 {{ timeline.length }} 条</span>
            <el-button
              v-if="hiddenEventCount > 0"
              size="small"
              round
              plain
              :type="timelineFull ? 'info' : 'primary'"
              @click="timelineFull = !timelineFull"
            >
              {{ timelineFull ? '只看关键节点' : '展开全部 ' + timeline.length + ' 条' }}
            </el-button>
          </span>
        </div>
      </template>
      <!-- 只保留时间线列表（时序图已迁至执行对话流卡）；技术详情不再露出，例行事件由卡头「展开全部」回查 -->
      <el-empty
        v-if="!timeline.length"
        description="暂无时间线事件"
      />
      <el-timeline v-else>
        <el-timeline-item
          v-for="ev in viewTimeline"
          :key="ev.id"
          :type="eventTypeColor(ev.eventType)"
        >
          <!-- 事件卡统一尺寸：默认只露 2 行描述，整卡可点展开全文、再点收回。
               统一高度让时间线读起来像一条「节奏序列」，而不是长短不一的色块堆。 -->
          <div
            class="tl-item"
            :class="[
              'tone-' + eventTypeColor(ev.eventType),
              { 'is-open': isEventOpen(ev.id), 'is-expandable': isEventExpandable(ev) }
            ]"
            @click="toggleEvent(ev)"
          >
            <div class="tl-top">
              <el-tag
                size="small"
                effect="light"
                :type="eventTypeColor(ev.eventType)"
              >
                {{ eventCategory(ev.eventType) }}
              </el-tag>
              <span class="tl-time">{{ fmtTime(ev.createTime) }}</span>
            </div>
            <div class="tl-title-row">
              <div
                class="tl-title"
                :title="eventTitleWithDetail(ev)"
              >
                {{ eventTitleWithDetail(ev) }}
              </div>
              <el-icon
                v-if="isEventExpandable(ev)"
                class="tl-caret"
                :class="{ open: isEventOpen(ev.id) }"
              >
                <ArrowRight />
              </el-icon>
            </div>
            <!-- 人话化：把事件类型/payload 翻译成非开发者能看懂的一句话 -->
            <div
              class="tl-desc"
              :class="{ 'is-open': isEventOpen(ev.id) }"
            >
              {{ eventDescription(ev) }}
            </div>
          </div>
        </el-timeline-item>
      </el-timeline>
    </el-card>

    <!-- 方案 2：产出附件（执行产出物化后可单独下载；无附件时不展示卡片）。
         右栏沉底：时间线恒与对话流卡顶对齐，附件条件渲染不产生空行间隙 -->
    <el-card
      v-if="item && attachments.length"
      id="sec-att"
      class="side-card att-card"
    >
      <template #header>
        <div class="card-header">
          <span>产出附件</span>
          <span style="font-size:12px;color:var(--ha-muted)">共 {{ attachments.length }} 个</span>
          <el-switch
            v-if="historyAttachments.length"
            v-model="showHistoryAtt"
            size="small"
            inline-prompt
            active-text="历史"
            inactive-text="有效"
            style="margin-left:12px"
            @change="() => {}"
          />
        </div>
      </template>
      <div class="att-list">
        <div
          v-for="att in viewAttachments"
          :key="String(att.id)"
          class="att-item"
          :class="{ inactive: att.status !== 'ACTIVE' }"
        >
          <div class="att-thumb">
            {{ attExt(att.fileName) }}
          </div>
          <div class="att-info">
            <span
              class="att-name"
              :title="att.fileName"
            >{{ att.fileName }}</span>
            <span class="att-meta">{{ attExt(att.fileName) }} · {{ fmtSize(att.fileSize) }}</span>
          </div>
          <el-tag
            v-if="att.status === 'INACTIVE'"
            size="small"
            type="info"
          >
            旧版本
          </el-tag>
          <el-button
            link
            size="small"
            :disabled="!isPreviewable(att)"
            :title="isPreviewable(att) ? '在线预览' : '该类型不支持在线预览（可下载查看）'"
            @click="openPreview(att)"
          >
            预览
          </el-button>
          <el-button
            link
            size="small"
            type="primary"
            :loading="downloadingAttId === att.id"
            @click="downloadAttachment(att)"
          >
            下载
          </el-button>
        </div>
      </div>
    </el-card>

    <!-- 产出附件在线预览：与附件管理页共用同一组件（图片/PDF 走 iframe、Markdown 渲染、文本等宽） -->
    <PreviewDialog
      v-model="previewVisible"
      :attachment="previewTarget"
    />
  </div>
</template>

<script setup lang="ts">
import { ref, computed, watch, nextTick, onMounted, onBeforeUnmount, onActivated, onDeactivated } from 'vue'
import type { ComponentPublicInstance } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { ArrowRight, Clock, Refresh } from '@element-plus/icons-vue'
import { subTaskApi } from '@/api/subTask'
import { taskApi, taskMemberApi, type TaskMemberView } from '@/api/task'
import { agentApi } from '@/api/agent'
import { reviewApi } from '@/api/review'
import { attachmentApi } from '@/api/attachment'
import { saveBlobResponse } from '@/utils/download'
import PreviewDialog from '@/components/PreviewDialog.vue'
import DrillHandle from '@/components/DrillHandle.vue'
import { isPreviewableAttachment } from '@/utils/filePreview'
import MarkdownView from '@/components/MarkdownView.vue'
import StructuredTextView from '@/components/StructuredTextView.vue'
import PartListView from '@/components/PartListView.vue'
import { renderInline } from '@/utils/structuredText'
import ReviewVerdictView from '@/components/ReviewVerdictView.vue'
import SubTaskSequenceFlow from '@/components/SubTaskSequenceFlow.vue'
import TaskGitDeliveryPanel from '@/views/task/components/TaskGitDeliveryPanel.vue'
import { SUB_TASK_STATUS_MAP, SCORE_GRADE_MAP } from '@/types'
import { fmtTime } from '@/utils/tableConfig'
// G-006 抽取：事件字典与语义色/分类派生统一由 utils/eventMeta 提供（与事件流工作台同源）
import { eventCategory, eventLabel, eventTypeColor } from '@/utils/eventMeta'
import { useToolCatalogStore } from '@/stores/toolCatalog'
import { orderByDependency } from '@/utils/subTaskDag'
import { nextPollDelay } from '@/utils/pollBackoff'
import { useEventCatalogStore } from '@/stores/eventCatalog'
import { useSkillCatalogStore } from '@/stores/skillCatalog'
import { resolvePendingWait, usePendingCountdown } from '@/composables/usePendingCountdown'
import type { SubTask, Task, TaskTimelineItem, ConversationMessageItem, Attachment, LongId, Agent, SubTaskExecutionResult } from '@/types'
import { sameId } from '@/utils/id'

const route = useRoute()
const router = useRouter()
// 技能标签显示名（REF-1.2c）：懒加载服务端目录，未命中回退原文
const skillCatalog = useSkillCatalogStore()
const eventCatalog = useEventCatalogStore()
eventCatalog.ensureLoaded()
const item = ref<SubTask | null>(null)
const loading = ref(false)
/** 手动刷新态：与整页 v-loading 遮罩（loading）分开，避免点一下就把整页压白 */
const refreshing = ref(false)
const timeline = ref<TaskTimelineItem[]>([])
const conversation = ref<ConversationMessageItem[]>([])
/** MA-1 执行结果结构化契约：独立只读请求，不阻塞详情主请求；失败静默回落老路径 */
const executionResult = ref<SubTaskExecutionResult | null>(null)
let pollTimer: number | null = null
const timelinePolling = ref(false)
// 对话流卡内页签：执行对话流 / 执行时序图 / Git 交付（后两者从独立卡片迁入，一屏只看一件事）
const convView = ref<'conv' | 'seq' | 'git'>('conv')

// 版本三：时间线默认只呈现关键里程碑，例行内部事件静默过滤（技术详情不再露出）
const timelineFull = ref(false)

// 精简版隐藏的例行内部事件（分发/指令流转/上下文装配/思考过程等，全量视图仍可回查）
const COMPACT_HIDDEN_EVENTS = new Set([
  'sub_task_dispatch_prepare',
  'sub_task_no_candidate',
  'sub_task_auto_execute_dispatch_enter',
  'sub_task_auto_execute_dispatch',
  'sub_task_auto_execute_dispatch_ok',
  'sub_task_execution_command_created',
  'sub_task_execution_command_consume',
  'sub_task_execution_command_consume_skipped',
  'sub_task_execution_command_poll_recovery',
  'sub_task_execute_enter',
  'sub_task_execute_before_platform',
  'sub_task_deps_context_loaded',
  'sub_task_spec_context_loaded',
  'sub_task_execute_thinking',
  'sub_task_llm_call_start',
  'subtask_review_prompt',
  'subtask_review_thinking',
  'subtask_dual_review_prompt',
  'subtask_dual_review_thinking',
  'subtask_recheck_prompt',
  'subtask_recheck_thinking',
  // A6 并轨：agent_event 例行执行轨迹（列表默认隐藏，时序图仍全量展示）
  'skill_resolved',
  'tool_resolved',
  'environment_resolved',
  'context_built',
  'tool_call_started',
  'tool_call_completed'
])

const viewTimeline = computed(() => {
  if (timelineFull.value) return timeline.value
  return timeline.value.filter(ev => !COMPACT_HIDDEN_EVENTS.has(ev.eventType))
})

// 可被精简过滤的例行事件数（基于全量稳定计数，不随展开态变化，否则展开后按钮消失）
// >0 时卡头露出「展开全部 / 只看关键节点」切换入口
const hiddenEventCount = computed(() => timeline.value.filter(ev => COMPACT_HIDDEN_EVENTS.has(ev.eventType)).length)

// ── 时间线事件卡：统一高度 + 点击展开/收起 ──
// 折叠态只露 2 行描述（CSS 裁断），展开态显示完整描述与完整标题。
// 是否「有更多可看」按描述长度粗判：右栏卡片每行约 22 个汉字，2 行 ≈ 44 字。
// 不逐卡 ref 量 scrollHeight——时间线有几十条、轮询还会重建，逐条测量得不偿失。
const EXPANDABLE_DESC_LENGTH = 48
const expandedEvents = ref<Record<string, boolean>>({})

function isEventOpen(id: LongId | string | number): boolean {
  return !!expandedEvents.value[String(id)]
}

function isEventExpandable(ev: TaskTimelineItem): boolean {
  return (eventDescription(ev) || '').length > EXPANDABLE_DESC_LENGTH
}

function toggleEvent(ev: TaskTimelineItem) {
  if (!isEventExpandable(ev)) return
  const key = String(ev.id)
  expandedEvents.value = { ...expandedEvents.value, [key]: !expandedEvents.value[key] }
}

// ── 任务详情展开/收缩（完整展示子任务具体内容：内容/交付物/验收标准/约束/技能/不确定性）──
// 折叠判定 = 渲染后实测溢出（scrollHeight > clientHeight），宽屏/窄屏均精确：
// 溢出长文本折叠 3 行 + 「展开全文（N 字）/收起」；未溢出直接全量展示、不出开关
const detailExpanded = ref<Record<string, boolean>>({})
const detailOverflow = ref<Record<string, boolean>>({})
const detailEls = new Map<string, HTMLElement>()

function bindDetailEl(key: string, el: Element | ComponentPublicInstance | null) {
  if (el instanceof HTMLElement) {
    detailEls.set(key, el)
  } else {
    detailEls.delete(key)
  }
}

function detailToggleText(key: string, text?: string | number | null): string {
  const n = typeof text === 'number' ? text : (text?.length || 0)
  return detailExpanded.value[key] ? '收起' : ('展开全文（' + n + '字）')
}

function toggleDetail(key: string) {
  detailExpanded.value[key] = !detailExpanded.value[key]
}

// 折叠态测量溢出（展开态保留上次结论，避免按钮闪失）；数据刷新/窗口缩放后重测
function measureDetailOverflow() {
  detailEls.forEach((el, key) => {
    if (detailExpanded.value[key]) return
    detailOverflow.value[key] = el.scrollHeight - el.clientHeight > 2
  })
}

let detailMeasureRaf: number | null = null
function scheduleDetailMeasure() {
  if (detailMeasureRaf !== null) return
  detailMeasureRaf = requestAnimationFrame(() => {
    detailMeasureRaf = null
    measureDetailOverflow()
  })
}

watch(item, () => nextTick(scheduleDetailMeasure))
// 执行结果是独立异步请求（晚于 item 到达）：只在 watch(item) 里测量会漏掉这一块，
// 「展开全文」按钮永远不会出现。同理，切换格式（markdown ↔ parts）也要重测。
watch(executionResult, () => nextTick(scheduleDetailMeasure))

onMounted(() => window.addEventListener('resize', scheduleDetailMeasure))
onBeforeUnmount(() => {
  window.removeEventListener('resize', scheduleDetailMeasure)
  if (detailMeasureRaf !== null) cancelAnimationFrame(detailMeasureRaf)
})

// 头部详情块显隐：任一详情字段有值即展示（存量数据 content 恒有，窄化不影响既有展示）
const hasDetailInfo = computed(() => {
  const it = item.value
  if (!it) return false
  return !!(it.content || it.deliverable || it.acceptance || it.constraints
    || it.requiredSkills?.length || it.uncertainties?.length)
})

const TERMINAL_STATUSES: SubTask['status'][] = ['DONE', 'CANCELLED']

// ── V27 依赖编排可视化补全：同主任务兄弟子任务（前置/被依赖标签映射）──
const siblings = ref<SubTask[]>([])

async function loadSiblings(taskId: LongId | null | undefined) {
  if (!taskId) { siblings.value = []; return }
  try {
    siblings.value = await subTaskApi.listAllByTask(taskId)
  } catch {
    // 拉取失败不阻断详情展示，依赖行降级显示"无"
    siblings.value = []
  }
}

// 拓扑正序全局序号（与子任务列表依赖列/依赖图的 #序号 口径一致）
const siblingSeqMap = computed(() => {
  const map = new Map<string, number>()
  orderByDependency(siblings.value).forEach((s, i) => map.set(String(s.id), i + 1))
  return map
})

interface DepDisplayItem { id: string; text: string; tagType: '' | 'success' | 'warning' | 'danger' | 'info' | 'primary' }

function toDepItem(s: SubTask): DepDisplayItem {
  const seq = siblingSeqMap.value.get(String(s.id))
  const meta = SUB_TASK_STATUS_MAP[s.status]
  return {
    id: String(s.id),
    text: '#' + (seq ?? '?') + ' ' + s.title + '（' + (meta?.label || s.status) + '）',
    tagType: meta?.type || 'info'
  }
}

// 前置依赖：本任务 dependsOn 指向的兄弟（全部 DONE 后才会被分发）
const upstreamItems = computed<DepDisplayItem[]>(() => {
  if (!item.value) return []
  const deps = new Set((item.value.dependsOn || []).map(String))
  return siblings.value.filter(s => deps.has(String(s.id))).map(toDepItem)
})

// 被依赖：dependsOn 包含本任务的下游兄弟（本任务完成后被解锁）
const downstreamItems = computed<DepDisplayItem[]>(() => {
  if (!item.value) return []
  const myId = String(item.value.id)
  return siblings.value.filter(s => (s.dependsOn || []).map(String).includes(myId)).map(toDepItem)
})

// 跳兄弟子任务详情（同组件复用，路由参数变化由 watch 重新加载）
function goSibling(id: string) {
  if (String(route.params.id) === id) return
  router.push('/sub-tasks/' + id)
}

function getSubTaskStatusMeta(status: SubTask['status']) {
  return SUB_TASK_STATUS_MAP[status]
}

const TRIGGER_LABEL: Record<string, string> = {
  auto_assign: '自动分配', manual: '手动触发', blocked_reassign: '阻塞后重新调度',
  dead_letter_redispatch: '死信重投', poll_recovery: '巡检恢复',
  agent_offline: 'Agent 离线（心跳丢失）', assigned_timeout: '分配后超时未领取',
  external_fallback: '外部失败回退'
}

// payload 内英文枚举值人话化（避免用户看到裸英文，如 dependency_not_ready）
const REASON_LABEL: Record<string, string> = {
  dependency_not_ready: '依赖任务未完成',
  not_in_executor_whitelist: '不在执行者白名单内',
  skill_not_matched: '缺少必需技能',
  review_verdict_invalid: '核验判定不可采信（判定矛盾）',
  review_evidence_unavailable: '核验证据不可得',
  review_visual_evidence_unavailable: '视觉证据不可得',
  reviewer_score_inconsistent: '评分与判定不一致',
  reviewer_disagreement: '双审结论分歧'
}
function reasonText(reason: unknown): string {
  const r = String(reason || '')
  return REASON_LABEL[r] || r
}

// Agent ID → 注册名字映射（一次性拉取全量 Agent），展示注册名而非原始 ID
const agentNameMap = ref<Record<string, string>>({})
// §6.52 人工介入面板：全量 Agent 候选（改派目标选择器数据源）
const agents = ref<Agent[]>([])
async function loadAgents() {
  try {
    const list = await agentApi.list()
    agents.value = list
    const map: Record<string, string> = {}
    list.forEach((a) => { map[String(a.id)] = a.name })
    agentNameMap.value = map
  } catch (e) {
    // 拉取失败不阻断详情展示，降级显示短 ID
  }
}
// 优先显示注册名字；未命中（如系统/已删除 Agent）降级为短 ID
function resolveAgentName(agentId: string | number | null): string {
  if (!agentId) return ''
  const s = String(agentId)
  return agentNameMap.value[s] || ('Agent #' + s.slice(-4))
}

// 双审单侧结论人话化：通过/驳回（评分 N/5）；字段缺失返回空串由调用方降级
type DualVerdictPayload = { pass1?: boolean; pass2?: boolean; score1?: number; score2?: number }
function dualVerdictText(pass: boolean | undefined, score: number | undefined): string {
  if (pass === undefined || pass === null) return ''
  const text = pass ? '通过' : '驳回'
  return score !== undefined && score !== null ? text + '（评分 ' + score + '/5）' : text
}

/**
 * 时间线卡片标题：静态 label + 具体名称。
 *
 * <p>「工具调用 · web_search」「工具返回 · web_search」比只有「工具调用」信息量高得多；
 * 无具体名称的事件（大部分状态流转）保持原样，不产生视觉噪声。</p>
 */
function eventTitleWithDetail(ev: TaskTimelineItem): string {
  const base = eventLabel(ev.eventType)
  const p = ev.payload || {}
  switch (ev.eventType) {
    case 'tool_call_started':
    case 'tool_call_completed': {
      const code = String(p.tool || '')
      return code ? `${base} · ${toolLabelOf(code)}` : base
    }
    case 'skill_resolved': {
      const skills = (p.requiredSkills as string[] | undefined) ?? []
      if (!skills.length) return base
      return `${base} · ${skills.length <= 2 ? skills.join('、') : skills.slice(0, 2).join('、') + ' 等 ' + skills.length + ' 个'}`
    }
    case 'tool_resolved': {
      const effective = (p.effectiveTools as string[] | undefined) ?? []
      return `${base} · ${effective.length} 个可用`
    }
    default:
      return base
  }
}

/**
 * 工具名 → 中文短名：`internal_run_in_sandbox` → `沙箱执行`。
 *
 * <p>非技术用户看不懂英文工具标识；目录来自后端 {@code /api/tools/catalog}
 * （{@code ToolDisplayName} 单一事实源），未就绪/未收录时回退原名。</p>
 */
function toolLabelOf(toolName: string): string {
  if (!toolName) return '未知工具'
  const store = useToolCatalogStore()
  store.ensureLoaded()
  return store.labelOf(toolName, toolName)
}

/** 工具名 → 「中文名（英文标识）」，需要同时保留可检索原始名的场景用。 */
function toolLabelWithCode(toolName: string): string {
  const label = toolLabelOf(toolName)
  return label === toolName ? toolName : `${label}（${toolName}）`
}

/**
 * 执行链事件的具体化描述。
 *
 * <p>背景：agent_event 里 `skill_resolved` / `tool_resolved` / `tool_call_started` /
 * `tool_call_completed` 的 payload 已带具体名称（技能名+版本、模型可见工具集、
 * 工具名+入参+成败+输出），但时间线只显示静态 label（「技能解析」「工具调用」）——
 * 内部 LLM 到底用了哪些技能、调了哪些工具，界面上完全不可见。</p>
 *
 * <p>参照实现：deepseek-harness 的 Chat 折叠行「类别文案 + 从参数提取的摘要」、
 * Trajectory 视图「工具名 + 完整参数 + 输出 + 耗时」。本函数做同一件事的最小版本。</p>
 *
 * @return 具体化描述；非执行链事件返回 null（交回原通用分支处理）
 */
function executionChainDetail(ev: TaskTimelineItem, p: Record<string, unknown>): string | null {
  switch (ev.eventType) {
    case 'skill_resolved': {
      const skills = (p.requiredSkills as string[] | undefined) ?? []
      // ★resolvedVersions 是 Map<技能名, 版本>（后端 ResolvedSpec 定义），不是数组——
      //   按数组 join 会得到 [object Object]
      const versions = (p.resolvedVersions as Record<string, string> | undefined) ?? {}
      const specs = (p.resolvedSpecs as string[] | undefined) ?? []
      const parts: string[] = []
      if (skills.length) parts.push('技能：' + skills.join('、'))
      const versionText = Object.entries(versions).map(([name, v]) => `${name}@${v}`).join('、')
      if (versionText) parts.push('版本：' + versionText)
      if (specs.length && specs.join(',') !== skills.join(',')) parts.push('命中：' + specs.join('、'))
      if (!parts.length) return '技能解析：本次未声明技能（纯通用能力执行）'
      return '技能解析：' + parts.join('；')
    }
    case 'tool_resolved': {
      const effective = (p.effectiveTools as string[] | undefined) ?? []
      const removed = (p.removedTools as string[] | undefined) ?? []
      const parts: string[] = []
      // 工具清单也走中文名（用户诉求：英文标识非专业人士看不懂），
      // 但保留原标识括注以便对日志/文档检索
      parts.push(`模型可见工具 ${effective.length} 个` +
          (effective.length ? '：' + effective.map(toolLabelWithCode).join('、') : ''))
      if (removed.length) parts.push(`按条件摘除 ${removed.length} 个：${removed.map(toolLabelWithCode).join('、')}`)
      return '工具解析：' + parts.join('；')
    }
    case 'tool_call_started': {
      const code = String(p.tool || '')
      const args = compactArgs(p.arguments)
      return `工具调用：${toolLabelWithCode(code)}` + (args ? `，入参 ${args}` : '')
    }
    case 'tool_call_completed': {
      const code = String(p.tool || '')
      const ok = p.success === true
      const out = p.output ? String(p.output) : ''
      const outSummary = out ? '，返回 ' + abbreviateText(out, 60) : ''
      return `工具返回：${toolLabelWithCode(code)} · ${ok ? '成功' : '失败'}${outSummary}`
    }
    case 'environment_resolved':
      return '环境解析：' + [p.environment, p.accessType].filter(Boolean).join(' / ')
    case 'context_built': {
      const total = Number(p.promptChars ?? 0)
      const sys = Number(p.systemPromptChars ?? 0)
      return `上下文装配：提示词 ${total} 字（系统段 ${sys} 字）`
    }
    default:
      return null
  }
}

/** 入参 JSON 压缩成一行短摘要（超长截断，避免时间线被撑开）。 */
function compactArgs(raw: unknown): string {
  if (raw === undefined || raw === null || raw === '') return ''
  const text = typeof raw === 'string' ? raw : JSON.stringify(raw)
  return abbreviateText(text.replace(/\s+/g, ' '), 80)
}

/** 文本截断（保留头部语义，尾部省略号）。 */
function abbreviateText(text: string, limit: number): string {
  const s = String(text ?? '')
  return s.length <= limit ? s : s.slice(0, limit) + '…'
}

function eventDescription(ev: TaskTimelineItem): string {
  const base = eventCatalog.descOf(ev.eventType) || ev.eventType
  const p = ev.payload || {}
  // ── 执行链细节：把「技能解析/工具解析/工具调用/工具返回」落到具体名称 ──
  // 后端 payload 早已带全量字段（skill_resolved.resolvedSpecs / tool_resolved.effectiveTools /
  // tool_call_*.tool），此前只在卡片上显示阶段名，等于把执行细节藏起来了。
  const chainDetail = executionChainDetail(ev, p)
  if (chainDetail) return chainDetail
  // 改派专属事件：标注改派前的原负责人（从 Agent 名单解析名字，失败降级短 ID）
  if (ev.eventType === 'sub_task_offline_reassign'
      || ev.eventType === 'sub_task_unclaimed_timeout_reassign'
      || ev.eventType === 'sub_task_execution_timeout_reassign') {
    const prev = p.previousAgentId ?? ev.agentId
    if (prev) return base + '（原负责人：' + resolveAgentName(String(prev)) + '）'
  }
  // 自动派单：标注派往的 Agent（事件列 agent_id 即目标）
  if (ev.eventType === 'sub_task_auto_execute_dispatch' && ev.agentId) {
    return base + '（派往：' + resolveAgentName(ev.agentId) + '）'
  }
  // 双审并行校验结果：后端事件 payload 已含双方结论，此处翻译成人话展示
  if (ev.eventType === 'sub_task_dual_review_consented' || ev.eventType === 'sub_task_reviewer_disagreement') {
    const dp = p as DualVerdictPayload
    const v1 = dualVerdictText(dp.pass1, dp.score1)
    const v2 = dualVerdictText(dp.pass2, dp.score2)
    if (v1 && v2) return base + '（评审1：' + v1 + '；评审2：' + v2 + '）'
  }
  // 双审降级：候选数人话化（避免裸露英文 reason 键值）
  if (ev.eventType === 'sub_task_dual_review_degraded' && p.available !== undefined) {
    return base + '（可用核验候选 ' + p.available + ' 个）'
  }
  // 核验驳回（B1b，`LOG-20261025-014`）：payload 一直带 score/issues/analysis，
  // 但此前前端不渲染 ⇒ 时间线上只有字典兜底文案「核验驳回，需要返工」，
  // 用户看不到「为什么被驳回」，只能去会话流里翻 verdict 卡片。
  // 这里把评分 + 问题摘要摆到事件行上，与 §6.41 的 reviewHistory 口径一致。
  if (ev.eventType === 'sub_task_auto_review_rejected') {
    const parts: string[] = []
    if (p.score !== undefined && p.score !== null && p.score !== '') {
      parts.push('评分 ' + p.score + '/5')
    }
    if (p.issues) parts.push(abbreviateText(String(p.issues), 160))
    if (parts.length) return base + '（' + parts.join('；') + '）'
  }
  // 静态判定告警：WARN 只观测，BLOCK 会真正拦截本轮判定（payload 的 enforced=true）。
  // 事件字典是通用文案，这里按 blockCount 说清楚是哪一种，避免「只记录不改变判定」与随后「核验不可判定」看起来自相矛盾。
  if (ev.eventType === 'sub_task_auto_review_verdict_warn' && Number(p.blockCount) > 0) {
    const codes = Array.isArray(p.findings)
      ? (p.findings as Array<Record<string, unknown>>)
        .filter(f => f.severity === 'BLOCK')
        .map(f => String(f.code || ''))
        .filter(Boolean)
      : []
    return '判定静态校验命中 ' + p.blockCount + ' 条拦截项'
      + (codes.length ? '（' + codes.join('、') + '）' : '')
      + '，本轮判定按 RV-2 落 INCONCLUSIVE 转人工（不消耗返工预算）'
  }
  const extras: string[] = []
  if (p.trigger) extras.push('触发方式：' + (TRIGGER_LABEL[String(p.trigger)] || p.trigger))
  // 准备分发：具体到 Agent 名字——有原负责人先标原负责人，否则标首选目标（如自动分配）
  const prevAgent = p.previousAgentId
  const targetAgent = p.preferredAgentId
  if (prevAgent !== undefined && prevAgent !== null && prevAgent !== '') {
    extras.push('原负责人：' + resolveAgentName(String(prevAgent)))
  } else if (targetAgent !== undefined && targetAgent !== null && targetAgent !== '') {
    extras.push('目标 Agent：' + resolveAgentName(String(targetAgent)))
  }
  if (p.reason) extras.push('原因：' + reasonText(p.reason))
  // 派单失败的真实原因在 payload.message（如「子任务已有进行中的执行记录」），
  // 而 reason 只是异常类名（BizException）——此前 message 完全不渲染，用户只能看到
  // 事件字典里的兜底文案「暂时没有空闲的执行 Agent」，把「前一次执行未收口」误读成「没人可用」。
  // 仅收敛到本事件码（payload.message 只由 SubTaskAutoExecutionDispatcher 写入），不影响其他事件。
  if (ev.eventType === 'sub_task_auto_execute_dispatch_fail' && p.message) {
    extras.push('详情：' + abbreviateText(String(p.message), 120))
  }
  if (p.error) extras.push('错误：' + p.error)
  const attempt = p.attempt ?? p.reassignAttemptCount
  if (attempt) extras.push('第 ' + attempt + ' 次尝试')
  return extras.length ? base + '（' + extras.join('；') + '）' : base
}

// 返回列表：携带当前子任务所属主任务 taskId，回到本主任务的子任务列表
function goBackToList() {
  const tid = item.value?.taskId
  router.push(tid ? { path: '/sub-tasks', query: { taskId: String(tid) } } : '/sub-tasks')
}

// ── 派生血缘导航（ADR-008）──
// 下钻指针：草案期派生在物化时写进 sub_task.context.derivedTaskId；执行期重构只把指针
// 写进「状态变更」事件 payload，故对 AWAITING_DERIVED 再兜一次时间线（同一事实两处载体，
// 但不新开查询接口——context 与时间线都已在手）。
// 上钻指针：task.parent_sub_task_id，即「本子任务所属任务是哪个子任务派生出来的」。
const currentTask = ref<Task | null>(null)

/**
 * 本子任务所属任务是否 Git 交付任务（判定标准=任务 deliveryState，不另立标记）。
 * 字段缺失时按 fail-close 不显示 Git 页签——非 Git 任务不出现一个只有「无需交付」的空面板。
 */
const subTaskIsGit = computed(() => {
  const state = currentTask.value?.deliveryState
  return !!state && state !== 'NOT_REQUIRED'
})

const derivedTaskId = computed(() => {
  const fromCtx = item.value?.context?.derivedTaskId
  if (fromCtx != null && String(fromCtx) !== '') return String(fromCtx)
  if (item.value?.status !== 'AWAITING_DERIVED') return ''
  for (let i = timeline.value.length - 1; i >= 0; i--) {
    const v = timeline.value[i].payload?.derivedTaskId
    if (v != null && String(v) !== '') return String(v)
  }
  return ''
})

const parentSubTaskId = computed(() => {
  const v = currentTask.value?.parentSubTaskId
  return v != null && String(v) !== '' ? String(v) : ''
})

/** 拉所属任务的血缘锚（失败静默：导航箭头是辅助入口，不该阻断主体渲染）。 */
async function loadTaskRelation(taskId: LongId | null | undefined) {
  if (taskId == null || taskId === '') {
    currentTask.value = null
    return
  }
  // 同一任务的 5s 轮询刷新不清空旧值：否则依赖 deliveryState 的 Git 页签会每轮闪没一次
  if (!sameId(currentTask.value?.id, taskId)) currentTask.value = null
  try {
    currentTask.value = await taskApi.getById(taskId)
  } catch {
    if (!sameId(currentTask.value?.id, taskId)) currentTask.value = null
  }
}

/**
 * 下钻：跳到二次拆分出的**那个主任务本身**（任务管理里按 taskId 筛选）。
 *
 * <p>不跳 `/sub-tasks?taskId=`——那直接进它的子任务列表，跳过了主任务本体（状态、进度、
 * 报告、操作入口都在主任务上）。要看它的子任务，从那一行点标题即可。</p>
 */
function goDerivedTask() {
  const id = derivedTaskId.value
  if (!id) return
  router.push('/tasks?taskId=' + id)
}

/** 上钻：回到派生来源的那个子任务详情。 */
function goParentSubTask() {
  const id = parentSubTaskId.value
  if (!id) return
  router.push('/sub-tasks/' + id)
}

// 事件流工作台：带 taskId + subTaskId 深链（Replay 自动聚焦该子任务的执行轨迹）
function goEventStream() {
  if (!item.value) return
  router.push({
    path: '/event-stream',
    query: { taskId: String(item.value.taskId), subTaskId: String(item.value.id) }
  })
}

// ── §6.52 人工介入：返工达上限 / 降级能力不匹配时，用户自主选择 agent 改派或直接通过 ──
const manualTargetAgentId = ref<string>('')
const manualNote = ref('')
const manualSubmitting = ref(false)

// 「原执行者重做」特殊值：提交时映射为 reworkAgentId=null（后端 = 原执行者重做）
const KEEP_CURRENT = '__KEEP_CURRENT__'
// 当前负责人展示名（Agent 列表缺失时降级为短 ID）
const currentExecutorName = computed(() => {
  if (!item.value?.assignedAgent) return ''
  return resolveAgentName(item.value.assignedAgent)
})

// 人工介入判定：context 有人工介入标记（核验熔断后状态已转 DEAD_LETTER，
// 与 REVIEW 同样需人工处置面板；返工次数达后端默认上限也视为待介入）
const needsManualIntervention = computed(() => {
  if (!item.value) return false
  if (item.value.status !== 'REVIEW' && item.value.status !== 'DEAD_LETTER') return false
  if (item.value.context?.manualIntervention) return true
  return item.value.reworkCount >= 3
})

const manualReasonText = computed(() => {
  const mark = item.value?.context?.manualIntervention as Record<string, unknown> | undefined
  switch (mark?.reason as string | undefined) {
    case 'fallback_skip_execution_dense':
      return '降级能力不匹配：执行密集任务未自动回退给无本机能力的 LLM Agent'
    case 'review_verdict_invalid':
      return '核验判定不可采信（结论与验收覆盖 / UNCONFIRMED 处置不一致），已转人工复核'
    case 'review_evidence_unavailable':
      return '证据不可得：核验依赖的附件内容被截断/不可读且无可返工目标，已转人工补证据'
    case 'review_visual_evidence_unavailable':
      return '视觉证据未被核验：受审产物含图片，而本次核验模型不具备图片理解能力，已转人工复核（换能看图的 reviewer 或人工看图裁决）'
    case 'reviewer_score_inconsistent':
      return '核验评分与判定不一致（通过但评分过低 / 驳回却给高分），已转人工复核'
    case 'reviewer_disagreement':
      return '双审结论分歧（两个核验模型判定不一致），已转人工裁定'
    case 'git_merge_failed':
      return '候选集成或合并执行者分支失败（可能尚未进入核验），等待人工确认工作区后重试'
    case 'git_publish_failed':
      return '审核已通过，但发布到远端任务分支失败（远端可能已前进），等待人工取回后重投'
    case 'git_workspace_advance_blocked':
      return '审核已通过，但工作区前进受阻，等待人工清理后重试'
    case 'git_acceptance_failed':
      return '审核已通过，但合并后验收命令未通过，等待人工确认代码或验收命令'
    case 'git_acceptance_env_unavailable':
      return '审核已通过，但验收机环境不可用（命令未取得结论），等待人工确认镜像 / 规格'
    case 'git_acceptance_not_declared':
      return '审核已通过，但代码类子任务未声明可执行的验收命令，等待补齐 acceptanceCommand 后重新审核'
    case 'git_delivery_mismatch':
      return '审核已通过，但验收提交与待发布任务分支不一致（或审核提交不在选择历史中），等待人工核对后重新审核'
    default:
      break
  }
  // 无评审侧标记时才是返工次数达上限；有标记时不会走到"0 次"误导文案
  return '返工已达上限（' + (item.value?.reworkCount ?? 0) + ' 次），自动核验已停止'
})

// 人工介入标记里已有具体 findings（例如 U1 未处理）；展示出来，人工写驳回说明时不用去翻会话。
const manualFindings = computed(() => {
  const mark = item.value?.context?.manualIntervention as Record<string, unknown> | undefined
  const rows = mark?.findings
  if (!Array.isArray(rows)) return []
  return rows
    .map((row) => {
      const finding = row as Record<string, unknown>
      return {
        code: typeof finding.code === 'string' ? finding.code : '',
        detail: typeof finding.detail === 'string' ? finding.detail : ''
      }
    })
    .filter((row) => row.code || row.detail)
})

// PENDING 等待文案：人工介入优先于倒计时（后端已停止自动重派，倒计时会误导）
const pendingWait = computed(() => resolvePendingWait(
  item.value?.status,
  item.value?.context,
  nowTick.value
))

// 仅在确有可见倒计时时才启动 1s 定时器（转人工 / 非 PENDING 时自动停表），避免空转；
// 定时器清理由 usePendingCountdown 内部的 onBeforeUnmount 兜底
const countdownActive = computed(() => pendingWait.value?.kind === 'countdown')
const { now: nowTick } = usePendingCountdown({ active: countdownActive })

// 改派候选：EXECUTOR 角色 + ACTIVE，排除当前负责人（原执行者重做走下方独立选项），
// 在线优先（外部/内部 Agent 均可选）；当前负责人若为唯一内部 Agent 时仍可通过
// 「原执行者重做」选项（reworkAgentId=null）回到原执行者，避免候选列表出现外部 Agent
// 一枝独秀、内部 Agent 完全不可选的情况（§6.55/§6.57 决策）
// 外部 Agent 要求在线（ONLINE/IDLE）：人工改派给离线 CLI/网页 Agent 后命令无人消费
const manualCandidates = computed(() => {
  if (!item.value) return []
  const current = item.value.assignedAgent != null ? String(item.value.assignedAgent) : ''
  return agents.value
    .filter(a => a.role === 'EXECUTOR' && a.status === 'ACTIVE' && String(a.id) !== current)
    .filter(a => a.accessType === 'API_KEY_LLM'
      || a.onlineStatus === 'ONLINE'
      || a.onlineStatus === 'IDLE')
    .sort((a, b) => {
      const rank = (x: Agent) => (x.onlineStatus === 'IDLE' || x.onlineStatus === 'ONLINE' ? 0 : 1)
      return rank(a) - rank(b)
    })
})

function accessTypeLabel(t: string | undefined): string {
  if (t === 'CLI_CLIENT') return '外部 CLI'
  if (t === 'API_KEY_LLM') return '内部 LLM'
  return t || '未知'
}

// 驳回并改派：REVIEW → REWORK + 换 assignedAgent（后端 createReview REJECTED + reworkAgentId）
// 选中「原执行者重做」（KEEP_CURRENT）时 reworkAgentId=null，后端 reworkFresh 重置计数后原执行者重做
async function submitManualRework() {
  if (!item.value || !manualTargetAgentId.value) return
  const note = manualNote.value.trim()
  if (!note) {
    ElMessage.warning('请先填写驳回内容')
    return
  }
  manualSubmitting.value = true
  try {
    const reworkAgentId = manualTargetAgentId.value === KEEP_CURRENT ? null : manualTargetAgentId.value
    await reviewApi.create({
      subTaskId: item.value.id,
      result: 'REJECTED',
      score: 1,
      issues: note,
      comment: reworkAgentId ? '人工驳回改派（平台管理员）' : '人工驳回，原执行者重做（平台管理员）',
      reworkAgentId
    })
    ElMessage.success(reworkAgentId ? '已驳回并改派，等待新 Agent 认领执行' : '已驳回，等待原执行者重做提交')
    manualTargetAgentId.value = ''
    manualNote.value = ''
    await pollOnce()
  } catch {
    // 拦截器已弹错误提示
  } finally {
    manualSubmitting.value = false
  }
}

// 直接通过：人工验收（APPROVED 不受返工上限限制，必然能收尾）
async function submitManualApprove() {
  if (!item.value) return
  const note = manualNote.value.trim()
  manualSubmitting.value = true
  try {
    await reviewApi.create({
      subTaskId: item.value.id,
      result: 'APPROVED',
      score: 4,
      issues: '',
      comment: note || '人工验收通过（平台管理员）',
      reworkAgentId: null
    })
    ElMessage.success('已人工验收通过，子任务完成')
    manualTargetAgentId.value = ''
    manualNote.value = ''
    await pollOnce()
  } catch {
    // 拦截器已弹错误提示
  } finally {
    manualSubmitting.value = false
  }
}

// V28: 对话流消息来源标签（toolName → 展示文案/颜色）
const CONV_TAG_MAP: Record<string, { label: string; type: 'success' | 'danger' | 'info' | 'warning' }> = {
  sub_task_execute_user_prompt: { label: '执行请求', type: 'info' },
  sub_task_execute_thinking: { label: '思考过程', type: 'info' },
  sub_task_execute: { label: '执行产出', type: 'success' },
  sub_task_execute_failed: { label: '执行失败', type: 'danger' },
  sub_task_execute_blocked: { label: '阻塞结论', type: 'warning' },
  subtask_review_prompt: { label: '核验请求', type: 'info' },
  subtask_review_thinking: { label: '核验思考', type: 'info' },
  subtask_review_verdict: { label: '核验分析', type: 'warning' },
  subtask_review_result: { label: '核验结论', type: 'success' },
  // V58: 双审 / 抽检链路来源区分（与单审独立标签，执行对话流可分辨）
  subtask_dual_review_prompt: { label: '双审请求', type: 'info' },
  subtask_dual_review_thinking: { label: '双审思考', type: 'info' },
  subtask_dual_review_verdict: { label: '双审分析', type: 'warning' },
  subtask_dual_review_result: { label: '双审结论', type: 'success' },
  subtask_recheck_prompt: { label: '抽检请求', type: 'info' },
  subtask_recheck_thinking: { label: '抽检思考', type: 'info' },
  subtask_recheck_verdict: { label: '抽检分析', type: 'warning' },
  subtask_recheck_result: { label: '抽检结论', type: 'danger' },
  // 核验跳过 / 终态分支：让终态分支对话流与时间线「对得上」
  subtask_review_skip_max_rework: { label: '跳过核验·返工超限', type: 'warning' },
  subtask_review_skip_no_capability: { label: '跳过核验·无本机能力', type: 'warning' },
  subtask_review_skip_no_evidence: { label: '跳过核验·无产出证据', type: 'warning' },
  subtask_review_skip_disagreement: { label: '跳过核验·双审分歧', type: 'warning' },
  subtask_review_skip_repeated_failure: { label: '跳过核验·重复失败', type: 'danger' }
}

/**
 * 核验不可解析即时重试轮的消息类型统一加 `_retry` 后缀（后端 ReviewExecutionEngine.runOnce）。
 * 查标签 / 判类型 / 折叠判定都按归一化后的基名做，避免 `_retry` 落到 fallback 而显示裸英文名、
 * 且不折叠不配色（新消息类型必须给前端消费路径，否则等于后台写了前台看不见）。
 */
function splitRetrySuffix(toolName: string | null | undefined): { base: string; retried: boolean } {
  if (toolName && toolName.endsWith('_retry')) {
    return { base: toolName.slice(0, -'_retry'.length), retried: true }
  }
  return { base: toolName || '', retried: false }
}

interface ConvRound {
  type: 'execute' | 'review'
  roundNo: number
  /** 本轮主体 Agent ID（字符串）；平台侧消息 senderId 为空，取不到时为 null */
  senderKey: string | null
  messages: ConversationMessageItem[]
  /**
   * 本轮是否已被后续执行轮次取代（即「历史轮次」）。
   *
   * <p>判定：本轮之后还存在另一个 {@code execute} 轮。核验轮不参与判定——一次执行后
   * 跟一次核验是被驳回前的正常配对，只有「又出现新一轮执行」才说明上一版执行被否掉了。</p>
   *
   * <p>为什么需要：返工 3 次就有 3 份完整执行产出 + 3 份核验分析同屏展开，页面变成
   * 一条时间倒序的变更史。用户要的是最终内容，历史只在需要追溯时展开。</p>
   */
  superseded: boolean
}

// 把扁平消息按「执行轮次 / 核验轮次」分组，方便看清 Agent ↔ LLM 完整请求/返回
// 分段键由「仅 type」扩为「type + Agent」——执行中换人（如 kimi 失败后
// 人工换 qwen 重跑）会在同一 type 下混入两个 Agent 的消息，此前全被并进一轮，
// 轮头 Agent 取轮内第一条（显示旧 Agent）、状态取「轮内存在失败」（整轮标失败），
// 于是轮头写着 kimi 失败、轮内却装着 qwen 的成功产出，误导运维判断。
const convRounds = computed<ConvRound[]>(() => {
  const rounds: ConvRound[] = []
  let executeNo = 0
  let reviewNo = 0
  const current: { value: ConvRound | null } = { value: null }

  const flush = () => {
    if (current.value) {
      rounds.push(current.value)
      current.value = null
    }
  }
  const startRound = (type: 'execute' | 'review', senderKey: string | null) => {
    flush()
    current.value = {
      type,
      roundNo: type === 'execute' ? ++executeNo : ++reviewNo,
      senderKey,
      messages: [],
      // 先置 false，分组结束后按「后面还有没有别的 execute 轮」统一回填
      superseded: false
    }
  }

  for (const msg of conversation.value) {
    const tool = msg.toolName || ''
    const isExecute = tool === 'sub_task_execute_user_prompt' || tool === 'sub_task_execute' || tool === 'sub_task_execute_failed' || tool === 'sub_task_execute_blocked'
    // V58: 核验轮次识别含单审 / 双审 / 抽检三链路前缀
    const isReview = tool.startsWith('subtask_review') || tool.startsWith('subtask_dual_review') || tool.startsWith('subtask_recheck')
    const key = msg.senderId != null ? String(msg.senderId) : null
    const cur = current.value
    // Agent 变更即开新轮（平台侧 senderId 为空，不触发切换）
    const agentSwitched = cur !== null && key !== null && cur.senderKey !== null && cur.senderKey !== key
    if (isExecute && (!cur || cur.type !== 'execute' || agentSwitched)) {
      startRound('execute', key)
    } else if (isReview && (!cur || cur.type !== 'review' || agentSwitched)) {
      startRound('review', key)
    }
    if (!current.value) {
      startRound('execute', key)
    } else if (current.value.senderKey === null && key !== null) {
      // 平台侧前置消息（如核验 Prompt）先出现时本轮还没有主体 Agent，采纳随后首个 Agent
      current.value.senderKey = key
    }
    current.value!.messages.push(msg)
  }
  flush()

  // 回填 superseded：从后往前扫，只要「最后一次执行轮」之前的执行轮都算历史。
  // 用 reverse 扫而不是正向比 roundNo，是因为 executeNo 在换人时也会 +1——
  // 正向容易把「同一版被两个 Agent 接力执行」误判成两版。这里只认「之后还有 execute 轮」。
  let lastExecuteIdx = -1
  for (let i = rounds.length - 1; i >= 0; i--) {
    if (rounds[i].type === 'execute') { lastExecuteIdx = i; break }
  }
  for (let i = 0; i < rounds.length; i++) {
    // 末次执行之前的执行轮 = 已被否掉的历史版本；其后的核验轮同样属于历史
    rounds[i].superseded = lastExecuteIdx >= 0 && i < lastExecuteIdx
  }
  return rounds
})

function convTagLabel(toolName: string | null) {
  const { base, retried } = splitRetrySuffix(toolName)
  const label = (base && CONV_TAG_MAP[base]?.label) || base || '消息'
  return retried ? `${label}·重试` : label
}

function convTagType(toolName: string | null, content: string | null | undefined = null) {
  const { base: tagBase } = splitRetrySuffix(toolName)
  const base = (tagBase && CONV_TAG_MAP[tagBase]?.type) || 'info'
  // 核验结论类（_result）跟随 verdict.pass 切色：默认绿（success），驳回走红（danger）。
  // 说明：仅 _result 动态切；_verdict（核验分析）保持原 warning 黄色作类别标识，
  // 因为其内容已走 ReviewVerdictView 单独展示 通过/未通过 tag，避免重复表达。
  if (tagBase && /subtask_(review|dual_review|recheck)_result$/.test(tagBase)) {
    return parseVerdictPass(content) ? 'success' : 'danger'
  }
  return base
}

// 设计图润色：消息块语义分类 → is-user / is-execute / is-analysis / is-result
// 互不冲突的修饰类，驱动头像、背景、边框的颜色分支
// 说明：is-result 现在包含 _verdict 与 _result 两类（核验分析与核验结论），
// 外层框体都需要按 pass/fail 切色；_verdict 内容走 JSON 解析，_result 多为遗留 Markdown 走关键字兜底
function convItemClass(msg: ConversationMessageItem): Record<string, boolean> {
  // 重试轮消息按基名分类（`_retry` 后缀不得让核验分析退化成普通消息）
  const tool = splitRetrySuffix(msg.toolName).base
  const isUser = tool === 'sub_task_execute_user_prompt'
  const isExecute = tool === 'sub_task_execute' || tool === 'sub_task_execute_failed' || tool === 'sub_task_execute_blocked'
  const isAnalysis = isAnalysisMsg(msg)
  // 核验类（subtask_(review|dual_review|recheck)_(verdict|result)）
  const isResult = /subtask_(review|dual_review|recheck)_(verdict|result)$/.test(tool)
  const verdictFail = isResult && !isUser && !isExecute && !parseVerdictPass(msg.content)
  return {
    'is-user': isUser,
    'is-execute': isExecute && !isUser,
    'is-analysis': isAnalysis && !isUser && !isExecute,
    'is-result': isResult && !isUser && !isExecute,
    'is-result-fail': verdictFail
  }
}

// 从核验结论内容中判断通过/驳回：先尝试解析 JSON verdict.pass，
// 失败则按文案关键字兑底（兼容 `- 结果: 驳回` 这类遗留 Markdown 结论）。
// 解析不出时默认 true（走原绿色），避免误将未知内容刷红。
// 冒号同时匹配 ASCII 半角与中文全角（\uFF1A），避免遗漏 `结果：驳回` 这类中文写法。
// 说明：is-result 现在包含 _verdict 与 _result 两类（核验分析与核验结论），
// 外层框体都需要按 pass/fail 切色；_verdict 内容走 JSON 解析，_result 多为遗留 Markdown 走关键字兜底
function parseVerdictPass(content: string | null | undefined): boolean {
  const raw = (content || '').trim()
  if (!raw) return true
  try {
    const t = raw.replace(/^```(?:json)?\s*([\s\S]*?)\s*```$/, '$1').trim()
    if (t.startsWith('{')) {
      const obj = JSON.parse(t)
      if (obj && typeof obj === 'object' && 'pass' in obj) {
        return !!obj.pass
      }
    }
  } catch { /* 不是 JSON，回退关键字判定 */ }
  if (/结果\s*[:：]\s*(驳回|未通过|拒绝|失败|不达标)|核验未通过|核验驳回|未达标|\b驳回\b|\b未通过\b/.test(raw)) return false
  return true
}

// 设计图润色：头像缩写（USER/AI/审核）三角色
function convAvatarText(msg: ConversationMessageItem): string {
  const tool = msg.toolName || ''
  if (tool === 'sub_task_execute_user_prompt') return 'U'
  if (tool === 'sub_task_execute' || tool === 'sub_task_execute_failed' || tool === 'sub_task_execute_blocked') return 'AI'
  // 核验类：审核（双审、抽检、单审均走核验视觉）
  if (tool.startsWith('subtask_review') || tool.startsWith('subtask_dual_review') || tool.startsWith('subtask_recheck')) return '审'
  // 思考类同走核验视觉（橙）
  if (tool === 'sub_task_execute_thinking') return '思'
  return '·'
}

// 设计图润色：可折叠消息的真实字数（用于展开全文括号提示）
function msgContentLength(msg: ConversationMessageItem): number {
  return (msg.content || '').length
}

// ── 对话流消息块展开/收缩：核验分析/思考过程默认收起（一行摘要预览），长文按需展开 ──
// 分析/思考类消息（单审/双审/抽检 verdict + thinking + 执行思考）信息密度低、篇幅长，默认折叠
const ANALYSIS_TOOLS = new Set([
  'subtask_review_verdict', 'subtask_dual_review_verdict', 'subtask_recheck_verdict',
  'subtask_review_thinking', 'subtask_dual_review_thinking', 'subtask_recheck_thinking',
  'sub_task_execute_thinking'
])

function isAnalysisMsg(msg: ConversationMessageItem): boolean {
  return ANALYSIS_TOOLS.has(splitRetrySuffix(msg.toolName).base)
}

/**
 * 已被「执行结果」块取代的最后一条执行产出消息 id。
 *
 * 同一条产出会出现在两处：上方「执行结果」块（后端读模型，已剥机器块、已声明格式）与
 * 对话流里的 sub_task_execute 消息（读侧同样已剥机器块的可读正文）。后者是审计用的
 * 原样证据行，不该删；但默认全展开就变成同页两份正文。这里让最后一条执行产出默认收起
 * 并说明「正文在上方」，既保留复制 / 导出入口与轮次时序，又去掉视觉重复。
 *
 * 只在「执行结果」块真的有正文时才成立（executionResult 已经过 hasRenderableResult 过滤），
 * 否则收起等于把唯一一份正文藏起来。
 */
const supersededExecMsgId = computed<string | null>(() => {
  if (!executionResult.value) return null
  for (let i = conversation.value.length - 1; i >= 0; i--) {
    const m = conversation.value[i]
    if (m.toolName === 'sub_task_execute' && m.content) return String(m.id)
  }
  return null
})

function isSupersededExec(msg: ConversationMessageItem): boolean {
  return supersededExecMsgId.value != null && String(msg.id) === supersededExecMsgId.value
}

function isCollapsible(msg: ConversationMessageItem): boolean {
  return isSupersededExec(msg) || isAnalysisMsg(msg) || (msg.content?.length || 0) > 300
}

// 逐条用户开关（默认值：分析类收起、其余展开），轮询刷新不重置已打开的块
const msgToggleOverride = ref<Record<string, boolean>>({})

/**
 * 历史轮次的展开开关（键 = `type#roundNo`）。
 *
 * <p>默认空表 ⇒ 所有历史轮次收起，只展示最终内容。用户点开某一轮后置 true，
 * 轮询刷新不重置（与 {@link msgToggleOverride} 同口径，避免「看着看着被收回去」）。</p>
 */
const roundOpenOverride = ref<Record<string, boolean>>({})

function roundKey(round: ConvRound): string {
  return round.type + '#' + round.roundNo
}

function isRoundOpen(round: ConvRound): boolean {
  return !!roundOpenOverride.value[roundKey(round)]
}

function toggleRound(round: ConvRound) {
  const k = roundKey(round)
  roundOpenOverride.value = { ...roundOpenOverride.value, [k]: !roundOpenOverride.value[k] }
}

function isMsgExpanded(msg: ConversationMessageItem): boolean {
  const key = String(msg.id)
  if (key in msgToggleOverride.value) return msgToggleOverride.value[key]
  return false
}

function toggleMsg(msg: ConversationMessageItem) {
  const key = String(msg.id)
  msgToggleOverride.value[key] = !(key in msgToggleOverride.value ? msgToggleOverride.value[key] : false)
}

// 收起态预览：首个非空行，剖掉 Markdown 符号，截断 120 字
function msgPreview(msg: ConversationMessageItem): string {
  if (isSupersededExec(msg)) return '正文同上方「执行结果」，点此展开可复制 / 导出'
  const line = (convContent(msg) || '').split('\n').map(l => l.trim()).find(l => l) || ''
  const plain = line.replace(/[#*`>_|-]/g, ' ').replace(/\s+/g, ' ').trim()
  return plain.length > 120 ? plain.slice(0, 120) + '…' : (plain || '（无内容）')
}

/**
 * 外部执行回执缺少 error 文本时，旧实现会落 `unknown_error`；
 * 这里统一改为可读提示，并给时间线入口（blocked 原因在 timeline payload）。
 */
function isUnsubmittedFailure(msg: ConversationMessageItem): boolean {
  const content = (msg.content || '').trim()
  return msg.toolName === 'sub_task_execute_failed'
    && (content === '' || content === 'unknown_error')
}

function convContent(msg: ConversationMessageItem): string {
  return isUnsubmittedFailure(msg) ? '执行未提交结果，详情见时间线' : (msg.content || '')
}

function jumpToTimeline() {
  timelineFull.value = true
  setTimeout(() => {
    document.getElementById('sec-tl')?.scrollIntoView({ behavior: 'smooth', block: 'start' })
  }, 0)
}

// ── 轮次头部元信息（设计图：#N · type 徽标 + Agent 标签 + 状态标签 + 时间右对齐）──
function roundAgentName(round: ConvRound): string {
  const first = round.messages.find(m => m.senderId)
  if (first) return resolveAgentName(first.senderId)
  return item.value?.assignedAgentName || resolveAgentName(item.value?.assignedAgent ?? null) || '-'
}

function roundMeta(round: ConvRound): { statusLabel: string; failed: boolean; blocked: boolean; time: string } {
  const blocked = round.messages.some(m => m.toolName === 'sub_task_execute_blocked')
  const failed = round.messages.some(m => m.toolName === 'sub_task_execute_failed')
  const last = round.messages[round.messages.length - 1]
  return {
    statusLabel: blocked ? '已阻塞' : (failed ? '失败' : '已完成'),
    failed,
    blocked,
    time: last ? fmtTime(last.createTime) : ''
  }
}

// 版本三第四轮修正：概览统计卡已移除（计数与各卡头「共 N 条」重复），statCards/scrollToSection 一并下线

// 方案 1：前端导出工具（无后端、无第三方依赖，直接把已展示的产出文本落成文件）
function sanitizeFilename(name: string): string {
  return (name || 'subtask').replace(/[\\/:*?"<>|\r\n]/g, '_').trim().slice(0, 60) || 'subtask'
}

function downloadText(filename: string, content: string, mime: string) {
  const blob = new Blob([content], { type: mime })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = filename
  document.body.appendChild(a)
  a.click()
  document.body.removeChild(a)
  URL.revokeObjectURL(url)
}

function exportMarkdown(msg: ConversationMessageItem) {
  const base = sanitizeFilename(item.value?.title || 'subtask')
  const tag = convTagLabel(msg.toolName)
  downloadText(`${base}-${tag}-#${msg.seq}.md`, msg.content || '', 'text/markdown;charset=utf-8')
  ElMessage.success('已导出 Markdown 文件')
}

async function copyMessage(msg: ConversationMessageItem) {
  try {
    await navigator.clipboard.writeText(msg.content || '')
    ElMessage.success('已复制到剪贴板')
  } catch {
    ElMessage.error('复制失败，请手动选择文本复制')
  }
}

async function loadDetail(id: string) {
  try {
    const fresh = await subTaskApi.getById(id)
    item.value = fresh
    return fresh
  } catch (e) {
    ElMessage.error('刷新子任务失败')
    return null
  }
}

// ── 本任务参与成员：task_agent_member 实际参与，只读展示 ──
const taskMembers = ref<TaskMemberView[]>([])

/**
 * 拉「所属任务的参与成员」。
 *
 * <p>口径：task_agent_member（加入过即成员），与任务详情弹窗同一数据源。
 * 失败静默为空——成员是辅助信息，不阻断子任务详情主体。</p>
 */
async function loadTaskMembers(taskId: LongId | null | undefined) {
  taskMembers.value = []
  if (taskId == null || taskId === '') return
  try {
    taskMembers.value = await taskMemberApi.list(taskId)
  } catch {
    taskMembers.value = []
  }
}

/** 该成员是否为当前子任务的执行者（高亮用；改派过的历史成员不高亮）。 */
function isCurrentExecutor(m: TaskMemberView): boolean {
  // sameId 内部已处理 null：空 ID 永不相等，无需额外判空
  return sameId(item.value?.assignedAgent, m.agentId)
}

/** Agent 已删除时后端 name 为 null：回退显示 ID 短尾，绝不显示「未知」。 */
function shortAgentId(id: string | number | null | undefined): string {
  const s = String(id ?? '')
  return s.length > 6 ? '…' + s.slice(-6) : s
}

const ROLE_LABEL: Record<string, string> = {
  PLANNER: '规划',
  EXECUTOR: '执行',
  REVIEWER: '核验',
  SYSTEM: '系统'
}
function roleLabel(role: string): string {
  return ROLE_LABEL[role] || role
}

const JOIN_SOURCE_LABEL: Record<string, string> = {
  ASSIGNED: '拆解分配',
  CLAIMED: '自主认领',
  REASSIGNED: '改派加入',
  MANUAL: '人工登记',
  REBUILT: '对账补齐'
}

/** 成员悬浮说明：入队来源 + 加入时间 + 接入类型。 */
function memberTip(m: TaskMemberView): string {
  const parts: string[] = []
  if (m.joinSource) parts.push('来源：' + (JOIN_SOURCE_LABEL[m.joinSource] || m.joinSource))
  if (m.joinTime) parts.push('加入：' + new Date(m.joinTime).toLocaleString())
  if (m.accessType) parts.push('接入：' + m.accessType)
  return parts.join(' · ')
}

async function loadTimeline(id: string) {
  try {
    timeline.value = await subTaskApi.timeline(id)
  } catch (e) {
    // 时间线拉取失败不影响主流程
  }
}

async function loadConversation(id: string) {
  try {
    conversation.value = await subTaskApi.conversation(id)
  } catch (e) {
    // 对话流拉取失败不影响主流程
  }
}

/**
 * MA-1 执行结果结构化契约：独立只读请求。
 *
 * <p><b>不阻塞详情主请求</b>：本请求只决定「执行产出正文」呈现形态，失败/缺失时沿用
 * 对话流会话里的既有 Markdown 展示（老路径逐像素不变），静默回落后端未升级也兼容。</p>
 */
async function loadExecutionResult(id: string) {
  try {
    const r = await subTaskApi.getExecutionResult(id)
    // format 恒存在（后端固定二选一），「能不能渲染」要看正文：未执行的子任务会返回
    // {format:'markdown', markdown:null}，只判 format 会留下一个空的「执行结果」标题
    executionResult.value = hasRenderableResult(r) ? r : null
  } catch {
    executionResult.value = null
  }
}

/** 结构化契约是否真的带正文（parts 非空 / markdown 非空白）。 */
function hasRenderableResult(r: SubTaskExecutionResult | null): r is SubTaskExecutionResult {
  if (!r?.format) return false
  if (r.format === 'parts') return (r.parts?.length ?? 0) > 0
  return !!r.markdown && r.markdown.trim().length > 0
}

/**
 * 执行结果正文字数（「展开全文（N 字）」用；parts 按分片正文合计）。
 *
 * <p>与 {@link hasRenderableResult} 同源：只有真的会渲染出正文时才有字数，
 * 避免折叠开关在一个空块下面挂「展开全文（0 字）」。</p>
 */
const executionResultLength = computed<number>(() => {
  const r = executionResult.value
  if (!r) return 0
  if (r.format === 'parts') {
    return (r.parts || []).reduce((n, p) => n + ((p.text || '') + (p.data || '')).length, 0)
  }
  return (r.markdown || '').length
})

/**
 * 当前「执行结果」是不是一份**已被驳回、尚未重做**的草稿。
 *
 * <p><b>为什么需要这个判定</b>：执行结果读的是 {@code sub_task.context.lastExecution}，
 * 而核验驳回后子任务进入 {@code REWORK} 等重做，这段窗口里 {@code lastExecution}
 * 仍是**被驳回的那一版**。此时把它当「最终执行结果」展示，等于让页面替一份已被否掉的
 * 产出背书——审核方明确判了不通过，页面却只字不提。</p>
 *
 * <p>判定口径（两条同时成立才判「已被驳回」）：</p>
 * <ol>
 *   <li>{@code context.reviewHistory} 末轮存在且是非通过轮（有 {@code issues} 或
 *       {@code executorDoneIssues} 非空）——沿用 {@code TaskIterationServiceImpl} 对
 *       {@code reviewHistory} 的既有读法，不另立口径；</li>
 *   <li>子任务当前停在待重做态（{@code REWORK}）或已终结但仍有未消化驳回
 *       （{@code DEAD_LETTER} / {@code BLOCKED}）。</li>
 * </ol>
 *
 * <p>只看「末轮有 issues」不够：通过轮也可能带非阻断的 {@code issues}（评语里的改进建议），
 * 那不该被标成驳回。所以还要看状态——已重做完成（{@code DONE}）时即便末轮有 issues，
 * 展示的就是最终版，不再加警示。</p>
 */
const executionResultSuperseded = computed<boolean>(() => {
  const it = item.value
  if (!it) return false
  // 只有「还没拿到最终版」的态才可能展示到驳回稿
  if (!['REWORK', 'DEAD_LETTER', 'BLOCKED'].includes(it.status)) return false
  const history = it.context?.reviewHistory
  if (!Array.isArray(history) || !history.length) return false
  const last = history[history.length - 1] as Record<string, unknown> | null
  if (!last) return false
  const hasIssues = (v: unknown) => Array.isArray(v) ? v.length > 0 : !!(v && String(v).trim())
  return hasIssues(last.issues) || hasIssues(last.executorDoneIssues)
})

/**
 * 「执行结果」的轮次说明（仅在有多轮返工史时给出），例如「第 2 版」。
 *
 * <p>只呈现最终内容，不铺历史：返工过几次这件事压缩成一个标签即可，正文本身
 * 只显示当前 {@code lastExecution}（后端单写点每轮覆盖，不会累积历史）。</p>
 */
const executionResultRoundLabel = computed<string>(() => {
  const n = item.value?.reworkCount ?? 0
  // reworkCount=0 表示从未返工，不需要版本标签占位
  if (n <= 0) return ''
  return '第 ' + (n + 1) + ' 版'
})

// ── 方案 2：产出附件列表 + 单附件下载 ──
const attachments = ref<Attachment[]>([])
const downloadingAttId = ref<LongId | null>(null)
// 在线预览（复用附件管理页的 PreviewDialog；不可预览类型按钮禁用，避免点了才发现 413）
const previewVisible = ref(false)
const previewTarget = ref<Attachment | null>(null)
// 附件版本化：同名重传后旧版 INACTIVE；默认只看有效版，"历史"开关回查旧版
const showHistoryAtt = ref(false)
const historyAttachments = computed(() => attachments.value.filter(a => a.status !== 'ACTIVE'))
const viewAttachments = computed(() => showHistoryAtt.value ? attachments.value : attachments.value.filter(a => a.status === 'ACTIVE'))

async function loadAttachments(id: string) {
  try {
    attachments.value = await attachmentApi.list(id)
  } catch (e) {
    // 附件拉取失败不影响主流程
  }
}

function fmtSize(bytes: number | null | undefined): string {
  if (bytes == null || bytes < 0) return '-'
  if (bytes < 1024) return bytes + ' B'
  if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB'
  return (bytes / (1024 * 1024)).toFixed(1) + ' MB'
}

// 附件类型缩略块：取扩展名大写（无扩展名降级 FILE），对齐设计图缩略图位置
function attExt(fileName: string | null | undefined): string {
  const ext = (fileName || '').split('.').pop()?.toUpperCase() || ''
  return ext && ext.length <= 5 ? ext : 'FILE'
}

/** 前端估算是否可内联预览（后端 isPreviewable 为权威源）。 */
function isPreviewable(att: Attachment): boolean {
  return isPreviewableAttachment(att)
}

function openPreview(att: Attachment) {
  previewTarget.value = att
  previewVisible.value = true
}

async function downloadAttachment(att: Attachment) {
  downloadingAttId.value = att.id
  try {
    const resp = await attachmentApi.download(att.id)
    saveBlobResponse(resp, att.fileName || 'attachment')
  } catch { /* 拦截器已弹错 */ }
  finally { downloadingAttId.value = null }
}

const POLL_INTERVAL = 5000
// 连续失败次数：整轮失败才累加，整轮成功即复位（见 utils/pollBackoff）
let pollFailStreak = 0

/**
 * 重新拉取子任务详情的全部数据源（详情 / 参与成员 / 兄弟子任务 / 时间线 / 对话流 / 附件）。
 *
 * <p>页面初始化、5s 轮询、手动刷新三处共用同一个加载序列——保证「手动刷新看到的」
 * 与「轮询看到的」口径完全一致，不会出现刷新了但某一栏仍是旧数据的半刷新状态。</p>
 *
 * @returns 最新子任务；详情拉取失败时为 null（失败提示由 loadDetail 内部弹出）
 */
async function reloadAllData(id: string): Promise<SubTask | null> {
  const fresh = await loadDetail(id)
  // 详情拉取失败：后续数据源没有有效主键（taskId），继续拉只会把兄弟子任务列表清空
  if (!fresh) return null
  await loadTaskMembers(fresh.taskId)
  await loadTaskRelation(fresh.taskId)
  await loadSiblings(fresh.taskId)
  await loadTimeline(id)
  await loadConversation(id)
  await loadExecutionResult(id)
  await loadAttachments(id)
  return fresh
}

/**
 * 手动刷新：重新拉取全部数据。
 *
 * <p>刻意不碰轮询状态——非终态时 5s 轮询本来就在跑，手动刷新与轮询并发最坏结果只是
 * 「刷新结果被下一轮轮询覆盖」；而在这里停/启轮询反而可能与 pollOnce 末尾的
 * scheduleNextPoll 撞出双定时器。</p>
 */
async function refreshDetail() {
  if (refreshing.value) return
  refreshing.value = true
  try {
    const id = String(route.params.id)
    const fresh = await reloadAllData(id)
    // 详情拉取失败时 loadDetail 内部已弹过错误提示，这里不重复报成功
    if (!fresh) return
    ElMessage.success('已刷新')
  } catch {
    ElMessage.error('刷新子任务失败')
  } finally {
    refreshing.value = false
  }
}

async function pollOnce() {
  pollTimer = null
  try {
    const id = String(route.params.id)
    const fresh = await reloadAllData(id)
    pollFailStreak = 0
    if (fresh && TERMINAL_STATUSES.includes(fresh.status)) {
      stopPolling()
      return
    }
  } catch {
    // 单轮失败不终止轮询：按退避重试（后端重启 / 网关 502 时，固定 5s 会变成持续打点）
    pollFailStreak += 1
  }
  scheduleNextPoll()
}

function scheduleNextPoll() {
  if (!timelinePolling.value) return
  pollTimer = window.setTimeout(pollOnce, nextPollDelay(POLL_INTERVAL, pollFailStreak))
}

function startPolling() {
  if (pollTimer !== null) return
  timelinePolling.value = true
  pollFailStreak = 0
  scheduleNextPoll()
}

function stopPolling() {
  if (pollTimer !== null) {
    window.clearTimeout(pollTimer)
    pollTimer = null
  }
  timelinePolling.value = false
}

// 页面初始化（首次挂载与依赖标签跳兄弟子任务复用；路由参数变化时重新执行）
async function initPage() {
  loading.value = true
  stopPolling()
  try {
    // v1.1 修复：路由参数是 string，不要 Number() 转 LongID（>2^53 会丢精度）
    const id = String(route.params.id)
    await reloadAllData(id)
    // 进入页面时启动 5s 轮询；进入终态后停止
    // 判据用 item.value（而非本次拉取结果）：详情拉取失败时 item.value 仍是上一条，
    // 此时继续轮询才能自愈；用本次结果会直接停摆。
    if (item.value && !TERMINAL_STATUSES.includes(item.value.status)) {
      startPolling()
    }
  } catch (e) {
    ElMessage.error('加载子任务详情失败')
  } finally {
    loading.value = false
  }
}

onMounted(async () => {
  await loadAgents()
  skillCatalog.ensureLoaded()
  await initPage()
})

// 依赖标签跳兄弟子任务是同组件路由复用，参数变化时重新加载全部数据
watch(() => route.params.id, (nv, ov) => {
  if (nv && nv !== ov) initPage()
})

onBeforeUnmount(() => {
  stopPolling()
})
// keep-alive 缓存：切走页面时组件不卸载（onBeforeUnmount 不触发），必须用 onDeactivated 停表；
// 切回时若仍未到终态则恢复轮询。菜单 keep_alive=0 时这两个钩子不触发，属零成本前置防御。
onDeactivated(() => {
  stopPolling()
})
onActivated(() => {
  if (item.value && !TERMINAL_STATUSES.includes(item.value.status)) startPolling()
})
</script>

<style scoped>
/* 版本三：页面级 CSS Grid 双栏——头部/统计/摘要/人工介入通栏，
   对话流占左主栏（跨 2 行），产出附件 + 时间线自然堆叠在右栏 */
.page {
  max-width: var(--ha-content-width);
  display: grid;
  grid-template-columns: minmax(0, 1fr) 360px;
  gap: 16px;
  align-items: start;
}
.page .full-row { grid-column: 1 / -1; }
.page .main-col { grid-column: 1; grid-row: span 2; }
/* 右栏自动堆叠（DOM 顺序 = 时间线先、附件后）：时间线恒与对话流卡顶对齐，
   附件条件渲染缺失时不产生空行间隙 */
.page .side-card { grid-column: 2; }
#sec-conv, #sec-att, #sec-tl { scroll-margin-top: 16px; }

/* 版本三：头部卡片（状态徽标 + 标题 + 元信息 + 依赖标签） */
.head-card {
  border: 1px solid var(--ha-border);
  box-shadow: var(--ha-shadow-sm);
  transition: box-shadow var(--ha-duration-normal) var(--ha-ease-out);
}
.head-card:hover { box-shadow: var(--ha-shadow-md); }
.head-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 6px;
}
.head-actions { display: flex; gap: 8px; flex: none; }
.head-badges {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
/* 设计图：左侧"子任务详情"小标签，作为页内面包屑替代 */
.head-crumb {
  font-size: 12px;
  font-weight: 500;
  color: var(--ha-muted);
  letter-spacing: 0.01em;
}
/* 设计图：标题字重加大、字距收紧，与下方元信息形成强对比 */
.head-title {
  margin: 10px 0 8px;
  font-size: 22px;
  line-height: 1.35;
  font-weight: 600;
  letter-spacing: -0.015em;
  color: var(--ha-ink);
  text-wrap: balance;
  /* 血缘导航按钮与标题同一行：flex 让按钮始终贴住标题末字，标题换行时按钮跟随 */
  display: flex;
  align-items: flex-start;
  flex-wrap: wrap;
  gap: 8px;
}
.head-title-text { min-width: 0; }
/* 血缘手柄（下钻/上钻）贴标题末字：22px 标题行高 1.35 ⇒ 29.7px，
   28px 与 24px 都只需 2px 下沉即可视觉居中（多行标题时贴顶更稳定）。 */
.head-drill { margin-top: 2px; }
/* 设计图：元信息行字号统一 12px，字色 muted，主标签/值之间用细分隔点 */
.head-meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  color: var(--ha-muted);
  font-size: 12px;
  line-height: 1.6;
  gap: 0;
}
.head-meta > span { display: inline-flex; align-items: center; gap: 6px; }
.head-meta > span + span::before {
  content: '';
  display: inline-block;
  width: 3px;
  height: 3px;
  margin: 0 10px;
  border-radius: 50%;
  background: var(--ha-border);
}
.head-meta .meta-key { color: var(--ha-muted); }
/* 设计图：依赖行小标签（前置依赖 / 被依赖），与下方面包屑色一致 */
.dep-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px 6px;
  margin-top: 14px;
  padding-top: 14px;
  border-top: 1px solid var(--ha-border-light);
}
.dep-label {
  font-size: 12px;
  font-weight: 500;
  color: var(--ha-muted);
  margin-left: 12px;
}
.dep-row > .dep-label:first-child { margin-left: 0; }
/* 设计图：依赖标签胶囊化（圆角更小）+ hover 提亮（参考图标签形态：圆角胶囊） */
.dep-tag {
  cursor: pointer;
  margin: 0;
  border-radius: 999px !important;
  font-variant-numeric: tabular-nums;
}
.dep-tag:hover { filter: brightness(1.08); }

/* 无候选等待倒计时标签：状态徽标行内，等宽数字避免秒数跳动导致布局抖动 */
.pending-wait-tag {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-variant-numeric: tabular-nums;
}
.pending-wait-icon { font-size: 12px; }

/* 版本三：任务摘要（已并入头部卡，虚线分隔） */
.head-summary {
  margin-top: 14px;
  padding: 12px 14px;
  border: 1px solid var(--ha-border-light);
  border-radius: var(--ha-radius-md);
  background: var(--ha-surface);
}
.head-summary-label {
  font-size: 12px;
  font-weight: 600;
  color: var(--ha-muted);
  margin-bottom: 6px;
  letter-spacing: 0.01em;
}
/* 任务详情小节（内容/交付物/验收标准/约束/技能/不确定性）；长文本折叠 3 行 + 展开全文 */
/* 小节之间用虚线分隔 + 左侧主色标记：字段多时靠分隔线分区，比纯靠留白更好扫读 */
.detail-sec {
  margin-top: 14px;
  padding-top: 12px;
  border-top: 1px dashed var(--ha-border-light);
}
/* 首个可见小节不画分隔线：`:first-of-type` 在这里失效（父节点第一个 div 是
   `.head-summary-label`），只能用相邻兄弟选择器 */
.head-summary-label + .detail-sec {
  margin-top: 2px;
  padding-top: 0;
  border-top: none;
}
.detail-sec-label {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  font-weight: 600;
  color: var(--ha-ink, var(--ha-ink-secondary));
  margin-bottom: 8px;
  letter-spacing: 0.01em;
}
.detail-sec-label::before {
  content: '';
  width: 3px;
  height: 12px;
  border-radius: 2px;
  background: var(--ha-primary, #7C3AED);
  opacity: 0.65;
}
/* 正文用主文本色：这几个字段是执行者真正要逐条读的内容，
   用次级灰会让 1500 字的长段落更难辨认边界 */
.detail-text {
  font-size: 13.5px;
  line-height: 1.85;
  color: var(--ha-ink, inherit);
  word-break: break-word;
}
/* 折叠用 max-height 而不是 -webkit-line-clamp：结构化视图内部是 flex/列表块，
   行数裁断对块级子节点不生效（会整段露出来）。
   收 6 行（1.85 × 6 ≈ 11.1em）而不是 3 行：结构化后前 3 行往往只够显示步骤 1 的前半句，
   看不到「这是一个步骤列表」这件事，折叠就失去了「先给个结构感」的意义。
   底部渐隐代替硬切——硬切会把最后一行拦腰截断，视觉上像坏了。
   渐隐起点取 92% 而不是 72%：更低的起点会把整行一起淡掉，最后一行几乎透明，
   看起来像「渲染漏了几行」而不是「还有更多内容」。 */
.detail-text.is-collapsed {
  max-height: 11.1em;
  overflow: hidden;
  mask-image: linear-gradient(180deg, #000 92%, transparent 100%);
  -webkit-mask-image: linear-gradient(180deg, #000 92%, transparent 100%);
}
.detail-toggle {
  display: inline-block;
  margin-top: 6px;
  font-size: 12px;
  font-weight: 500;
  color: var(--el-color-primary);
  cursor: pointer;
  user-select: none;
}
.detail-toggle:hover { text-decoration: underline; }
/* 段落标签右侧的状态小标（执行结果的「已被驳回」/「第 N 版」） */
.detail-sec-tag {
  margin-left: 8px;
  vertical-align: middle;
}
.detail-skills { display: flex; flex-wrap: wrap; gap: 4px; }
.detail-unc-row {
  display: flex;
  gap: 8px;
  align-items: flex-start;
  margin-top: 8px;
  font-size: 13px;
  line-height: 1.8;
  color: var(--ha-ink, inherit);
  word-break: break-word;
}
.detail-unc-note {
  flex: 1 1 auto;
  min-width: 0;
}

/* §6.52 人工介入面板 */
.manual-body { display: flex; flex-direction: column; gap: 12px; }
.manual-reason { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.manual-current { color: var(--ha-muted); font-size: 12px; }
.manual-findings { display: flex; flex-direction: column; gap: 4px; padding: 8px 10px; border: 1px solid var(--ha-border); border-radius: var(--ha-radius-md); background: var(--ha-surface, transparent); color: var(--ha-muted); font-size: 12px; line-height: 1.6; }
.manual-finding { word-break: break-word; }
.manual-actions { display: flex; flex-direction: column; gap: 10px; }
.manual-row { display: flex; align-items: center; gap: 10px; }
.manual-row--note { align-items: flex-start; }
.manual-row--note .manual-label { padding-top: 6px; }
.manual-label { width: 60px; color: var(--ha-muted); font-size: 12px; flex-shrink: 0; }
/* M4.5: 执行时间线——设计图润色：事件卡片化（语义色淑底） + 顶部分类徽标 + 标题/描述/时间分层 */
.tl-card,
.att-card {
  border: 1px solid var(--ha-border);
  box-shadow: var(--ha-shadow-sm);
}
.tl-head-right { display: flex; align-items: center; gap: 8px; }
/* 设计图润色：事件卡片化——语义色淑底 + 细边框 + 微阴影，hover 边框提亮 */
.tl-item {
  min-width: 0;
  padding: 10px 12px;
  border: 1px solid var(--ha-border);
  border-radius: var(--ha-radius-md);
  background: var(--ha-surface, transparent);
  transition: border-color var(--ha-duration-fast, 150ms) var(--ha-ease-out, ease-out),
              background-color var(--ha-duration-fast, 150ms) var(--ha-ease-out, ease-out);
}
.tl-item:hover { border-color: var(--ha-primary); }
/* 可展开的卡给个手型；不可展开的保持默认箭头，避免「点了没反应」的错觉 */
.tl-item.is-expandable { cursor: pointer; }
/* 展开态整卡不提亮底色，只放宽描述裁断——否则一路展开下来又变成色块墙 */
.tl-item.is-open { border-color: var(--ha-primary); }
/* 设计图润色：事件卡顶行【分类徽标 · 右对齐时间】，统一间距 */
.tl-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 6px;
}
.tl-top :deep(.el-tag) { border-radius: 999px; font-size: 11px; }
/* 标题行：标题占满，右侧展开箭头 */
.tl-title-row {
  display: flex;
  align-items: flex-start;
  gap: 6px;
  min-width: 0;
}
/* 事件名单行裁断 */
.tl-title {
  flex: 1 1 auto;
  min-width: 0;
  font-size: 14px;
  font-weight: 600;
  color: var(--ha-ink, inherit);
  letter-spacing: -0.005em;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
/* 展开时标题也放开折行：标题里常带工具名与参数摘要 */
.tl-item.is-open .tl-title {
  white-space: normal;
  word-break: break-word;
}
.tl-caret {
  flex: 0 0 auto;
  margin-top: 3px;
  font-size: 12px;
  color: var(--ha-muted);
  transition: transform var(--ha-duration-fast, 150ms) var(--ha-ease-out, ease-out);
}
.tl-caret.open { transform: rotate(90deg); }
.tl-time {
  font-size: 12px;
  color: var(--ha-muted);
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}
.tl-desc {
  margin: 4px 0 0;
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--ha-muted);
  word-break: break-word;
}
/* 折叠态：固定 2 行（min-height 让只有 1 行的卡与其它卡等高，整条时间线才是齐的） */
.tl-desc:not(.is-open) {
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  min-height: calc(1.6em * 2);
}
/* 展开态：完整描述，保留原始换行（payload 里常带多行回执） */
.tl-desc.is-open {
  white-space: pre-wrap;
  color: var(--ha-ink-secondary, inherit);
}

/* 设计图润色：Timeline 本身的圆点改为语义色点 + 缩小默认尺寸 */
.tl-card :deep(.el-timeline-item__node) {
  background-color: var(--ha-primary);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--ha-primary) 18%, transparent);
}
.tl-card :deep(.el-timeline-item__node--success) { background-color: var(--ha-success); box-shadow: 0 0 0 3px color-mix(in srgb, var(--ha-success) 18%, transparent); }
.tl-card :deep(.el-timeline-item__node--warning) { background-color: var(--ha-warning); box-shadow: 0 0 0 3px color-mix(in srgb, var(--ha-warning) 18%, transparent); }
.tl-card :deep(.el-timeline-item__node--danger)  { background-color: var(--ha-danger);  box-shadow: 0 0 0 3px color-mix(in srgb, var(--ha-danger) 18%, transparent); }
.tl-card :deep(.el-timeline-item__node--info)    { background-color: var(--ha-info);    box-shadow: 0 0 0 3px color-mix(in srgb, var(--ha-info) 18%, transparent); }
.tl-card :deep(.el-timeline) { padding-left: 4px; }
.tl-card :deep(.el-timeline-item__wrapper) { padding-left: 14px; top: -2px; }
.tl-card :deep(.el-timeline-item__timestamp) { display: none; }

/* 产出附件：设计图润色——左侧类型缩略块 + 右侧文件名/类型·大小双行 */
.att-list { display: flex; flex-direction: column; gap: 8px; }
.att-item {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 10px 12px;
  border: 1px solid var(--ha-border-light);
  border-radius: var(--ha-radius-md);
  background: var(--ha-surface);
  transition: border-color var(--ha-duration-fast) var(--ha-ease-out);
}
.att-item:hover { border-color: var(--ha-border); }
/* 历史版本（INACTIVE）灰显：仍可下载回查，但视觉上弱化 */
.att-item.inactive { opacity: 0.55; }
.att-item.inactive .att-name { text-decoration: line-through; }
.att-thumb {
  width: 44px;
  height: 44px;
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  border-radius: var(--ha-radius-md);
  background: color-mix(in srgb, var(--ha-primary) 12%, var(--ha-surface));
  border: 1px solid color-mix(in srgb, var(--ha-primary) 28%, var(--ha-border-light));
  color: var(--ha-primary);
  font-size: 11px;
  font-weight: 700;
  letter-spacing: 0.04em;
  text-transform: uppercase;
}
.att-info { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 2px; }
.att-name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-size: 13px; font-weight: 500; color: var(--ha-ink); }
.att-meta { color: var(--ha-muted); font-size: 12px; white-space: nowrap; font-variant-numeric: tabular-nums; }

/* V28: 执行对话流（设计图润色：轮次头左圆角胶囊 + 消息块三段语义底色） */
.conv-card {
  border: 1px solid var(--ha-border);
  box-shadow: var(--ha-shadow-sm);
}
.conv-tabs :deep(.el-tabs__header) { margin-bottom: 12px; }
.conv-tabs :deep(.el-tabs__nav-wrap::after) { background-color: var(--ha-border-light); }
.conv-tabs :deep(.el-tabs__item) {
  font-size: 13px;
  font-weight: 500;
  color: var(--ha-muted);
}
.conv-tabs :deep(.el-tabs__item.is-active) { color: var(--ha-primary); font-weight: 600; }
.conv-tabs :deep(.el-tabs__active-bar) { background-color: var(--ha-primary); }

/* 轮次列表：间距与左对齐 */
.conv-rounds { display: flex; flex-direction: column; gap: 14px; }

/* 轮次卡：细边框 + 与表面同色背景（不要额外 surface，避免与卡片背景色冲突） */
.conv-round {
  border: 1px solid var(--ha-border);
  border-radius: var(--ha-radius-md);
  padding: 12px 14px;
  background: transparent;
}
/* 轮次头：左徽标堆叠 + 右时间，底部细线分隔 */
.round-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 12px;
  padding-bottom: 10px;
  border-bottom: 1px solid var(--ha-border-light);
}
.round-badges { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.round-badges :deep(.el-tag) { border-radius: 999px; }
.round-time {
  color: var(--ha-muted);
  font-size: 12px;
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
/* 历史轮次（已被后续执行取代）：整轮收起时把轮头压成一条可点摘要，
   去掉底部分隔线与 margin，视觉上明显弱于「当前轮」，不抢最终内容的注意力 */
.conv-round.is-history {
  background: var(--ha-surface-sunken, rgba(0, 0, 0, 0.015));
  border-style: dashed;
}
.conv-round.is-history .round-header {
  margin-bottom: 0;
  padding-bottom: 0;
  border-bottom: none;
}
.round-header.clickable { cursor: pointer; user-select: none; }
.round-header.clickable:hover .round-time { color: var(--el-color-primary); }
.round-caret {
  font-size: 12px;
  transition: transform var(--ha-duration-fast) var(--ha-ease-out);
}
.round-caret.open { transform: rotate(90deg); }

/* 消息列表 */
.conv-list { display: flex; flex-direction: column; gap: 10px; }

/* 消息块：默认表面背景（用户/AI），分析类另加语义底色 */
.conv-item {
  display: flex;
  align-items: stretch;
  gap: 10px;
  border: 1px solid var(--ha-border-light);
  border-radius: var(--ha-radius-md);
  padding: 10px 12px;
  background: var(--ha-surface);
  transition: border-color var(--ha-duration-fast) var(--ha-ease-out);
}
.conv-item:hover { border-color: var(--ha-border); }
/* 设计图：AI 产出（sub_task_execute）背景走 success 语义底 */
.conv-item.is-execute {
  background: color-mix(in srgb, var(--ha-success) 6%, var(--ha-surface));
  border-color: color-mix(in srgb, var(--ha-success) 22%, var(--ha-border-light));
}
/* 用户请求走 info 语义底（与 AI 反差） */
.conv-item.is-user {
  background: color-mix(in srgb, var(--ha-info) 6%, var(--ha-surface));
  border-color: color-mix(in srgb, var(--ha-info) 20%, var(--ha-border-light));
}
/* 核验分析 / 思考过程：警告底色 + 语义边框（设计图核验分析黄块） */
.conv-item.is-analysis {
  background: color-mix(in srgb, var(--ha-warning) 7%, var(--ha-surface));
  border-color: color-mix(in srgb, var(--ha-warning) 28%, var(--ha-border-light));
}
/* 核验结论：默认 success 绿色语义（与核验分析黄块区分） */
.conv-item.is-result:not(.is-result-fail) {
  background: color-mix(in srgb, var(--ha-success) 7%, var(--ha-surface));
  border-color: color-mix(in srgb, var(--ha-success) 28%, var(--ha-border-light));
}
/* 核验结论：驳回则走 danger 红色语义（绿色代表通过，红色代表驳回） */
.conv-item.is-result.is-result-fail {
  background: color-mix(in srgb, var(--ha-danger) 7%, var(--ha-surface));
  border-color: color-mix(in srgb, var(--ha-danger) 30%, var(--ha-border-light));
}

/* 设计图：左侧角色小图标（圆形背景） */
.conv-avatar {
  flex-shrink: 0;
  width: 26px;
  height: 26px;
  border-radius: 50%;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 12px;
  font-weight: 600;
  letter-spacing: 0.02em;
  background: color-mix(in srgb, var(--ha-info) 14%, transparent);
  color: var(--ha-info-text);
}
.conv-item.is-execute .conv-avatar {
  background: color-mix(in srgb, var(--ha-success) 18%, transparent);
  color: var(--ha-success-text);
}
.conv-item.is-analysis .conv-avatar {
  background: color-mix(in srgb, var(--ha-warning) 22%, transparent);
  color: var(--ha-warning-text);
}
.conv-item.is-result:not(.is-result-fail) .conv-avatar {
  background: color-mix(in srgb, var(--ha-success) 22%, transparent);
  color: var(--ha-success-text);
}
.conv-item.is-result.is-result-fail .conv-avatar {
  background: color-mix(in srgb, var(--ha-danger) 22%, transparent);
  color: var(--ha-danger-text);
}
/* 用户消息头像走主色 */
.conv-item.is-user .conv-avatar {
  background: color-mix(in srgb, var(--ha-primary) 18%, transparent);
  color: var(--ha-primary);
}

.conv-body { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 6px; }
.conv-timeline-link { align-self: flex-start; padding-left: 0; }
.conv-item-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.conv-item-head.clickable { cursor: pointer; }
.conv-item-head :deep(.el-tag) { border-radius: 999px; }
.conv-actions {
  margin-left: auto;
  display: flex;
  align-items: center;
  gap: 2px;
}
.conv-meta {
  color: var(--ha-muted);
  font-size: 12px;
  font-variant-numeric: tabular-nums;
}
.conv-caret {
  margin-left: 4px;
  color: var(--ha-muted);
  transition: transform var(--ha-duration-fast) var(--ha-ease-out);
}
.conv-caret.open { transform: rotate(90deg); }

/* 设计图：可折叠消息的折叠预览（单行摘要 + 角标提示） */
.conv-preview {
  margin-top: 2px;
  padding: 8px 10px;
  font-size: 13px;
  line-height: 1.55;
  color: var(--ha-ink-secondary);
  background: transparent;
  border: 0px dashed var(--ha-border);
  border-radius: var(--ha-radius-sm);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

/* 设计图：展开/收起交互按钮（“展开全文（810字）”） */
.conv-toggle {
  align-self: flex-start;
  margin-top: 6px;
  font-size: 12px;
  font-weight: 500;
  color: var(--ha-primary);
  cursor: pointer;
  user-select: none;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 0;
  transition: color var(--ha-duration-fast) var(--ha-ease-out);
}
.conv-toggle:hover { color: var(--ha-primary-hover); }
.conv-toggle .toggle-caret {
  display: inline-block;
  transition: transform var(--ha-duration-fast) var(--ha-ease-out);
}
.conv-toggle .toggle-caret.open { transform: rotate(90deg); }

/* 版本三响应式：窄屏收起为单列（沿用项目 1024/768 断点口径） */
@media (max-width: 1024px) {
  .page { grid-template-columns: 1fr; }
  .page .full-row { grid-column: auto; }
  .page .main-col { grid-column: auto; grid-row: auto; }
  .page .side-card { grid-column: auto; }
}
/* 本任务参与成员：与任务详情弹窗同一视觉语言 */
.member-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin-top: 8px;
}
.member-row-label {
  font-size: 12px;
  color: var(--ha-muted);
  margin-right: 2px;
}
.member-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 9px;
  border-radius: 11px;
  background: var(--el-fill-color-light);
  border: 1px solid var(--el-border-color-lighter);
  font-size: 12px;
  line-height: 1.6;
}
.member-chip.is-current {
  background: var(--el-color-primary-light-9);
  border-color: var(--el-color-primary-light-5);
}
.member-name { font-weight: 500; }
.member-role { color: var(--ha-muted); font-size: 11px; }
.member-current-tag {
  color: var(--el-color-primary);
  font-size: 10.5px;
  font-weight: 600;
}
</style>
