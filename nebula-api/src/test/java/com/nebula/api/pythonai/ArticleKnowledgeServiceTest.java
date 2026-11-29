package com.nebula.api.pythonai;

import com.nebula.article.entity.Article;
import com.nebula.article.service.ArticleReadAccess;
import com.nebula.common.exception.BusinessException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.nebula.common.exception.code.ArticleErrorCode.ARTICLE_NOT_FOUND;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ArticleKnowledgeServiceTest {
    private final ArticleReadAccess articles = mock(ArticleReadAccess.class);
    private final PythonAiService python = mock(PythonAiService.class);
    private final ArticleKnowledgeService knowledge = new ArticleKnowledgeServiceImpl(articles, python);
    private final MarkdownKnowledge.Request input = MarkdownKnowledge.Request.forArticle(17, "# 原文\r\n正文", 900, 120);

    @Test
    void refusesOutdatedResultEvenIfAnImportKeepsTheOldEditVersion() {
        when(articles.requirePublishedArticle(17)).thenReturn(snapshot(input.markdown()), snapshot("# 新原文"));
        when(python.chunkMarkdown(input)).thenReturn(document());
        var failure = assertThrows(PythonAiException.class, () -> knowledge.preparePublishedArticle(17, 900, 120));
        assertEquals(PythonAiException.Kind.STALE_CONTENT, failure.getKind());
        verify(python).chunkMarkdown(input);
    }

    @Test
    void refusesDraftOrMissingInputBeforeContactingPython() {
        when(articles.requirePublishedArticle(17)).thenThrow(new BusinessException(ARTICLE_NOT_FOUND));
        assertThrows(BusinessException.class, () -> knowledge.preparePublishedArticle(17, 900, 120));
        verifyNoInteractions(python);
    }

    @Test
    void discardsResultsWhenPublicationIsWithdrawnDuringProcessing() {
        when(articles.requirePublishedArticle(17)).thenReturn(snapshot(input.markdown()))
                .thenThrow(new BusinessException(ARTICLE_NOT_FOUND));
        when(python.chunkMarkdown(input)).thenReturn(document());
        assertThrows(BusinessException.class, () -> knowledge.preparePublishedArticle(17, 900, 120));
        verify(python).chunkMarkdown(input);
    }

    private Article snapshot(String markdown) {
        return Article.create().setContent(markdown).setEditVersion(3L);
    }

    private MarkdownKnowledge.Document document() {
        return new MarkdownKnowledge.Document(input.articleId(), input.contentVersion(), MarkdownKnowledge.PROCESSING_VERSION,
                input.chunkSize(), input.overlap(), List.of());
    }
}
