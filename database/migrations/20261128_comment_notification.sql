-- 站内通知只保存收件人和评论编号，读取时重新检查来源的可见性。
CREATE TABLE IF NOT EXISTS comment_notification (
  user_id BIGINT NOT NULL,
  comment_id BIGINT NOT NULL,
  kind VARCHAR(20) NOT NULL,
  read_at DATETIME(3) NULL,
  PRIMARY KEY (user_id, comment_id),
  KEY idx_comment_notification_unread (user_id, read_at, comment_id),
  KEY idx_comment_notification_comment (comment_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
