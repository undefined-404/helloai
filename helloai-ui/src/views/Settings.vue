<template>
  <div class="page settings-page ha-entrance-up">

    <header class="page-hero">
<!--      <div
        class="page-hero-icon"
        aria-hidden="true"
      >
        <el-icon :size="20">
          <Setting />
        </el-icon>
      </div>
      <p class="page-hero-subtitle">
        配置平台基础参数、模型供应商与通知方式
      </p>-->
    </header>

    <!-- ============================================================
         主包裹卡 sheet：所有设置内容收纳在一张大卡内，铺满页面宽度
         ============================================================ -->
    <el-card
      class="settings-sheet"
      shadow="never"
    >
      <header class="sheet-header">
        <div class="sheet-header-text">
          <h1 class="sheet-title">
            平台设置
          </h1>
          <p class="sheet-subtitle">
            配置平台基础参数、模型供应商与通知方式
          </p>
        </div>
        <el-button
          size="small"
          plain
          :disabled="!isDirty"
          @click="handleReset"
        >
          <el-icon><RefreshLeft /></el-icon>
          <span>重置</span>
        </el-button>
      </header>

      <el-form
        ref="formRef"
        :model="form"
        label-width="120px"
        class="settings-form"
      >
        <div class="settings-stack">
          <!-- 1 基础配置 -->
          <div
            class="section-block"
          >
            <div class="section-header">
              <div class="section-mark">
                <span class="section-mark-num">1</span>
                <h2 class="section-mark-title">
                  基础配置
                </h2>
              </div>
<!--              <el-button
                size="small"
                plain
                :disabled="!isDirty"
                @click="handleReset"
              >
                <el-icon><RefreshLeft /></el-icon>
                <span>重置</span>
              </el-button>-->
            </div>
            <el-form-item label="外部访问地址">
              <el-input
                v-model="form.externalUrl"
                placeholder="http://192.168.1.100:6565"
              />
              <div class="form-hint">
                用于生成 SKILL 接入内容（Agent 凭此地址回连本平台）。
                本机可直接用 <code>http://localhost:6565</code>，其他设备用
                <code>http://&lt;本机IP&gt;:6565</code>，公网部署用域名或公网 IP。
              </div>
            </el-form-item>
            <el-form-item label="质量门控">
              <div class="switch-field">
                <el-switch
                  v-model="form.qualityGateEnabled"
                  :before-change="beforeQualityGateChange"
                />
                <!-- 文字态双保险：开关动画视觉之外提供不依赖颜色的状态通道 -->
                <span
                  class="switch-state"
                  :class="form.qualityGateEnabled ? 'on' : 'off'"
                >{{ form.qualityGateEnabled ? '已开启' : '已关闭' }}</span>
              </div>
              <div class="form-hint">
                默认开启；关闭后
                <router-link
                  class="hint-link"
                  to="/quality-dashboard"
                >
                  质量看板
                </router-link>
                及画像重算、自动派发等管理侧入口不可用（§6.151 起默认开放）。
              </div>
            </el-form-item>
          </div>

          <!-- 2 联网搜索 -->
          <div
            class="section-block"
          >
            <div class="section-header">
              <div class="section-mark">
                <span class="section-mark-num">2</span>
                <h2 class="section-mark-title">
                  联网搜索
                </h2>
              </div>
              <div class="section-actions">
                <el-button
                  size="small"
                  plain
                  @click="openWebSearchKeyDialog"
                >
                  配置 Key
                </el-button>
                <el-button
                  size="small"
                  plain
                  :loading="verifyingWebSearchKey"
                  @click="verifyWebSearchKey(true)"
                >
                  <el-icon><CircleCheck /></el-icon>
                  <span>验证 Key</span>
                </el-button>
              </div>
            </div>
            <el-form-item label="博查 API Key">
              <el-input
                :model-value="webSearchMasked"
                disabled
                :placeholder="webSearchKeyConfigured ? '' : '未配置'"
              />
              <div class="form-hint">
                需求对话每轮联网检索（默认供应商博查）使用，加密存储，保存后立即生效无需重启。
                <el-tag
                  v-if="webSearchKeyConfigured"
                  type="success"
                  size="small"
                  class="hint-tag"
                >
                  已配置
                </el-tag>
                <el-tag
                  v-else
                  type="warning"
                  size="small"
                  class="hint-tag"
                >
                  未配置 · 联网搜索不可用
                </el-tag>
              </div>
            </el-form-item>
          </div>

          <!-- 3 LLM 供应商 -->
          <div
            class="section-block"
          >
            <div class="section-header">
              <div class="section-mark">
                <span class="section-mark-num">3</span>
                <h2 class="section-mark-title">
                  LLM 供应商
                </h2>
              </div>
              <el-button
                type="primary"
                size="small"
                :icon="Plus"
                @click="openPickerDialog"
              >
                添加模型
              </el-button>
            </div>

            <div class="provider-layout">
              <!-- 左侧列表：role="listbox" + option 支持键盘漫游（Tab 进入，↑↓ 移动，Enter/空格 选中） -->
              <div
                class="provider-list"
                role="listbox"
                aria-label="LLM 供应商列表"
              >
                <div
                  v-for="(p, idx) in configuredProviders"
                  :key="p.id"
                  class="provider-item"
                  :class="{ active: selectedId === p.id }"
                  role="option"
                  :aria-selected="selectedId === p.id"
                  tabindex="0"
                  @click="selectedId = p.id"
                  @keydown="onProviderKeydown($event, idx)"
                >
                  <div class="provider-item-name">
                    <el-icon
                      v-if="p.enabled === 1"
                      class="status-dot on"
                    >
                      <CircleCheckFilled />
                    </el-icon>
                    <el-icon
                      v-else
                      class="status-dot off"
                    >
                      <CircleCloseFilled />
                    </el-icon>
                    <span>{{ p.providerName }}</span>
                    <el-tag
                      v-if="p.builtin === 1"
                      type="info"
                      size="small"
                      class="tag-builtin"
                    >
                      内置
                    </el-tag>
                  </div>
                  <div class="provider-item-code">
                    {{ p.providerCode }}
                  </div>
                </div>
                <button
                  v-if="unconfiguredProviders.length > 0"
                  type="button"
                  class="provider-unconfigured-toggle"
                  :aria-expanded="showUnconfigured"
                  @click="showUnconfigured = !showUnconfigured"
                >
                  <el-icon class="toggle-arrow" :class="{ open: showUnconfigured }"><ArrowRight /></el-icon>
                  未配置 Key（{{ unconfiguredProviders.length }}）
                </button>
                <template v-if="showUnconfigured">
                  <div
                    v-for="(p, uIdx) in unconfiguredProviders"
                    :key="p.id"
                    class="provider-item unconfigured"
                    :class="{ active: selectedId === p.id }"
                    role="option"
                    :aria-selected="selectedId === p.id"
                    tabindex="0"
                    @click="selectedId = p.id"
                    @keydown="onProviderKeydown($event, configuredProviders.length + uIdx)"
                  >
                    <div class="provider-item-name">
                      <el-icon class="status-dot off">
                        <CircleCloseFilled />
                      </el-icon>
                      <span>{{ p.providerName }}</span>
                      <el-tag
                        v-if="p.builtin === 1"
                        type="info"
                        size="small"
                        class="tag-builtin"
                      >
                        内置
                      </el-tag>
                    </div>
                    <div class="provider-item-code">
                      {{ p.providerCode }}
                    </div>
                  </div>
                </template>
                <el-empty
                  v-if="!providersLoading && providers.length === 0"
                  description="还没有配置任何 LLM Provider"
                  :image-size="64"
                />
              </div>

              <!-- 右侧详情 -->
              <div
                v-if="selectedProvider"
                class="provider-detail"
              >
                <div class="detail-header">
                  <h3 class="detail-title">
                    <span class="detail-logo">
                      <el-icon :size="16"><MagicStick /></el-icon>
                    </span>
                    {{ selectedProvider.providerName }}
                    <el-tag
                      v-if="selectedProvider.builtin === 1"
                      type="info"
                      size="small"
                    >
                      内置
                    </el-tag>
                  </h3>
                  <div class="detail-actions">
                    <el-button
                      v-if="selectedProvider.builtin !== 1"
                      size="small"
                      plain
                      @click="openEditDialog(selectedProvider)"
                    >
                      编辑
                    </el-button>
                    <el-button
                      size="small"
                      plain
                      @click="openKeyDialog(selectedProvider)"
                    >
                      配置 Key
                    </el-button>
                    <el-button
                      size="small"
                      plain
                      :loading="verifyingKeyId === selectedProvider.id"
                      @click="verifyProviderKey(selectedProvider.id)"
                    >
                      验证 Key
                    </el-button>
                    <el-button
                      v-if="selectedProvider.builtin !== 1"
                      size="small"
                      plain
                      @click="handleToggle(selectedProvider)"
                    >
                      {{ selectedProvider.enabled === 1 ? '禁用' : '启用' }}
                    </el-button>
                    <el-button
                      v-if="selectedProvider.builtin !== 1"
                      size="small"
                      type="danger"
                      plain
                      @click="handleDelete(selectedProvider)"
                    >
                      删除
                    </el-button>
                  </div>
                </div>

                <el-descriptions
                  :column="1"
                  border
                  size="small"
                  class="detail-desc"
                >
                  <el-descriptions-item label="协议">
                    {{ protocolLabel(selectedProvider.protocolType) }}
                  </el-descriptions-item>
                  <el-descriptions-item label="计费类型">
                    {{ billingLabel(selectedProvider.billingType) }}
                  </el-descriptions-item>
                  <el-descriptions-item label="Provider Code">
                    <code>{{ selectedProvider.providerCode }}</code>
                  </el-descriptions-item>
                  <el-descriptions-item label="Base URL">
                    <span class="base-url-cell">
                      <span class="base-url-text">{{ selectedProvider.baseUrl || '-' }}</span>
                      <el-button
                        v-if="selectedProvider.baseUrl"
                        size="small"
                        plain
                        class="base-url-copy"
                        @click="copyText(selectedProvider.baseUrl)"
                      >
                        复制
                      </el-button>
                    </span>
                  </el-descriptions-item>
                  <el-descriptions-item label="默认模型">
                    {{ selectedProviderDefaultModel || selectedProvider.defaultModel || '-' }}
                  </el-descriptions-item>
                  <el-descriptions-item label="API Key">
                    <span v-if="selectedProvider.apiKeyConfigured">{{ selectedProvider.apiKeyMasked }}</span>
                    <span
                      v-else
                      class="key-missing"
                    >未配置</span>
                    <el-tag
                      v-if="selectedProvider.apiKeyFromVault"
                      type="success"
                      size="small"
                      class="key-source"
                    >
                      vault
                    </el-tag>
                    <el-button
                      size="small"
                      plain
                      class="key-manage-btn"
                      @click="openApiKeysDialog(selectedProvider)"
                    >
                      管理 Key
                    </el-button>
                  </el-descriptions-item>
                  <el-descriptions-item label="状态">
                    <el-tag
                      v-if="selectedProvider.enabled === 1"
                      type="success"
                      size="small"
                      effect="light"
                    >
                      已启用
                    </el-tag>
                    <el-tag
                      v-else
                      type="info"
                      size="small"
                      effect="light"
                    >
                      已禁用
                    </el-tag>
                  </el-descriptions-item>
                </el-descriptions>

                <div class="model-section">
                  <div class="model-section-header">
                    <span class="model-section-title">
                      <el-icon class="model-section-icon"><Cpu /></el-icon>
                      模型配置
                    </span>
                    <div class="model-section-actions">
                      <template v-if="!isBuiltinSelected">
                        <el-button
                          size="small"
                          :disabled="!providerModels.length"
                          @click="selectAllModels"
                        >
                          全选
                        </el-button>
                        <el-button
                          size="small"
                          :disabled="!providerModels.length"
                          @click="checkedModels = []"
                        >
                          清空
                        </el-button>
                      </template>
                      <el-button
                        v-if="!isBuiltinSelected"
                        size="small"
                        type="primary"
                        :loading="modelSaving"
                        @click="handleSaveModels"
                      >
                        保存模型配置
                      </el-button>
                    </div>
                  </div>

                  <el-checkbox-group
                    v-model="checkedModels"
                    class="model-checkbox-group"
                  >
                    <el-checkbox
                      v-for="m in providerModels"
                      :key="m.modelName"
                      :value="m.modelName"
                      :disabled="isBuiltinSelected"
                      class="model-checkbox"
                    >
                      <span class="model-row">
                        <span class="model-row-name">{{ m.modelName }}</span>
                        <el-tag
                          v-if="m.isDefault === 1"
                          type="warning"
                          size="small"
                          class="model-row-tag"
                        >
                          默认
                        </el-tag>
                        <el-tag
                          v-if="m.enabled !== 1"
                          type="info"
                          size="small"
                          class="model-row-tag"
                        >
                          已禁用
                        </el-tag>
                      </span>
                    </el-checkbox>
                  </el-checkbox-group>
                  <el-empty
                    v-if="!providerModels.length"
                    description="该 Provider 还没有配置模型"
                    :image-size="48"
                  />

                  <div
                    v-if="!isBuiltinSelected"
                    class="custom-model-row"
                  >
                    <el-input
                      v-model="customModelInput"
                      placeholder="输入自定义模型名称，回车添加"
                      class="custom-model-input"
                      @keyup.enter="addCustomModel"
                    />
                    <el-button
                      size="small"
                      @click="addCustomModel"
                    >
                      添加
                    </el-button>
                  </div>

                  <div class="default-model-row">
                    <span class="default-model-label">默认模型</span>
                    <el-select
                      v-if="!isBuiltinSelected"
                      v-model="selectedDefaultModel"
                      placeholder="从已选模型中选择"
                      style="width: 240px"
                    >
                      <el-option
                        v-for="m in checkedModels"
                        :key="m"
                        :label="m"
                        :value="m"
                      />
                    </el-select>
                    <el-tag
                      v-else
                      type="warning"
                      effect="light"
                    >
                      {{ selectedProviderDefaultModel || '-' }}
                    </el-tag>
                  </div>

                  <div class="form-hint">
                    每个 Provider 必须至少配置一个启用模型并指定默认模型；内置供应商的预设模型固定不可修改。
                  </div>
                </div>

                <div class="detail-hint">
                  <el-alert
                    type="warning"
                    :closable="false"
                    show-icon
                  >
                    <template #title>
                      启用后才能在 Agent 注册时被选为默认 provider；禁用仅是管理侧的"软隐藏"，不会删除任何 Agent。
                    </template>
                  </el-alert>
                </div>
              </div>
              <div
                v-else
                class="provider-detail placeholder"
              >
                <el-empty
                  description="左侧选择一个 Provider 查看详情"
                  :image-size="64"
                />
              </div>
            </div>
          </div>

          <!-- 4 额度监控 -->
          <div
            class="section-block"
          >
            <div class="section-header">
              <div class="section-mark">
                <span class="section-mark-num">4</span>
                <h2 class="section-mark-title">
                  额度监控
                </h2>
              </div>
            </div>
            <el-form-item label="显示额度浮球">
              <div class="switch-field">
                <el-switch v-model="form.quotaWidgetEnabled" />
                <span
                  class="switch-state"
                  :class="form.quotaWidgetEnabled ? 'on' : 'off'"
                >{{ form.quotaWidgetEnabled ? '已开启' : '已关闭' }}</span>
              </div>
              <div class="form-hint">
                关闭后右下角余额浮球不渲染，也不发起任何余额查询请求。
              </div>
            </el-form-item>
            <el-form-item label="自动刷新">
              <div class="switch-field">
                <el-switch v-model="form.quotaAutoRefresh" />
                <span
                  class="switch-state"
                  :class="form.quotaAutoRefresh ? 'on' : 'off'"
                >{{ form.quotaAutoRefresh ? '自动刷新' : '仅手动刷新' }}</span>
                <template v-if="form.quotaAutoRefresh">
                  <span class="refresh-interval-label">间隔</span>
                  <el-input-number
                    v-model="form.quotaRefreshMinutes"
                    :min="1"
                    :max="60"
                    :step="1"
                    :precision="0"
                    controls-position="right"
                    class="refresh-interval-input"
                  />
                  <span class="refresh-interval-unit">分钟</span>
                </template>
              </div>
              <div class="form-hint">
                余额查询走供应商的余额接口，不消耗 LLM Token，每次刷新仅产生一次网络请求。
                选「仅手动刷新」时不会自动查询，只在点击浮球「刷新」按钮时获取。
              </div>
            </el-form-item>
            <el-form-item label="MiniMax 管理 Key">
              <div class="switch-field">
                <span v-if="minimaxAdminKeyConfigured">{{ minimaxAdminKeyMasked }}</span>
                <span
                  v-else
                  class="key-missing"
                >未配置</span>
                <el-button
                  size="small"
                  plain
                  @click="openMinimaxAdminKeyDialog"
                >
                  {{ minimaxAdminKeyConfigured ? '更新 Key' : '配置 Key' }}
                </el-button>
              </div>
              <div class="form-hint">
                普通按量付费 API Key（<code>sk-api-</code> 开头）会自动查询账户余额，无需在此配置。
                本项仅在需要走 MiniMax Admin API（Admin API Key，与推理 Key 分开）时填写；未配置且 Key 不是 sk-api- 时按 Token Plan 套餐百分比展示。
              </div>
            </el-form-item>
          </div>

          <!-- 5 通知配置 -->
          <div
            class="section-block"
          >
            <div class="section-header">
              <div class="section-mark">
                <span class="section-mark-num">5</span>
                <h2 class="section-mark-title">
                  通知配置
                </h2>
              </div>
            </div>
            <el-form-item label="通知方式">
              <div class="switch-field">
                <!--
                  独立 checkbox（非 el-checkbox-group）：modelValue 须为布尔/字符串/数字，
                  不能直接绑定数组（会触发 EP 的 Invalid prop 告警且勾选态不可靠）；
                  此处为只读展示，故用 notifyChannels 派生布尔值，并去掉已废弃的 label 属性。
                -->
                <el-checkbox
                  :model-value="form.notifyChannels.includes('web')"
                  disabled
                  class="notify-checkbox"
                >
                  <span class="notify-label">
                    <el-icon><BellFilled /></el-icon>
                    站内通知
                  </span>
                </el-checkbox>
              </div>
              <div class="form-hint">
                系统消息推送。当前仅支持站内通知，其他通道（邮件、IM）后续接入。
              </div>
            </el-form-item>
            <el-form-item label="站内消息">
              <div class="switch-field">
                <el-switch v-model="form.notificationEnabled" />
                <span
                  class="switch-state"
                  :class="form.notificationEnabled ? 'on' : 'off'"
                >{{ form.notificationEnabled ? '已开启' : '已关闭' }}</span>
              </div>
              <div class="form-hint">
                开启后工作台显示消息铃铛，业务事件（拆解就绪 / 产出提交 / 死信等）自动产生站内提醒。
                关闭即停发并隐藏：不再产生新消息，铃铛与抽屉不渲染（默认关闭）。
              </div>
            </el-form-item>
            <el-form-item label="置顶公告">
              <div class="switch-field">
                <el-switch v-model="form.announcementEnabled" />
                <span
                  class="switch-state"
                  :class="form.announcementEnabled ? 'on' : 'off'"
                >{{ form.announcementEnabled ? '已开启' : '已关闭' }}</span>
              </div>
              <div class="form-hint">
                开启后工作台顶部展示置顶公告条，支持版本已读与折叠记忆。关闭即隐藏公告条（默认关闭）。
              </div>
            </el-form-item>
          </div>
        </div>
      </el-form>

      <!-- 主卡底部保存区：嵌入 settings-sheet，不悬浮 -->
      <footer class="sheet-footer">
        <div class="sheet-footer-actions">
          <el-button
            :disabled="!isDirty"
            @click="handleReset"
          >
            取消
          </el-button>
          <el-button
            type="primary"
            :loading="saving"
            @click="handleSave"
          >
            保存设置
          </el-button>
        </div>
      </footer>
    </el-card>

    <!-- 配置 API Key 对话框 -->
    <el-dialog
      v-model="keyDialogVisible"
      :title="'配置 API Key：' + (keyDialogProvider?.providerName || '')"
      width="480px"
    >
      <el-input
        v-model="newApiKey"
        type="password"
        show-password
        placeholder="输入新 API Key（将覆盖旧 Key，实时生效无需重启）"
      />
      <template #footer>
        <el-button @click="keyDialogVisible = false">
          取消
        </el-button>
        <el-button
          type="primary"
          @click="handleSaveKey"
        >
          保存
        </el-button>
      </template>
    </el-dialog>

    <!-- 配置博查 API Key 对话框（与 LLM Provider「配置 Key」同口径：弹窗内保存即生效） -->
    <el-dialog
      v-model="webSearchKeyDialogVisible"
      title="配置博查 API Key"
      width="480px"
    >
      <el-input
        v-model="newWebSearchKey"
        type="password"
        show-password
        placeholder="输入博查 API Key（加密存储，保存后立即生效）"
        @keyup.enter="handleSaveWebSearchKey"
      />
      <div class="form-hint">
        保存后自动做一次最小搜索验证；留空保存则清除 Key（清除后联网搜索不可用）。
      </div>
      <template #footer>
        <el-button @click="webSearchKeyDialogVisible = false">
          取消
        </el-button>
        <el-button
          type="primary"
          :loading="webSearchKeySaving"
          @click="handleSaveWebSearchKey"
        >
          保存
        </el-button>
      </template>
    </el-dialog>

    <!-- MiniMax Admin API Key 对话框（按量付费余额查询专用，与推理 Key 分开、加密存储） -->
    <el-dialog
      v-model="minimaxAdminKeyDialogVisible"
      title="配置 MiniMax Admin API Key"
      width="480px"
    >
      <el-input
        v-model="newMinimaxAdminKey"
        type="password"
        show-password
        placeholder="粘贴 MiniMax Admin API Key（sk-…，保存后立即生效）"
        @keyup.enter="handleSaveMinimaxAdminKey"
      />
      <div class="form-hint">
        仅用于查询按量付费账户余额（Admin API），不能用于模型推理；加密存储。
        留空保存则清除（回退 Token Plan / M Plan 百分比）。
      </div>
      <template #footer>
        <el-button @click="minimaxAdminKeyDialogVisible = false">
          取消
        </el-button>
        <el-button
          type="primary"
          :loading="minimaxAdminKeySaving"
          @click="handleSaveMinimaxAdminKey"
        >
          保存
        </el-button>
      </template>
    </el-dialog>

    <!-- 添加 / 编辑 Provider 对话框 -->
    <el-dialog
      v-model="formDialogVisible"
      :title="formDialogMode === 'create' ? '添加 LLM 供应商' : '编辑 LLM 供应商'"
      width="560px"
    >
      <el-form
        ref="formDialogRef"
        :model="formDraft"
        :rules="formRules"
        label-width="110px"
      >
        <el-form-item
          label="Provider Code"
          prop="providerCode"
        >
          <el-input
            v-model="formDraft.providerCode"
            placeholder="小写字母数字中划线，如 my-openai"
            :disabled="formDialogMode === 'edit'"
          />
          <div class="form-hint">
            唯一标识，创建后不可修改（内置 Provider 不可改）
          </div>
        </el-form-item>
        <el-form-item
          label="显示名称"
          prop="providerName"
        >
          <el-input
            v-model="formDraft.providerName"
            placeholder="如 我的 OpenAI"
          />
        </el-form-item>
        <el-form-item
          label="协议类型"
          prop="protocolType"
        >
          <el-select
            v-model="formDraft.protocolType"
            style="width: 100%"
          >
            <el-option
              v-for="opt in PROTOCOL_OPTIONS"
              :key="opt.value"
              :label="opt.label"
              :value="opt.value"
            />
          </el-select>
        </el-form-item>
        <el-form-item
          label="Base URL"
          prop="baseUrl"
        >
          <el-input
            v-model="formDraft.baseUrl"
            placeholder="如 https://api.openai.com/v1"
          />
        </el-form-item>
        <el-form-item
          v-if="formDialogMode === 'create'"
          label="API Key"
        >
          <el-input
            v-model="formDraft.apiKey"
            type="password"
            show-password
            placeholder="新增时可一并填写；也可稍后单独配置"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="formDialogVisible = false">
          取消
        </el-button>
        <el-button
          type="primary"
          @click="handleSubmitForm"
        >
          保存
        </el-button>
      </template>
    </el-dialog>

    <!-- 添加模型（LP-7）：选供应商九宫格 → 单页填 API Key + 模型多选勾选导入 -->
    <ProviderPickerDialog
      v-model="pickerVisible"
      :configured-codes="configuredProviderCodes"
      @pick="handlePickProvider"
    />
    <AddModelFormDialog
      v-model="addModelVisible"
      :providers="providers"
      :initial="addModelInitial"
      @added="handleModelAdded"
    />
    <!-- `M-8` Key 主备管理（列表 / 手动切换 / 停用 / 删除） -->
    <ProviderApiKeysDialog
      v-model="apiKeysDialogVisible"
      :provider="apiKeysDialogProvider"
      @changed="handleApiKeysChanged"
    />
  </div>
</template>

<script setup lang="ts">
import { reactive, ref, onMounted, computed, watch } from 'vue'
import { ElMessage, ElMessageBox, FormInstance, FormRules } from 'element-plus'
import {
  Plus,
  CircleCheckFilled,
  CircleCloseFilled,
  Setting,
  RefreshLeft,
  CircleCheck,
  MagicStick,
  Cpu,
  BellFilled,
  ArrowRight
} from '@element-plus/icons-vue'
import {
  settingsApi,
  LlmProviderResponse,
  LlmProviderModelResponse,
  CreateLlmProviderRequest,
  ProtocolType,
  PROTOCOL_OPTIONS,
  BILLING_TYPE_OPTIONS
} from '@/api/settings'
import { quotaApi } from '@/api/quota'
import ProviderPickerDialog from './settings/ProviderPickerDialog.vue'
import AddModelFormDialog from './settings/AddModelFormDialog.vue'
import ProviderApiKeysDialog from './settings/ProviderApiKeysDialog.vue'
import type { PickerEntry } from './settings/providerCatalog'
import type { LongId } from '@/types'
import { useNotificationStore } from '@/stores/notification'

const formRef = ref()
// MSG-5/6：保存开关后重评铃铛 / 公告条闸门
const notifStore = useNotificationStore()
/** 「仅手动刷新」时输入框的占位分钟数（切回自动刷新时的默认值）。 */
const DEFAULT_REFRESH_MINUTES = 5
const form = reactive({
  externalUrl: '',
  qualityGateEnabled: false,
  notifyChannels: ['web'] as string[],
  quotaWidgetEnabled: true,
  quotaAutoRefresh: true,
  quotaRefreshMinutes: 1,
  // MSG-5/6 平台开关：默认 OFF（键缺省即关闭，停发 + 隐藏）
  notificationEnabled: false,
  announcementEnabled: false
})

// 博查 Key 只读回显（与 LLM Provider 区块同形：前 4 + … + 后 4）；编辑走「配置 Key」弹窗，不参与整页表单脏状态。
const webSearchKeyConfigured = ref(false)
const webSearchMasked = ref('')
const webSearchKeyDialogVisible = ref(false)
const newWebSearchKey = ref('')
const webSearchKeySaving = ref(false)

// MiniMax Admin API Key（按量付费余额查询专用；与推理 Key 分开，只读回显脱敏值）
const minimaxAdminKeyConfigured = ref(false)
const minimaxAdminKeyMasked = ref('')
const minimaxAdminKeyDialogVisible = ref(false)
const newMinimaxAdminKey = ref('')
const minimaxAdminKeySaving = ref(false)

/** 未保存变更指示：加载快照与当前表单值比对（保存成功后同步快照）。 */
const loadedExternalUrl = ref('')
const loadedQualityGate = ref(false)
const loadedQuotaWidgetEnabled = ref(true)
const loadedQuotaAutoRefresh = ref(true)
const loadedQuotaRefreshMinutes = ref(1)
const loadedNotificationEnabled = ref(false)
const loadedAnnouncementEnabled = ref(false)
const saving = ref(false)

const isDirty = computed(() =>
  form.externalUrl !== loadedExternalUrl.value
  || form.qualityGateEnabled !== loadedQualityGate.value
  || form.quotaWidgetEnabled !== loadedQuotaWidgetEnabled.value
  || form.quotaAutoRefresh !== loadedQuotaAutoRefresh.value
  || (form.quotaAutoRefresh && form.quotaRefreshMinutes !== loadedQuotaRefreshMinutes.value)
  || form.notificationEnabled !== loadedNotificationEnabled.value
  || form.announcementEnabled !== loadedAnnouncementEnabled.value
)

const providers = ref<LlmProviderResponse[]>([])
const providersLoading = ref(false)
const selectedId = ref<LongId | null>(null)

/** 已配置 API Key 的厂商（列表主展示区）。 */
const configuredProviders = computed(() => providers.value.filter(p => p.apiKeyConfigured))
// 九宫格置灰依据：已配置 Key 的厂商 code（防二次配置，覆盖走详情页「配置 Key」）
const configuredProviderCodes = computed(() => configuredProviders.value.map(p => p.providerCode))
/** 未配置 API Key 的厂商（默认折叠，保留选中/配 Key 入口避免死锁）。 */
const unconfiguredProviders = computed(() => providers.value.filter(p => !p.apiKeyConfigured))
const showUnconfigured = ref(false)
/** 键盘漫游的可见序：已配置组在前，展开时未配置组随后（与 DOM 渲染顺序一致）。 */
const visibleProviders = computed(() =>
  showUnconfigured.value
    ? [...configuredProviders.value, ...unconfiguredProviders.value]
    : configuredProviders.value
)

const selectedProvider = computed<LlmProviderResponse | null>(
  () => providers.value.find(p => p.id === selectedId.value) || null
)

// ---- 模型配置（V49）----
const providerModels = ref<LlmProviderModelResponse[]>([])
const checkedModels = ref<string[]>([])
const selectedDefaultModel = ref('')
const customModelInput = ref('')
const modelSaving = ref(false)

/** 内置 Provider 的预设模型固定不可修改。 */
const isBuiltinSelected = computed(() => selectedProvider.value?.builtin === 1)

/** 模型配置区的默认模型（以 llm_provider_model 表为准）。 */
const selectedProviderDefaultModel = computed(
  () => providerModels.value.find(m => m.isDefault === 1)?.modelName || ''
)

watch(selectedProvider, () => {
  loadModels()
})

const keyDialogVisible = ref(false)
const keyDialogProvider = ref<LlmProviderResponse | null>(null)
/** `M-8`：Key 主备管理弹窗（列表 / 手动切换 / 停用 / 删除）。 */
const apiKeysDialogVisible = ref(false)
const apiKeysDialogProvider = ref<LlmProviderResponse | null>(null)
const newApiKey = ref('')

const formDialogVisible = ref(false)
const formDialogMode = ref<'create' | 'edit'>('create')
const formDialogRef = ref<FormInstance>()
const formDraft = reactive<CreateLlmProviderRequest & { apiKey?: string }>({
  providerCode: '',
  providerName: '',
  protocolType: 'OPENAI_COMPATIBLE' as ProtocolType,
  baseUrl: '',
  apiKey: ''
})

const formRules: FormRules = {
  providerCode: [
    { required: true, message: '请输入 Provider Code', trigger: 'blur' },
    { pattern: /^[a-z0-9][a-z0-9-]{1,63}$/, message: '全小写字母数字中划线，长度 2-64', trigger: 'blur' }
  ],
  providerName: [{ required: true, message: '请输入显示名称', trigger: 'blur' }],
  protocolType: [{ required: true, message: '请选择协议类型', trigger: 'change' }],
  baseUrl: [{ required: true, message: '请输入 Base URL', trigger: 'blur' }]
}

function protocolLabel(type: ProtocolType): string {
  return PROTOCOL_OPTIONS.find(o => o.value === type)?.label || type
}

/** 计费类型展示标签：无值兜底按量付费（与后端 toResponse 口径一致）。 */
function billingLabel(type?: string): string {
  const value = type && !/^\s*$/.test(type) ? type : 'API_KEY'
  return BILLING_TYPE_OPTIONS.find(o => o.value === value)?.label?.replace(/（敬请期待）$/, '') || value
}

// ---- 添加模型三步式弹窗（LP-7）：九宫格选供应商 → 填 Key → 发现勾选导模型 ----
const pickerVisible = ref(false)
const addModelVisible = ref(false)
const addModelInitial = ref<PickerEntry | null>(null)
const verifyingKeyId = ref<LongId | null>(null)
// 博查 Key 手动验证 loading（与供应商验证同源：按钮转圈 + 过程消息提示）
const verifyingWebSearchKey = ref(false)

function openPickerDialog() {
  pickerVisible.value = true
}

/** 第一步选中供应商（九宫格项或自定义模型卡片）→ 进入第二步填 Key 表单。 */
function handlePickProvider(entry: PickerEntry) {
  addModelInitial.value = entry
  addModelVisible.value = true
}

/** 第二步保存完成：刷新列表并定位到新/更新的 Provider。 */
async function handleModelAdded(providerId: LongId) {
  await loadProviders()
  selectedId.value = providerId
}

/** Provider Key 连通性验证（详情页「验证 Key」与保存后自动验证共用）。 */
async function verifyProviderKey(providerId: LongId) {
  verifyingKeyId.value = providerId
  const loading = ElMessage({ message: '正在验证 API Key（最小请求探测）…', type: 'info', duration: 0 })
  try {
    const res = await settingsApi.verifyLlmProviderApiKey(providerId)
    if (res.success) {
      ElMessage.success(res.message)
    } else {
      ElMessage({ message: res.message, type: 'error', duration: 8000 })
    }
  } catch {
    ElMessage.error('验证请求失败')
  } finally {
    loading.close()
    verifyingKeyId.value = null
  }
}

/** 博查 Key 验证（保存设置后自动调用 / 详情页「验证 Key」按钮手动触发；供应商不支持时降级为提示）。 */
async function verifyWebSearchKey(manual = false) {
  verifyingWebSearchKey.value = manual
  const loading = manual
    ? ElMessage({ message: '正在验证博查 API Key（最小搜索请求探测）…', type: 'info', duration: 0 })
    : null
  try {
    const res = await settingsApi.verifyWebSearchApiKey()
    if (res.supported === false) {
      ElMessage.info(res.message)
    } else if (res.success) {
      ElMessage.success(res.message)
    } else {
      ElMessage({ message: res.message, type: 'error', duration: 8000 })
    }
  } catch {
    ElMessage.error('博查 Key 验证请求失败')
  } finally {
    loading?.close()
    verifyingWebSearchKey.value = false
  }
}

/**
 * 博查 Key 状态（脱敏回显）：与 LLM Provider 区块同口径（前 4 + … + 后 4，置灰只读）。
 * 取数走专用端点——config 批量 GET 对 `.api-key` 后缀统一回 ********。
 *
 * @param configMasked 配置批量 GET 里的该键值（旧后端无专用端点时的回退展示）
 */
async function loadWebSearchKeyState(configMasked?: string) {
  try {
    const state = await settingsApi.getWebSearchApiKeyState()
    webSearchKeyConfigured.value = !!state?.configured
    webSearchMasked.value = state?.masked || ''
  } catch {
    // 滚动升级窗口（旧后端 + 新前端）：回退到 ******** 掩码；「验证 Key」仍可手动给出真实结论
    webSearchKeyConfigured.value = !!configMasked
    webSearchMasked.value = configMasked || ''
  }
}

/** MiniMax Admin API Key 状态（脱敏回显）；失败按未配置处理，不阻断设置页加载。 */
async function loadMinimaxAdminKeyState() {
  try {
    const state = await quotaApi.minimaxAdminKeyState()
    minimaxAdminKeyConfigured.value = !!state?.configured
    minimaxAdminKeyMasked.value = state?.masked || ''
  } catch {
    minimaxAdminKeyConfigured.value = false
    minimaxAdminKeyMasked.value = ''
  }
}

function openMinimaxAdminKeyDialog() {
  newMinimaxAdminKey.value = ''
  minimaxAdminKeyDialogVisible.value = true
}

/** 保存 / 清除 MiniMax Admin API Key；留空且有配置时二次确认清除。 */
async function handleSaveMinimaxAdminKey() {
  if (minimaxAdminKeySaving.value) return
  const value = newMinimaxAdminKey.value.trim()
  if (!value) {
    if (!minimaxAdminKeyConfigured.value) {
      minimaxAdminKeyDialogVisible.value = false
      return
    }
    try {
      await ElMessageBox.confirm(
        '留空保存将清除 MiniMax Admin API Key，清除后按量付费余额不可查（回退 Token Plan 百分比）。确认清除？',
        '清除 MiniMax Admin API Key',
        { confirmButtonText: '清除', cancelButtonText: '取消', type: 'warning' }
      )
    } catch {
      return
    }
  }
  minimaxAdminKeySaving.value = true
  try {
    await quotaApi.saveMinimaxAdminKey(value)
    minimaxAdminKeyDialogVisible.value = false
    newMinimaxAdminKey.value = ''
    await loadMinimaxAdminKeyState()
    ElMessage.success(value ? 'MiniMax Admin API Key 已保存（加密存储），立即生效' : 'MiniMax Admin API Key 已清除')
  } catch {
    // 失败由拦截器统一弹后端 msg
  } finally {
    minimaxAdminKeySaving.value = false
  }
}

function openWebSearchKeyDialog() {
  newWebSearchKey.value = ''
  webSearchKeyDialogVisible.value = true
}

/**
 * 弹窗保存博查 Key：保存即生效，随后自动做一次最小搜索验证（与 LLM Provider 保存 Key 后自动验证同口径）。
 * 留空保存视为清除，已配置时二次确认。
 */
async function handleSaveWebSearchKey() {
  if (webSearchKeySaving.value) return
  const value = newWebSearchKey.value.trim()
  if (!value) {
    if (!webSearchKeyConfigured.value) {
      webSearchKeyDialogVisible.value = false
      return
    }
    try {
      await ElMessageBox.confirm(
        '留空保存将清除博查 API Key，清除后联网搜索不可用。确认清除？',
        '清除博查 API Key',
        { confirmButtonText: '清除', cancelButtonText: '取消', type: 'warning' }
      )
    } catch {
      return
    }
  }
  webSearchKeySaving.value = true
  try {
    await settingsApi.saveWebSearchApiKey(value)
    webSearchKeyDialogVisible.value = false
    newWebSearchKey.value = ''
    // 旧后端（无状态端点）回退值与 config 批量 GET 的掩码同形，避免保存后误显示「未配置」
    await loadWebSearchKeyState(value ? '********' : '')
    if (value) {
      ElMessage.success('博查 API Key 已生效，无需重启')
      await verifyWebSearchKey()
    } else {
      ElMessage.success('博查 API Key 已清除')
    }
  } catch {
    // PUT 保存已移出白名单静默范围：失败由拦截器统一弹后端 msg，此处不重复弹
  } finally {
    webSearchKeySaving.value = false
  }
}

/**
 * 质量门控开关确认：§6.151 起默认开启，开启方向是恢复默认（仍二次确认防误点）；
 * 关闭为收敛动作直接放行。before-change 返回 false 时开关保持原值，不污染表单脏状态。
 */
function beforeQualityGateChange(): Promise<boolean> {
  if (!form.qualityGateEnabled) {
    return ElMessageBox.confirm(
      '开启后将开放质量看板及画像重算、自动派发等管理侧入口（默认开启状态）。确认开启？',
      '开启质量门控',
      { confirmButtonText: '开启', cancelButtonText: '取消', type: 'warning' }
    ).then(() => true).catch(() => false)
  }
  return Promise.resolve(true)
}

/**
 * 卸载未保存改动：把基础配置字段恢复到加载快照。
 * 博查 Key 走「配置 Key」弹窗独立保存，LLM Provider / 模型变更属独立保存路径，均不参与此处的"未保存"语义。
 */
function handleReset() {
  if (!isDirty.value) return
  form.externalUrl = loadedExternalUrl.value
  form.qualityGateEnabled = loadedQualityGate.value
  form.quotaWidgetEnabled = loadedQuotaWidgetEnabled.value
  form.quotaAutoRefresh = loadedQuotaAutoRefresh.value
  form.quotaRefreshMinutes = loadedQuotaRefreshMinutes.value
  form.notificationEnabled = loadedNotificationEnabled.value
  form.announcementEnabled = loadedAnnouncementEnabled.value
  ElMessage.success('已重置为上次保存的版本')
}

/** 供应商列表键盘漫游：Enter/空格选中，↑↓ 在同级 option 间移动焦点。 */
function onProviderKeydown(e: KeyboardEvent, idx: number) {
  if (e.key === 'Enter' || e.key === ' ') {
    e.preventDefault()
    selectedId.value = visibleProviders.value[idx]?.id ?? null
    return
  }
  if (e.key !== 'ArrowDown' && e.key !== 'ArrowUp') return
  e.preventDefault()
  const items = (e.currentTarget as HTMLElement)
    .closest('.provider-list')
    ?.querySelectorAll<HTMLElement>('.provider-item')
  if (!items || items.length === 0) return
  const next = e.key === 'ArrowDown'
    ? Math.min(idx + 1, items.length - 1)
    : Math.max(idx - 1, 0)
  items[next]?.focus()
}

/** 通用复制到剪贴板，回退到旧 execCommand 兼容 HTTPS 外的环境。 */
async function copyText(text: string) {
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text)
    } else {
      const ta = document.createElement('textarea')
      ta.value = text
      ta.style.position = 'fixed'
      ta.style.opacity = '0'
      document.body.appendChild(ta)
      ta.select()
      document.execCommand('copy')
      document.body.removeChild(ta)
    }
    ElMessage.success('已复制到剪贴板')
  } catch {
    ElMessage.error('复制失败，请手动复制')
  }
}

/** 开关值判定：与后端 SysConfigServiceImpl 同口径（'1' 或 'true' 视为开启，缺省 OFF）。 */
function isSwitchOn(val: string | undefined | null): boolean {
  return val === '1' || String(val).toLowerCase() === 'true'
}

async function load() {
  try {
    const config = await settingsApi.getConfig()
    if (config) {
      form.externalUrl = config['helloai.base-url'] || ''
      form.qualityGateEnabled = config['admin.quality.enabled'] === 'true'
      loadedExternalUrl.value = form.externalUrl
      loadedQualityGate.value = form.qualityGateEnabled

      // 额度浮球：0=仅手动刷新；60~3600=自动刷新间隔（后端读取时同样归一化，空值回退 60s）
      const rawIntervalValue = config['quota.refresh.interval-seconds']
      const rawInterval = rawIntervalValue == null || rawIntervalValue === ''
        ? 60
        : Number(rawIntervalValue)
      const intervalSeconds = Number.isFinite(rawInterval) ? rawInterval : 60
      form.quotaWidgetEnabled = config['quota.widget.enabled'] !== '0'
      form.quotaAutoRefresh = intervalSeconds > 0
      form.quotaRefreshMinutes = intervalSeconds > 0
        ? Math.min(60, Math.max(1, Math.round(intervalSeconds / 60)))
        : DEFAULT_REFRESH_MINUTES
      loadedQuotaWidgetEnabled.value = form.quotaWidgetEnabled
      loadedQuotaAutoRefresh.value = form.quotaAutoRefresh
      loadedQuotaRefreshMinutes.value = form.quotaRefreshMinutes

      // MSG-5/6 平台开关：与后端 isNotificationEnabled/isAnnouncementEnabled 同口径（'1' 或 'true' 开启，缺省 OFF）。
      // 只认 '1' 会让库里手写 'true' 的开关「后端已生效、设置页显示已关闭」，再保存一次即被静默关掉。
      form.notificationEnabled = isSwitchOn(config['notification.enabled'])
      form.announcementEnabled = isSwitchOn(config['announcement.enabled'])
      loadedNotificationEnabled.value = form.notificationEnabled
      loadedAnnouncementEnabled.value = form.announcementEnabled
    }
    // 博查 Key 状态单列取自脱敏端点（config 批量 GET 对该键只回 ********，无法展示前后缀）
    await loadWebSearchKeyState(config?.['web-search.bocha.api-key'])
    await loadMinimaxAdminKeyState()
  } catch {
    ElMessage.error('加载配置失败')
  }
}

async function loadProviders() {
  providersLoading.value = true
  try {
    providers.value = (await settingsApi.listLlmProviders()) || []
    if (!selectedId.value && providers.value.length > 0) {
      // 默认选第一个启用的 provider
      const firstEnabled = providers.value.find(p => p.enabled === 1)
      selectedId.value = (firstEnabled || providers.value[0]).id
    } else if (selectedId.value && !providers.value.find(p => p.id === selectedId.value)) {
      selectedId.value = providers.value.length > 0 ? providers.value[0].id : null
    }
  } catch {
    providers.value = []
    ElMessage.error('加载 LLM Provider 列表失败')
  } finally {
    providersLoading.value = false
  }
}

/** 加载当前选中 Provider 的模型列表（启用模型默认勾选）。 */
async function loadModels() {
  if (!selectedId.value) {
    providerModels.value = []
    checkedModels.value = []
    selectedDefaultModel.value = ''
    return
  }
  try {
    const list = (await settingsApi.listProviderModels(selectedId.value)) || []
    providerModels.value = list
    checkedModels.value = list.filter(m => m.enabled === 1).map(m => m.modelName)
    selectedDefaultModel.value = list.find(m => m.isDefault === 1)?.modelName || ''
  } catch {
    providerModels.value = []
    checkedModels.value = []
    selectedDefaultModel.value = ''
    ElMessage.error('加载模型列表失败')
  }
}

function selectAllModels() {
  checkedModels.value = providerModels.value.map(m => m.modelName)
}

/** 添加自定义模型（仅自定义 Provider；回车或点击添加）。 */
function addCustomModel() {
  const name = customModelInput.value?.trim()
  if (!name) return
  if (providerModels.value.some(m => m.modelName === name)) {
    ElMessage.warning('模型已存在')
    customModelInput.value = ''
    return
  }
  providerModels.value.push({
    id: 0,
    modelName: name,
    isDefault: 0,
    enabled: 1,
    sortOrder: 100
  })
  checkedModels.value = [...checkedModels.value, name]
  customModelInput.value = ''
}

async function handleSaveModels() {
  if (!selectedId.value) return
  if (!checkedModels.value.length) {
    ElMessage.warning('请至少选择一个可用模型')
    return
  }
  if (!selectedDefaultModel.value || !checkedModels.value.includes(selectedDefaultModel.value)) {
    ElMessage.warning('默认模型必须在已选模型列表中')
    return
  }
  modelSaving.value = true
  try {
    await settingsApi.saveAllProviderModels(selectedId.value, {
      modelNames: checkedModels.value,
      defaultModel: selectedDefaultModel.value
    })
    ElMessage.success('模型配置已保存')
    await loadModels()
    await loadProviders()
  } catch {
    ElMessage.error('保存失败')
  } finally {
    modelSaving.value = false
  }
}

async function handleSave() {
  saving.value = true
  try {
    await settingsApi.batchUpdateConfig({
      'helloai.base-url': form.externalUrl,
      'admin.quality.enabled': form.qualityGateEnabled ? 'true' : 'false',
      'quota.widget.enabled': form.quotaWidgetEnabled ? '1' : '0',
      'quota.refresh.interval-seconds': String(form.quotaAutoRefresh ? form.quotaRefreshMinutes * 60 : 0),
      'notification.enabled': form.notificationEnabled ? '1' : '0',
      'announcement.enabled': form.announcementEnabled ? '1' : '0'
    })
    // 博查 Key 走「配置 Key」弹窗的专用加密端点，不参与整页保存。
    loadedExternalUrl.value = form.externalUrl
    loadedQualityGate.value = form.qualityGateEnabled
    loadedQuotaWidgetEnabled.value = form.quotaWidgetEnabled
    loadedQuotaAutoRefresh.value = form.quotaAutoRefresh
    loadedQuotaRefreshMinutes.value = form.quotaRefreshMinutes
    loadedNotificationEnabled.value = form.notificationEnabled
    loadedAnnouncementEnabled.value = form.announcementEnabled
    // 开关变更后立即重评铃铛闸门（开启即建连拉未读，关闭即停发隐藏），无需刷新页面
    await notifStore.reload()
    ElMessage.success('保存成功')
  } catch {
    ElMessage.error('保存失败')
  } finally {
    saving.value = false
  }
}

function openKeyDialog(row: LlmProviderResponse) {
  keyDialogProvider.value = row
  newApiKey.value = ''
  keyDialogVisible.value = true
}

/** `M-8`：打开 Key 主备管理弹窗（列表 / 手动切换 / 停用 / 删除）。 */
function openApiKeysDialog(row: LlmProviderResponse) {
  apiKeysDialogProvider.value = row
  apiKeysDialogVisible.value = true
}

/** Key 变过 ⇒ 刷新 Provider 列表（脱敏值 / 是否已配置可能都变了）。 */
async function handleApiKeysChanged() {
  await loadProviders()
}

async function handleSaveKey() {
  if (!newApiKey.value || !newApiKey.value.trim()) {
    ElMessage.warning('请输入 API Key')
    return
  }
  if (!keyDialogProvider.value) return
  const providerId = keyDialogProvider.value.id
  try {
    // 后端 /api/admin/llm-providers/{id}/api-key 接收纯字符串，request.ts 默认按 JSON 提交会多包一层引号；
    // 这里用 settingsApi 中显式声明 Content-Type: text/plain 的版本。
    await settingsApi.saveLlmProviderApiKey(providerId, newApiKey.value.trim())
    // `G-064` 单行覆盖：重复保存同一把也是成功（覆盖为同值）
    ElMessage.success('API Key 已生效，无需重启')
    keyDialogVisible.value = false
    await loadProviders()
    // 保存后自动验证连通性（最小请求探测）
    await verifyProviderKey(providerId)
  } catch {
    ElMessage.error('保存失败')
  }
}

function openEditDialog(row: LlmProviderResponse) {
  formDialogMode.value = 'edit'
  formDraft.providerCode = row.providerCode
  formDraft.providerName = row.providerName
  formDraft.protocolType = row.protocolType
  formDraft.baseUrl = row.baseUrl || ''
  formDraft.apiKey = ''
  formDialogVisible.value = true
  formDialogRef.value?.clearValidate()
}

async function handleSubmitForm() {
  if (!formDialogRef.value) return
  try {
    await formDialogRef.value.validate()
  } catch {
    return
  }
  try {
    if (formDialogMode.value === 'create') {
      const payload: CreateLlmProviderRequest = {
        providerCode: formDraft.providerCode.trim(),
        providerName: formDraft.providerName.trim(),
        protocolType: formDraft.protocolType,
        baseUrl: formDraft.baseUrl.trim(),
        enabled: 1
      }
      const created = await settingsApi.createLlmProvider(payload)
      if (formDraft.apiKey && formDraft.apiKey.trim()) {
        await settingsApi.saveLlmProviderApiKey(created.id, formDraft.apiKey.trim())
      }
      // 自动选中新 Provider，便于直接配置模型
      selectedId.value = created.id
      ElMessage.success('供应商已添加')
    } else {
      // 编辑：定位当前选中 id
      const id = selectedId.value
      if (!id) return
      await settingsApi.updateLlmProvider(id, {
        providerName: formDraft.providerName.trim(),
        protocolType: formDraft.protocolType,
        baseUrl: formDraft.baseUrl.trim()
      })
      ElMessage.success('已更新')
    }
    formDialogVisible.value = false
    await loadProviders()
  } catch {
    ElMessage.error('保存失败')
  }
}

async function handleToggle(row: LlmProviderResponse) {
  try {
    await settingsApi.toggleLlmProvider(row.id)
    ElMessage.success(row.enabled === 1 ? '已禁用' : '已启用')
    await loadProviders()
  } catch {
    ElMessage.error('操作失败')
  }
}

async function handleDelete(row: LlmProviderResponse) {
  try {
    await ElMessageBox.confirm(
      `确认删除自定义供应商 "${row.providerName}"（code=${row.providerCode}）？该操作不可恢复。`,
      '删除确认',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    await settingsApi.deleteLlmProvider(row.id)
    ElMessage.success('已删除')
    selectedId.value = providers.value.length > 0 ? providers.value[0].id : null
    await loadProviders()
  } catch {
    ElMessage.error('删除失败')
  }
}

onMounted(() => {
  load()
  loadProviders()
})
</script>

<style scoped>
/* ============================================================
   页面外壳：Hero + Stack + Save Footer
   ============================================================ */
.settings-page {
  max-width: 1200px;
  margin: 0 auto;
}

/* 顶部 Hero ===================================================== */
.page-hero {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 0 0 20px;
}
.page-hero-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 40px;
  height: 40px;
  border-radius: var(--ha-radius-md);
  background: var(--ha-primary-muted);
  color: var(--ha-primary);
  flex-shrink: 0;
}
.page-hero-subtitle {
  margin: 0;
  font-size: 13px;
  color: var(--ha-ink-secondary);
  line-height: 1.5;
}

/* 主包裹卡 settings-sheet ============================================= */
.settings-sheet {
  border: 1px solid var(--ha-border-light);
  border-radius: var(--ha-radius-lg);
  background: var(--ha-surface);
  box-shadow: var(--ha-shadow-sm);
  overflow: hidden;
}
.settings-sheet :deep(.el-card__body) {
  padding: 0;
}
/* 主卡标题区 */
.sheet-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 22px 24px 18px;
  border-bottom: 1px solid var(--ha-border-light);
}
.sheet-header-text {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}
.sheet-title {
  margin: 0;
  font-size: 20px;
  font-weight: 600;
  color: var(--ha-ink);
  letter-spacing: -0.02em;
  text-wrap: balance;
}
.sheet-subtitle {
  margin: 0;
  font-size: 13px;
  color: var(--ha-ink-secondary);
  line-height: 1.5;
}

/* 表单容器：去掉 960px 限制，跟随主卡宽度 */
.settings-form {
  width: 100%;
}
.settings-form :deep(.el-form-item) {
  margin-bottom: 18px;
}
.settings-form :deep(.el-form-item:last-child) {
  margin-bottom: 0;
}
.settings-stack {
  display: flex;
  flex-direction: column;
}

/* 章节区块：主卡内的分隔区块，仅用编号 chip + 细底边区分，不做紫线悬停提示 */
.section-block {
  padding: 22px 24px;
  border-bottom: 1px solid var(--ha-border-light);
}
.section-block:last-child {
  border-bottom: none;
}

/* 章节标题行：编号 + 标题 + 右侧操作区 */
.section-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding-bottom: 14px;
  margin-bottom: 18px;
  border-bottom: 1px solid var(--ha-border-light);
}
.section-mark {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}
.section-mark-num {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 22px;
  height: 22px;
  border-radius: var(--ha-radius-sm);
  background: var(--ha-primary-muted);
  color: var(--ha-primary);
  font-size: 12px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  flex-shrink: 0;
}
.section-mark-title {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
  color: var(--ha-ink);
  letter-spacing: -0.01em;
  text-wrap: balance;
}

/* 表单提示文案 ==================================================== */
.form-hint {
  font-size: 13px;
  color: var(--ha-ink-secondary);
  line-height: 1.55;
  margin-top: 6px;
}
.form-hint code {
  font-family: var(--ha-font-mono);
  background: var(--ha-surface-hover);
  color: var(--ha-ink-secondary);
  padding: 1px 6px;
  border-radius: var(--ha-radius-sm);
  font-size: 12px;
}
.form-hint .hint-link {
  color: var(--ha-primary);
  text-decoration: none;
}
.form-hint .hint-link:hover {
  text-decoration: underline;
}
.form-hint .hint-tag {
  margin-left: 6px;
  vertical-align: middle;
}

/* 开关文字态（亮/暗双主题同色板） ================================ */
.switch-field {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.switch-state {
  font-size: 13px;
  font-weight: 500;
  color: var(--ha-ink-secondary);
}
.switch-state.on {
  color: var(--ha-success-text);
}

/* 额度刷新间隔：开关 + 分钟输入同排 ============================== */
.refresh-interval-label,
.refresh-interval-unit {
  font-size: 13px;
  color: var(--ha-ink-secondary);
}
.refresh-interval-input {
  width: 120px;
}

/* 通知复选框 ===================================================== */
.notify-checkbox {
  pointer-events: none;
}
.notify-checkbox :deep(.el-checkbox__label) {
  color: var(--ha-ink);
}
.notify-label {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

/* 章节标题右侧操作区（联网搜索：配置 Key + 验证 Key 并排） ========= */
.section-actions {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

/* LLM 供应商：左列表 + 右详情 ==================================== */
.provider-layout {
  display: grid;
  grid-template-columns: 280px 1fr;
  gap: 16px;
  min-height: 280px;
}
.provider-list {
  border: 1px solid var(--ha-border-light);
  border-radius: var(--ha-radius-md);
  padding: 8px;
  background: var(--ha-surface-hover);
  max-height: 640px;
  overflow-y: auto;
}
.provider-item {
  padding: 10px 12px;
  border-radius: var(--ha-radius-md);
  cursor: pointer;
  margin-bottom: 4px;
  transition: background var(--ha-duration-fast) var(--ha-ease-out),
              border-color var(--ha-duration-fast) var(--ha-ease-out);
  border: 1px solid transparent;
}
.provider-item:hover {
  background: var(--ha-surface);
  border-color: var(--ha-border-light);
}
/* 键盘漫游焦点环：与按钮 :focus-visible 先例对齐 */
.provider-item:focus-visible {
  outline: 2px solid var(--ha-primary);
  outline-offset: 2px;
}
.provider-item.active {
  background: var(--ha-primary-light);
  border-color: var(--ha-primary-muted);
}
/* 未配置 Key 折叠组：按钮头 + 弱化条目 */
.provider-unconfigured-toggle {
  display: flex;
  align-items: center;
  gap: 6px;
  width: 100%;
  margin: 6px 0 4px;
  padding: 6px 12px;
  border: none;
  background: transparent;
  color: var(--ha-ink-secondary, #8a8f9d);
  font-size: 12px;
  cursor: pointer;
  border-radius: var(--ha-radius-md);
  text-align: left;
}
.provider-unconfigured-toggle:hover {
  background: var(--ha-surface);
}
.provider-unconfigured-toggle .toggle-arrow {
  transition: transform var(--ha-duration-fast) var(--ha-ease-out);
}
.provider-unconfigured-toggle .toggle-arrow.open {
  transform: rotate(90deg);
}
.provider-item.unconfigured {
  opacity: 0.72;
}
.provider-item-name {
  display: flex;
  align-items: center;
  gap: 6px;
  font-weight: 500;
  color: var(--ha-ink);
}
.provider-item-code {
  font-size: 12px;
  color: var(--ha-ink-secondary);
  margin-top: 2px;
  padding-left: 22px;
  font-family: var(--ha-font-mono);
}
.status-dot {
  font-size: 14px;
}
.status-dot.on { color: var(--ha-success); }
.status-dot.off { color: var(--ha-muted); }
.tag-builtin {
  margin-left: auto;
}

.provider-detail {
  border: 1px solid var(--ha-border-light);
  border-radius: var(--ha-radius-md);
  padding: 18px 20px;
  background: var(--ha-surface-elevated);
  box-shadow: var(--ha-shadow-sm);
}
.provider-detail.placeholder {
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--ha-surface-hover);
  box-shadow: none;
}

/* 详情头部：Provider logo + 标题 + 操作区 ========================= */
.detail-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
  margin-bottom: 14px;
  padding-bottom: 14px;
  border-bottom: 1px solid var(--ha-border-light);
}
.detail-title {
  margin: 0;
  font-size: 16px;
  font-weight: 600;
  display: flex;
  align-items: center;
  gap: 8px;
  color: var(--ha-ink);
  text-wrap: balance;
}
.detail-logo {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  border-radius: var(--ha-radius-sm);
  background: var(--ha-primary-muted);
  color: var(--ha-primary);
  flex-shrink: 0;
}
.detail-actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.detail-desc :deep(.el-descriptions__label) {
  width: 100px;
  color: var(--ha-ink-secondary);
  font-weight: 500;
}
.detail-desc :deep(.el-descriptions__content) {
  color: var(--ha-ink);
}
.detail-desc :deep(code) {
  font-family: var(--ha-font-mono);
  font-size: 12px;
  background: var(--ha-surface-hover);
  padding: 1px 6px;
  border-radius: var(--ha-radius-sm);
  color: var(--ha-ink-secondary);
}

.base-url-cell {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  max-width: 100%;
}
.base-url-text {
  font-family: var(--ha-font-mono);
  font-size: 12px;
  word-break: break-all;
  color: var(--ha-ink);
}
.base-url-copy {
  flex-shrink: 0;
}

.detail-hint {
  margin-top: 12px;
}

/* 模型配置区 ====================================================== */
.model-section {
  margin-top: 18px;
  border: 1px solid var(--ha-border-light);
  border-radius: var(--ha-radius-md);
  padding: 14px 16px;
  background: var(--ha-surface-hover);
}
.model-section-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 12px;
}
.model-section-title {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-weight: 600;
  color: var(--ha-ink);
}
.model-section-icon {
  color: var(--ha-primary);
}
.model-section-actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}
.model-checkbox-group {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 8px;
  /* 默认展示 3 个模型项；超过 3 个时自动出现纵向滚动条，避免 .model-section 被无限拉长 */
  max-height: 112px;
  overflow-y: auto;
  padding-right: 4px;
  scrollbar-width: thin;
  scrollbar-color: var(--ha-border-light) transparent;
}
.model-checkbox-group::-webkit-scrollbar {
  width: 6px;
}
.model-checkbox-group::-webkit-scrollbar-thumb {
  background: var(--ha-border-light);
  border-radius: 3px;
}
.model-checkbox-group::-webkit-scrollbar-thumb:hover {
  background: var(--ha-primary-muted);
}
.model-checkbox-group::-webkit-scrollbar-track {
  background: transparent;
}
.model-checkbox {
  width: 100%;
  margin-right: 0 !important;
}
.model-checkbox :deep(.el-checkbox__label) {
  width: 100%;
}
.model-row {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.model-row-name {
  font-family: var(--ha-font-mono);
  font-size: 13px;
}
.model-row-tag {
  flex-shrink: 0;
}
.custom-model-row {
  display: flex;
  gap: 8px;
  margin-top: 12px;
  flex-wrap: wrap;
}
.custom-model-input {
  flex: 1;
  min-width: 200px;
}
.default-model-row {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 14px;
  flex-wrap: wrap;
}
.default-model-label {
  color: var(--ha-ink-secondary);
  font-size: 14px;
  white-space: nowrap;
}
.key-missing {
  color: var(--ha-warning-text);
}
.key-source {
  margin-left: 6px;
}
/* `M-8`「管理 Key」入口（主备列表 / 手动切换） */
.key-manage-btn {
  margin-left: 10px;
}

/* 主卡底部保存区 sheet-footer ========================================== */
.sheet-footer {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 10px;
  padding: 16px 24px;
  border-top: 1px solid var(--ha-border-light);
  background: var(--ha-surface-elevated);
}
.sheet-footer-actions {
  display: inline-flex;
  align-items: center;
  gap: 10px;
}

/* 响应式 =========================================================== */
@media (max-width: 768px) {
  .settings-form :deep(.el-form-item__label) {
    width: auto !important;
    padding-bottom: 4px;
  }
  .provider-layout {
    grid-template-columns: 1fr;
  }
  .detail-actions {
    width: 100%;
  }
  .sheet-header {
    flex-wrap: wrap;
  }
  .section-block {
    padding: 18px 16px;
  }
  .sheet-footer {
    flex-wrap: wrap;
    justify-content: flex-end;
  }
  .sheet-footer-actions {
    width: 100%;
    justify-content: flex-end;
  }
}
</style>
