import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import vm from 'node:vm'
import ts from 'typescript'
import * as httpError from '../src/utils/http-error.ts'

const file = new URL('../src/api/article-question.ts', import.meta.url)
const { outputText } = ts.transpileModule(readFileSync(file, 'utf8'), {
  compilerOptions: { module: ts.ModuleKind.CommonJS },
})
const module = { exports: {} }
vm.runInNewContext(outputText, {
  module,
  exports: module.exports,
  TextDecoder,
  require(name) {
    assert.equal(name, '@/utils/http-error')
    return httpError
  },
})
const { readArticleQuestionStream } = module.exports

function byteStream(value, stride = 2) {
  const bytes = new TextEncoder().encode(value)
  let offset = 0
  return new ReadableStream({
    pull(controller) {
      if (offset >= bytes.length) controller.close()
      else {
        controller.enqueue(bytes.slice(offset, offset + stride))
        offset += stride
      }
    },
  })
}

test('文章问答依次解析跨字节块的回答、引用和完成事件', async () => {
  const stream = byteStream(
    'event:delta\r\ndata:{"text":"缓存"}\r\n\r\n' +
      'event:sources\ndata:[{"section":"正文","quote":"缓存减少重复读取"}]\n\n' +
      'event:done\ndata:{"provider":"mock"}\n\n',
  )
  const events = []
  await readArticleQuestionStream(stream, (event) => events.push(event))
  assert.deepEqual(JSON.parse(JSON.stringify(events)), [
    { type: 'delta', text: '缓存' },
    { type: 'sources', sources: [{ section: '正文', quote: '缓存减少重复读取' }] },
  ])
})

test('文章问答收到未结束的响应时标记回答中断', async () => {
  const stream = byteStream('event:delta\ndata:{"text":"半段回答"}\n\n')
  const events = []
  await assert.rejects(
    () => readArticleQuestionStream(stream, (event) => events.push(event)),
    /回答中断/,
  )
  assert.equal(events[0].text, '半段回答')
})

const knowledgeModule = new URL('../src/api/knowledge-question.ts', import.meta.url)
const { outputText: knowledgeOutput } = ts.transpileModule(readFileSync(knowledgeModule, 'utf8'), {
  compilerOptions: { module: ts.ModuleKind.CommonJS },
})

function knowledgeClient(events) {
  const target = { exports: {} }
  vm.runInNewContext(knowledgeOutput, {
    module: target,
    exports: target.exports,
    require(name) {
      assert.equal(name, './article-question')
      return {
        ...module.exports,
        postQuestionStream: async (path) => {
          assert.equal(path, '/api/knowledge/questions')
          return byteStream(events)
        },
      }
    },
  })
  return target.exports.askKnowledgeQuestion
}

test('知识库问答在完成事件后返回同一批回答和引用', async () => {
  const source = {
    articleId: 7,
    editVersion: 0,
    title: '线程安全',
    section: '并发',
    startLine: 3,
    endLine: 5,
    quote: '使用互斥锁。',
  }
  const ask = knowledgeClient(
    'event:progress\ndata:{"stage":"retrieving"}\n\n' +
      `event:answer\ndata:${JSON.stringify({ text: '查看引用', sources: [source] })}\n\n` +
      'event:done\ndata:{"provider":"mock"}\n\n',
  )
  const progress = []
  const answer = await ask('怎样加锁？', [], '测试', new AbortController().signal, (stage) =>
    progress.push(stage),
  )
  assert.deepEqual(progress, ['retrieving'])
  assert.deepEqual(JSON.parse(JSON.stringify(answer)), { text: '查看引用', sources: [source] })
})

test('知识库问答在流中断时不返回已经收到的回答', async () => {
  const ask = knowledgeClient('event:answer\ndata:{"text":"未完成","sources":[]}\n\n')
  await assert.rejects(
    () => ask('问题', [], '测试', new AbortController().signal, () => {}),
    /回答中断/,
  )
})
