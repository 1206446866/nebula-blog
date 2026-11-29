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
