package com.nebula.article.vo;

import java.util.List;

/** 服务端核对后供作者确认的实际外发素材。 */
public record WritingPreviewVO(String previewId, String title, String text, List<String> tags) {
    @Override
    public String toString() {
        return "WritingPreviewVO[tags=" + tags.size() + "]";
    }
}
