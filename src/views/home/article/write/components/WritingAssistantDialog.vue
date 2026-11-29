<script setup lang="ts">
import type { WritingAssistant } from '../logic/useWritingAssistant'

const props = defineProps<{ assistant: WritingAssistant }>()
const {
  visible,
  task,
  suggestion,
  titles,
  selectedTitle,
  deepSeekAvailable,
  remotePreview,
  loading,
  error,
  outdated,
  canApply,
  taskHint,
  generate,
  stopWaiting,
  previewRemote,
  cancelRemote,
  confirmRemote,
  apply,
} = props.assistant

const applyLabels = {
  TITLE: '使用此标题',
  SUMMARY: '插入正文开头',
  OUTLINE: '插入正文末尾',
  TAGS: '添加可用标签',
  POLISH: '替换选中正文',
  EXPAND: '替换选中正文',
}
</script>

<template>
  <el-dialog
    v-model="visible"
    title="AI 写作助手"
    width="min(580px, 94vw)"
    append-to-body
    :close-on-click-modal="false"
  >
    <p class="assistant-note">可在本站生成示例建议，预览后再应用到编辑器。</p>
    <label class="assistant-task" for="writing-task">
      生成内容
      <select id="writing-task" v-model="task">
        <option value="TITLE">标题</option>
        <option value="SUMMARY">摘要</option>
        <option value="OUTLINE">大纲</option>
        <option value="TAGS">标签推荐</option>
        <option value="POLISH">润色选中文字</option>
        <option value="EXPAND">扩写选中文字</option>
      </select>
    </label>
    <p class="assistant-note" role="status">
      {{
        taskHint ||
        (task === 'POLISH' || task === 'EXPAND'
          ? '仅处理所选正文。'
          : '参考标题和正文前 6000 个字符。')
      }}
    </p>
    <p v-if="loading" role="status">正在处理写作请求…</p>
    <p v-if="error" class="assistant-error" role="alert">{{ error }}</p>
    <section v-if="remotePreview" class="disclosure" aria-labelledby="writing-disclosure-title">
      <h3 id="writing-disclosure-title">发送给 DeepSeek 的素材</h3>
      <p>确认后，下列内容会发送到 DeepSeek。账号信息和文章编号留在本站。</p>
      <dl>
        <template v-if="remotePreview.input.title">
          <dt>标题</dt>
          <dd>{{ remotePreview.input.title }}</dd>
        </template>
        <template v-if="remotePreview.input.text">
          <dt>{{ task === 'POLISH' || task === 'EXPAND' ? '所选正文' : '正文片段' }}</dt>
          <dd>
            <pre>{{ remotePreview.input.text }}</pre>
          </dd>
        </template>
        <template v-if="remotePreview.input.tags?.length">
          <dt>候选标签</dt>
          <dd>{{ remotePreview.input.tags.join('、') }}</dd>
        </template>
      </dl>
    </section>
    <section v-if="suggestion" aria-label="写作建议">
      <fieldset v-if="task === 'TITLE' && titles.length" class="title-options">
        <legend>候选标题</legend>
        <label v-for="title in titles" :key="title">
          <input v-model="selectedTitle" type="radio" name="writing-title" :value="title" />
          {{ title }}
        </label>
      </fieldset>
      <pre v-else-if="suggestion.text" class="assistant-result">{{ suggestion.text }}</pre>
      <p v-else-if="task === 'TAGS'" class="assistant-result">
        {{ suggestion.tags.join('、') || '素材中没有匹配的现有标签。' }}
      </p>
      <p v-else class="assistant-result">本次没有生成可用的建议。</p>
      <p class="assistant-note">
        {{ suggestion.model }} ·
        <template v-if="suggestion.usage">
          实际用量 {{ suggestion.usage.inputTokens }} 输入 /
          {{ suggestion.usage.outputTokens }} 输出 Token
        </template>
        <template v-else>
          估算用量 {{ suggestion.estimatedInputTokens }} 输入 /
          {{ suggestion.estimatedOutputTokens }} 输出 Token
        </template>
      </p>
      <p v-if="outdated" class="assistant-error" role="status">文章内容已变化，请重新生成建议。</p>
      <p v-else-if="task === 'POLISH' && suggestion.text && !canApply" class="assistant-note">
        建议与原选区一致。
      </p>
      <p v-else-if="task === 'TAGS' && suggestion.tags.length && !canApply" class="assistant-note">
        当前没有可添加的推荐标签。
      </p>
    </section>
    <template #footer>
      <template v-if="remotePreview">
        <el-button @click="cancelRemote">取消发送</el-button>
        <el-button type="primary" @click="confirmRemote">确认并发送</el-button>
      </template>
      <template v-else>
        <el-button @click="visible = false">关闭</el-button>
        <template v-if="loading">
          <p class="assistant-note">
            停止等待会结束页面等待。已提交的 DeepSeek 请求仍可能产生用量。
          </p>
          <el-button @click="stopWaiting">停止等待</el-button>
        </template>
        <template v-else>
          <el-button :disabled="!!taskHint" @click="generate">本地生成</el-button>
          <el-button v-if="deepSeekAvailable" :disabled="!!taskHint" @click="previewRemote"
            >使用 DeepSeek</el-button
          >
          <el-button v-if="suggestion" type="primary" :disabled="!canApply" @click="apply">
            {{ applyLabels[task] }}
          </el-button>
        </template>
      </template>
    </template>
  </el-dialog>
</template>

<style scoped>
.assistant-note,
.assistant-error {
  margin: 10px 0;
  line-height: 1.6;
}
.assistant-note {
  color: var(--el-text-color-regular);
}
.assistant-error {
  color: var(--el-color-danger);
}
.assistant-task {
  display: flex;
  align-items: center;
  gap: 12px;
}
.assistant-task select {
  max-width: 100%;
  padding: 6px 10px;
  color: var(--el-text-color-primary);
  background: var(--el-fill-color-blank);
  border: 1px solid var(--el-border-color);
  border-radius: 6px;
  font: inherit;
}
.assistant-result {
  max-height: 42vh;
  overflow: auto;
  overflow-wrap: anywhere;
  white-space: pre-wrap;
  padding: 12px;
  border-radius: 8px;
  background: var(--el-fill-color-light);
  color: var(--el-text-color-primary);
  font: inherit;
}
.disclosure,
.title-options {
  margin: 12px 0;
  padding: 12px;
  border: 1px solid var(--el-border-color);
  border-radius: 8px;
}
.disclosure h3,
.disclosure p {
  margin: 0 0 8px;
  line-height: 1.6;
}
.disclosure dt {
  font-weight: 600;
}
.disclosure dd {
  margin: 4px 0 12px;
  overflow-wrap: anywhere;
}
.disclosure pre {
  margin: 0;
  max-height: 190px;
  overflow: auto;
  white-space: pre-wrap;
  font: inherit;
}
.title-options label {
  display: flex;
  gap: 8px;
  padding: 5px 0;
  overflow-wrap: anywhere;
}
</style>
