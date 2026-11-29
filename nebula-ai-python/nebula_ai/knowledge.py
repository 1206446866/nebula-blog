from bisect import bisect_right
from collections.abc import Iterator
from dataclasses import dataclass
import re
from typing import Annotated, Literal

from markdown_it import MarkdownIt
from markdown_it.token import Token
from pydantic import BaseModel, ConfigDict, Field, StringConstraints, field_validator, model_validator

MAX_MARKDOWN = 120_000
MAX_CHUNKS = 512
PROCESSING_VERSION = "markdown-chunks-v1"
_MARKDOWN = MarkdownIt("commonmark", {"html": True}).enable("table")
_BREAK = re.compile(r"[。！？!?；;\n]|\.(?=\s|$)|[ \t]+")
_OPAQUE_TAG = re.compile(r"<\s*(/?)\s*(script|style)\b", re.IGNORECASE)


class MarkdownRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    articleId: Annotated[int, Field(strict=True, gt=0, le=2**63 - 1)]
    contentVersion: Annotated[str, StringConstraints(strict=True, pattern=r"^[a-f0-9]{64}$")]
    markdown: Annotated[str, StringConstraints(strict=True, max_length=MAX_MARKDOWN)]
    chunkSize: Annotated[int, Field(strict=True, ge=256, le=4096)] = 900
    overlap: Annotated[int, Field(strict=True, ge=0, le=512)] = 120

    @field_validator("markdown")
    @classmethod
    def check_unicode(cls, markdown: str) -> str:
        try:
            markdown.encode("utf-8")
        except UnicodeEncodeError as failure:
            raise ValueError("Markdown 包含无效的 Unicode 字符") from failure
        return markdown

    @model_validator(mode="after")
    def check_overlap(self) -> "MarkdownRequest":
        if self.overlap > self.chunkSize // 2:
            raise ValueError("重叠不能超过切分长度的一半")
        return self


class KnowledgeChunk(BaseModel):
    index: int
    kind: Literal["text", "code"]
    headings: list[str]
    text: str
    startLine: int
    endLine: int
    oversized: bool


class KnowledgeDocument(BaseModel):
    articleId: int
    contentVersion: str
    processingVersion: Literal["markdown-chunks-v1"] = PROCESSING_VERSION
    chunkSize: int
    overlap: int
    chunks: list[KnowledgeChunk]


class ChunkLimitExceeded(ValueError):
    """文档在当前切分配置下超出片段数量预算。"""


@dataclass(frozen=True)
class Block:
    kind: Literal["heading", "text", "code"]
    text: str
    start_line: int
    end_line: int
    level: int = 0


def _inline_text(token: Token) -> str:
    """提取可见文字，保留标签说明与行内代码，省略链接地址和 HTML 标记。"""
    parts = []
    opaque = ""
    for child in token.children or []:
        if child.type == "html_inline":
            tag = _OPAQUE_TAG.match(child.content)
            if tag:
                closing, name = tag.groups()
                name = name.lower()
                if closing and opaque == name:
                    opaque = ""
                elif not closing and not opaque:
                    opaque = name
            continue
        if opaque:
            continue
        if child.type in {"text", "code_inline"}:
            parts.append(child.content)
        elif child.type in {"hardbreak", "softbreak"}:
            parts.append("\n")
    return "\n".join(" ".join(line.split()) for line in "".join(parts).split("\n")).strip()


def _code_text(token: Token) -> str:
    """保留代码行和缩进，围栏足够长以容纳内容里的反引号。"""
    body = token.content
    if not body.strip():
        return ""
    marker = token.markup
    if not marker:
        width = max((len(run) for run in re.findall(r"`+", body)), default=2) + 1
        marker = "`" * width
    suffix = "" if body.endswith("\n") else "\n"
    return f"{marker}{token.info.strip()}\n{body}{suffix}{marker}"


def _table_text(tokens: list[Token], start: int) -> tuple[int, str]:
    """按原顺序保留表格各行和单元格文字。"""
    rows = []
    cells = []
    for index in range(start + 1, len(tokens)):
        token = tokens[index]
        if token.type == "inline":
            cells.append(_inline_text(token))
        elif token.type == "tr_close":
            if any(cells):
                rows.append(" | ".join(cells))
            cells.clear()
        elif token.type == "table_close":
            return index, "\n".join(rows)
    return len(tokens) - 1, "\n".join(rows)


def _blocks(markdown: str) -> Iterator[Block]:
    """从 Markdown 语法单元提取正文、真实标题及独立代码块。"""
    tokens = _MARKDOWN.parse(markdown)
    skip_through = -1
    for index, token in enumerate(tokens):
        if index <= skip_through or token.map is None:
            continue
        start_line, end_line = token.map[0] + 1, token.map[1]
        if token.type == "heading_open" and token.level == 0:
            text = _inline_text(tokens[index + 1])
            skip_through = index + 1
            yield Block("heading", text, start_line, end_line, int(token.tag[1]))
        elif token.type == "inline":
            text = _inline_text(token)
            if text:
                yield Block("text", text, start_line, end_line)
        elif token.type in {"fence", "code_block"}:
            text = _code_text(token)
            if text:
                yield Block("code", text, start_line, end_line)
        elif token.type == "table_open":
            skip_through, text = _table_text(tokens, index)
            if text:
                yield Block("text", text, start_line, end_line)


def _prose_chunks(blocks: list[Block], size: int, overlap: int) -> Iterator[tuple[str, int, int]]:
    """先在段落间切分，再选择邻近的句尾或空白；只在同一组正文内保留重叠。"""
    if not blocks:
        return
    text = "\n\n".join(block.text for block in blocks)
    starts, ends = [], []
    cursor = 0
    for block in blocks:
        starts.append(cursor)
        cursor += len(block.text)
        ends.append(cursor)
        cursor += 2

    start = 0
    while start < len(text):
        end = min(start + size, len(text))
        if end < len(text):
            floor = start + size * 2 // 3
            boundary = ends[bisect_right(ends, end) - 1] if ends[0] <= end else -1
            if boundary >= floor:
                end = boundary
            else:
                end = max((match.end() for match in _BREAK.finditer(text, floor, end)), default=end)
        body = text[start:end]
        cleaned = body.strip()
        if cleaned:
            first = start + len(body) - len(body.lstrip())
            last = start + len(body.rstrip()) - 1
            yield (
                cleaned,
                blocks[bisect_right(starts, first) - 1].start_line,
                blocks[bisect_right(starts, last) - 1].end_line,
            )
        if end == len(text):
            break
        start = end - overlap


def build_document(request: MarkdownRequest) -> KnowledgeDocument:
    """构造带内容版本、顺序、标题路径和原始行范围的知识片段。"""
    chunks: list[KnowledgeChunk] = []
    headings: list[tuple[int, str]] = []
    prose: list[Block] = []

    def add(kind: Literal["text", "code"], text: str, first: int, last: int) -> None:
        if len(chunks) >= MAX_CHUNKS:
            raise ChunkLimitExceeded()
        chunks.append(KnowledgeChunk(
            index=len(chunks), kind=kind, headings=[label for _, label in headings],
            text=text, startLine=first, endLine=last, oversized=len(text) > request.chunkSize,
        ))

    def flush_prose() -> None:
        for text, first, last in _prose_chunks(prose, request.chunkSize, request.overlap):
            add("text", text, first, last)
        prose.clear()

    for block in _blocks(request.markdown):
        if block.kind == "heading":
            flush_prose()
            while headings and headings[-1][0] >= block.level:
                headings.pop()
            if block.text:
                headings.append((block.level, block.text[:96].rstrip()))
                prose.append(block)
        elif block.kind == "code":
            flush_prose()
            add("code", block.text, block.start_line, block.end_line)
        else:
            prose.append(block)
    flush_prose()
    return KnowledgeDocument(
        articleId=request.articleId, contentVersion=request.contentVersion,
        chunkSize=request.chunkSize, overlap=request.overlap, chunks=chunks,
    )
