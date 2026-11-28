import {
  suggestWritingApi,
  type WritingSuggestion,
  type WritingTask,
} from '@/api/writing-assistant'
import { getHttpErrorMessage, getRetryAfterSeconds } from '@/utils/http-error'
import type { MarkdownEdit } from '@/utils/markdown-edit'
import { isAxiosError } from 'axios'
import { computed, ref, shallowRef, watch, type Ref } from 'vue'

const MATERIAL_LIMIT = 6000
const TAG_LIMIT = 100

function usesSelection(task: WritingTask) {
  return task === 'POLISH' || task === 'EXPAND'
}

/** 建议只应用到生成时的编辑内容与选区，正文改动沿用编辑器撤销历史。 */
export function useWritingAssistant(context: {
  form: { title: string; content: string; tagIds: number[] }
  id: Ref<number | undefined>
  textarea: Ref<HTMLTextAreaElement | undefined>
  available: () => boolean
  canReadTags: () => boolean
  tags: Ref<{ id: number; name: string }[]>
  applyEdit: (edit: MarkdownEdit) => Promise<void>
}) {
  const { form, id, textarea } = context
  const visible = ref(false)
  const loading = ref(false)
  const task = ref<WritingTask>('TITLE')
  const suggestion = shallowRef<WritingSuggestion>()
  const error = ref('')
  const selection = shallowRef({ start: 0, end: 0, content: '' })
  const selectedText = computed(() =>
    selection.value.content === form.content
      ? form.content.slice(selection.value.start, selection.value.end)
      : '',
  )
  let controller: AbortController | undefined
  const source = shallowRef<{ title: string; content: string; id: number | undefined }>()
  const outdated = computed(
    () =>
      !!source.value &&
      (source.value.id !== id.value ||
        source.value.title !== form.title ||
        source.value.content !== form.content),
  )
  const matchingTags = computed(() => {
    if (!context.canReadTags() || task.value !== 'TAGS') return []
    const names = new Set(suggestion.value?.tags)
    const used = new Set(form.tagIds)
    return context.tags.value
      .filter((tag) => names.has(tag.name) && !used.has(tag.id))
      .slice(0, Math.max(0, TAG_LIMIT - used.size))
  })
  const canApply = computed(() => {
    if (!suggestion.value || !context.available() || outdated.value) return false
    if (task.value === 'TAGS') return matchingTags.value.length > 0
    return (
      !!suggestion.value.text.trim() &&
      (!usesSelection(task.value) || suggestion.value.text !== selectedText.value)
    )
  })
  const taskHint = computed(() => {
    if (usesSelection(task.value)) {
      if (!selectedText.value.trim()) return '请关闭助手，在正文中选中文字后再打开。'
      if (selectedText.value.length > MATERIAL_LIMIT) return '请选择不超过 6000 字符的正文。'
    }
    if (task.value === 'SUMMARY' && !form.content.trim()) return '请先填写正文。'
    if (!usesSelection(task.value) && !form.title.trim() && !form.content.trim()) {
      return '请先填写标题或正文。'
    }
    if (task.value === 'TAGS' && !context.canReadTags()) return '当前账号无法读取标签。'
    return ''
  })

  function clear() {
    controller?.abort()
    controller = undefined
    loading.value = false
    source.value = undefined
    suggestion.value = undefined
    error.value = ''
  }

  function open() {
    if (!context.available()) return
    clear()
    selection.value = {
      start: textarea.value?.selectionStart ?? 0,
      end: textarea.value?.selectionEnd ?? 0,
      content: form.content,
    }
    visible.value = true
  }

  function close() {
    visible.value = false
  }

  watch(task, clear, { flush: 'sync' })
  watch(id, close, { flush: 'sync' })
  watch(
    visible,
    (opened) => {
      if (opened) return
      clear()
      selection.value = { start: 0, end: 0, content: '' }
    },
    { flush: 'sync' },
  )

  async function generate() {
    if (!visible.value || loading.value || !context.available() || taskHint.value) return
    clear()
    const pending = new AbortController()
    controller = pending
    source.value = { title: form.title, content: form.content, id: id.value }
    const selected = usesSelection(task.value)
    // 只对常规任务截取正文开头，选区改写保持完整选区。
    const text = selected
      ? selectedText.value
      : form.content.slice(0, MATERIAL_LIMIT).replace(/[\uD800-\uDBFF]$/, '')
    const corpus = (form.title + '\n' + text).toLowerCase()
    const tags =
      task.value === 'TAGS'
        ? [
            ...new Set(
              context.tags.value
                .map((tag) => tag.name)
                .filter(
                  (name) => name.trim() && name.length <= 50 && corpus.includes(name.toLowerCase()),
                ),
            ),
          ].slice(0, 20)
        : undefined
    loading.value = true
    try {
      const response = await suggestWritingApi(
        {
          articleId: id.value,
          task: task.value,
          title: selected ? undefined : form.title,
          text,
          tags,
        },
        pending.signal,
      )
      if (controller === pending && context.available()) suggestion.value = response.data
    } catch (cause) {
      if (controller !== pending || !context.available()) return
      const status = isAxiosError(cause) ? cause.response?.status : 400
      const retry = isAxiosError(cause)
        ? getRetryAfterSeconds(cause.response?.headers?.['retry-after'])
        : 0
      error.value = getHttpErrorMessage(status, isAxiosError(cause) ? cause.response?.data : cause)
      if (retry) error.value += '，' + retry + ' 秒后可重试'
    } finally {
      if (controller === pending) {
        controller = undefined
        loading.value = false
      }
    }
  }

  function apply() {
    if (!visible.value || !canApply.value || !suggestion.value) return
    const text = suggestion.value.text
    if (task.value === 'TITLE') {
      form.title = text.split('\n', 1)[0]!.trim().slice(0, 255)
      close()
      return
    }
    if (task.value === 'TAGS') {
      form.tagIds = [...form.tagIds, ...matchingTags.value.map((tag) => tag.id)]
      close()
      return
    }
    let start = 0
    let end = 0
    let insertion = text
    if (usesSelection(task.value)) {
      start = selection.value.start
      end = selection.value.end
    } else if (task.value === 'SUMMARY') {
      insertion =
        text
          .split('\n')
          .map((line) => '> ' + line)
          .join('\n') + '\n\n'
    } else {
      start = end = form.content.length
      if (start) insertion = '\n\n' + text
    }
    const content = form.content.slice(0, start) + insertion + form.content.slice(end)
    close()
    void context.applyEdit({
      content,
      selectionStart: start,
      selectionEnd: start + insertion.length,
    })
  }

  return {
    visible,
    task,
    suggestion,
    loading,
    error,
    outdated,
    canApply,
    taskHint,
    open,
    close,
    generate,
    apply,
  }
}

export type WritingAssistant = ReturnType<typeof useWritingAssistant>
