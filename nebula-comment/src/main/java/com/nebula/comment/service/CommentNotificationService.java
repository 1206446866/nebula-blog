package com.nebula.comment.service;

import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.row.RowMapper;
import com.nebula.common.util.PageLimits;
import com.nebula.common.util.SecurityUtils;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;
import java.util.Collection;
import java.util.Collections;

/** 评论通知及其已读状态，查询始终限定当前收件人。 */
@Service
public class CommentNotificationService {
    private static final String VISIBLE = """
            FROM comment_notification n
            JOIN comment c ON c.id=n.comment_id AND c.status=0
            JOIN article a ON a.id=c.article_id AND a.status=1 AND a.deleted=0
            WHERE n.user_id=?
            """;
    private final RowMapper queries;

    public CommentNotificationService(SqlSessionTemplate sessions) {
        this.queries = sessions.getMapper(RowMapper.class);
    }

    public record Item(Long id, Long articleId, String articleTitle, String actorName, String kind,
                       String createTime, boolean read) {}

    public record Inbox(Page<Item> page, long unreadCount) {}

    /** 在评论写入的同一事务创建通知，跳过本人操作和没有收件人的历史数据。 */
    void add(Long recipient, Long actor, Long commentId, boolean reply) {
        if (recipient == null || Objects.equals(recipient, actor)) return;
        queries.insertBySql("INSERT INTO comment_notification(user_id,comment_id,kind) VALUES(?,?,?)",
                recipient, commentId, reply ? "comment_reply" : "article_comment");
    }

    /** 评论删除时清理对应通知，保留仍在讨论中的回复通知。 */
    void removeForComments(Collection<Long> ids) {
        String parameters = String.join(",", Collections.nCopies(ids.size(), "?"));
        queries.deleteBySql("DELETE FROM comment_notification WHERE comment_id IN (" + parameters + ")", ids.toArray());
    }

    /** 在同一只读快照中返回当前可见通知及未读总数。 */
    @Transactional(readOnly = true)
    public Inbox inbox(int current, int size) {
        PageLimits.requireValid(current, size);
        Long userId = SecurityUtils.getUserId();
        var counts = queries.selectOneBySql("SELECT COUNT(*) total,COUNT(*)-COUNT(n.read_at) unread " + VISIBLE, userId);
        long total = counts.getLong("total");
        long pageNumber = Math.min(current, Math.max(1, (total + size - 1) / size));
        Page<Item> page = Page.of(pageNumber, size, total);
        page.setRecords(queries.selectListBySql("""
                SELECT n.comment_id,c.article_id,a.title,n.kind,n.read_at,c.create_time,
                       (SELECT u.username FROM user u WHERE u.id=c.user_id AND u.deleted=0 AND u.status=0) actor_name
                """ + VISIBLE + "ORDER BY n.comment_id DESC LIMIT ? OFFSET ?", userId, size, (pageNumber - 1) * size)
                .stream().map(row -> new Item(row.getLong("comment_id"), row.getLong("article_id"),
                        row.getString("title"), row.getString("actor_name"), row.getString("kind"),
                        row.getString("create_time"), row.get("read_at") != null)).toList());
        return new Inbox(page, counts.getLong("unread"));
    }

    /** 标记当前用户的通知，重复请求保持同一已读时间。 */
    public void markRead(Long commentId) {
        Long userId = SecurityUtils.getUserId();
        if (commentId == null) {
            queries.updateBySql("UPDATE comment_notification SET read_at=NOW(3) WHERE user_id=? AND read_at IS NULL", userId);
        } else {
            queries.updateBySql("UPDATE comment_notification SET read_at=NOW(3) WHERE user_id=? AND comment_id=? AND read_at IS NULL",
                    userId, commentId);
        }
    }
}
