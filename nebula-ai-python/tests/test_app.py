import asyncio
from hashlib import sha256
import json
import math
import os
import subprocess
import sys

import httpx
import pytest

from nebula_ai.app import create_app
from nebula_ai.knowledge import MarkdownRequest, build_document


@pytest.fixture
def service(monkeypatch: pytest.MonkeyPatch):
    token = "nb12a_fixture_test_token_" + "x" * 32
    monkeypatch.setenv("NEBULA_PYTHON_AI_TOKEN", token)
    app = create_app()

    def request(method: str, path: str, authorized: bool = True, **kwargs) -> httpx.Response:
        async def send() -> httpx.Response:
            headers = {"Authorization": f"Bearer {token}"} if authorized else {}
            transport = httpx.ASGITransport(app=app)
            async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
                return await client.request(method, path, headers=headers, **kwargs)

        return asyncio.run(send())

    return request


def test_requires_service_credential_on_both_routes(service):
    assert service("GET", "/internal/health", authorized=False).status_code == 401
    response = service("POST", "/internal/text/normalize", authorized=False, json={"text": "正文"})
    assert response.status_code == 401
    assert response.headers["www-authenticate"] == "Bearer"


def test_missing_token_prevents_startup(monkeypatch: pytest.MonkeyPatch):
    monkeypatch.delenv("NEBULA_PYTHON_AI_TOKEN", raising=False)
    with pytest.raises(RuntimeError, match="共享凭据"):
        create_app()


def test_authenticated_health_and_normalization(service):
    health = service("GET", "/internal/health")
    assert health.json() == {"status": "ok", "service": "nebula-ai-python"}
    response = service(
        "POST", "/internal/text/normalize", json={"text": "  星云\t博客\r\n\r\n\r\n Cafe\u0301 😀 "}
    )
    assert response.status_code == 200
    result = "星云 博客\n\nCafé 😀"
    assert response.json() == {"provider": "mock", "text": result, "characterCount": len(result)}


@pytest.mark.parametrize(
    "payload",
    [{"text": 1}, {"text": " \t"}, {"text": "甲" * 6001}, {"text": "文本", "extra": 1}],
)
def test_rejects_invalid_payload(service, payload):
    response = service("POST", "/internal/text/normalize", json=payload)
    assert response.status_code == 422
    assert response.json() == {"detail": "请求参数有误"}


def document_payload(markdown: str, **options):
    return {
        "articleId": 42,
        "contentVersion": sha256(markdown.encode("utf-8")).hexdigest(),
        "markdown": markdown,
        **options,
    }


def test_document_keeps_title_context_table_cells_and_code_lines(service):
    code = "    # 保留缩进\n" + "变量 = 1\n" * 70 + "\n"
    markdown = (
        "# 文章知识\n\n## 缓存\n\n[参考](https://invalid.example) ![图片](/upload/private/path)\n\n"
        "~~~python\n" + code + "~~~\n\n"
        "### 比较\n\n| 特性 | 说明 |\n| --- | --- |\n| TTL | 自动过期 |\n\n"
        "<script>跳过脚本正文</script>\n\n## 发布\n\n发布后可见。\n"
    )
    payload = document_payload(markdown, chunkSize=256, overlap=32)
    response = service("POST", "/internal/knowledge/chunk", json=payload)
    assert response.status_code == 200
    document = response.json()
    assert document["contentVersion"] == payload["contentVersion"]
    assert document["processingVersion"] == "markdown-chunks-v1"
    assert document["chunks"] == service("POST", "/internal/knowledge/chunk", json=payload).json()["chunks"]
    chunks = document["chunks"]
    assert [chunk["index"] for chunk in chunks] == list(range(len(chunks)))
    code_chunk = next(chunk for chunk in chunks if chunk["kind"] == "code")
    assert code_chunk["headings"] == ["文章知识", "缓存"]
    assert code_chunk["text"] == "~~~python\n" + code + "~~~"
    assert code_chunk["oversized"]
    assert code_chunk["startLine"] == 7
    assert markdown.splitlines()[code_chunk["endLine"] - 1] == "~~~"
    assert any("TTL | 自动过期" in chunk["text"] for chunk in chunks)
    assert chunks[-1]["headings"] == ["文章知识", "发布"]
    text = "\n".join(chunk["text"] for chunk in chunks)
    assert "参考" in text and "invalid.example" not in text and "private/path" not in text
    assert "跳过脚本正文" not in text


def test_long_prose_overlaps_and_keeps_source_range():
    prose = "".join(chr(0x4E00 + index) for index in range(760))
    document = build_document(MarkdownRequest(**document_payload(prose, chunkSize=256, overlap=24)))
    assert len(document.chunks) > 2
    assert all(len(chunk.text) <= 256 and not chunk.oversized for chunk in document.chunks)
    assert all(chunk.startLine == chunk.endLine == 1 for chunk in document.chunks)
    for first, second in zip(document.chunks, document.chunks[1:]):
        assert first.text[-24:] == second.text[:24]
    rebuilt = document.chunks[0].text + "".join(chunk.text[24:] for chunk in document.chunks[1:])
    assert rebuilt == prose


def test_indented_code_inside_list_and_unclosed_fence_remain_separate():
    markdown = "- 说明\n\n      值 = 1\n\n续篇\n\n```python\nprint('完成')"
    document = build_document(MarkdownRequest(**document_payload(markdown)))
    code = [chunk.text for chunk in document.chunks if chunk.kind == "code"]
    assert code == ["```\n值 = 1\n```", "```python\nprint('完成')\n```"]


def test_chunk_api_authenticates_and_detects_original_line_ending_changes(service):
    payload = document_payload("# 标题\r\n\r\n正文")
    url = "/internal/knowledge/chunk"
    assert service("POST", url, authorized=False, json=payload).status_code == 401
    assert service("POST", url, json=payload).status_code == 200
    payload["markdown"] = payload["markdown"].replace("\r\n", "\n")
    assert service("POST", url, json=payload).status_code == 409


def test_rejects_excessive_overlap_and_chunk_count(service):
    url = "/internal/knowledge/chunk"
    assert service("POST", url, json=document_payload("测试", chunkSize=256, overlap=129)).status_code == 422
    headings = "\n\n".join(f"# 节 {index}" for index in range(513))
    response = service("POST", url, json=document_payload(headings))
    assert response.status_code == 422
    assert response.json()["detail"].startswith("文档片段过多")


def test_embedding_is_authenticated_ordered_and_normalized(service):
    url = "/internal/embedding"
    texts = ["Redis 缓存", "连接池", "Redis 缓存", "CAFÉ", "Cafe\u0301", "……"]
    assert service("POST", url, authorized=False, json={"texts": texts}).status_code == 401
    response = service("POST", url, json={"texts": texts})
    assert response.status_code == 200
    result = response.json()
    assert (result["provider"], result["model"], result["dimensions"]) == ("mock", "mock-feature-hash-v1", 128)
    vectors = result["vectors"]
    assert len(vectors) == len(texts)
    assert vectors[0] == vectors[2] and vectors[0] != vectors[1]
    assert vectors[3] == vectors[4]
    assert all(len(vector) == 128 and all(math.isfinite(value) for value in vector) for vector in vectors)
    assert all(math.isclose(sum(value * value for value in vector), 1.0, rel_tol=1e-12) for vector in vectors)
    assert service("POST", url, json={"texts": texts}).json() == result


def test_embedding_is_repeatable_across_separate_python_processes():
    script = (
        'from nebula_ai.embedding import MockEmbedding; '
        'print(MockEmbedding().embed(["缓存 Redis", "prepareStatement"]).model_dump_json())'
    )
    first, second = [
        subprocess.run(
            [sys.executable, "-c", script],
            capture_output=True, text=True, check=True, timeout=10,
            env={**os.environ, "PYTHONHASHSEED": str(seed)},
        ).stdout
        for seed in (123, 456)
    ]
    assert json.loads(first) == json.loads(second)


@pytest.mark.parametrize(
    "texts",
    [[], ["缓存"] * 17, [" \u00a0"], [123], ["甲" * 180_001, "乙" * 180_000]],
)
def test_embedding_rejects_invalid_or_oversized_batches(service, texts):
    response = service("POST", "/internal/embedding", json={"texts": texts})
    assert response.status_code == 422
    assert response.json() == {"detail": "请求参数有误"}
