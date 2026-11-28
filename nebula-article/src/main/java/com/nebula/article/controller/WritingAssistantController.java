package com.nebula.article.controller;

import com.nebula.article.dto.WritingSuggestionRequest;
import com.nebula.article.service.WritingAssistantService;
import com.nebula.article.vo.WritingSuggestionVO;
import com.nebula.common.result.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/article-writing-assistant")
@RequiredArgsConstructor
@Tag(name = "写作助手", description = "根据当前编辑素材生成可预览的写作建议。")
public class WritingAssistantController {
    private final WritingAssistantService assistant;

    @Operation(summary = "生成写作建议",
            description = "新文章需创建权限，已有文章需编辑权限并检查归属。返回 Mock 建议和估算用量，不写入文章。")
    @PreAuthorize("#p0.articleId() == null ? hasAuthority('article:create') : hasAuthority('article:update')")
    @PostMapping
    public ResponseEntity<Result<WritingSuggestionVO>> suggest(@RequestBody @Valid WritingSuggestionRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Result.success(assistant.suggest(request)));
    }
}
