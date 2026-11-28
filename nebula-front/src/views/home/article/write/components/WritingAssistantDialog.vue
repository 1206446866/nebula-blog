<script setup lang="ts">
import type { WritingAssistant } from '../logic/useWritingAssistant'

const props = defineProps<{ assistant: WritingAssistant }>()
const { visible, task, suggestion, loading, error, outdated, canApply, taskHint, generate, apply } =
  props.assistant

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
    <p class="assistant-note">Mock 模式在本站生成示例建议。预览后可应用到编辑器。</p>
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
    <p v-if="loading" role="status">正在生成建议…</p>
    <p v-if="error" class="assistant-error" role="alert">{{ error }}</p>
    <section v-if="suggestion" aria-label="写作建议">
      <pre v-if="suggestion.text" class="assistant-result">{{ suggestion.text }}</pre>
      <p v-else-if="task === 'TAGS'" class="assistant-result">
        {{ suggestion.tags.join('、') || '素材中没有匹配的现有标签。' }}
      </p>
      <p v-else class="assistant-result">本次没有生成可用的建议。</p>
      <p class="assistant-note">
        {{ suggestion.model }} · 估算用量 {{ suggestion.estimatedInputTokens }} 输入 /
        {{ suggestion.estimatedOutputTokens }} 输出 Token
      </p>
      <p v-if="outdated" class="assistant-error" role="status">文章内容已变化，请重新生成建议。</p>
      <p v-else-if="task === 'POLISH' && suggestion.text && !canApply" class="assistant-note">
        Mock 未找到可润色的措辞。
      </p>
      <p v-else-if="task === 'TAGS' && suggestion.tags.length && !canApply" class="assistant-note">
        当前没有可添加的推荐标签。
      </p>
    </section>
    <template #footer>
      <el-button @click="visible = false">关闭</el-button>
      <el-button :disabled="!!taskHint" :loading="loading" @click="generate">生成建议</el-button>
      <el-button v-if="suggestion" type="primary" :disabled="!canApply" @click="apply">
        {{ applyLabels[task] }}
      </el-button>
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
</style>
