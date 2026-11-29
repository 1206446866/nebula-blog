package com.nebula.article.controller;

import com.nebula.article.dto.WritingSuggestionRequest;
import com.nebula.article.service.WritingAssistantService;
import com.nebula.article.vo.WritingPreviewVO;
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
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/article-writing-assistant")
@RequiredArgsConstructor
@Tag(name = "写作助手", description = "根据当前编辑素材生成可预览的写作建议。")
public class WritingAssistantController {
    private static final String CAN_PREPARE = "(#p0.articleId() == null ? hasAuthority('article:create') : hasAuthority('article:update'))"
            + " and (#p0.task().name() != 'TAGS' or hasAuthority('tag:list'))";
    private final WritingAssistantService assistant;

    @Operation(summary = "生成写作建议",
            description = "新文章需创建权限，已有文章检查编辑权限及归属。推荐标签还需标签读取权限。外发须确认当前会话的有效预览，建议仅供预览。")
    @PreAuthorize(CAN_PREPARE)
    @PostMapping
    public ResponseEntity<Result<WritingSuggestionVO>> suggest(@RequestBody @Valid WritingSuggestionRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Result.success(assistant.suggest(request)));
    }

    @Operation(summary = "预览素材外发", description = "核对文章权限及实际外发素材，返回当前会话的一次性预览，不调用外部模型。")
    @PreAuthorize(CAN_PREPARE)
    @PostMapping("/preview")
    public ResponseEntity<Result<WritingPreviewVO>> preview(@RequestBody @Valid WritingSuggestionRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Result.success(assistant.preview(request)));
    }

    @Operation(summary = "查询写作模型选项", description = "有创建或编辑文章权限时可查询是否允许发起 DeepSeek 生成。")
    @PreAuthorize("hasAnyAuthority('article:create','article:update')")
    @GetMapping("/options")
    public ResponseEntity<Result<Options>> options() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Result.success(new Options(assistant.remoteAvailable())));
    }

    public record Options(boolean deepSeekAvailable) {}
}
