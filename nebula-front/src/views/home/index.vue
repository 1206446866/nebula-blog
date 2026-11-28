<template>
  <NebulaHero id="home-start" tabindex="-1" @github="goGithub" />
  <ArticleSection />
  <LatestArticles v-if="auth.canReadPublic('article:list')" />
  <TagSection />
  <CategorySection />
  <HomeClosing />
</template>

<script setup lang="ts">
import CategorySection from '@/components/client/home/CategorySection.vue'
import NebulaHero from '@/components/client/home/NebulaHero.vue'
import ArticleSection from '@/components/client/home/ArticleSection.vue'
import LatestArticles from '@/components/client/home/LatestArticles.vue'
import TagSection from '@/components/client/home/TagSection.vue'
import HomeClosing from '@/components/client/home/HomeClosing.vue'

import { useHomePage } from './logic/useHomePage'
import { useAuthStore } from '@/stores/auth'

defineOptions({
  name: 'ClintHome',
})

const { goGithub } = useHomePage()
const auth = useAuthStore()
</script>
