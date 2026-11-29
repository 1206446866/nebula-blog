import {
  getWritingOptionsApi,
  prepareWritingPreviewApi,
  suggestWritingApi,
  type WritingSuggestion,
  type WritingSuggestionRequest,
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
  const selectedTitle = ref('')
  const deepSeekAvailable = ref(false)
  const error = ref('')
  const selection = shallowRef({ start: 0, end: 0, content: '' })
  const selectedText = computed(() =>
    selection.value.content === form.content
      ? form.content.slice(selection.value.start, selection.value.end)
      : '',
  )
  let controller: AbortController | undefined
  let optionsController: AbortController | undefined
  type EditorSource = { title: string; content: string; id: number | undefined }
  const source = shallowRef<EditorSource>()
  const remotePreview = shallowRef<{ input: WritingSuggestionRequest; source: EditorSource }>()
  const isSelectionCurrent = () =>
    !usesSelection(task.value) ||
    (textarea.value?.selectionStart === selection.value.start &&
      textarea.value?.selectionEnd === selection.value.end)
  const isCurrent = (snapshot: EditorSource) =>
    snapshot.id === id.value &&
    snapshot.title === form.title &&
    snapshot.content === form.content &&
    isSelectionCurrent()
  const outdated = computed(() => !!source.value && !isCurrent(source.value))
  const titles = computed(() => {
    if (task.value !== 'TITLE' || !suggestion.value) return []
    return suggestion.value.titles?.length ? suggestion.value.titles : [suggestion.value.text]
  })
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
    if (task.value === 'TITLE')
      return !!selectedTitle.value.trim() && titles.value.includes(selectedTitle.value)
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
    selectedTitle.value = ''
    remotePreview.value = undefined
    error.value = ''
  }

  function open() {
    if (!context.available()) return
    clear()
    deepSeekAvailable.value = false
    selection.value = {
      start: textarea.value?.selectionStart ?? 0,
      end: textarea.value?.selectionEnd ?? 0,
      content: form.content,
    }
    visible.value = true
    void loadOptions()
  }

  /** 选项查询只发送会话凭据，未取得远端可用状态时保留本地入口。 */
  async function loadOptions() {
    optionsController?.abort()
    const pending = new AbortController()
    optionsController = pending
    try {
      const options = await getWritingOptionsApi(pending.signal)
      if (optionsController === pending && visible.value && context.available()) {
        deepSeekAvailable.value = options.data.deepSeekAvailable
      }
    } catch {
      // 查询失败时默认只提供本地生成。
    }
  }

  function close() {
    visible.value = false
  }

  watch(task, clear, { flush: 'sync' })
  watch(id, close, { flush: 'sync' })
  watch(
    context.available,
    (available) => {
      if (!available) close()
    },
    { flush: 'sync' },
  )
  watch(
    visible,
    (opened) => {
      if (opened) return
      optionsController?.abort()
      optionsController = undefined
      deepSeekAvailable.value = false
      clear()
      selection.value = { start: 0, end: 0, content: '' }
    },
    { flush: 'sync' },
  )

  /** 只为当次任务准备界面上可核对的素材。 */
  function prepare(remote: boolean) {
    const selected = usesSelection(task.value)
    // 只对常规任务截取正文开头，选区改写保持完整选区。
    const text = selected
      ? selectedText.value
      : form.content.slice(0, MATERIAL_LIMIT).replace(/[\uD800-\uDBFF]$/, '')
    const corpus = (form.title + '\n' + text).toLowerCase()
    let tags: string[] | undefined
    if (task.value === 'TAGS') {
      const available = [...new Set(context.tags.value.map((tag) => tag.name))].filter(
        (name) => name.trim() && name.length <= 50,
      )
      const matching = available.filter((name) => corpus.includes(name.toLowerCase()))
      tags = (remote ? [...new Set([...matching, ...available])] : matching).slice(0, 20)
    }
    const input: WritingSuggestionRequest = {
      articleId: id.value,
      task: task.value,
      title: selected ? undefined : remote ? form.title.trim() : form.title,
      text,
      tags,
    }
    return { input, source: { title: form.title, content: form.content, id: id.value } }
  }

  const canGenerate = () =>
    visible.value &&
    !loading.value &&
    context.available() &&
    !taskHint.value &&
    isSelectionCurrent()

  async function generate() {
    if (!canGenerate() || remotePreview.value) return
    const prepared = prepare(false)
    await requestSuggestion(prepared.input, prepared.source)
  }

  /** 先向本站核对外发素材，只有拿到当前快照的服务端预览才可确认。 */
  async function previewRemote() {
    if (!canGenerate() || !deepSeekAvailable.value) return
    clear()
    const prepared = prepare(true)
    if (prepared.input.task === 'TAGS' && !prepared.input.tags?.length) {
      error.value = '当前没有可提供的候选标签。'
      return
    }
    const pending = new AbortController()
    controller = pending
    loading.value = true
    try {
      const { data } = await prepareWritingPreviewApi(prepared.input, pending.signal)
      if (controller !== pending || !context.available()) return
      if (!isCurrent(prepared.source)) {
        error.value = '编辑素材或选区已有变化，请重新预览。'
        return
      }
      remotePreview.value = {
        source: prepared.source,
        input: { ...prepared.input, ...data },
      }
    } catch (cause) {
      if (controller === pending && context.available()) showError(cause)
    } finally {
      if (controller === pending) {
        controller = undefined
        loading.value = false
      }
    }
  }

  function cancelRemote() {
    remotePreview.value = undefined
  }

  /** 只发送本次预览快照，切换任务、文章或编辑内容后重新确认。 */
  async function confirmRemote() {
    const preview = remotePreview.value
    if (!preview) return
    if (
      !canGenerate() ||
      !deepSeekAvailable.value ||
      !isCurrent(preview.source) ||
      preview.input.task !== task.value
    ) {
      cancelRemote()
      error.value = '编辑素材或任务已有变化，请重新预览。'
      return
    }
    await requestSuggestion({ ...preview.input, externalConsent: true }, preview.source)
  }

  async function requestSuggestion(input: WritingSuggestionRequest, snapshot: EditorSource) {
    clear()
    const pending = new AbortController()
    controller = pending
    source.value = snapshot
    loading.value = true
    try {
      const response = await suggestWritingApi(input, pending.signal)
      if (controller === pending && context.available() && isCurrent(snapshot)) {
        suggestion.value = response.data
        selectedTitle.value = titles.value[0] ?? ''
      }
    } catch (cause) {
      if (controller !== pending || !context.available()) return
      showError(cause)
    } finally {
      if (controller === pending) {
        controller = undefined
        loading.value = false
      }
    }
  }

  function showError(cause: unknown) {
    const status = isAxiosError(cause) ? cause.response?.status : 400
    const retry = isAxiosError(cause)
      ? getRetryAfterSeconds(cause.response?.headers?.['retry-after'])
      : 0
    error.value = getHttpErrorMessage(status, isAxiosError(cause) ? cause.response?.data : cause)
    if (retry) error.value += '，' + retry + ' 秒后可重试'
  }

  function apply() {
    if (!visible.value || !canApply.value || !suggestion.value) return
    if (!source.value || !isCurrent(source.value)) {
      error.value = '编辑素材或选区已有变化，请重新生成建议。'
      return
    }
    const text = suggestion.value.text
    if (task.value === 'TITLE') {
      form.title = selectedTitle.value.split('\n', 1)[0]!.trim().slice(0, 255)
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
    titles,
    selectedTitle,
    deepSeekAvailable,
    remotePreview,
    loading,
    error,
    outdated,
    canApply,
    taskHint,
    open,
    close,
    stopWaiting: clear,
    generate,
    previewRemote,
    cancelRemote,
    confirmRemote,
    apply,
  }
}

export type WritingAssistant = ReturnType<typeof useWritingAssistant>
