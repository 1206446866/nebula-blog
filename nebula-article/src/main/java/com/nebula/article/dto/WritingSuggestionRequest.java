package com.nebula.article.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.util.List;

public record WritingSuggestionRequest(
        @Positive Long articleId,
        @NotNull(message = "请选择写作任务") Task task,
        @Size(max = 255, message = "标题不能超过255个字符") String title,
        @Size(max = 6000, message = "写作素材不能超过6000个字符") String text,
        @Size(max = 20) List<@NotBlank @Size(max = 50) String> tags,
        Boolean externalConsent,
        @Pattern(regexp = "[a-f0-9-]{36}", message = "外发预览编号无效") String previewId
) {
    public WritingSuggestionRequest(Long articleId, Task task, String title, String text, List<String> tags) {
        this(articleId, task, title, text, tags, false, null);
    }

    /** 兼容省略字段的本地调用，只有明确同意才允许外发。 */
    public boolean permitsExternalUse() {
        return Boolean.TRUE.equals(externalConsent);
    }

    @Override
    public String toString() {
        return "WritingSuggestionRequest[task=" + task + ", externalConsent=" + externalConsent + "]";
    }

    /** 提示模板由服务端按任务选择，标题、素材及标签始终作为独立输入。 */
    public enum Task {
        TITLE("根据文章素材建议一个简洁的标题，保留原意。"),
        SUMMARY("根据已有正文写一段摘要，只使用素材中的信息。"),
        OUTLINE("梳理文章主题，给出适合正文的 Markdown 提纲。"),
        TAGS("从给定的标签中选择与标题或正文相关的标签。"),
        POLISH("润色所选文字，保持原意和 Markdown 结构。"),
        EXPAND("扩写所选文字，保留原意并避免引入未经提供的事实。");

        private final String instruction;

        Task(String instruction) {
            this.instruction = instruction;
        }

        public String instruction() {
            return instruction;
        }
    }
}
