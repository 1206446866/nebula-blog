import request from '@/utils/request'
import type { Page } from '@/types/page'
import type { Result } from '@/types/result'

export interface CommentNotification {
  id: number
  articleId: number
  articleTitle: string
  actorName: string | null
  kind: 'article_comment' | 'comment_reply'
  createTime: string | null
  read: boolean
}

export interface CommentInbox {
  page: Page<CommentNotification>
  unreadCount: number
}

export const getCommentInbox = (current: number, signal: AbortSignal) =>
  request.get<Result<CommentInbox>>('/notifications/comments', { params: { current }, signal, silentError: true })

export const markCommentNotificationsRead = (id?: number) =>
  request.put<Result<boolean>>('/notifications/comments/read', null, { params: { id } })
