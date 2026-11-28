package com.nebula.comment.controller;

import com.nebula.comment.service.CommentNotificationService;
import com.nebula.common.result.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@Validated
@RestController
@RequestMapping("/notifications/comments")
@PreAuthorize("isAuthenticated()")
@RequiredArgsConstructor
@Tag(name = "站内评论通知", description = "本人收到的新评论与回复通知。")
public class CommentNotificationController {
    private final CommentNotificationService notifications;

    @Operation(summary = "分页读取本人评论通知", description = "只返回当前可见的评论通知和未读总数。")
    @GetMapping
    public Result<CommentNotificationService.Inbox> inbox(
            @Parameter(description = "页码，从1开始") @RequestParam(defaultValue = "1") @Min(1) int current,
            @Parameter(description = "每页条数") @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return Result.success(notifications.inbox(current, size));
    }

    @Operation(summary = "标记本人评论通知为已读", description = "省略评论编号时标记全部；重复操作和无对应通知均返回成功。")
    @PutMapping("/read")
    public Result<Boolean> read(@Parameter(description = "评论编号，可省略") @RequestParam(required = false) @Min(1) Long id) {
        notifications.markRead(id);
        return Result.success(true);
    }
}
