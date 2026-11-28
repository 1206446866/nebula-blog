import request from '@/utils/request'
import type { Result } from '@/types/result'

export type WritingTask = 'TITLE' | 'SUMMARY' | 'OUTLINE' | 'TAGS' | 'POLISH' | 'EXPAND'

export interface WritingSuggestionRequest {
  articleId?: number
  task: WritingTask
  title?: string
  text: string
  tags?: string[]
}

export interface WritingSuggestion {
  provider: string
  model: string
  text: string
  tags: string[]
  estimatedInputTokens: number
  estimatedOutputTokens: number
}

export const suggestWritingApi = (input: WritingSuggestionRequest, signal: AbortSignal) =>
  request.post<Result<WritingSuggestion>>('/article-writing-assistant', input, {
    signal,
    silentError: true,
  })
