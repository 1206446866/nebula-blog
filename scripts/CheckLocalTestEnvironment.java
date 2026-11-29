import com.mybatisflex.core.MybatisFlexBootstrap;
import com.mybatisflex.core.row.Db;
import com.mybatisflex.core.row.Row;
import com.mybatisflex.core.row.RowKey;
import com.zaxxer.hikari.HikariDataSource;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import org.apache.ibatis.logging.nologging.NoLoggingImpl;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** 检查隔离测试库、迁移和 Redis。仅在业务数据已清理后删除本轮生成的搜索任务。 */
class CheckLocalTestEnvironment {
    private static final Set<String> REFERENCE_TABLES = Set.of("role", "permission", "role_permission", "search_index_state");
    private static final Set<String> REQUIRED_TABLES = Set.of("user", "user_role", "article", "article_revision",
            "article_like", "article_category", "article_tag", "comment", "comment_like", "category", "tag",
            "user_follow", "search_sync_task", "search_index_state");

    public static void main(String[] args) throws Exception {
        if (args.length != 4 || !args[1].matches("nebula_es_[0-9_]+")
                || !List.of("preflight", "finish").contains(args[0])) {
            throw new IllegalArgumentException("须指定检查阶段、专用测试库、本地 Redis 端口和数据库编号");
        }
        String database = args[1];
        int redisPort = Integer.parseInt(args[2]);
        int redisDatabase = Integer.parseInt(args[3]);
        if (redisDatabase < 13 || redisDatabase > 15) throw new IllegalArgumentException("请指定专用 Redis 测试库");

        try (var pool = new HikariDataSource()) {
            pool.setJdbcUrl("jdbc:mysql://127.0.0.1:3306/" + database + "?serverTimezone=Asia/Shanghai&connectTimeout=2000");
            pool.setUsername(readCredential("NEBULA_DB_USERNAME"));
            pool.setPassword(readCredential("NEBULA_DB_PASSWORD"));
            pool.setMaximumPoolSize(1);
            pool.setConnectionTimeout(2500);
            new MybatisFlexBootstrap().setDataSource("local-test-preflight", pool).setLogImpl(NoLoggingImpl.class).start();
            if (!database.equals(Db.selectOneBySql("SELECT DATABASE() AS name").getString("name"))) {
                throw new IllegalStateException("MySQL 实际连接的数据库与指定隔离库不同");
            }
            var tables = Db.selectListBySql("""
                    SELECT table_name AS name FROM information_schema.tables
                    WHERE table_schema=DATABASE() AND table_type='BASE TABLE'
                    """).stream().map(row -> row.getString("name")).collect(Collectors.toSet());
            if (!tables.containsAll(REQUIRED_TABLES)) {
                var missing = new java.util.TreeSet<>(REQUIRED_TABLES);
                missing.removeAll(tables);
                throw new IllegalStateException("测试库缺少表或搜索迁移：" + missing);
            }
            var occupied = tables.stream().filter(table -> !REFERENCE_TABLES.contains(table))
                    .filter(table -> !table.equals("search_sync_task")).sorted()
                    .filter(table -> count(table) != 0).toList();
            if (!occupied.isEmpty()) throw new IllegalStateException("隔离库有业务或测试数据：" + occupied);

            if (args[0].equals("preflight")) {
                if (count("search_sync_task") != 0) throw new IllegalStateException("隔离库有待处理搜索任务");
                requireMigration();
                checkRedis(redisPort, redisDatabase);
                System.out.println("LOCAL_TEST_PREFLIGHT_OK");
            } else {
                Db.deleteBySql("DELETE FROM search_sync_task");
                if (count("search_sync_task") != 0) throw new IllegalStateException("搜索任务仍有残留");
                System.out.println("LOCAL_TEST_CLEANUP_OK");
            }
        }
    }

    private static long count(String table) {
        if (!table.matches("[a-z_]+")) throw new IllegalStateException("测试库表名不符合预期");
        return Db.selectOneBySql("SELECT COUNT(*) AS total FROM `" + table + "`").getLong("total");
    }

    /** 应用账号无法读取触发器定义，使用会回滚的读写检查验证实际索引任务。 */
    private static void requireMigration() {
        if (Db.selectOneBySql("SELECT COUNT(*) AS total FROM role WHERE id IN (1,2,3) AND deleted=0")
                .getLong("total") != 3 || count("permission") == 0) {
            throw new IllegalStateException("隔离库缺少内置角色或权限定义");
        }
        Db.tx(() -> {
            var user = Row.ofKey(RowKey.AUTO).set("nid", "preflight-fixture").set("username", "预检账号")
                    .set("password", "inactive-test-value").set("status", 0).set("deleted", 0);
            Db.insert("user", user);
            var document = Row.ofKey(RowKey.AUTO).set("user_id", user.getLong("id")).set("author", "预检账号")
                    .set("title", "预检").set("content", "预检正文").set("status", 1).set("deleted", 0);
            Db.insert("article", document);
            long id = document.getLong("id");
            long inserted = searchGeneration(id);
            Db.updateBySql("UPDATE article SET title=? WHERE id=?", "预检更新", id);
            long updated = searchGeneration(id);
            Db.deleteBySql("DELETE FROM article WHERE id=?", id);
            if (updated <= inserted || searchGeneration(id) <= updated) {
                throw new IllegalStateException("搜索迁移缺少文章更新或删除触发器");
            }
            return false;
        });
        if (count("user") != 0 || count("article") != 0 || count("search_sync_task") != 0) {
            throw new IllegalStateException("迁移预检的事务未回滚");
        }
    }

    private static long searchGeneration(long article) {
        var task = Db.selectOneBySql("SELECT generation FROM search_sync_task WHERE kind='article' AND target_id=?", article);
        if (task == null) throw new IllegalStateException("搜索迁移缺少文章新增触发器");
        return task.getLong("generation");
    }

    private static void checkRedis(int port, int database) throws Exception {
        var address = RedisURI.Builder.redis("127.0.0.1", port).withDatabase(database)
                .withPassword(readCredential("NEBULA_REDIS_PASSWORD").toCharArray()).withTimeout(Duration.ofSeconds(2)).build();
        var client = RedisClient.create(address);
        try (var connection = client.connect()) {
            if (!"PONG".equals(connection.sync().ping())) throw new IllegalStateException("Redis 未通过连接验证");
        } finally {
            client.shutdown();
        }
    }

    private static String readCredential(String name) throws Exception {
        var value = Files.readString(Path.of("nebula-start", ".secrets", name)).strip();
        if (value.isEmpty()) throw new IllegalStateException("本地配置缺少 " + name);
        return value;
    }
}
