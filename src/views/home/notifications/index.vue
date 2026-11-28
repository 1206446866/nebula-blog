<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { getCommentInbox, markCommentNotificationsRead, type CommentInbox } from '@/api/comment-notification'
import { formatDateTime } from '@/utils/date'

const inbox = ref<CommentInbox>()
const loading = ref(true)
const marking = ref(false)
const failed = ref(false)
let controller: AbortController | undefined
let disposed = false

async function load(page = 1) {
  controller?.abort()
  const request = new AbortController()
  controller = request
  loading.value = true
  failed.value = false
  try {
    const result = await getCommentInbox(page, request.signal)
    if (!request.signal.aborted) inbox.value = result.data
  } catch {
    if (!request.signal.aborted) failed.value = true
  } finally {
    if (!request.signal.aborted) loading.value = false
  }
}

async function markRead(id?: number) {
  if (marking.value) return
  marking.value = true
  try {
    await markCommentNotificationsRead(id)
    if (!disposed) await load(inbox.value?.page.pageNumber)
  } catch {
    // 请求层显示失败原因，保留当前未读状态。
  } finally {
    marking.value = false
  }
}

onMounted(() => load())
onBeforeUnmount(() => {
  disposed = true
  controller?.abort()
})
</script>

<template>
  <main class="inbox" :aria-busy="loading">
    <header>
      <div>
        <h1>站内通知</h1>
        <p v-if="inbox">{{ inbox.unreadCount }} 条未读</p>
      </div>
      <button v-if="inbox?.unreadCount" type="button" :disabled="marking" @click="markRead()">
        全部标为已读
      </button>
    </header>
    <p v-if="loading" role="status">正在加载通知…</p>
    <p v-else-if="failed" role="alert">
      通知暂时无法加载。<button type="button" @click="load(inbox?.page.pageNumber)">重试</button>
    </p>
    <template v-else-if="inbox?.page.records.length">
      <ul>
        <li v-for="item in inbox.page.records" :key="item.id">
          <div>
            <RouterLink :to="{ path: `/article/${item.articleId}`, hash: '#article-comments' }">
              {{ item.articleTitle }}
            </RouterLink>
            <p>{{ item.actorName || '一位读者' }}{{ item.kind === 'comment_reply' ? '回复了你的评论' : '评论了你的文章' }}</p>
            <time>{{ formatDateTime(item.createTime ?? undefined) }}</time>
          </div>
          <button v-if="!item.read" type="button" :disabled="marking" @click="markRead(item.id)">标为已读</button>
        </li>
      </ul>
      <el-pagination
        v-if="inbox.page.totalRow > inbox.page.pageSize"
        :current-page="inbox.page.pageNumber"
        :page-size="inbox.page.pageSize"
        :total="inbox.page.totalRow"
        layout="prev, pager, next"
        @current-change="load"
      />
    </template>
    <p v-else>暂无评论通知。</p>
  </main>
</template>

<style scoped>
.inbox { max-width: 780px; margin: 0 auto; padding: 48px 20px; color: #e2e8f0; }
header, li { display: flex; justify-content: space-between; align-items: center; gap: 16px; }
h1 { margin: 0 0 8px; font-size: clamp(28px, 5vw, 40px); }
p, time { color: #94a3b8; }
ul { list-style: none; margin: 20px 0; padding: 0; }
li { padding: 18px 0; border-bottom: 1px solid #334155; overflow-wrap: anywhere; }
li p { margin: 8px 0; }
a { color: #bae6fd; }
button { padding: 7px 12px; flex: none; border: 1px solid #64748b; border-radius: 8px; color: inherit; background: #172036; cursor: pointer; }
button:disabled { opacity: .55; cursor: wait; }
</style>
