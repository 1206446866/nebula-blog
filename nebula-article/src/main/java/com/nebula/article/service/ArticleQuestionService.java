package com.nebula.article.service;

import com.nebula.article.dto.ArticleQuestionRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 持有所需资源名额，在文章问答流关闭时释放。 */
public interface ArticleQuestionService {
    /**
     * 按当前已发布文章及近期提问生成流式回答。调用方须已检查当前账号的文章读取权限。
     * @param articleId 已发布文章编号
     * @param request 本轮问题及短期上下文
     * @param ip 服务端解析的可信来源 IP
     * @param userId 当前认证账号编号
     * @return 回答片段、原文引用及结束状态的 SSE 流
     */
    SseEmitter ask(long articleId, ArticleQuestionRequest request, String ip, long userId);
}
