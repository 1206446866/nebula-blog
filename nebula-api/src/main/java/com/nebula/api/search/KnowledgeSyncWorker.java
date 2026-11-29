package com.nebula.api.search;

import com.nebula.api.pythonai.PythonAiException;
import com.nebula.common.exception.ResourceLimitException;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;

/** 知识索引联网处理运行在独立线程，领取与确认只使用短数据库操作。 */
class KnowledgeSyncWorker implements KnowledgeSyncService {
    private final KnowledgeSyncStore tasks;
    private final KnowledgeSearchServiceImpl knowledge;

    KnowledgeSyncWorker(KnowledgeSyncStore tasks, KnowledgeSearchServiceImpl knowledge) {
        this.tasks = tasks;
        this.knowledge = knowledge;
    }

    @Override
    public Status status() {
        return tasks.status();
    }

    @Override
    public void requestRebuild() {
        tasks.requestRebuild();
    }

    /** 每轮推进一段重建游标，再处理最多一篇文章；进程退出时租约允许后继接管。 */
    @Scheduled(scheduler = "nebulaKnowledgeScheduler", fixedDelay = 1000)
    public void tick() {
        tasks.enqueueRebuildBatch();
        var task = tasks.claim();
        if (task == null) return;
        try {
            if (knowledge.synchronize(task.articleId(), task.generation(), () -> tasks.current(task))) {
                tasks.complete(task);
            }
        } catch (RuntimeException failure) {
            tasks.fail(task, failureCode(failure));
        } finally {
            tasks.release(task);
        }
    }

    /** 仅保留错误分类，避免保存远端响应、文章内容或连接配置。 */
    private String failureCode(RuntimeException failure) {
        if (failure instanceof PythonAiException python) return "PYTHON_" + python.getKind().name();
        if (failure instanceof ResourceLimitException limit && limit.getHttpStatus() == 503)
            return "DEPENDENCY_UNAVAILABLE";
        if (failure instanceof DataAccessException) return "DATABASE_UNAVAILABLE";
        if (failure instanceof IllegalArgumentException) return "ARTICLE_CONTENT_UNSUPPORTED";
        return "SYNC_FAILED";
    }
}
