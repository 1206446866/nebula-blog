package com.nebula.api.pythonai;

import com.nebula.article.entity.Article;
import com.nebula.article.service.ArticleReadAccess;
import com.nebula.common.security.DatabaseReadBudget;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;

class ArticleKnowledgeServiceImpl implements ArticleKnowledgeService {
    private final ArticleReadAccess articles;
    private final PythonAiService python;

    ArticleKnowledgeServiceImpl(ArticleReadAccess articles, PythonAiService python) {
        this.articles = articles;
        this.python = python;
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public MarkdownKnowledge.Document preparePublishedArticle(long articleId, int chunkSize, int overlap) {
        Article initial = published(articleId);
        String markdown = Objects.toString(initial.getContent(), "");
        Long editVersion = initial.getEditVersion();
        var document = python.chunkMarkdown(MarkdownKnowledge.Request.forArticle(articleId, markdown, chunkSize, overlap));
        Article current = published(articleId);
        if (!Objects.equals(editVersion, current.getEditVersion())
                || !markdown.equals(Objects.toString(current.getContent(), ""))) {
            throw new PythonAiException(PythonAiException.Kind.STALE_CONTENT);
        }
        return document;
    }

    /** 每次读取独立检查发布状态，数据库预算在调用 Python 前关闭。 */
    private Article published(long id) {
        try (var budget = DatabaseReadBudget.open(2)) {
            var article = articles.requirePublishedArticle(id);
            DatabaseReadBudget.remainingSeconds();
            return article;
        }
    }
}
