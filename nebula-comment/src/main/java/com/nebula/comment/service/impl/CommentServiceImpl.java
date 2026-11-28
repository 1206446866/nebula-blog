package com.nebula.comment.service.impl;

import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryMethods;
import com.mybatisflex.core.query.QueryWrapper;
import com.mybatisflex.core.util.StringUtil;
import com.mybatisflex.spring.service.impl.ServiceImpl;
import com.nebula.comment.dto.ArticleCommentCountDTO;
import com.nebula.comment.dto.CommentLikeDto;
import com.nebula.comment.dto.ReleaseCommentDto;
import com.nebula.comment.entity.Comment;
import com.nebula.comment.entity.CommentLike;
import com.nebula.comment.mapper.CommentLikeMapper;
import com.nebula.comment.mapper.CommentMapper;
import com.nebula.comment.service.CommentService;
import com.nebula.comment.vo.CommentVO;
import com.nebula.article.service.ArticleReadAccess;
import com.nebula.comment.service.CommentThreadService;
import com.nebula.common.exception.BusinessException;
import com.nebula.common.exception.code.CommentErrorCode;
import com.nebula.common.util.SecurityUtils;
import com.nebula.user.vo.PublicUserVO;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import static com.nebula.comment.entity.table.CommentLikeTableDef.COMMENT_LIKE;
import static com.nebula.comment.entity.table.CommentTableDef.COMMENT;
import static com.nebula.user.entity.table.UserTableDef.USER;

@Service
@RequiredArgsConstructor
public class CommentServiceImpl extends ServiceImpl<CommentMapper, Comment> implements CommentService {

    private final CommentLikeMapper commentLikeMapper;
    private final ArticleReadAccess articleReadAccess;
    private final CommentThreadService threads;

    @Override
    public Page<CommentVO> pageThreads(Long articleId, int page, int size) {
        return threads.pageThreads(articleId, page, size);
    }

    @Override
    public Page<CommentVO> pageReplies(Long rootId, int page, int size) {
        return threads.pageReplies(rootId, page, size);
    }

    @Override
    public Page<CommentVO> pageComments(Long articleId, String content, int page, int size) {
        if (articleId != null) articleReadAccess.requireReadableArticle(articleId);
        var viewer = SecurityUtils.getLoginUser();
        Long viewerId = viewer == null || viewer.getUserId() == null ? -1L : viewer.getUserId();
        QueryWrapper queryWrapper = QueryWrapper.create()
                .select(COMMENT.ID,
                        COMMENT.USER_ID,
                        USER.USERNAME,
                        COMMENT.ARTICLE_ID,
                        COMMENT.PARENT_ID,
                        COMMENT.LIKE_COUNT,
                        USER.AVATAR,
                        COMMENT.CONTENT,
                        COMMENT.CREATE_TIME,
                        QueryMethods.case_()
                                .when(COMMENT_LIKE.ID.isNotNull()).then(QueryMethods.true_())
                                .else_(QueryMethods.false_()).end().as("liked")
                )
                .from(COMMENT)
                .leftJoin(USER)
                .on(COMMENT.USER_ID.eq(USER.ID).and(USER.DELETED.eq(0)))
                .leftJoin(COMMENT_LIKE)
                .on(COMMENT_LIKE.COMMENT_ID.eq(COMMENT.ID)
                        .and(COMMENT_LIKE.USER_ID.eq(viewerId)))
                .where(COMMENT.ARTICLE_ID.eq(articleId, Objects::nonNull))
                .and(COMMENT.CONTENT.like(content, StringUtil::hasText))
                .and(COMMENT.ARTICLE_ID.in(articleReadAccess.readableArticleIds()))
                .orderBy(COMMENT.CREATE_TIME.desc(), COMMENT.ID.desc());
        var result = getMapper().paginateAs(page, size, queryWrapper, CommentVO.class);
        result.getRecords().forEach(comment ->
                comment.setAvatar(PublicUserVO.avatarUrl(comment.getUserId(), comment.getAvatar())));
        return result;
    }

    @Override
    public Boolean releaseComment(ReleaseCommentDto comment) {
        return threads.release(comment);
    }

    @Override
    public Boolean deleteCommentById(Long id) {
        return threads.delete(id);
    }

    @Override
    public Long getAllCount(Long userId) {
        return getMapper().selectCountByCondition(COMMENT.USER_ID.eq(userId));
    }

    @Override
    public Page<Comment> getCommentPageByUserId(Long userId, int currentPage, int size) {
        return page(Page.of(currentPage, size), visibleProfileComments(userId)
                .orderBy(COMMENT.CREATE_TIME.desc(), COMMENT.ID.desc()));
    }

    /** 限定个人主页评论来自仍存在且已发布的文章，避免暴露草稿评论。 */
    private QueryWrapper visibleProfileComments(Long userId) {
        return QueryWrapper.create().where(COMMENT.USER_ID.eq(userId))
                .and(COMMENT.ARTICLE_ID.in(articleReadAccess.publishedArticleIds()));
    }

    @Override
    public Map<Long, Long> getCountByArticleIds(List<Long> articleIds) {
        if (articleIds == null || articleIds.isEmpty()) {
            return new HashMap<>();
        }
        QueryWrapper queryWrapper = QueryWrapper.create().select(COMMENT.ARTICLE_ID, QueryMethods.count(COMMENT.ID).as("commentCount"))
                .from(COMMENT).where(COMMENT.ARTICLE_ID.in(articleIds))
                .and(COMMENT.ARTICLE_ID.in(articleReadAccess.readableArticleIds())).groupBy(COMMENT.ARTICLE_ID);
        List<ArticleCommentCountDTO> count = getMapper().selectListByQueryAs(queryWrapper, ArticleCommentCountDTO.class);
        return count.stream().collect(Collectors.toMap(ArticleCommentCountDTO::getArticleId, ArticleCommentCountDTO::getCommentCount));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Boolean like(CommentLikeDto dto) {
        var actor = SecurityUtils.getLoginUser();
        if (actor == null || actor.getUserId() == null) throw new AccessDeniedException("请先登录");
        if (dto == null || dto.getCommentId() == null || dto.getCommentId() < 1) {
            throw new BusinessException(CommentErrorCode.COMMENT_NOT_FOUND);
        }
        Comment comment = mapper.selectOneByQuery(QueryWrapper.create().where(COMMENT.ID.eq(dto.getCommentId())).forUpdate());
        if (comment == null) throw new BusinessException(CommentErrorCode.COMMENT_NOT_FOUND);
        articleReadAccess.requireReadableArticle(comment.getArticleId());
        var condition = COMMENT_LIKE.COMMENT_ID.eq(dto.getCommentId()).and(COMMENT_LIKE.USER_ID.eq(actor.getUserId()));
        boolean liked = commentLikeMapper.selectOneByCondition(condition) == null;
        int affected = liked ? commentLikeMapper.insert(CommentLike.create().setCommentId(dto.getCommentId()).setUserId(actor.getUserId()))
                : commentLikeMapper.deleteByCondition(condition);
        if (affected != 1) throw new BusinessException(CommentErrorCode.COMMENT_LIKE_FAILED);
        long count = commentLikeMapper.selectCountByCondition(COMMENT_LIKE.COMMENT_ID.eq(dto.getCommentId()));
        if (mapper.update(Comment.create().setId(dto.getCommentId()).setLikeCount(count)) != 1) {
            throw new BusinessException(CommentErrorCode.COMMENT_LIKE_FAILED);
        }
        return liked;
    }

    @Override
    public Long getLikeAllCount(Long userId) {
        Long total = getMapper().selectObjectByQueryAs(visibleProfileComments(userId).select(QueryMethods.sum(COMMENT.LIKE_COUNT)), Long.class);
        return total == null ? 0L : total;
    }

}
