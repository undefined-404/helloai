<template>
  <!-- ⚠️ append-to-body 不可移除：页面根节点常带 .ha-entrance-up 等入场动画，
       其 animation-fill-mode:both 会让动画结束后长期保留 transform:translateY(0)，
       从而使该节点成为 position:fixed 的包含块 —— 若不传送到 body，
       el-overlay 会被钉在页面顶部而非视口（页面滚动后弹窗跑到屏幕外）。
       与项目内其余 23 个弹窗的既有写法保持一致。 -->
  <el-dialog
    v-model="visible"
    :title="title"
    width="85%"
    top="4vh"
    destroy-on-close
    append-to-body
    @close="handleClose"
  >
    <div
      v-loading="loading"
      class="preview-wrap"
    >
      <!-- SVG / HTML：默认渲染成图 / 页面，可切回源码（其余类型不显示切换） -->
      <div
        v-if="richKind"
        class="preview-toolbar"
      >
        <el-button
          size="small"
          :type="richView === 'render' ? 'primary' : undefined"
          @click="switchRichView('render')"
        >
          渲染预览
        </el-button>
        <el-button
          size="small"
          :type="richView === 'source' ? 'primary' : undefined"
          @click="switchRichView('source')"
        >
          查看源码
        </el-button>
      </div>
      <!-- SVG 用 img 渲染（脚本不执行、不同源）；HTML 才走 iframe -->
      <img
        v-if="showSvgImage"
        :src="blobUrl"
        :alt="attachment?.fileName || 'SVG 预览'"
        class="preview-image"
      >
      <!-- 图片 / PDF — 浏览器原生渲染；HTML 必须 sandbox（allow-scripts 但不带 allow-same-origin） -->
      <iframe
        v-else-if="blobUrl"
        :src="blobUrl"
        :sandbox="richKind === 'html' ? 'allow-scripts' : undefined"
        class="preview-iframe"
      />
      <!-- Markdown — 走项目 MarkdownView，自动继承主题色 -->
      <div
        v-else-if="mode === 'markdown' && textContent"
        class="preview-md"
      >
        <MarkdownView :content="textContent" />
      </div>
      <!-- 纯文本 / 源码 — pre + 等宽字体，深色背景浅色字 -->
      <pre
        v-else-if="mode === 'text' && textContent"
        class="preview-pre"
      >{{ textContent }}</pre>
      <el-empty
        v-else-if="!loading"
        description="暂无预览内容"
      />
    </div>
    <template #footer>
      <el-button @click="handleDownload">
        下载原文件
      </el-button>
      <el-button
        type="primary"
        @click="handleClose"
      >
        关闭
      </el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { ref, watch, computed, onBeforeUnmount } from 'vue'
import { attachmentApi } from '@/api/attachment'
import { saveBlobResponse } from '@/utils/download'
import { previewModeOf, richPreviewKindOf, type PreviewMode } from '@/utils/filePreview'
import MarkdownView from '@/components/MarkdownView.vue'
import type { Attachment } from '@/types'

const props = defineProps<{
  /** v-model 可见性 */
  modelValue: boolean
  /** 当前预览的附件（modelValue=true 时必填） */
  attachment: Attachment | null
}>()

const emit = defineEmits<{
  'update:modelValue': [boolean]
}>()

const visible = computed<boolean>({
  get: () => props.modelValue,
  set: (v) => emit('update:modelValue', v)
})

const loading = ref(false)
const blobUrl = ref('')
const textContent = ref('')
const mode = ref<PreviewMode>('iframe')
/** 富预览类型（svg / html）与「渲染 / 源码」视图；其他类型 richKind=null、走原逻辑。 */
const richKind = computed(() => richPreviewKindOf(props.attachment?.fileName))
const richView = ref<'render' | 'source'>('render')
/** 只让最后一次加载生效：快速切换视图 / 关闭弹窗时丢弃过期响应。 */
let loadSeq = 0

const showSvgImage = computed(() => richKind.value === 'svg'
  && richView.value === 'render' && !!blobUrl.value)

const title = computed<string>(() => props.attachment
  ? `预览：${props.attachment.fileName}`
  : '预览')

// 弹窗打开时按 mode 分流拉取内容；关闭时及时释放 URL 避免内存泄漏
watch(visible, (v) => {
  if (v && props.attachment) {
    richView.value = 'render'
    void loadPreview()
  } else {
    cleanup()
  }
})

function revokeBlobUrl() {
  if (blobUrl.value) {
    URL.revokeObjectURL(blobUrl.value)
    blobUrl.value = ''
  }
}

/** 切换「渲染预览 / 查看源码」：重新走对应通道加载（blob 或 text）。 */
function switchRichView(view: 'render' | 'source') {
  if (richView.value === view) return
  richView.value = view
  void loadPreview()
}

async function loadPreview() {
  if (!props.attachment) return
  const seq = ++loadSeq
  loading.value = true
  revokeBlobUrl()
  textContent.value = ''
  const nextMode = previewModeOf(props.attachment.fileName)
  mode.value = nextMode
  const rich = richKind.value
  const renderRich = !!rich && richView.value === 'render'
  try {
    if (renderRich) {
      // 富预览走后端内联预览的 blob 通道（带鉴权头）；MIME 由文件类型决定。
      const resp = await attachmentApi.previewById(props.attachment.id)
      if (seq !== loadSeq) return
      const mime = rich === 'svg' ? 'image/svg+xml' : 'text/html;charset=UTF-8'
      blobUrl.value = URL.createObjectURL(new Blob([resp.data], { type: mime }))
    } else if (nextMode === 'iframe') {
      const resp = await attachmentApi.previewById(props.attachment.id)
      if (seq !== loadSeq) return
      const mime = (resp.headers['content-type'] as string | undefined) || 'application/octet-stream'
      blobUrl.value = URL.createObjectURL(new Blob([resp.data], { type: mime }))
    } else {
      const resp = await attachmentApi.previewTextById(props.attachment.id)
      if (seq !== loadSeq) return
      textContent.value = resp.data
    }
  } catch {
    // 业务异常（413 / 404 / 500）由 axios 拦截器统一弹错；
    // 关闭弹窗避免遗留空状态
    if (seq === loadSeq) visible.value = false
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

function cleanup() {
  loadSeq += 1
  revokeBlobUrl()
  textContent.value = ''
}

function handleClose() {
  visible.value = false
}

async function handleDownload() {
  if (!props.attachment) return
  try {
    const resp = await attachmentApi.download(props.attachment.id)
    saveBlobResponse(resp, props.attachment.fileName || 'attachment')
  } catch {
    // 拦截器已弹错
  }
}

onBeforeUnmount(cleanup)
</script>

<style scoped>
.preview-wrap {
  min-height: 80vh;
  max-height: 86vh;
  background: var(--ha-surface);
  color: var(--ha-ink);
  border-radius: var(--ha-radius-md);
  overflow: auto;
  display: flex;
  flex-direction: column;
}
.preview-iframe {
  width: 100%;
  height: 80vh;
  border: none;
  background: var(--ha-surface);
}
.preview-toolbar {
  display: flex;
  justify-content: flex-end;
  gap: 6px;
  padding: 10px 16px 0;
  flex-shrink: 0;
}
.preview-image {
  display: block;
  max-width: 100%;
  height: auto;
  margin: 0 auto;
  padding: 12px 16px 20px;
  background: var(--ha-surface);
}
.preview-md {
  flex: 1;
  padding: 20px 28px;
  background: var(--ha-surface);
  overflow: auto;
}
.preview-pre {
  flex: 1;
  margin: 0;
  padding: 20px 24px;
  font-family: var(--ha-font-mono);
  font-size: 13px;
  line-height: 1.6;
  color: var(--ha-ink);
  background: var(--ha-surface);
  white-space: pre-wrap;
  word-break: break-word;
  overflow: auto;
  tab-size: 2;
}
</style>
