package com.nebula.article.controller;

import com.nebula.article.dto.ArticleQuestionRequest;
import com.nebula.article.service.ArticleQuestionService;
import com.nebula.common.util.ClientIpResolver;
import com.nebula.common.util.SecurityUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/articles/{articleId}/questions")
@RequiredArgsConstructor
@Validated
@Tag(name = "文章问答", description = "根据当前已发布文章的正文提供流式 Mock 回答。")
public class ArticleQuestionController {
    private final ArticleQuestionService questions;
    private final ClientIpResolver ips;

    @Operation(summary = "流式回答文章问题",
            description = "需文章读取权限，只处理当前已发布文章。通过 SSE 返回回答片段、原文引用和结束事件。")
    @PreAuthorize("hasAuthority('article:list')")
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<SseEmitter> ask(
            @Parameter(description = "已发布文章编号") @PathVariable @Min(1) long articleId,
            @Valid @RequestBody ArticleQuestionRequest input,
            HttpServletRequest request) {
        SseEmitter stream = questions.ask(articleId, input, ips.getIp(request), SecurityUtils.getUserId());
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                .cacheControl(CacheControl.noStore()).header("X-Accel-Buffering", "no").body(stream);
    }
}
