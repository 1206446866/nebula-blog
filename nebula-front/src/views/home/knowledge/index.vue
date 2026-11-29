<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ArticleQuestionError } from '@/api/article-question'
import {
  askKnowledgeQuestion,
  type KnowledgeAnswer,
  type KnowledgeSource,
} from '@/api/knowledge-question'
import { useAuthStore } from '@/stores/auth'
import { loginLocation } from '@/router/policy'

interface Turn {
  id: number
  question: string
  answer?: KnowledgeAnswer
  stage: 'retrieving' | 'answering' | 'done' | 'stopped' | 'failed'
}

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()
const question = ref('')
const turns = ref<Turn[]>([])
const error = ref('')
const selectedTurn = ref<number>()
const conversation = ref<HTMLOListElement>()
const activeTurn = computed(() => turns.value.at(-1))
const references = computed(
  () => turns.value.find((turn) => turn.id === selectedTurn.value)?.answer?.sources ?? [],
)
const busy = computed(
  () => activeTurn.value?.stage === 'retrieving' || activeTurn.value?.stage === 'answering',
)
let nextId = 1
let controller: AbortController | undefined

function cancel(stage: 'stopped' | 'failed' = 'stopped') {
  if (!controller) return
  controller.abort()
  controller = undefined
  if (activeTurn.value && busy.value) activeTurn.value.stage = stage
}

function newConversation() {
  cancel()
  turns.value = []
  selectedTurn.value = undefined
  question.value = ''
  error.value = ''
}

watch([() => auth.getToken(), () => auth.hasPermission('article:list')], newConversation, {
  flush: 'sync',
})
watch(
  [() => turns.value.length, () => activeTurn.value?.stage],
  () => {
    const element = conversation.value
    if (element) element.scrollTop = element.scrollHeight
  },
  { flush: 'post' },
)
onBeforeUnmount(cancel)

function articleLocation(source: KnowledgeSource) {
  return {
    name: 'ArticleDetail',
    params: { id: source.articleId },
    query:
      source.editVersion == null ? {} : { line: source.startLine, version: source.editVersion },
  }
}

async function ask() {
  const input = question.value.trim()
  const token = auth.getToken()
  if (!input || input.length > 500 || busy.value || !token || !auth.hasPermission('article:list'))
    return
  error.value = ''
  const request = new AbortController()
  controller = request
  const history = turns.value
    .filter((turn) => turn.stage === 'done')
    .slice(-4)
    .map((turn) => turn.question)
  turns.value = [...turns.value.slice(-11), { id: nextId++, question: input, stage: 'retrieving' }]
  const turn = turns.value.at(-1)!
  question.value = ''
  const timeout = setTimeout(() => {
    if (controller !== request) return
    error.value = '回答等待超时，请重试'
    cancel('failed')
    if (!question.value) question.value = input
  }, 25_000)
  try {
    const answer = await askKnowledgeQuestion(input, history, token, request.signal, (stage) => {
      if (controller === request) turn.stage = stage
    })
    if (controller !== request) return
    turn.answer = answer
    turn.stage = 'done'
    selectedTurn.value = turn.id
  } catch (cause) {
    if (controller !== request) return
    turn.stage = 'failed'
    if (
      cause instanceof ArticleQuestionError &&
      cause.status === 401 &&
      auth.getToken() === token
    ) {
      auth.clearAuth()
      void router.replace(loginLocation(route.fullPath))
      return
    }
    error.value = cause instanceof ArticleQuestionError ? cause.message : '回答中断，请重新提问'
    if (!question.value) question.value = input
  } finally {
    clearTimeout(timeout)
    if (controller === request) controller = undefined
  }
}
</script>

<template>
  <div class="knowledge-page">
    <div class="knowledge-frame">
      <header class="page-heading">
        <div>
          <h1>知识库问答</h1>
          <p>从已发布文章中查找相关内容，按原文摘录回答。</p>
        </div>
        <button
          type="button"
          class="secondary"
          :disabled="!turns.length && !question"
          @click="newConversation"
        >
          新对话
        </button>
      </header>
      <div class="workspace" :class="{ 'has-references': references.length }">
        <section class="conversation" aria-label="知识库对话">
          <ol v-if="turns.length" ref="conversation" class="turns" aria-label="问答记录">
            <li v-for="turn in turns" :key="turn.id" class="turn">
              <p class="question">{{ turn.question }}</p>
              <div v-if="turn.answer" class="answer">
                <p>{{ turn.answer.text }}</p>
                <button
                  v-if="turn.answer.sources.length && turn.id !== selectedTurn"
                  type="button"
                  class="reference-button"
                  @click="selectedTurn = turn.id"
                >
                  查看 {{ turn.answer.sources.length }} 处引用
                </button>
              </div>
              <p v-else class="turn-status" role="status">
                {{
                  {
                    retrieving: '正在检索文章…',
                    answering: '正在核对引用…',
                    stopped: '已停止',
                    failed: '本轮未完成',
                    done: '',
                  }[turn.stage]
                }}
              </p>
            </li>
          </ol>
          <form class="composer" @submit.prevent="ask">
            <label for="knowledge-input">你的问题</label>
            <textarea
              id="knowledge-input"
              v-model="question"
              rows="3"
              maxlength="500"
              placeholder="例如，多线程更新共享数据时，怎样保证线程安全？"
              @keydown.ctrl.enter.prevent="ask"
            />
            <p v-if="error" class="error" role="alert">{{ error }}</p>
            <div class="composer-actions">
              <span>{{ question.length }} / 500</span>
              <button v-if="busy" type="button" class="secondary" @click="cancel()">
                停止回答
              </button>
              <button v-else type="submit" class="primary" :disabled="!question.trim()">
                发送问题
              </button>
            </div>
          </form>
        </section>
        <aside v-if="references.length" class="references" aria-labelledby="knowledge-references">
          <h2 id="knowledge-references">来源引用</h2>
          <ol>
            <li
              v-for="(source, index) in references"
              :key="`${source.articleId}-${source.startLine}-${index}`"
            >
              <RouterLink :to="articleLocation(source)">
                <span class="source-number">[{{ index + 1 }}]</span> {{ source.title }}
              </RouterLink>
              <div class="source-location">
                <span v-if="source.section">{{ source.section }} · </span>
                {{
                  source.startLine === source.endLine
                    ? `第 ${source.startLine} 行`
                    : `第 ${source.startLine}–${source.endLine} 行`
                }}
              </div>
              <blockquote>{{ source.quote }}</blockquote>
            </li>
          </ol>
        </aside>
      </div>
    </div>
  </div>
</template>

<style scoped>
.knowledge-page {
  min-height: 100vh;
  padding: clamp(104px, 13vw, 148px) clamp(16px, 5vw, 48px) 80px;
  background: radial-gradient(ellipse at 30% 0%, #222240 0%, #101323 38%, #0d0f1b 70%);
  color: #f1eef9;
}
.knowledge-frame {
  width: min(1080px, 100%);
  margin: 0 auto;
}
.page-heading {
  display: flex;
  gap: 18px;
  align-items: end;
  justify-content: space-between;
  margin-bottom: 30px;
}
.page-heading h1 {
  margin: 0;
  font-size: clamp(32px, 5.5vw, 49px);
  letter-spacing: -0.045em;
  font-weight: 650;
}
.page-heading p {
  margin: 10px 0 0;
  color: #b5aecb;
  line-height: 1.6;
}
.workspace {
  display: grid;
  gap: 20px;
  align-items: start;
}
.workspace.has-references {
  grid-template-columns: minmax(0, 1fr) minmax(245px, 0.48fr);
}
.conversation,
.references {
  min-width: 0;
  border: 1px solid #34344d;
  border-radius: 16px;
  background: #161829;
}
.turns {
  max-height: min(58vh, 620px);
  margin: 0;
  padding: 18px 20px 4px;
  overflow-y: auto;
  list-style: none;
}
.turn {
  margin-bottom: 19px;
  display: grid;
  gap: 12px;
  overflow-wrap: anywhere;
}
.question {
  margin: 0 0 0 auto;
  padding: 9px 14px;
  max-width: min(88%, 520px);
  border-radius: 11px 11px 3px 11px;
  background: #34304d;
  white-space: pre-wrap;
}
.answer,
.turn-status {
  margin: 0;
  padding: 12px 14px;
  border-radius: 11px;
  background: #1d2035;
}
.answer p {
  margin: 0;
  white-space: pre-wrap;
  line-height: 1.65;
}
.turn-status,
.composer-actions,
.source-location {
  color: #a9a3bf;
  font-size: 0.875rem;
}
.composer {
  display: grid;
  gap: 9px;
  padding: 20px;
}
.composer label {
  font-weight: 600;
}
textarea,
button {
  font: inherit;
}
textarea {
  width: 100%;
  box-sizing: border-box;
  min-height: 94px;
  resize: vertical;
  border: 1px solid #454463;
  border-radius: 10px;
  padding: 12px;
  color: inherit;
  background: #101222;
}
textarea::placeholder {
  color: #a7a0b9;
}
.composer-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
button {
  padding: 8px 13px;
  border: 1px solid transparent;
  border-radius: 8px;
  cursor: pointer;
}
button:disabled {
  cursor: default;
  opacity: 0.55;
}
.primary {
  color: #19152d;
  background: #c4b6f7;
  font-weight: 650;
}
.secondary {
  color: #e8e3f5;
  background: #202137;
  border-color: #484762;
  white-space: nowrap;
}
.reference-button {
  padding: 7px 0 0;
  background: transparent;
  color: #c9bdf5;
}
.references {
  padding: 19px;
}
.references h2 {
  margin: 0 0 14px;
  font-size: 1rem;
}
.references ol {
  margin: 0;
  padding: 0;
  list-style: none;
}
.references li {
  padding: 12px 0;
  border-top: 1px solid #34344d;
  overflow-wrap: anywhere;
}
.references a {
  color: #e5dafa;
  text-underline-offset: 3px;
}
.source-number {
  color: #bfb0f2;
}
.source-location {
  margin-top: 5px;
}
blockquote {
  margin: 8px 0 0;
  font-size: 0.875rem;
  line-height: 1.5;
  color: #c8c2d8;
  white-space: pre-wrap;
}
.error {
  margin: 0;
  color: #ffb6c7;
}
:is(button, a, textarea):focus-visible {
  outline: 2px solid #c4b6f7;
  outline-offset: 3px;
}
@media (max-width: 740px) {
  .workspace.has-references {
    grid-template-columns: minmax(0, 1fr);
  }
  .page-heading {
    align-items: flex-start;
  }
  .turns {
    max-height: 52vh;
    padding-inline: 12px;
  }
  .composer {
    padding: 14px;
  }
}
</style>
