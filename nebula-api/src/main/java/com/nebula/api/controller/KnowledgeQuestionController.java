package com.nebula.api.controller;

import com.nebula.api.knowledge.KnowledgeQuestionService;
import com.nebula.article.dto.ArticleQuestionRequest;
import com.nebula.common.util.ClientIpResolver;
import com.nebula.common.util.SecurityUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequiredArgsConstructor
@Tag(name = "知识库问答", description = "在已发布文章中跨文章检索，提供引用和 Mock 回答。")
public class KnowledgeQuestionController {
    private final KnowledgeQuestionService questions;
    private final ClientIpResolver ips;

    @Operation(summary = "流式回答知识库问题",
            description = "需文章读取权限并启用知识检索。通过 SSE 返回检索进度、回答、已复核的原文引用和结束事件。")
    @PreAuthorize("hasAuthority('article:list')")
    @PostMapping(path = "/knowledge/questions", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> ask(@Valid @RequestBody ArticleQuestionRequest input, HttpServletRequest request) {
        var stream = questions.ask(input, ips.getIp(request), SecurityUtils.getUserId());
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                .cacheControl(CacheControl.noStore()).header("X-Accel-Buffering", "no").body(stream);
    }
}
