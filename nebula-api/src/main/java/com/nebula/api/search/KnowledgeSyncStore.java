package com.nebula.api.search;

import com.mybatisflex.core.row.Row;
import com.mybatisflex.core.row.RowMapper;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** 用 MySQL 保留文章版本、处理租约和重建游标。 */
class KnowledgeSyncStore {
    static final int MAX_ATTEMPTS = 5;
    private static final List<Integer> RETRY_SECONDS = List.of(2, 8, 30, 90);
    private static final int REBUILD_BATCH = 100;
    private static final String OWNED = " WHERE article_id=? AND generation=? AND lease_token=?";
    private final RowMapper queries;

    KnowledgeSyncStore(SqlSessionTemplate sessions) {
        queries = sessions.getMapper(RowMapper.class);
    }

    record Task(long articleId, long generation, int attempt, String token) {}

    /** 每轮最多领取一篇文章。租约过期后允许其他进程接手，领取本身计入失败预算。 */
    Task claim() {
        String due = """
                dirty=1 AND next_attempt_at<=CURRENT_TIMESTAMP(6)
                AND (lease_until IS NULL OR lease_until<=CURRENT_TIMESTAMP(6))
                """;
        Row row = one("SELECT article_id,generation,attempts FROM knowledge_sync_task WHERE " + due
                + " ORDER BY next_attempt_at,article_id LIMIT 1");
        if (row == null) return null;
        long id = row.getLong("article_id");
        long generation = row.getLong("generation");
        int previousAttempts = row.getInt("attempts");
        if (previousAttempts >= MAX_ATTEMPTS) {
            queries.updateBySql("""
                    UPDATE knowledge_sync_task SET next_attempt_at=NULL,last_error='LEASE_EXPIRED',
                    lease_token=NULL,lease_until=NULL WHERE article_id=? AND generation=? AND attempts=? AND
                    """ + due, id, generation, previousAttempts);
            return null;
        }
        String token = UUID.randomUUID().toString();
        int claimed = queries.updateBySql("""
                UPDATE knowledge_sync_task SET lease_token=?,lease_until=DATE_ADD(CURRENT_TIMESTAMP(6), INTERVAL 8 MINUTE),
                attempts=attempts+1 WHERE article_id=? AND generation=? AND attempts=? AND
                """ + due, token, id, generation, previousAttempts);
        return claimed == 1 ? new Task(id, generation, previousAttempts + 1, token) : null;
    }

    /** 在提交外部写入前确认当前任务版本和租约。八分钟覆盖现有客户端最坏分批请求时间。 */
    boolean current(Task task) {
        return one("SELECT article_id FROM knowledge_sync_task" + OWNED + " AND lease_until>CURRENT_TIMESTAMP(6)",
                task.articleId(), task.generation(), task.token()) != null;
    }

    /** 确认当前版本全部写入并清理完毕，过期进程不能确认后来领取的任务。 */
    void complete(Task task) {
        queries.updateBySql("""
                UPDATE knowledge_sync_task SET applied_generation=generation,dirty=0,attempts=0,last_error=NULL,
                next_attempt_at=NULL,lease_token=NULL,lease_until=NULL
                """.stripTrailing() + OWNED + " AND lease_until>CURRENT_TIMESTAMP(6)",
                task.articleId(), task.generation(), task.token());
    }

    /** 短暂故障延迟重试，第五次失败后等待重建或下次文章变更。 */
    void fail(Task task, String code) {
        Integer delay = task.attempt() >= MAX_ATTEMPTS ? null : RETRY_SECONDS.get(task.attempt() - 1);
        queries.updateBySql("""
                UPDATE knowledge_sync_task SET last_error=?,next_attempt_at=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6)),
                lease_token=NULL,lease_until=NULL
                """.stripTrailing() + OWNED, code, delay, task.articleId(), task.generation(), task.token());
    }

    /** 仅释放本次领取的令牌，更新期间记录的新任务仍可立即领取。 */
    void release(Task task) {
        queries.updateBySql("UPDATE knowledge_sync_task SET lease_token=NULL,lease_until=NULL WHERE article_id=? AND lease_token=?",
                task.articleId(), task.token());
    }

    /** 只接受当前版本已完整同步的向量，候选数量由知识检索入口限制。 */
    Map<Long, Long> applied(Set<Long> articleIds) {
        if (articleIds.isEmpty()) return Map.of();
        String placeholders = String.join(",", Collections.nCopies(articleIds.size(), "?"));
        return queries.selectListBySql("SELECT article_id,generation FROM knowledge_sync_task WHERE dirty=0 AND applied_generation=generation AND article_id IN ("
                        + placeholders + ")", articleIds.toArray()).stream()
                .collect(Collectors.toMap(row -> row.getLong("article_id"), row -> row.getLong("generation")));
    }

    /** 请求重放已有文章，游标内重复的请求合并，新文章由事务触发器登记。 */
    void requestRebuild() {
        queries.updateBySql("""
                UPDATE knowledge_index_state SET rebuild_cursor=0,
                rebuild_through=(SELECT COALESCE(MAX(article_id),0) FROM knowledge_sync_task)
                WHERE id=1 AND rebuild_through IS NULL
                """);
    }

    /** 每轮最多重新排队 100 篇，进程重启后接续游标。已排队任务依旧按常规预算处理。 */
    @Transactional(timeout = 3)
    public void enqueueRebuildBatch() {
        Row state = one("SELECT rebuild_cursor,rebuild_through FROM knowledge_index_state WHERE id=1 AND rebuild_through IS NOT NULL FOR UPDATE");
        if (state == null) return;
        long cursor = state.getLong("rebuild_cursor");
        long through = state.getLong("rebuild_through");
        List<Row> batch = queries.selectListBySql("""
                SELECT article_id FROM knowledge_sync_task WHERE article_id>? AND article_id<=?
                ORDER BY article_id LIMIT ?
                """, cursor, through, REBUILD_BATCH);
        long next = batch.isEmpty() ? cursor : batch.get(batch.size() - 1).getLong("article_id");
        queries.updateBySql("""
                UPDATE knowledge_sync_task SET generation=generation+1,dirty=1,attempts=0,last_error=NULL,
                next_attempt_at=CURRENT_TIMESTAMP(6) WHERE article_id>? AND article_id<=?
                """, cursor, next);
        queries.updateBySql("UPDATE knowledge_index_state SET rebuild_cursor=?,rebuild_through=? WHERE id=1",
                next, next >= through || batch.size() < REBUILD_BATCH ? null : through);
    }

    /** 返回持久化积压和失败分类，管理接口用来确认重建及重试进展。 */
    KnowledgeSyncService.Status status() {
        Row state = one("SELECT id,rebuild_through FROM knowledge_index_state WHERE id=1");
        Row tasks = one("""
                SELECT COUNT(*) AS pending,COALESCE(SUM(next_attempt_at IS NULL),0) AS exhausted,
                MAX(last_error) AS sample_error FROM knowledge_sync_task WHERE dirty=1
                """);
        return new KnowledgeSyncService.Status(state.get("rebuild_through") != null,
                tasks.getLong("pending"), tasks.getLong("exhausted"), tasks.getString("sample_error"));
    }

    /** 使用当前 Spring 会话与事务执行固定的单行查询。 */
    private Row one(String sql, Object... args) {
        List<Row> rows = queries.selectListBySql(sql, args);
        return rows.isEmpty() ? null : rows.get(0);
    }
}
