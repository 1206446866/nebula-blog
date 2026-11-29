import assert from 'node:assert/strict'
import { test } from 'node:test'
import { readFileSync } from 'node:fs'
import vm from './helpers/vue-modules.mjs'
import ts from 'typescript'
import { JSDOM } from 'jsdom'
import { parse, compileScript } from '@vue/compiler-sfc'
import * as cache from '../src/utils/session-cache.ts'
import * as policy from '../src/router/policy.ts'
import { revokeCurrentSession } from '../src/utils/auth-session.ts'
import { Role } from '../src/constants/role.ts'
import { clientFeatures } from '../src/constants/client-features.ts'
import * as resource from '../src/utils/resource.ts'
import * as privateCache from '../src/utils/private-cache.ts'
import * as sessionExit from '../src/utils/session-exit.ts'
import * as passwordPolicy from '../src/utils/password-policy.ts'

const dom = new JSDOM('<!doctype html><html><body></body></html>', { url: 'http://localhost/' })
for (const key of ['window', 'document', 'Element', 'HTMLElement', 'SVGElement', 'Node'])
  globalThis[key] = dom.window[key]
globalThis.history = dom.window.history
const vue = await import('vue')
const piniaModule = await import('pinia')
const routerModule = await import('vue-router')

test('the actual public article route keeps its identity for case and trailing slash variants', () => {
  const { default: router } = evaluate(
    readFileSync(new URL('../src/router/index.ts', import.meta.url), 'utf8'),
    {
      'vue-router': { ...routerModule, createWebHistory: routerModule.createMemoryHistory },
      '@/constants/role.ts': { Role },
      '@/constants/client-features': { clientFeatures },
    },
  )
  assert.equal(router.resolve({ name: 'ArticleHome' }).path, '/article')
  for (const path of ['/article/', '/ARTICLE', '/ARTICLE/']) {
    assert.equal(router.resolve(path).name, 'ArticleHome')
    assert.equal(router.resolve(path).meta.articleQuery, true)
  }
})

function evaluate(source, dependencies, globals = {}, entry) {
  const module = { exports: {} }
  const { outputText } = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, esModuleInterop: true },
  })
  vm.runInNewContext(
    outputText,
    {
      module,
      exports: module.exports,
      AbortController,
      ...globals,
      require(name) {
        if (name === '@/utils/resource') return resource
        assert.ok(name in dependencies, `Unexpected dependency: ${name}`)
        return dependencies[name]
      },
    },
    { entry },
  )
  return module.exports
}

const token = (id) =>
  `header.${Buffer.from(JSON.stringify({ sub: String(id), exp: Date.now() / 1000 + 3600 })).toString('base64url')}.signature`
const identity = (id, permissions = ['article:list', 'tag:list']) => ({
  user: { id, username: `user${id}` },
  roles: ['USER'],
  permissions,
})
const settle = async () => {
  await Promise.resolve()
  await vue.nextTick()
}

async function harness(path = '/user/1', guest = false) {
  const storage = new Map()
  const rechecks = new Set()
  const page = Object.assign(new EventTarget(), { hidden: false })
  const state = {
    server: identity(1),
    wait: null,
    sessionError: null,
    mounts: 0,
    unmounts: 0,
    logouts: 0,
    confirms: 0,
    cancelExit: false,
    logoutFailure: null,
  }
  const { useAuthStore } = evaluate(
    readFileSync(new URL('../src/stores/auth.ts', import.meta.url), 'utf8'),
    {
      pinia: piniaModule,
      '@/api/auth.ts': {
        currentSessionApi: async () => {
          if (state.sessionError) throw state.sessionError
          return { data: state.wait ? await state.wait : state.server }
        },
        logoutApi: async () => {
          state.logouts++
          if (state.logoutFailure) throw state.logoutFailure
        },
      },
      '@/utils/auth-session': { revokeCurrentSession },
      '@/constants/role': { Role },
      '@/utils/session-cache': cache,
      '@/utils/private-cache': privateCache,
      '@/utils/session-exit': sessionExit,
      'element-plus': {
        ElMessageBox: {
          confirm: async () => {
            state.confirms++
            if (state.cancelExit) throw new Error('取消退出')
          },
        },
      },
    },
    {
      localStorage: {
        get length() {
          return storage.size
        },
        key: (i) => [...storage.keys()][i] ?? null,
        getItem: (key) => storage.get(key),
        setItem: (key, value) => storage.set(key, value),
        removeItem: (key) => storage.delete(key),
      },
    },
  )
  const pinia = piniaModule.createPinia()
  piniaModule.setActivePinia(pinia)
  const auth = useAuthStore(pinia)
  auth.setAuth({ token: token(1), ...identity(1) })
  const snapshot = vue.defineComponent({
    setup() {
      state.mounts++
      vue.onBeforeUnmount(() => state.unmounts++)
      const text = auth.user
        ? `private-user-${auth.user.id}-${auth.hasPermission('tag:list') ? 'tag-snapshot' : 'basic'}`
        : 'guest-public'
      return () => vue.h('p', text)
    },
  })
  const publicPage = vue.defineComponent({
    setup() {
      state.mounts++
      return () => vue.h('p', 'public-login')
    },
  })
  const router = routerModule.createRouter({
    history: routerModule.createMemoryHistory(),
    routes: [
      { path: '/user/:id', component: snapshot, meta: { idParam: 'id', guest } },
      { path: '/login', component: publicPage, meta: { public: true } },
      { path: '/403', component: publicPage, meta: { public: true } },
    ],
  })
  router.beforeEach(policy.createNavigationGuard(auth))
  const descriptor = parse(
    readFileSync(new URL('../src/App.vue', import.meta.url), 'utf8'),
  ).descriptor
  const compiled = compileScript(descriptor, { id: 'session-boundary-test', inlineTemplate: true })
  const component = evaluate(compiled.content, {
    vue,
    'vue-router': routerModule,
    '@/stores/auth': { useAuthStore },
    '@/router/policy': policy,
    '@/utils/session-cache': cache,
  }, {
    setTimeout,
    clearTimeout,
    setInterval: (check) => {
      rechecks.add(check)
      return check
    },
    clearInterval: (check) => rechecks.delete(check),
    document: page,
  }).default
  await router.push(path)
  const container = document.createElement('div')
  document.body.append(container)
  const app = vue.createApp(component)
  app.use(pinia).use(router).mount(container)
  await settle()
  return {
    state,
    auth,
    storage,
    router,
    container,
    page,
    async recheck() {
      await Promise.all([...rechecks].map((check) => check()))
      await settle()
    },
    cleanup: () => {
      app.unmount()
      container.remove()
    },
  }
}

test('公开页面退出后卸载旧账号内容并在同一路径加载游客视图', async () => {
  const h = await harness('/user/1?tab=comments#latest', true)
  try {
    assert.match(h.container.textContent, /private-user-1/)
    h.auth.clearAuth()
    await settle()
    assert.equal(h.router.currentRoute.value.fullPath, '/user/1?tab=comments#latest')
    assert.doesNotMatch(h.container.textContent, /private-user-1/)
    assert.match(h.container.textContent, /guest-public/)
    assert.equal(h.state.unmounts, 1)
  } finally {
    h.cleanup()
  }
})

test('服务端撤销后原地降为游客并卸载已加载的私人内容', async () => {
  const h = await harness('/user/1?tab=comments#latest', true)
  try {
    assert.match(h.container.textContent, /private-user-1/)
    h.storage.set('nebula-writing-v1:1:new:tab', JSON.stringify({ time: Date.now(), draft: {} }))
    h.state.sessionError = { response: { status: 401 } }
    await h.recheck()
    assert.equal(h.router.currentRoute.value.fullPath, '/user/1?tab=comments#latest')
    assert.equal(h.storage.has('token'), false)
    assert.match(h.container.textContent, /guest-public/)
    assert.doesNotMatch(h.container.textContent, /private-user-1/)
    assert.ok(h.storage.has('nebula-writing-v1:1:new:tab'))
  } finally {
    h.cleanup()
  }
})

test('服务暂不可用时保留会话，下一次复核仍能识别撤销', async () => {
  const h = await harness('/user/1', true)
  try {
    h.state.sessionError = { response: { status: 503 } }
    await h.recheck()
    assert.ok(h.auth.getToken())
    assert.match(h.container.textContent, /private-user-1/)

    h.state.sessionError = { response: { status: 401 } }
    await h.recheck()
    assert.equal(h.auth.getToken(), '')
    assert.match(h.container.textContent, /guest-public/)
  } finally {
    h.cleanup()
  }
})

test('后台标签页暂停复核，恢复可见时回到私人页面的登录入口', async () => {
  const h = await harness('/user/1?tab=comments#latest')
  try {
    h.state.sessionError = { code: 401 }
    h.page.hidden = true
    await h.recheck()
    assert.match(h.container.textContent, /private-user-1/)

    h.page.hidden = false
    h.page.dispatchEvent(new Event('visibilitychange'))
    await new Promise(setImmediate)
    assert.equal(h.router.currentRoute.value.path, '/login')
    assert.equal(h.router.currentRoute.value.query.redirect, '/user/1?tab=comments#latest')
    assert.doesNotMatch(h.container.textContent, /private-user-1/)
  } finally {
    h.cleanup()
  }
})

test('旧会话复核迟到的 401 不会清除新会话', async () => {
  const h = await harness('/user/1', true)
  try {
    let revokeOld
    h.state.wait = new Promise((_, reject) => { revokeOld = reject })
    void h.state.wait.catch(() => {})
    const oldCheck = h.recheck()
    await settle()
    h.state.wait = null
    h.state.server = identity(2)
    const newToken = token(2)
    h.auth.setAuth({ token: newToken, ...identity(2) })
    await h.router.replace({ path: '/user/1', force: true })
    revokeOld({ response: { status: 401 } })
    await oldCheck
    assert.equal(h.auth.getToken(), newToken)
    assert.match(h.container.textContent, /private-user-2/)
  } finally {
    h.cleanup()
  }
})

test('switching accounts removes the old mounted private view before the new session is verified', async () => {
  const h = await harness()
  try {
    assert.match(h.container.textContent, /private-user-1/)
    let confirm
    h.state.wait = new Promise((resolve) => {
      confirm = resolve
    })
    h.auth.setAuth({ token: token(2), ...identity(2) })
    const navigation = h.router.replace({ path: '/user/1', force: true })
    await settle()
    assert.doesNotMatch(h.container.textContent, /private-user-1/)
    assert.match(h.container.textContent, /正在确认登录状态/)
    assert.equal(h.state.unmounts, 1)
    confirm(identity(2))
    await navigation
    await settle()
    assert.match(h.container.textContent, /private-user-2/)
    assert.equal(h.state.mounts, 2)
  } finally {
    h.cleanup()
  }
})

test('跨标签页换号尚未写入新令牌时，游客导航不会清除新账号资料', async () => {
  const h = await harness('/user/1', true)
  try {
    const next = identity(2)
    const nextToken = token(2)
    h.storage.delete('token')
    h.storage.set('user', JSON.stringify(next.user))
    h.storage.set('roles', JSON.stringify(next.roles))
    h.storage.set('permissions', JSON.stringify(next.permissions))
    h.auth.syncFromStorage()
    await h.router.replace({ path: '/user/1', force: true })
    assert.match(h.container.textContent, /guest-public/)
    assert.deepEqual(JSON.parse(h.storage.get('user')), next.user)

    h.storage.set('token', nextToken)
    h.state.server = next
    h.auth.syncFromStorage()
    await h.router.replace({ path: '/user/1', force: true })
    assert.equal(h.auth.getToken(), nextToken)
    assert.match(h.container.textContent, /private-user-2/)
  } finally {
    h.cleanup()
  }
})

test('当前标签页尚未收到换号通知时，旧会话响应也不能覆盖新账号缓存', async () => {
  const h = await harness('/user/1', true)
  try {
    let resolveOld
    h.state.wait = new Promise((resolve) => { resolveOld = resolve })
    const oldCheck = h.recheck()
    await settle()
    const next = identity(2)
    const nextToken = token(2)
    h.storage.set('user', JSON.stringify(next.user))
    h.storage.set('roles', JSON.stringify(next.roles))
    h.storage.set('permissions', JSON.stringify(next.permissions))
    h.storage.set('token', nextToken)
    resolveOld(identity(1))
    await oldCheck
    assert.equal(h.storage.get('token'), nextToken)
    assert.deepEqual(JSON.parse(h.storage.get('user')), next.user)
  } finally {
    h.cleanup()
  }
})

test('changed authorization replaces cached page data even when the account and URL stay the same', async () => {
  const h = await harness()
  try {
    assert.match(h.container.textContent, /tag-snapshot/)
    h.state.server = identity(1, ['article:list'])
    await h.router.replace({ path: '/user/1', force: true })
    await settle()
    assert.doesNotMatch(h.container.textContent, /tag-snapshot/)
    assert.match(h.container.textContent, /basic/)
    assert.equal(h.state.mounts, 2)
  } finally {
    h.cleanup()
  }
})

test('unchanged authorization preserves the mounted view during normal query navigation', async () => {
  const h = await harness()
  try {
    await h.router.push('/user/1?tab=comments')
    await settle()
    assert.equal(h.state.mounts, 1)
    assert.equal(h.state.unmounts, 0)
  } finally {
    h.cleanup()
  }
})

test('public login views stay mounted while a new login is being installed', async () => {
  const h = await harness('/login')
  try {
    h.auth.setAuth({ token: token(2), ...identity(2) })
    await settle()
    assert.equal(h.container.textContent, 'public-login')
    assert.equal(h.state.mounts, 1)
    assert.equal(h.state.unmounts, 0)
  } finally {
    h.cleanup()
  }
})

function setupComponent(relative, dependencies, props = {}) {
  const cleanups = []
  const descriptor = parse(readFileSync(new URL(relative, import.meta.url), 'utf8')).descriptor
  const compiled = compileScript(descriptor, { id: 'flow-test' })
  const component = evaluate(
    compiled.content,
    {
      vue: { ...vue, onBeforeUnmount: (callback) => cleanups.push(callback), onMounted: () => {} },
      ...dependencies,
    },
    { document: dom.window.document, setTimeout, clearTimeout },
    new URL(relative, import.meta.url),
  ).default
  return {
    view: component.setup(props, { expose() {}, emit() {} }),
    dispose: () => cleanups.forEach((callback) => callback()),
  }
}

for (const action of ['password', 'cancellation']) {
  for (const switched of [false, true]) {
    test(`${action} completion clears only its own session (account switched: ${switched})`, async () => {
      const state = { token: 'old', clears: 0, routes: [], messages: [] }
      const auth = {
        getToken: () => state.token,
        clearAuth: () => {
          state.token = ''
          state.clears++
        },
      }
      let confirm
      const request = () =>
        new Promise((resolve) => {
          confirm = resolve
        })
      const { view, dispose } = setupComponent(
        '../src/views/home/profile/ProfileInfo.vue',
        {
          './components/DeviceSessionsDialog.vue': { default: {} },
          '@/stores/auth.ts': { useAuthStore: () => auth },
          'element-plus': {
            ElMessage: {
              success: (message) => state.messages.push(message),
              error: assert.fail,
              warning: assert.fail,
            },
          },
          '@/api/auth.ts': { changePasswordApi: request },
          '@/api/user.ts': { cancelSelfAccountApi: request },
          '@/api/profile.ts': { signedProfile: (profile) => profile },
          '@/router': { replace: async (path) => state.routes.push(path) },
          '@/router/policy': policy,
          '@/utils/date.ts': { formatDateTime: () => '' },
          '@/utils/password-policy': passwordPolicy,
        },
        { isSelf: true, profile: null },
      )
      try {
        view.pwdForm.value = {
          oldPassword: 'fixture-old',
          newPassword: 'fixture-new',
          confirmPassword: 'fixture-new',
        }
        view.cancellationForm.value = { password: 'fixture-old', confirmed: true }
        const pending =
          action === 'password' ? view.submitChangePassword() : view.submitCancellation()
        if (switched) state.token = 'new'
        confirm({ code: 200, data: true })
        await pending
        assert.equal(state.clears, switched ? 0 : 1)
        assert.equal(state.token, switched ? 'new' : '')
        assert.deepEqual(state.routes, switched ? [] : ['/login'])
        assert.equal(state.messages.length, switched ? 0 : 1)
      } finally {
        dispose()
      }
    })
  }
}

test('a completed avatar upload cannot assign the former account avatar to the new account', async () => {
  let currentToken = 'old',
    confirm,
    updates = 0
  const { useUploadAvatar } = evaluate(
    readFileSync(new URL('../src/composables/useUploadAvatar.ts', import.meta.url), 'utf8'),
    {
      vue,
      'element-plus': { ElMessage: { error: assert.fail, success: assert.fail } },
      '@/api/user': {
        uploadAvatarApi: () =>
          new Promise((resolve) => {
            confirm = resolve
          }),
      },
      '../stores/auth': {
        useAuthStore: () => ({ getToken: () => currentToken, updateAvatar: () => updates++ }),
      },
    },
  )
  const { uploadAvatar } = useUploadAvatar()
  const pending = uploadAvatar({ type: 'image/png', size: 10 })
  currentToken = 'new'
  confirm({ code: 200, data: 'old-avatar.png' })
  assert.equal(await pending, undefined)
  assert.equal(updates, 0)
})

test('leaving the login form cancels its pending login before it can change the session or route', async () => {
  let signal,
    installs = 0,
    routes = 0
  const { view, dispose } = setupComponent('../src/views/login/components/LoginForm.vue', {
    'vue-router': {
      useRoute: () => ({ query: {} }),
      useRouter: () => ({ replace: () => routes++ }),
    },
    '@/router/policy': policy,
    '@/stores/auth.ts': { useAuthStore: () => ({ setAuth: () => installs++ }) },
    '@/api/auth.ts': {
      loginApi: (_form, currentSignal) =>
        new Promise((_resolve, reject) => {
          signal = currentSignal
          signal.addEventListener('abort', () => reject(new Error('cancelled')))
        }),
    },
    'element-plus': { ElMessage: { warning: assert.fail, error: assert.fail } },
    '@/constants/role.ts': { Role },
  })
  view.form.account = 'fixture'
  view.form.password = 'fixture-password'
  const pending = view.handleLogin()
  dispose()
  await pending
  assert.equal(signal.aborted, true)
  assert.equal(installs, 0)
  assert.equal(routes, 0)
})

function articleView() {
  const route = vue.reactive({ params: { id: '1' } })
  const requests = []
  const { view, dispose } = setupComponent('../src/views/home/article/detail/ArticleDetail.vue', {
    'vue-router': { useRoute: () => route },
    '@/api/article': {
      getArticleByIdApi: (id, signal) =>
        new Promise((resolve, reject) => requests.push({ id, signal, resolve, reject })),
    },
    '@/api/category': { listCategoryApi: assert.fail },
    '@/api/tag': { listTagApi: assert.fail },
    './components/ArticleHero.vue': {},
    './components/ArticleContent.vue': {},
    './components/ArticleSidebar.vue': {},
    './components/ArticleNavigation.vue': {},
    './components/ArticleComment.vue': {},
    './components/ReadingTools.vue': {},
    './components/ArticleSeriesLinks.vue': {},
    './components/ArticleQuestionPanel.vue': {},
    '@/api/user.ts': {
      getUserById: async (id) => ({ code: 200, data: { id, username: 'author' } }),
    },
    '@/stores/auth': { useAuthStore: () => ({ hasPermission: () => false }) },
  })
  return { route, requests, view, dispose }
}

test('文章问答保留已完成的上下文，换号时取消请求并清除对话', async () => {
  const auth = vue.reactive({ token: 'one', getToken() { return this.token }, hasPermission: () => true })
  const requests = []
  const { view, dispose } = setupComponent(
    '../src/views/home/article/detail/components/ArticleQuestionPanel.vue',
    {
      '@/stores/auth': { useAuthStore: () => auth },
      '@/composables/useLoginPrompt': { useLoginPrompt: () => ({ requireLogin: () => true }) },
      '@/api/article-question': {
        ArticleQuestionError: Error,
        askArticleQuestion(id, question, history, token, signal, receive) {
          return new Promise((resolve) => requests.push({ id, question, history, token, signal, receive, resolve }))
        },
      },
    },
    vue.reactive({ articleId: 72 }),
  )
  try {
    view.show()
    view.question.value = 'Redis 有什么作用？'
    const first = view.ask()
    requests[0].receive({ type: 'delta', text: '减少重复读取。' })
    requests[0].resolve()
    await first
    assert.equal(view.turns.value[0].status, 'done')
    view.question.value = '再讲讲'
    const second = view.ask()
    assert.deepEqual([...requests[1].history], ['Redis 有什么作用？'])
    auth.token = 'two'
    assert.equal(requests[1].signal.aborted, true)
    requests[1].receive({ type: 'delta', text: '旧会话响应' })
    requests[1].resolve()
    await second
    assert.equal(view.turns.value.length, 0)
    assert.equal(view.open.value, false)
  } finally {
    dispose()
  }
})

test('article parameter changes cancel the previous load and ignore its late response', async () => {
  const h = articleView()
  try {
    h.route.params.id = '2'
    await settle()
    assert.equal(h.requests[0].signal.aborted, true)
    h.requests[1].resolve({ code: 200, data: { id: 2, userId: 2 } })
    await settle()
    h.requests[0].resolve({ code: 200, data: { id: 1, userId: 1 } })
    await settle()
    assert.equal(h.view.article.value.id, 2)
    h.route.params = {}
    await settle()
    assert.equal(h.requests.length, 2)
  } finally {
    h.dispose()
  }
})

test('article loading failures are handled and can be retried', async () => {
  const h = articleView()
  try {
    h.requests[0].reject(new Error('offline'))
    await settle()
    assert.equal(h.view.loadError.value, true)
    const retry = h.view.fetchArticle()
    h.requests[1].resolve({ code: 200, data: { id: 1, userId: 1 } })
    await retry
    assert.equal(h.view.loadError.value, false)
    assert.equal(h.view.article.value.id, 1)
  } finally {
    h.dispose()
  }
})

test('unmounting the article details cancels the pending request', () => {
  const h = articleView()
  h.dispose()
  assert.equal(h.requests[0].signal.aborted, true)
})

test('取消退出保留登录和本机备份，不调用服务端撤销', async () => {
  const h = await harness()
  try {
    h.storage.set('nebula-writing-v1:1:new:tab', JSON.stringify({ time: Date.now(), draft: {} }))
    h.state.cancelExit = true
    const before = h.auth.getToken()
    assert.equal(await h.auth.logout(), false)
    assert.equal(h.auth.getToken(), before)
    assert.equal(h.state.logouts, 0)
    assert.equal(h.state.confirms, 1)
    assert.ok(h.storage.has('nebula-writing-v1:1:new:tab'))
  } finally {
    h.cleanup()
  }
})

test('确认退出清理本人所有文章备份，保留其他账号及其他本地设置', async () => {
  const h = await harness()
  try {
    for (const key of [
      'nebula-writing-v1:1:new:tab',
      'nebula-writing-v1:1:article-9:other',
      'nebula-writing-v1:2:new:tab',
    ])
      h.storage.set(key, JSON.stringify({ time: Date.now(), draft: {} }))
    h.storage.set('theme', 'dark')
    assert.equal(await h.auth.logout(), true)
    assert.equal(h.auth.getToken(), '')
    assert.equal(h.state.logouts, 1)
    assert.equal(h.storage.has('nebula-writing-v1:1:new:tab'), false)
    assert.equal(h.storage.has('nebula-writing-v1:1:article-9:other'), false)
    assert.ok(h.storage.has('nebula-writing-v1:2:new:tab'))
    assert.equal(h.storage.get('theme'), 'dark')
  } finally {
    h.cleanup()
  }
})

test('撤销失败时保留会话及编辑备份，避免离线误清', async () => {
  const h = await harness()
  try {
    h.storage.set('nebula-writing-v1:1:new:tab', JSON.stringify({ time: Date.now(), draft: {} }))
    h.state.logoutFailure = new Error('离线')
    const before = h.auth.getToken()
    assert.equal(await h.auth.logout(), false)
    assert.equal(h.auth.getToken(), before)
    assert.ok(h.storage.has('nebula-writing-v1:1:new:tab'))
  } finally {
    h.cleanup()
  }
})

test('换号清理原账号备份，但不清其他账号的恢复内容', async () => {
  const h = await harness()
  try {
    h.storage.set('nebula-writing-v1:1:new:tab', JSON.stringify({ time: Date.now(), draft: {} }))
    h.storage.set('nebula-writing-v1:2:new:tab', JSON.stringify({ time: Date.now(), draft: {} }))
    h.auth.setAuth({ token: token(2), ...identity(2) })
    assert.equal(h.storage.has('nebula-writing-v1:1:new:tab'), false)
    assert.ok(h.storage.has('nebula-writing-v1:2:new:tab'))
  } finally {
    h.cleanup()
  }
})

test('同步退出通知后不再显示旧身份，迟到的同账号登录通知不删除新备份', async () => {
  const h = await harness()
  try {
    h.storage.set('nebula-writing-v1:1:new:tab', JSON.stringify({ time: Date.now(), draft: {} }))
    h.storage.delete('token')
    // 发起退出的标签页已清理共享备份，其他标签页只同步身份并停止写入。
    privateCache.clearWritingCache(
      {
        get length() {
          return h.storage.size
        },
        key: (i) => [...h.storage.keys()][i],
        getItem: (key) => h.storage.get(key),
        removeItem: (key) => h.storage.delete(key),
      },
      1,
    )
    h.auth.syncFromStorage()
    assert.equal(h.auth.getToken(), '')
    assert.equal(h.storage.has('nebula-writing-v1:1:new:tab'), false)
    const next = token(1) + '-new'
    h.storage.set('token', next)
    h.storage.set('user', JSON.stringify(identity(1).user))
    h.storage.set('roles', '["USER"]')
    h.storage.set('permissions', '[]')
    h.auth.token = token(1)
    h.auth.user = identity(1).user
    h.storage.set('nebula-writing-v1:1:new:tab', JSON.stringify({ time: Date.now(), draft: {} }))
    h.auth.syncFromStorage()
    assert.equal(h.auth.getToken(), next)
    assert.ok(h.storage.has('nebula-writing-v1:1:new:tab'))
  } finally {
    h.cleanup()
  }
})

test('自然过期只清登录凭据，同账号重新登录仍能恢复未同步稿件', async () => {
  const h = await harness()
  try {
    h.storage.set('nebula-writing-v1:1:new:tab', JSON.stringify({ time: Date.now(), draft: {} }))
    h.auth.clearAuth()
    assert.equal(h.auth.getToken(), '')
    assert.equal(h.storage.has('token'), false)
    assert.ok(h.storage.has('nebula-writing-v1:1:new:tab'))
    h.auth.setAuth({ token: token(1), ...identity(1) })
    assert.ok(h.storage.has('nebula-writing-v1:1:new:tab'))
  } finally {
    h.cleanup()
  }
})
