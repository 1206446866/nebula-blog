package com.nebula.api.controller;

import com.nebula.api.search.KnowledgeSyncService;
import com.nebula.common.result.Result;
import com.nebula.common.util.SecurityUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/search/knowledge/index")
@PreAuthorize("hasRole('SUPER_ADMIN')")
@ConditionalOnProperty(prefix = "nebula", name = {"knowledge.enabled", "python-ai.enabled", "knowledge.synchronization-enabled"},
        havingValue = "true")
@Tag(name = "知识索引维护", description = "仅超级管理员查看同步状态和申请从 MySQL 重建。")
public class KnowledgeIndexController {
    private final KnowledgeSyncService sync;

    public KnowledgeIndexController(KnowledgeSyncService sync) {
        this.sync = sync;
    }

    @Operation(summary = "查询知识索引同步状态", description = "返回重建排队状态、未完成任务数和失败分类。")
    @GetMapping("/status")
    public Result<KnowledgeSyncService.Status> status() {
        SecurityUtils.requireSuperAdmin();
        return Result.success(sync.status());
    }

    @Operation(summary = "申请重建知识索引", description = "后台从 MySQL 读取当前发布正文，重新处理失败任务并清理已跟踪的旧向量。")
    @PostMapping("/rebuild")
    public Result<KnowledgeSyncService.Status> rebuild() {
        SecurityUtils.requireSuperAdmin();
        sync.requestRebuild();
        return Result.success(sync.status());
    }
}
