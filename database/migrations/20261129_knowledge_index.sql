-- 事务内只记录文章变化。已完成任务保留版本号和重建所需的文章编号。
CREATE TABLE IF NOT EXISTS knowledge_sync_task (
    article_id BIGINT PRIMARY KEY,
    generation BIGINT NOT NULL DEFAULT 1,
    applied_generation BIGINT NOT NULL DEFAULT 0,
    dirty TINYINT NOT NULL DEFAULT 1,
    attempts INT NOT NULL DEFAULT 0,
    last_error VARCHAR(64) NULL,
    next_attempt_at DATETIME(6) NULL DEFAULT CURRENT_TIMESTAMP(6),
    lease_token CHAR(36) NULL,
    lease_until DATETIME(6) NULL,
    INDEX idx_knowledge_pending(dirty, next_attempt_at, article_id)
) ENGINE=InnoDB CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS knowledge_index_state (
    id INT PRIMARY KEY,
    rebuild_cursor BIGINT NOT NULL DEFAULT 0,
    rebuild_through BIGINT NULL
) ENGINE=InnoDB CHARSET=utf8mb4;
INSERT IGNORE INTO knowledge_index_state(id) VALUES(1);

CREATE TRIGGER nebula_knowledge_article_i AFTER INSERT ON `article` FOR EACH ROW
INSERT INTO knowledge_sync_task(article_id)
SELECT NEW.id FROM DUAL WHERE NEW.status=1 AND NEW.deleted=0
ON DUPLICATE KEY UPDATE generation=generation+1,dirty=1,attempts=0,last_error=NULL,next_attempt_at=CURRENT_TIMESTAMP(6);

CREATE TRIGGER nebula_knowledge_article_u AFTER UPDATE ON `article` FOR EACH ROW
INSERT INTO knowledge_sync_task(article_id)
SELECT NEW.id FROM DUAL
WHERE ((OLD.status=1 AND OLD.deleted=0) <> (NEW.status=1 AND NEW.deleted=0))
    OR (NEW.status=1 AND NEW.deleted=0 AND NOT (BINARY OLD.content <=> BINARY NEW.content))
ON DUPLICATE KEY UPDATE generation=generation+1,dirty=1,attempts=0,last_error=NULL,next_attempt_at=CURRENT_TIMESTAMP(6);

CREATE TRIGGER nebula_knowledge_article_d AFTER DELETE ON `article` FOR EACH ROW
INSERT INTO knowledge_sync_task(article_id)
SELECT OLD.id FROM DUAL WHERE OLD.status=1 AND OLD.deleted=0
ON DUPLICATE KEY UPDATE generation=generation+1,dirty=1,attempts=0,last_error=NULL,next_attempt_at=CURRENT_TIMESTAMP(6);

-- 补齐已有发布文章。再次执行时保留已跟踪的任务和版本。
INSERT INTO knowledge_sync_task(article_id)
SELECT id FROM `article` WHERE id>0 AND status=1 AND deleted=0
ON DUPLICATE KEY UPDATE article_id=knowledge_sync_task.article_id;
