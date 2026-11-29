<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import {
  ArticleQuestionError,
  askArticleQuestion,
  type ArticleQuestionSource,
} from '@/api/article-question'
import { useAuthStore } from '@/stores/auth'
import { useLoginPrompt } from '@/composables/useLoginPrompt'

const props = defineProps<{ articleId: number }>()
const auth = useAuthStore()
const { requireLogin } = useLoginPrompt()
interface Turn {
  question: string
  answer: string
  sources: ArticleQuestionSource[]
  status: 'pending' | 'done' | 'stopped' | 'failed'
}

const open = ref(false)
const question = ref('')
const turns = ref<Turn[]>([])
const busy = ref(false)
const error = ref('')
const records = ref<HTMLOListElement>()
const permitted = computed(() => !!auth.getToken() && auth.hasPermission('article:list'))
let active: AbortController | undefined
let followLatest = true

function show() {
  if (requireLogin() && permitted.value) open.value = true
}

function stop(status: 'stopped' | 'failed' = 'stopped') {
  if (!active) return
  active.abort()
  active = undefined
  busy.value = false
  const turn = turns.value.at(-1)
  if (turn?.status === 'pending') turn.status = status
}

function reset() {
  stop()
  turns.value = []
  question.value = ''
  error.value = ''
}

function close() {
  stop()
  open.value = false
}

function trackScroll() {
  const list = records.value
  if (list) followLatest = list.scrollHeight - list.scrollTop - list.clientHeight < 32
}

watch(
  [records, () => turns.value.at(-1)?.answer, () => turns.value.at(-1)?.sources.length],
  () => {
    const list = records.value
    if (list && followLatest) list.scrollTop = list.scrollHeight
  },
  { flush: 'post' },
)

watch(
  [() => props.articleId, () => auth.getToken(), permitted],
  () => {
    reset()
    close()
  },
  { flush: 'sync' },
)
onBeforeUnmount(stop)

async function ask() {
  const input = question.value.trim()
  const token = auth.getToken()
  if (!open.value || !permitted.value || busy.value || !input || input.length > 500) return
  error.value = ''
  const controller = new AbortController()
  active = controller
  busy.value = true
  followLatest = true
  const history = turns.value
    .filter((turn) => turn.status === 'done')
    .slice(-4)
    .map((turn) => turn.question)
  const turn = reactive<Turn>({ question: input, answer: '', sources: [], status: 'pending' })
  turns.value = [...turns.value.slice(-11), turn]
  question.value = ''
  const timeout = setTimeout(() => {
    if (active !== controller) return
    error.value = '回答等待超时，请重试'
    stop('failed')
  }, 15_000)
  try {
    await askArticleQuestion(props.articleId, input, history, token, controller.signal, (event) => {
      if (active !== controller) return
      if (event.type === 'delta') turn.answer += event.text
      else turn.sources = event.sources
    })
    if (active === controller) turn.status = 'done'
  } catch (cause) {
    if (active !== controller) return
    turn.status = 'failed'
    if (
      cause instanceof ArticleQuestionError &&
      cause.status === 401 &&
      token === auth.getToken()
    ) {
      auth.clearAuth()
      return
    }
    error.value = cause instanceof ArticleQuestionError ? cause.message : '回答中断，请重新提问'
    if (!question.value) question.value = input
  } finally {
    clearTimeout(timeout)
    if (active === controller) {
      busy.value = false
      active = undefined
    }
  }
}
</script>

<template>
  <section
    v-if="!auth.getToken() || permitted"
    class="article-questions"
    aria-labelledby="article-question-title"
  >
    <header>
      <h2 id="article-question-title">文章问答</h2>
      <button v-if="!open" type="button" @click="show">向这篇文章提问</button>
      <template v-else>
        <button type="button" :disabled="!turns.length && !question" @click="reset">新对话</button>
        <button type="button" @click="close">收起</button>
      </template>
    </header>
    <div v-if="open">
      <p class="question-note">Mock 模式从当前正文选取引文。对话保留在当前页面。</p>
      <ol
        v-if="turns.length"
        ref="records"
        class="question-turns"
        aria-label="问答记录"
        @scroll="trackScroll"
      >
        <li v-for="(turn, index) in turns" :key="index">
          <strong>{{ turn.question }}</strong>
          <p v-if="turn.answer" class="question-answer">{{ turn.answer }}</p>
          <p v-if="turn.status === 'pending'" role="status">正在回答…</p>
          <p v-else-if="turn.status === 'stopped'" class="question-note" role="status">
            已停止生成
          </p>
          <p v-else-if="turn.status === 'failed'" class="question-note">本轮回答未完成</p>
          <details v-if="turn.sources.length">
            <summary>原文引用（{{ turn.sources.length }}）</summary>
            <ol>
              <li v-for="(source, sourceIndex) in turn.sources" :key="sourceIndex">
                <strong>{{ source.section }}</strong>
                <blockquote>{{ source.quote }}</blockquote>
              </li>
            </ol>
          </details>
        </li>
      </ol>
      <form @submit.prevent="ask">
        <label for="article-question-input">你的问题</label>
        <textarea
          id="article-question-input"
          v-model="question"
          maxlength="500"
          rows="2"
          placeholder="例如，这篇文章讲了什么？"
        />
        <p v-if="error" role="alert">{{ error }}</p>
        <button v-if="busy" type="button" @click="stop()">停止生成</button>
        <button v-else type="submit" :disabled="!question.trim()">发送问题</button>
      </form>
    </div>
  </section>
</template>

<style scoped>
.article-questions {
  margin: 24px 0;
  padding: 20px;
  border: 1px solid var(--reading-line);
  border-radius: 14px;
  background: #13162b;
  color: var(--reading-ink);
}
header {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
h2 {
  flex: 1 0 auto;
  font-size: 16px;
  margin: 0;
}
.question-note {
  color: var(--reading-muted);
}
.question-turns {
  padding: 0;
  max-height: 460px;
  overflow: auto;
  list-style: none;
  overflow-wrap: anywhere;
}
.question-turns > li {
  margin: 0 0 12px;
  padding: 12px;
  background: #1c203a;
  border-radius: 9px;
}
.question-answer {
  line-height: 1.65;
  white-space: pre-wrap;
}
summary {
  cursor: pointer;
}
blockquote {
  margin: 5px 0 8px;
  color: var(--reading-muted);
}
form {
  display: grid;
  gap: 8px;
}
textarea,
button {
  padding: 8px 12px;
  border: 1px solid #6171a5a0;
  border-radius: 8px;
  background: #14182e;
  color: inherit;
  font: inherit;
}
textarea {
  resize: vertical;
}
button {
  justify-self: end;
  cursor: pointer;
}
button:disabled {
  opacity: 0.55;
  cursor: default;
}
button:focus-visible,
textarea:focus-visible,
summary:focus-visible {
  outline: 2px solid var(--reading-accent);
  outline-offset: 2px;
}
</style>
