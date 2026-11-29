import request from '@/utils/request'
import type { Result } from '@/types/result'

export type WritingTask = 'TITLE' | 'SUMMARY' | 'OUTLINE' | 'TAGS' | 'POLISH' | 'EXPAND'

export interface WritingSuggestionRequest {
  articleId?: number
  task: WritingTask
  title?: string
  text: string
  tags?: string[]
  externalConsent?: true
  previewId?: string
}

export interface WritingPreview {
  previewId: string
  title: string
  text: string
  tags: string[]
}

export interface WritingUsage {
  inputTokens: number
  outputTokens: number
  totalTokens: number
  cachedInputTokens?: number | null
}

export interface WritingSuggestion {
  provider: string
  model: string
  text: string
  tags: string[]
  estimatedInputTokens: number
  estimatedOutputTokens: number
  titles?: string[]
  usage?: WritingUsage | null
}

export const getWritingOptionsApi = (signal: AbortSignal) =>
  request.get<Result<{ deepSeekAvailable: boolean }>>('/article-writing-assistant/options', {
    signal,
    silentError: true,
  })

export const prepareWritingPreviewApi = (input: WritingSuggestionRequest, signal: AbortSignal) =>
  request.post<Result<WritingPreview>>('/article-writing-assistant/preview', input, {
    signal,
    silentError: true,
  })

export const suggestWritingApi = (input: WritingSuggestionRequest, signal: AbortSignal) =>
  request.post<Result<WritingSuggestion>>('/article-writing-assistant', input, {
    signal,
    silentError: true,
    ...(input.externalConsent ? { timeout: 123_000 } : {}),
  })
