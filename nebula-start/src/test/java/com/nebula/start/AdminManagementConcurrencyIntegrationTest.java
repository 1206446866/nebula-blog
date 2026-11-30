package com.nebula.start;

import com.mybatisflex.core.query.QueryWrapper;
import com.mybatisflex.core.row.Db;
import com.nebula.article.dto.CreateArticleDto;
import com.nebula.article.dto.UpdateArticleDto;
import com.nebula.article.entity.Article;
import com.nebula.article.mapper.ArticleMapper;
import com.nebula.article.service.ArticleCatalogReferences;
import com.nebula.article.service.ArticleRevisionService;
import com.nebula.article.service.ArticleService;
import com.nebula.auth.AuthUserBuilder;
import com.nebula.category.dto.UpdateCategoryDTO;
import com.nebula.category.entity.Category;
import com.nebula.category.mapper.CategoryMapper;
import com.nebula.category.service.CategoryService;
import com.nebula.comment.dto.CommentLikeDto;
import com.nebula.comment.entity.Comment;
import com.nebula.comment.mapper.CommentMapper;
import com.nebula.comment.service.CommentService;
import com.nebula.common.exception.BusinessException;
import com.nebula.common.mail.service.MailService;
import com.nebula.common.redis.RedisService;
import com.nebula.role.dto.SaveRolePermissionsDto;
import com.nebula.role.entity.Role;
import com.nebula.role.entity.RolePermission;
import com.nebula.role.mapper.PermissionMapper;
import com.nebula.role.mapper.RoleMapper;
import com.nebula.role.mapper.RolePermissionMapper;
import com.nebula.role.service.PermissionService;
import com.nebula.role.service.RoleService;
import com.nebula.tag.entity.Tag;
import com.nebula.tag.mapper.TagMapper;
import com.nebula.tag.service.TagService;
import com.nebula.user.entity.User;
import com.nebula.user.entity.UserRole;
import com.nebula.user.dto.EditUserDTO;
import com.nebula.user.mapper.UserMapper;
import com.nebula.user.mapper.UserRoleMapper;
import com.nebula.user.service.UserService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.apache.ibatis.exceptions.PersistenceException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.LongStream;

import static com.nebula.article.entity.table.ArticleTableDef.ARTICLE;
import static com.nebula.common.constant.redisKey.ArticleRedisKey.*;
import static com.nebula.role.entity.table.PermissionTableDef.PERMISSION;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Committed, isolated fixtures exercise real InnoDB locking and after-commit callbacks. */
@SpringBootTest
class AdminManagementConcurrencyIntegrationTest extends JwtIntegrationTestSupport {
    @Autowired UserMapper users;
    @Autowired UserRoleMapper userRoles;
    @Autowired UserService userService;
    @Autowired TransactionTemplate transaction;
    @MockitoSpyBean ArticleMapper articles;
    @Autowired CategoryMapper categories;
    @Autowired TagMapper tags;
    @Autowired CommentMapper comments;
    @MockitoSpyBean RoleMapper roles;
    @Autowired PermissionMapper permissions;
    @Autowired RolePermissionMapper rolePermissions;
    @Autowired ArticleService articleService;
    @Autowired ArticleRevisionService revisions;
    @Autowired CommentService commentService;
    @Autowired CategoryService categoryService;
    @Autowired TagService tagService;
    @Autowired RoleService roleService;
    @Autowired PermissionService permissionService;
    @Autowired AuthUserBuilder principals;
    @MockitoSpyBean ArticleCatalogReferences references;
    @MockitoSpyBean RedisService cache;
    @Autowired StringRedisTemplate redis;
    @MockitoBean MailService mail;

    private final List<Long> categoryIds = new ArrayList<>();
    private final List<Long> tagIds = new ArrayList<>();
    private final List<Long> commentIds = new ArrayList<>();
    private final List<Long> roleIds = new ArrayList<>();
    private final List<Long> accountIds = new ArrayList<>();
    private final List<CountDownLatch> releases = new ArrayList<>();
    private final ExecutorService workers = Executors.newFixedThreadPool(6);
    private String marker;
    private User root;

    @BeforeEach void setup() {
        marker = "mc_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        root = User.create().setNid(marker).setUsername(marker).setPassword("isolated-committed-fixture").setStatus(0).setDeleted(0);
        users.insert(root); userRoles.insert(UserRole.create().setUserId(root.getId()).setRoleId(1L));
    }

    @AfterEach void cleanup() throws Exception {
        releases.forEach(CountDownLatch::countDown);
        workers.shutdownNow(); assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
        SecurityContextHolder.clearContext();
        for (var row : Db.selectListBySql("SELECT id FROM article WHERE user_id=?", root.getId())) {
            Long id = row.getLong("id");
            for (var comment : Db.selectListBySql("SELECT id FROM comment WHERE article_id=?", id)) {
                Db.deleteByMap("comment_like", Map.of("comment_id", comment.getLong("id")));
                Db.deleteById("comment", "id", comment.getLong("id"));
            }
            redis.delete(List.of(ARTICLE_DETAIL + id, ARTICLE_VIEW + id + ":" + root.getId()));
            Db.deleteByMap("article_category", Map.of("article_id", id));
            Db.deleteByMap("article_tag", Map.of("article_id", id));
            Db.deleteByMap("article_like", Map.of("article_id", id));
            Db.deleteByMap("article_revision", Map.of("article_id", id));
            Db.deleteById("article", "id", id);
        }
        for (Long id : commentIds) { Db.deleteByMap("comment_like", Map.of("comment_id", id)); Db.deleteById("comment", "id", id); }
        for (Long id : categoryIds) Db.deleteById("category", "id", id);
        for (Long id : tagIds) Db.deleteById("tag", "id", id);
        for (Long id : roleIds) {
            Db.deleteByMap("user_role", Map.of("role_id", id));
            Db.deleteByMap("role_permission", Map.of("role_id", id));
            Db.deleteById("role", "id", id);
        }
        Db.deleteByMap("user_role", Map.of("user_id", root.getId())); Db.deleteById("user", "id", root.getId());
        for (Long id : accountIds) {
            Db.deleteByMap("user_role", Map.of("user_id", id));
            Db.deleteById("user", "id", id);
        }
        verifyNoInteractions(mail);
    }

    private <T> T asRoot(Callable<T> action) throws Exception {
        return asAccount(root, action);
    }

    private <T> T asAccount(User account, Callable<T> action) throws Exception {
        var principal = principals.createLoginUser(account);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
        try { return action.call(); } finally { SecurityContextHolder.clearContext(); }
    }

    private <T> Future<T> start(String name, Callable<T> action) {
        return workers.submit(() -> { Thread.currentThread().setName(name + marker); return asRoot(action); });
    }

    private User account(String suffix, long roleId) {
        var account = User.create().setNid(marker + suffix).setUsername(marker + suffix)
                .setPassword("isolated-committed-fixture").setStatus(0).setDeleted(0);
        users.insert(account);
        accountIds.add(account.getId());
        userRoles.insert(UserRole.create().setUserId(account.getId()).setRoleId(roleId));
        return account;
    }

    private Category category() {
        return category("");
    }

    private Category category(String suffix) {
        var category = Category.create().setName(marker + suffix).setDescription("Committed fixture").setDeleted(0);
        categories.insert(category); categoryIds.add(category.getId()); return category;
    }

    private Tag tag() {
        var tag = Tag.create().setName(marker).setDescription("Committed fixture").setDeleted(0);
        tags.insert(tag); tagIds.add(tag.getId()); return tag;
    }

    private Article article() {
        var article = Article.create().setUserId(root.getId()).setAuthor(root.getUsername()).setTitle(marker)
                .setContent("original").setStatus(1).setDeleted(0).setLikeCount(0).setViewCount(0L);
        articles.insert(article); return article;
    }

    private void pause(CountDownLatch entered, CountDownLatch release) throws InterruptedException {
        entered.countDown(); assertTrue(release.await(8, TimeUnit.SECONDS));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void accountManagementRechecksRoleAfterConcurrentPromotion(boolean delete) throws Exception {
        var admin = account("a", 2L);
        var target = account("t", 3L);
        var promoted = new CountDownLatch(1);
        var committing = new CountDownLatch(1);
        var snapshotRead = new CountDownLatch(1);
        releases.add(committing);
        var edit = new EditUserDTO();
        edit.setId(target.getId());
        edit.setUsername(target.getUsername());
        edit.setRoleIds(List.of(1L));
        var promotion = start("account-role", () -> transaction.execute(status -> {
            assertTrue(userService.editUser(edit));
            try {
                pause(promoted, committing);
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("等待角色事务时被中断", failure);
            }
            return true;
        }));
        try {
            assertTrue(promoted.await(5, TimeUnit.SECONDS));
            var repeatableRead = new TransactionTemplate(Objects.requireNonNull(transaction.getTransactionManager()));
            repeatableRead.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            var mutation = workers.submit(() -> asAccount(admin, () -> repeatableRead.execute(status -> {
                // 先建立旧事务快照，释放提升事务后也能检验加锁读取是否看到新角色。
                assertEquals(0L, Db.selectOneBySql("SELECT COUNT(*) AS total FROM user_role WHERE user_id=? AND role_id=1",
                        target.getId()).getLong("total"));
                snapshotRead.countDown();
                return delete ? userService.deleteUserById(target.getId()) : userService.switchStatusById(target.getId(), 1);
            })));
            assertTrue(snapshotRead.await(5, TimeUnit.SECONDS));
            committing.countDown();
            assertTrue(promotion.get(5, TimeUnit.SECONDS));
            assertInstanceOf(AccessDeniedException.class,
                    assertThrows(ExecutionException.class, () -> mutation.get(5, TimeUnit.SECONDS)).getCause());
            assertEquals(0, users.selectOneById(target.getId()).getStatus());
            assertEquals(0L, users.selectOneById(target.getId()).currentSessionVersion());
        } finally {
            committing.countDown();
        }
    }

    @Test void concurrentStatusChangesLeaveOneActiveSuperAdmin() throws Exception {
        var other = account("r", 1L);
        long active = Db.selectOneBySql("""
                SELECT COUNT(*) AS total FROM user u JOIN user_role r ON r.user_id=u.id
                WHERE r.role_id=1 AND u.status=0 AND u.deleted=0
                """).getLong("total");
        Assumptions.assumeTrue(active == 2, "最后一位超级管理员用例需要只有测试账号的隔离库");
        var ready = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        releases.add(release);
        var requests = new ArrayList<Future<Boolean>>();
        for (var target : List.of(root, other)) {
            requests.add(start("root-status", () -> {
                pause(ready, release);
                return userService.switchStatusById(target.getId(), 1);
            }));
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        release.countDown();
        assertEquals(1, countSuccessfulWrites(requests));
        assertEquals(1, List.of(root.getId(), other.getId()).stream()
                .map(users::selectOneById).filter(account -> account.getStatus() == 0).count());
    }

    @Test void roleAssignmentRejectsAnOperatorWithAnOutdatedSuperAdminPrincipal() throws Exception {
        var operator = account("r", 1L);
        var target = account("t", 3L);
        var oldPrincipal = principals.createLoginUser(operator);
        var demotion = new EditUserDTO();
        demotion.setId(operator.getId());
        demotion.setUsername(operator.getUsername());
        demotion.setRoleIds(List.of(3L));
        assertTrue(asRoot(() -> userService.editUser(demotion)));

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(oldPrincipal, null, oldPrincipal.getAuthorities()));
        var assignment = new EditUserDTO();
        assignment.setId(target.getId());
        assignment.setUsername(target.getUsername());
        assignment.setRoleIds(List.of(1L));
        assertThrows(AccessDeniedException.class, () -> userService.editUser(assignment));
        assertEquals(0, Db.selectOneBySql("SELECT COUNT(*) AS total FROM user_role WHERE user_id=? AND role_id=1",
                target.getId()).getInt("total"));
    }

    @Test void concurrentArticleEditsFromSameVersionCommitOnlyOneChange() throws Exception {
        var saved = article();
        var edits = Map.of("正文版本一", category("1").getId(), "正文版本二", category("2").getId());
        var ready = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        releases.add(release);
        var requests = new ArrayList<Future<Boolean>>();
        for (var entry : edits.entrySet()) {
            requests.add(start("article-edit", () -> {
                pause(ready, release);
                var edit = UpdateArticleDto.create().setId(saved.getId()).setExpectedEditVersion(0L)
                        .setTitle(marker).setContent(entry.getKey()).setCategoryId(entry.getValue()).setTagIds(List.of());
                return articleService.updateArticle(edit);
            }));
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        release.countDown();
        assertEquals(1, countSuccessfulWrites(requests));
        var current = articles.selectOneById(saved.getId());
        assertEquals(1L, current.getEditVersion());
        assertTrue(edits.containsKey(current.getContent()));
        assertEquals(edits.get(current.getContent()), Db.selectOneBySql(
                "SELECT category_id FROM article_category WHERE article_id=?", saved.getId()).getLong("category_id"));
    }

    /** 统计成功提交，并检查竞争失败由业务返回明确的冲突。 */
    private int countSuccessfulWrites(List<Future<Boolean>> requests) throws Exception {
        int successes = 0;
        for (var request : requests) {
            try {
                assertTrue(request.get(10, TimeUnit.SECONDS));
                successes++;
            } catch (ExecutionException failure) {
                assertEquals(409, assertInstanceOf(BusinessException.class, failure.getCause()).getHttpStatus());
            }
        }
        return successes;
    }

    @Test void concurrentCommentTogglesKeepRelationshipsAndCountsConsistent() throws Exception {
        var article = article();
        var comment = Comment.create().setArticleId(article.getId()).setUserId(root.getId()).setContent(marker).setStatus(0).setLikeCount(0L);
        comments.insert(comment); commentIds.add(comment.getId());
        for (int count : List.of(6, 5)) {
            var gate = new CountDownLatch(1); var futures = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < count; i++) futures.add(start("like", () -> {
                assertTrue(gate.await(5, TimeUnit.SECONDS));
                var dto = new CommentLikeDto(); dto.setCommentId(comment.getId()); return commentService.like(dto);
            }));
            gate.countDown(); for (var future : futures) future.get(10, TimeUnit.SECONDS);
            long expected = count == 6 ? 0 : 1;
            assertEquals(expected, Db.selectOneBySql("SELECT COUNT(*) AS total FROM comment_like WHERE comment_id=?", comment.getId()).getLong("total"));
            assertEquals(expected, Db.selectOneBySql("SELECT like_count FROM comment WHERE id=?", comment.getId()).getLong("like_count"));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"category", "tag"})
    void aCommittedBindingPreventsAConcurrentCatalogDeletion(String kind) throws Exception {
        var category = category(); var tag = tag();
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); releases.add(release);
        var first = new AtomicBoolean(true);
        if (kind.equals("category")) {
            doAnswer(invocation -> { var result = invocation.callRealMethod();
                if (Thread.currentThread().getName().startsWith("bind") && first.getAndSet(false)) pause(entered, release);
                return result;
            }).when(references).lockCategory(category.getId());
        } else {
            doAnswer(invocation -> { var result = invocation.callRealMethod();
                if (Thread.currentThread().getName().startsWith("bind") && first.getAndSet(false)) pause(entered, release);
                return result;
            }).when(references).lockTags(anyList());
        }
        var binding = start("bind", () -> articleService.createArticle(new CreateArticleDto(marker, "new draft", category.getId(), List.of(tag.getId()))));
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        var deleting = start("catalog-delete", () -> kind.equals("category") ? categoryService.deleteCategory(category.getId()) : tagService.deleteTag(tag.getId()));
        assertThrows(TimeoutException.class, () -> deleting.get(200, TimeUnit.MILLISECONDS));
        release.countDown(); assertTrue(binding.get(10, TimeUnit.SECONDS));
        var failure = assertThrows(ExecutionException.class, () -> deleting.get(10, TimeUnit.SECONDS));
        assertInstanceOf(BusinessException.class, failure.getCause());
        assertEquals(409, ((BusinessException) failure.getCause()).getHttpStatus());
        assertNotNull(categories.selectOneById(category.getId())); assertNotNull(tags.selectOneById(tag.getId()));
    }

    @Test void differentArticlesCanBindTheSameCategoryWhileAnEditIsUncommitted() throws Exception {
        var category = category();
        var firstEdit = editInCategory(article(), category);
        var secondEdit = editInCategory(article(), category);
        var categoryLocked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        releases.add(release);
        var firstLock = new AtomicBoolean(true);
        doAnswer(invocation -> {
            var result = invocation.callRealMethod();
            if (Thread.currentThread().getName().startsWith("first-category-edit") && firstLock.getAndSet(false)) {
                pause(categoryLocked, release);
            }
            return result;
        }).when(references).lockCategory(category.getId());
        var first = start("first-category-edit", () -> articleService.updateArticle(firstEdit));
        try {
            assertTrue(categoryLocked.await(5, TimeUnit.SECONDS));
            var second = start("parallel-category-edit", () -> articleService.updateArticle(secondEdit));
            assertTrue(second.get(5, TimeUnit.SECONDS));
            // 第一笔仍未提交，分类修改或删除所需的排他锁此时应立即被拒绝。
            var conflict = assertThrows(PersistenceException.class, () -> transaction.execute(status -> Db.selectOneBySql(
                    "SELECT id FROM category WHERE id=? FOR UPDATE NOWAIT", category.getId())));
            assertEquals(3572, assertInstanceOf(SQLException.class, conflict.getCause()).getErrorCode());
        } finally {
            release.countDown();
        }
        assertTrue(first.get(5, TimeUnit.SECONDS));
        assertTrue(asRoot(() -> categoryService.updateCategory(UpdateCategoryDTO.create()
                .setId(category.getId()).setName(marker + "更新"))));
        assertEquals(marker + "更新", categories.selectOneById(category.getId()).getName());
        assertEquals(2L, Db.selectOneBySql("SELECT COUNT(*) AS total FROM article_category WHERE category_id=?",
                category.getId()).getLong("total"));
    }

    @Test void categoryDeletionCommittedAfterEditorsSnapshotRejectsAnEdit() throws Exception {
        var category = category();
        var target = article();
        var edit = editInCategory(target, category);
        var deleted = new CountDownLatch(1);
        var snapshotRead = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        releases.add(release);
        var deleting = start("category-delete", () -> transaction.execute(status -> {
            assertTrue(categoryService.deleteCategory(category.getId()));
            holdTransaction(deleted, release);
            return true;
        }));
        try {
            assertTrue(deleted.await(5, TimeUnit.SECONDS));
            var repeatableRead = new TransactionTemplate(Objects.requireNonNull(transaction.getTransactionManager()));
            repeatableRead.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            var editing = start("category-edit", () -> repeatableRead.execute(status -> {
                // 旧快照里分类仍然可见，真正绑定必须按加锁后的当前状态来判断。
                assertNotNull(categories.selectOneById(category.getId()));
                snapshotRead.countDown();
                return articleService.updateArticle(edit);
            }));
            assertTrue(snapshotRead.await(5, TimeUnit.SECONDS));
            release.countDown();
            assertTrue(deleting.get(5, TimeUnit.SECONDS));
            var failure = assertThrows(ExecutionException.class, () -> editing.get(5, TimeUnit.SECONDS));
            var rejection = assertInstanceOf(BusinessException.class, failure.getCause());
            assertEquals(com.nebula.common.exception.code.ManagementErrorCode.CATEGORY_INVALID.getCode(), rejection.getCode());
            assertEquals(target.getContent(), articles.selectOneById(target.getId()).getContent());
            assertEquals(0L, Db.selectOneBySql("SELECT COUNT(*) AS total FROM article_category WHERE category_id=?",
                    category.getId()).getLong("total"));
        } finally {
            release.countDown();
        }
    }

    @Test void pruningOldRevisionsDoesNotWaitForAnotherArticlesRevisionLock() throws Exception {
        var category = category();
        var neighbor = article();
        var target = article();
        Db.insertBySql("INSERT INTO article_revision(article_id,edit_version,editor_id,title,payload) VALUES(?,0,?,?,?)",
                neighbor.getId(), root.getId(), marker, "{}");
        // 让待清理记录超过单批上限，验证第二批同样无需等待相邻文章。
        seedRevisions(target, 160);
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        releases.add(release);
        var holder = start("neighbor-revision", () -> transaction.execute(status -> {
            assertNotNull(Db.selectOneBySql("SELECT id FROM article_revision WHERE article_id=? AND edit_version=0 FOR UPDATE",
                    neighbor.getId()));
            holdTransaction(locked, release);
            return true;
        }));
        try {
            assertTrue(locked.await(5, TimeUnit.SECONDS));
            var edit = editInCategory(target, category).setExpectedEditVersion(160L);
            assertTrue(start("prune-target", () -> articleService.updateArticle(edit)).get(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
        assertTrue(holder.get(5, TimeUnit.SECONDS));
        assertEquals(LongStream.rangeClosed(132, 161).boxed().toList(), revisionVersions(target.getId()));
        assertNotNull(Db.selectOneBySql("SELECT id FROM article_revision WHERE article_id=? AND edit_version=0", neighbor.getId()));
    }

    @Test void overlappingEditsKeepLatestThirtyRevisionsAndRepeatedCaptureKeepsTheSameHistory() throws Exception {
        var category = category();
        var target = article();
        seedRevisions(target, 29);
        var saved = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var secondStarted = new CountDownLatch(1);
        releases.add(release);
        var firstEdit = editInCategory(target, category).setExpectedEditVersion(29L);
        var secondEdit = editInCategory(target, category).setExpectedEditVersion(30L).setContent("第二次保存的正文");
        var first = start("first-revision-save", () -> transaction.execute(status -> {
            assertTrue(articleService.updateArticle(firstEdit));
            holdTransaction(saved, release);
            return true;
        }));
        try {
            assertTrue(saved.await(5, TimeUnit.SECONDS));
            var second = start("second-revision-save", () -> {
                secondStarted.countDown();
                return articleService.updateArticle(secondEdit);
            });
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> second.get(200, TimeUnit.MILLISECONDS));
            release.countDown();
            assertTrue(first.get(5, TimeUnit.SECONDS));
            assertTrue(second.get(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
        var expected = LongStream.rangeClosed(2, 31).boxed().toList();
        assertEquals(expected, revisionVersions(target.getId()));
        asRoot(() -> transaction.execute(status -> {
            var current = articles.selectOneByQuery(QueryWrapper.create().where(ARTICLE.ID.eq(target.getId())).forUpdate());
            assertEquals(31L, current.getEditVersion());
            revisions.capture(current);
            revisions.capture(current);
            return null;
        }));
        assertEquals(expected, revisionVersions(target.getId()));
    }

    @Test void deletingAnArticleWaitsForTheConcurrentSaveAndRemovesItsRevisions() throws Exception {
        var category = category();
        var target = article();
        seedRevisions(target, 29);
        var saved = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var deleteStarted = new CountDownLatch(1);
        releases.add(release);
        var edit = editInCategory(target, category).setExpectedEditVersion(29L);
        var editing = start("revision-before-delete", () -> transaction.execute(status -> {
            assertTrue(articleService.updateArticle(edit));
            assertEquals(LongStream.rangeClosed(1, 30).boxed().toList(), revisionVersions(target.getId()));
            holdTransaction(saved, release);
            return true;
        }));
        try {
            assertTrue(saved.await(5, TimeUnit.SECONDS));
            var deleting = start("delete-after-revision", () -> {
                deleteStarted.countDown();
                return articleService.delete(target.getId());
            });
            assertTrue(deleteStarted.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> deleting.get(200, TimeUnit.MILLISECONDS));
            release.countDown();
            assertTrue(editing.get(5, TimeUnit.SECONDS));
            assertTrue(deleting.get(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
        assertNull(articles.selectOneById(target.getId()));
        assertTrue(revisionVersions(target.getId()).isEmpty());
    }

    /** 预置连续的历史版本和文章当前版本。 */
    private void seedRevisions(Article article, int latest) {
        for (int version = 0; version <= latest; version++) {
            Db.insertBySql("INSERT INTO article_revision(article_id,edit_version,editor_id,title,payload) VALUES(?,?,?,?,?)",
                    article.getId(), version, root.getId(), marker, "{}");
        }
        articles.update(Article.create().setId(article.getId()).setEditVersion((long) latest));
    }

    /** 读取实际保留的版本号，包含任何超出保留上限的记录。 */
    private List<Long> revisionVersions(long articleId) {
        return Db.selectListBySql("SELECT edit_version FROM article_revision WHERE article_id=? ORDER BY edit_version",
                articleId).stream().map(row -> row.getLong("edit_version")).toList();
    }

    /** 为指定文章和分类生成有效的编辑请求。 */
    private UpdateArticleDto editInCategory(Article article, Category category) {
        return UpdateArticleDto.create().setId(article.getId()).setExpectedEditVersion(0L)
                .setTitle(marker).setContent("并发编辑后的正文").setCategoryId(category.getId()).setTagIds(List.of());
    }

    /** 显式保持事务未提交，直到并发用例完成观察。 */
    private void holdTransaction(CountDownLatch reached, CountDownLatch release) {
        try {
            pause(reached, release);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待事务提交时被中断", failure);
        }
    }

    @ParameterizedTest @ValueSource(ints = {0, 1})
    void articleDeletionSucceedsEvenWhenCacheEvictionFailsAndStaleCacheIsUnreadable(int status) throws Exception {
        var article = article(); String key = ARTICLE_DETAIL + article.getId();
        articles.update(Article.create().setId(article.getId()).setStatus(status));
        cache.set(key, com.nebula.article.vo.ArticleVO.create().setId(article.getId()).setContent("stale"));
        doReturn(false).when(cache).delete(key);
        assertTrue(asRoot(() -> articleService.delete(article.getId())));
        verify(cache).delete(key);
        assertEquals(1, Db.selectOneBySql("SELECT deleted FROM article WHERE id=?", article.getId()).getInt("deleted"));
        assertThrows(BusinessException.class, () -> asRoot(() -> articleService.getArticleById(article.getId())));
    }

    @ParameterizedTest @ValueSource(ints = {0, 1})
    void failedArticleDeletionDoesNotEvictTheCacheOrChangeTheRow(int status) throws Exception {
        var article = article(); String key = ARTICLE_DETAIL + article.getId();
        articles.update(Article.create().setId(article.getId()).setStatus(status));
        doReturn(0).when(articles).deleteById(article.getId());
        assertThrows(BusinessException.class, () -> asRoot(() -> articleService.delete(article.getId())));
        verify(cache, never()).delete(key);
        assertEquals(0, Db.selectOneBySql("SELECT deleted FROM article WHERE id=?", article.getId()).getInt("deleted"));
    }

    @ParameterizedTest @ValueSource(ints = {0, 1})
    void articleEditingEvictsDetailsOnlyAfterCommittedContentIsVisible(int status) throws Exception {
        var category = category(); var tag = tag(); var article = article();
        articles.update(Article.create().setId(article.getId()).setStatus(status));
        var observed = new AtomicReference<String>();
        doAnswer(invocation -> {
            observed.set(workers.submit(() -> Db.selectOneBySql("SELECT content FROM article WHERE id=?", article.getId())
                    .getString("content")).get(5, TimeUnit.SECONDS));
            return invocation.callRealMethod();
        }).when(cache).delete(ARTICLE_DETAIL + article.getId());
        var dto = UpdateArticleDto.create().setId(article.getId()).setTitle(marker).setContent("committed change")
                .setCategoryId(category.getId()).setTagIds(List.of(tag.getId()));
        assertTrue(asRoot(() -> articleService.updateArticle(dto)));
        assertEquals("committed change", observed.get());
        assertEquals(status, Db.selectOneBySql("SELECT status FROM article WHERE id=?", article.getId()).getInt("status"));
        assertEquals(1, Db.selectListBySql("SELECT category_id FROM article_category WHERE article_id=?", article.getId()).size());
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void repliesAndRootDeletionSerializeWithoutLeavingOrphans(boolean replyFirst) throws Exception {
        var article = article();
        var parent = Comment.create().setArticleId(article.getId()).setUserId(root.getId()).setParentId(0L)
                .setContent(marker).setStatus(0).setLikeCount(0L);
        comments.insertSelective(parent); commentIds.add(parent.getId());
        var dto = new com.nebula.comment.dto.ReleaseCommentDto().setArticleId(article.getId()).setParentId(parent.getId()).setContent(marker + " reply");
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); releases.add(release);
        var first = new AtomicBoolean(true); String winner = replyFirst ? "reply" : "thread-delete";
        doAnswer(invocation -> {
            var row = invocation.callRealMethod();
            if (Thread.currentThread().getName().startsWith(winner) && first.getAndSet(false)) pause(entered, release);
            return row;
        }).when(articles).selectOneByQuery(any(QueryWrapper.class));
        var winning = start(winner, () -> replyFirst ? commentService.releaseComment(dto) : commentService.deleteCommentById(parent.getId()));
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        var losing = start(replyFirst ? "thread-delete" : "reply", () -> replyFirst ? commentService.deleteCommentById(parent.getId()) : commentService.releaseComment(dto));
        assertThrows(TimeoutException.class, () -> losing.get(200, TimeUnit.MILLISECONDS));
        release.countDown(); assertTrue(winning.get(10, TimeUnit.SECONDS));
        if (replyFirst) assertTrue(losing.get(10, TimeUnit.SECONDS));
        else assertInstanceOf(BusinessException.class, assertThrows(ExecutionException.class, () -> losing.get(10, TimeUnit.SECONDS)).getCause());
        assertEquals(0, Db.selectOneBySql("SELECT COUNT(*) AS total FROM comment WHERE article_id=? AND status=0", article.getId()).getInt("total"));
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void roleDeletionAndPermissionAssignmentSerializeWithoutLeavingBindings(boolean assignmentFirst) throws Exception {
        var role = Role.create().setName(marker).setDescription("Committed fixture").setDeleted(0);
        roles.insert(role); roleIds.add(role.getId());
        var permission = permissions.selectOneByCondition(PERMISSION.NAME.eq("tag:list")); assertNotNull(permission);
        rolePermissions.insert(RolePermission.create().setRoleId(role.getId()).setPermissionId(permission.getId()));
        var dto = new SaveRolePermissionsDto(); dto.setRoleId(role.getId()); dto.setPermissionIds(List.of(permission.getId()));
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); releases.add(release);
        var first = new AtomicBoolean(true); String winner = assignmentFirst ? "assign" : "role-delete";
        doAnswer(invocation -> {
            var row = invocation.callRealMethod();
            if (Thread.currentThread().getName().startsWith(winner) && first.getAndSet(false)) pause(entered, release);
            return row;
        }).when(roles).selectOneByQuery(any(QueryWrapper.class));
        Future<Boolean> winning = start(winner, () -> assignmentFirst ? permissionService.assignPermissionsToRole(dto) : roleService.removeRole(role.getId()));
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        Future<Boolean> losing = start(assignmentFirst ? "role-delete" : "assign", () -> assignmentFirst ? roleService.removeRole(role.getId()) : permissionService.assignPermissionsToRole(dto));
        assertThrows(TimeoutException.class, () -> losing.get(200, TimeUnit.MILLISECONDS));
        release.countDown(); assertTrue(winning.get(10, TimeUnit.SECONDS));
        if (assignmentFirst) assertTrue(losing.get(10, TimeUnit.SECONDS));
        else assertInstanceOf(BusinessException.class, assertThrows(ExecutionException.class, () -> losing.get(10, TimeUnit.SECONDS)).getCause());
        assertNull(roles.selectOneById(role.getId()));
        assertTrue(Db.selectListBySql("SELECT id FROM role_permission WHERE role_id=?", role.getId()).isEmpty());
    }
}
