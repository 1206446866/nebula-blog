package com.nebula.api.knowledge;

import com.nebula.article.dto.ArticleQuestionRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 用全站已发布的文章片段回答登录读者的问题。 */
public interface KnowledgeQuestionService {
    /**
     * 按账号与来源取得问答名额并开始流式检索，返回前会复核引用文章状态。
     * @param input 本轮问题与最近四轮已完成提问
     * @param ip 可信来源地址
     * @param userId 已认证且有文章读取权限的账号编号
     * @return 发送检索状态、经复核的回答和结束事件的流
     */
    SseEmitter ask(ArticleQuestionRequest input, String ip, long userId);

    record Source(long articleId, Long editVersion, String title, String section,
                  int startLine, int endLine, String quote) {}
}
