import math
import os
from pathlib import Path

from fastapi.testclient import TestClient
import pytest

from nebula_ai.app import create_app
from nebula_ai.bge import BgeEmbedding, BgeSettings, DIMENSIONS, MODEL
from nebula_ai.embedding import EmbeddingBudgetExceeded


def test_missing_local_model_returns_503_without_mock(monkeypatch, tmp_path):
    token = "only-for-bge-regression-validation-001"
    monkeypatch.setenv("NEBULA_PYTHON_AI_TOKEN", token)
    monkeypatch.setenv("NEBULA_EMBEDDING_PROVIDER", "bge-onnx")
    monkeypatch.setenv("NEBULA_EMBEDDING_MODEL_DIR", str(tmp_path))
    with TestClient(create_app(), headers={"Authorization": f"Bearer {token}"}) as client:
        assert client.get("/internal/health").status_code == 200
        response = client.post("/internal/embedding", json={"texts": ["缓存失效"], "purpose": "query"})
        assert response.status_code == 503
        assert response.headers["retry-after"] == "2"
        assert str(tmp_path) not in response.text


@pytest.mark.skipif(not os.getenv("NEBULA_TEST_BGE_MODEL_DIR"), reason="需准备固定版本的本地 ONNX 权重")
def test_real_model_preserves_token_tails_and_checks_budget():
    directory = Path(os.environ["NEBULA_TEST_BGE_MODEL_DIR"])
    model = BgeEmbedding(BgeSettings(directory, max_tokens=64))
    prefix = "public synchronized void update() { count++; }\n" * 15
    a = prefix + "最终通过数据库事务加锁"
    b = prefix + "结尾讨论音阶与乐理节奏"
    result = model.embed([a, b])
    assert result.model == MODEL
    assert result.dimensions == DIMENSIONS
    assert result.vectors[0] != result.vectors[1]
    for vector in result.vectors:
        assert len(vector) == DIMENSIONS
        assert math.isclose(math.fsum(value * value for value in vector), 1, abs_tol=1e-9)
    assert model.embed(["连接池"], "query").vectors != model.embed(["连接池"]).vectors
    with pytest.raises(EmbeddingBudgetExceeded):
        model.embed([prefix * 70])
