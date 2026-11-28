<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { getPublishedArticlePageApi, type ArticleVO } from '@/api/article'
import { formatDate } from '@/utils/date'

const articles = ref<ArticleVO[]>([])
const loading = ref(true)
const failed = ref(false)
const controller = new AbortController()

async function load() {
  loading.value = true
  failed.value = false
  try {
    const response = await getPublishedArticlePageApi({ current: 1, size: 3 }, controller.signal, true)
    if (!controller.signal.aborted) articles.value = response.data.records
  } catch {
    if (!controller.signal.aborted) failed.value = true
  } finally {
    if (!controller.signal.aborted) loading.value = false
  }
}

onMounted(load)
onBeforeUnmount(() => controller.abort())
</script>

<template>
  <section class="latest" aria-labelledby="latest-title" :aria-busy="loading">
    <header>
      <h2 id="latest-title">最新文章</h2>
      <RouterLink to="/article">全部文章 ↗</RouterLink>
    </header>
    <p v-if="loading" role="status">正在加载文章…</p>
    <p v-else-if="failed" role="alert">暂时无法加载最新文章。<button type="button" @click="load">重试</button></p>
    <ul v-else-if="articles.length">
      <li v-for="article in articles" :key="article.id">
        <RouterLink :to="`/article/${article.id}`">
          <span>{{ article.title }}</span>
          <time>{{ formatDate(article.createTime) }}</time>
        </RouterLink>
      </li>
    </ul>
    <p v-else>暂无已发布文章。</p>
  </section>
</template>

<style scoped>
.latest { padding: 34px clamp(18px, 5vw, 64px); color: #e2e8f0; background: #080d18; }
header, ul, p { max-width: 1312px; margin-inline: auto; }
header { display: flex; align-items: center; justify-content: space-between; gap: 16px; }
h2 { margin: 0; font-size: clamp(22px, 4vw, 36px); }
ul { padding: 0; list-style: none; display: grid; grid-template-columns: repeat(auto-fit, minmax(min(220px, 100%), 1fr)); gap: 12px; }
li a { height: 100%; display: grid; gap: 14px; padding: 16px; border: 1px solid #334155; border-radius: 12px; color: inherit; background: #10192b; overflow-wrap: anywhere; }
a, button { color: #bae6fd; }
button { border: 0; background: transparent; cursor: pointer; }
time, p { color: #94a3b8; }
</style>
