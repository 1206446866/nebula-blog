package com.nebula.api.search;

/** 知识索引异步任务及维护入口。 */
public interface KnowledgeSyncService {
    /**
     * 查询重建排队状态和当前代次积压。
     * @return 排队进度、未完成数量、用尽重试的数量及错误分类
     */
    Status status();

    /**
     * 请求从 MySQL 重新安排全部已跟踪文章，后续由后台处理。
     * 管理接口仅向超级管理员开放。
     */
    void requestRebuild();

    record Status(boolean enqueueingRebuild, long pending, long exhausted, String sampleError) {}
}
