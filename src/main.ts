import { createApp } from 'vue'
import './icons'

import App from './App.vue'

import router from './router'

import { createPinia } from 'pinia'

import ElementPlus from 'element-plus'

import 'element-plus/dist/index.css'

import './assets/main.css'
import '@/router/permission'
import '@/styles/global.css'
import '@/styles/theme.css'
import '@/styles/element.css'
import { isGuestRoute } from '@/router/policy'

router.afterEach((to, from, failure) => {
  if (failure || (to.name === 'ArticleDetail' && to.path === from.path)) return
  document.title = to.meta.title && to.path !== '/' ? `${to.meta.title} · Nebula Blog` : 'Nebula Blog'
  const indexable = isGuestRoute(to) && to.name !== 'ArticleDetail' && to.name !== 'SiteSearch'
  document.querySelector('meta[name="robots"]')?.setAttribute('content', indexable ? 'index, follow' : 'noindex, follow')
})

const app = createApp(App)

app.use(createPinia())

app.use(router)

app.use(ElementPlus)

app.mount('#app')
