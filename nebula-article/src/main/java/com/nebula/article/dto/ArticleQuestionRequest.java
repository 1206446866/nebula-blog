package com.nebula.article.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

public record ArticleQuestionRequest(
        @NotBlank(message = "请输入问题") @Size(max = 500, message = "问题不能超过500个字符") String question,
        @Size(max = 4, message = "最多携带最近4轮提问") List<@NotBlank @Size(max = 500) String> previousQuestions
) {}
