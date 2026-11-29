import { ArticleQuestionError, postQuestionStream, readQuestionStream } from './article-question'

export interface KnowledgeSource {
  articleId: number
  editVersion: number | null
  title: string
  section: string
  startLine: number
  endLine: number
  quote: string
}

export interface KnowledgeAnswer {
  text: string
  sources: KnowledgeSource[]
}

export async function askKnowledgeQuestion(
  question: string,
  previousQuestions: string[],
  token: string,
  signal: AbortSignal,
  onProgress: (stage: 'retrieving' | 'answering') => void,
) {
  const stream = await postQuestionStream(
    '/api/knowledge/questions',
    question,
    previousQuestions,
    token,
    signal,
  )
  let answer: KnowledgeAnswer | undefined
  await readQuestionStream(stream, (type, value) => {
    if (type === 'done') return true
    if (!value || typeof value !== 'object') return false
    if (
      type === 'progress' &&
      'stage' in value &&
      (value.stage === 'retrieving' || value.stage === 'answering')
    ) {
      onProgress(value.stage)
    } else if (
      type === 'answer' &&
      'text' in value &&
      typeof value.text === 'string' &&
      'sources' in value &&
      Array.isArray(value.sources) &&
      value.sources.every(isSource)
    ) {
      answer = { text: value.text, sources: value.sources }
    } else if (type === 'error') {
      throw new ArticleQuestionError('知识库暂时无法完成检索，请稍后重试')
    }
    return false
  })
  if (!answer) throw new ArticleQuestionError('没有收到完整回答，请重试')
  return answer
}

/** 引用只允许站内文章编号、已校验的正整数行范围和纯文本。 */
function isSource(value: unknown): value is KnowledgeSource {
  if (!value || typeof value !== 'object') return false
  const source = value as Partial<KnowledgeSource>
  return (
    typeof source.articleId === 'number' &&
    Number.isSafeInteger(source.articleId) &&
    source.articleId > 0 &&
    (source.editVersion === null ||
      (typeof source.editVersion === 'number' &&
        Number.isSafeInteger(source.editVersion) &&
        source.editVersion >= 0)) &&
    typeof source.title === 'string' &&
    typeof source.section === 'string' &&
    typeof source.quote === 'string' &&
    typeof source.startLine === 'number' &&
    Number.isSafeInteger(source.startLine) &&
    source.startLine > 0 &&
    typeof source.endLine === 'number' &&
    Number.isSafeInteger(source.endLine) &&
    source.endLine >= source.startLine
  )
}
