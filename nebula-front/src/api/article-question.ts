import { getHttpErrorMessage, getRetryAfterSeconds } from '@/utils/http-error'

export interface ArticleQuestionSource {
  section: string
  quote: string
}

export type ArticleQuestionEvent =
  | { type: 'delta'; text: string }
  | { type: 'sources'; sources: ArticleQuestionSource[] }

export class ArticleQuestionError extends Error {
  constructor(
    message: string,
    readonly status?: number,
  ) {
    super(message)
  }
}

/** 读取当前提问的 SSE 事件，结束或取消时归还流的读取锁。 */
export async function askArticleQuestion(
  articleId: number,
  question: string,
  previousQuestions: string[],
  token: string,
  signal: AbortSignal,
  receive: (event: ArticleQuestionEvent) => void,
) {
  const body = await postQuestionStream(
    `/api/articles/${articleId}/questions`,
    question,
    previousQuestions,
    token,
    signal,
  )
  await readArticleQuestionStream(body, receive)
}

/** 两类问答使用相同的认证、重试提示和流响应校验。 */
export async function postQuestionStream(
  path: string,
  question: string,
  previousQuestions: string[],
  token: string,
  signal: AbortSignal,
) {
  const response = await fetch(path, {
    method: 'POST',
    headers: {
      Authorization: `Bearer ${token}`,
      'Content-Type': 'application/json',
    },
    body: JSON.stringify({ question, previousQuestions }),
    signal,
  }).catch((cause: unknown) => {
    if (signal.aborted) throw cause
    throw new ArticleQuestionError('连接失败，请检查网络后重试')
  })
  if (!response.ok) {
    const data: unknown = await response.json().catch(() => null)
    const retry = getRetryAfterSeconds(response.headers.get('Retry-After'))
    const message = getHttpErrorMessage(response.status, data)
    throw new ArticleQuestionError(
      retry ? `${message}，${retry} 秒后可重试` : message,
      response.status,
    )
  }
  if (!response.body || !response.headers.get('Content-Type')?.startsWith('text/event-stream')) {
    throw new ArticleQuestionError('问答响应格式异常，请重试')
  }
  return response.body
}

/** 字节块可能在汉字、行尾或事件中间断开，收到完整事件后才解析。 */
export async function readArticleQuestionStream(
  body: ReadableStream<Uint8Array>,
  receive: (event: ArticleQuestionEvent) => void,
) {
  await readQuestionStream(body, (type, value) => acceptEvent(type, value, receive))
}

/** 逐个读取命名 SSE 事件并限制缓存大小，断开和取消时均释放读取锁。 */
export async function readQuestionStream(
  body: ReadableStream<Uint8Array>,
  receive: (type: string, value: unknown) => boolean,
) {
  const reader = body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  let type = ''
  let data: string[] = []
  try {
    while (true) {
      const { value, done } = await reader.read()
      if (done) throw new ArticleQuestionError('回答中断，请重新提问')
      buffer += decoder.decode(value, { stream: true })
      const lines = buffer.split(/\r?\n/)
      buffer = lines.pop() || ''
      for (const line of lines) {
        if (line.startsWith('event:')) type = line.slice(6).trim()
        if (line.startsWith('data:')) data.push(line.slice(5).replace(/^ /, ''))
        if (line !== '') continue
        const payload = data.join('\n')
        if (payload.length > 32_768) throw new ArticleQuestionError('问答响应格式异常，请重试')
        if (payload && receive(type, JSON.parse(payload) as unknown)) return
        type = ''
        data = []
      }
      if (buffer.length > 32_768 || data.join('\n').length > 32_768) {
        throw new ArticleQuestionError('问答响应格式异常，请重试')
      }
    }
  } finally {
    void reader.cancel().catch(() => {})
    reader.releaseLock()
  }
}

function acceptEvent(type: string, value: unknown, receive: (event: ArticleQuestionEvent) => void) {
  if (type === 'done') return true
  if (type === 'sources' && Array.isArray(value)) {
    const sources = value.filter(
      (entry): entry is ArticleQuestionSource =>
        !!entry && typeof entry.section === 'string' && typeof entry.quote === 'string',
    )
    receive({ type, sources })
  } else if (
    type === 'delta' &&
    value &&
    typeof value === 'object' &&
    'text' in value &&
    typeof value.text === 'string'
  ) {
    receive({ type, text: value.text })
  } else if (type === 'error') {
    throw new ArticleQuestionError('暂时无法完成文章问答，请稍后重试')
  }
  return false
}
