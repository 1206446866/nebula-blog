import asyncio

import httpx
import pytest

from nebula_ai.app import create_app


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
