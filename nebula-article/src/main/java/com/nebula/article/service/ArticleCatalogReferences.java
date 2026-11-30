package com.nebula.article.service;

import com.mybatisflex.core.row.Db;
import com.nebula.common.exception.BusinessException;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;

import static com.nebula.common.exception.code.ManagementErrorCode.*;

/** 文章关联目录时，锁定对应记录以协调并发变更。 */
@Component
public class ArticleCatalogReferences {
    /** 在文章事务内共享锁定有效分类，允许并行绑定，并与分类更新、删除的排他锁协调。 */
    public void lockCategory(Long categoryId) {
        if (categoryId == null || categoryId < 1 || Db.selectOneBySql(
                "SELECT id FROM category WHERE id=? AND deleted=0 FOR SHARE", categoryId) == null) {
            throw new BusinessException(CATEGORY_INVALID);
        }
    }

    /** 校验标签数量和有效性，去重并按固定顺序锁定，防止并发删除及死锁。 */
    public List<Long> lockTags(List<Long> tagIds) {
        if (tagIds == null || tagIds.isEmpty()) return List.of();
        if (tagIds.size() > 100 || tagIds.stream().anyMatch(id -> id == null || id < 1)) {
            throw new BusinessException(TAG_INVALID);
        }
        var ids = tagIds.stream().distinct().sorted().toList();
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        var rows = Db.selectListBySql("SELECT id FROM tag WHERE deleted=0 AND id IN (" + placeholders
                + ") ORDER BY id FOR UPDATE", ids.toArray());
        if (rows.size() != ids.size()) throw new BusinessException(TAG_INVALID);
        return ids;
    }
}
