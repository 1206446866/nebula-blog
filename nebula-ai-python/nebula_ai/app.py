import os
from hashlib import sha256
import re
import secrets
import unicodedata
from typing import Annotated, Literal

from fastapi import Depends, FastAPI, HTTPException, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from pydantic import BaseModel, ConfigDict, StringConstraints, field_validator

from nebula_ai.embedding import (
    EmbeddingBatch, EmbeddingBudgetExceeded, EmbeddingProvider, EmbeddingRequest, EmbeddingUnavailable, MockEmbedding,
)
from nebula_ai.knowledge import ChunkLimitExceeded, KnowledgeDocument, MarkdownRequest, build_document

TOKEN_PATTERN = re.compile(r"[A-Za-z0-9_-]{32,128}")


def _embedding_provider() -> EmbeddingProvider:
    """按进程设置选择模型，模型故障时保留其他辅助接口。"""
    provider = os.environ.get("NEBULA_EMBEDDING_PROVIDER", "mock")
    if provider == "mock":
        return MockEmbedding()
    if provider == "bge-onnx":
        from nebula_ai.bge import BgeEmbedding, BgeSettings
        return BgeEmbedding(BgeSettings.from_env())
    raise ValueError("未知向量模型配置")


class TextRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    text: Annotated[str, StringConstraints(strict=True, min_length=1, max_length=6000)]

    @field_validator("text")
    @classmethod
    def require_visible_text(cls, text: str) -> str:
        if not text.strip():
            raise ValueError("请输入文本")
        try:
            text.encode("utf-8")
        except UnicodeEncodeError as failure:
            raise ValueError("文本包含无效的 Unicode 字符") from failure
        return text


class HealthResponse(BaseModel):
    status: Literal["ok"] = "ok"
    service: Literal["nebula-ai-python"] = "nebula-ai-python"


class TextResponse(BaseModel):
    provider: Literal["mock"] = "mock"
    text: str
    characterCount: int


def create_app() -> FastAPI:
    """读取进程内的共享凭据并创建仅供 Java 调用的服务。"""
    token = os.environ.get("NEBULA_PYTHON_AI_TOKEN", "")
    if not TOKEN_PATTERN.fullmatch(token):
        raise RuntimeError("请为 Python 辅助服务设置有效的共享凭据")

    bearer = HTTPBearer(auto_error=False)
    expected = token.encode("ascii")
    embedding = _embedding_provider()

    def require_service(
        credentials: Annotated[HTTPAuthorizationCredentials | None, Depends(bearer)],
    ) -> None:
        """按服务凭据鉴权，统一处理缺失与不匹配。"""
        if credentials is None or not secrets.compare_digest(
            credentials.credentials.encode("utf-8"), expected
        ):
            raise HTTPException(
                status_code=401,
                detail="服务身份验证失败",
                headers={"WWW-Authenticate": "Bearer"},
            )

    app = FastAPI(
        title="Nebula AI 辅助服务",
        dependencies=[Depends(require_service)],
        docs_url=None,
        redoc_url=None,
        openapi_url=None,
    )

    @app.exception_handler(RequestValidationError)
    async def invalid_request(_request: Request, _failure: RequestValidationError) -> JSONResponse:
        """返回统一校验错误，避免在响应中回显请求素材。"""
        return JSONResponse(status_code=422, content={"detail": "请求参数有误"})

    @app.get("/internal/health")
    def health() -> HealthResponse:
        return HealthResponse()

    @app.post("/internal/text/normalize")
    def normalize(request: TextRequest) -> TextResponse:
        """整理文本编码和空白，保留行与段落的先后关系。"""
        text = unicodedata.normalize("NFC", request.text)
        text = text.replace("\r\n", "\n").replace("\r", "\n")
        lines = [" ".join(line.split()) for line in text.split("\n")]
        result = re.sub(r"\n{3,}", "\n\n", "\n".join(lines)).strip()
        return TextResponse(text=result, characterCount=len(result))

    @app.post("/internal/knowledge/chunk")
    def chunk_document(request: MarkdownRequest) -> KnowledgeDocument:
        """校验原始 Markdown 版本，生成可重复的知识片段。"""
        if sha256(request.markdown.encode("utf-8")).hexdigest() != request.contentVersion:
            raise HTTPException(status_code=409, detail="文章正文版本不匹配")
        try:
            return build_document(request)
        except ChunkLimitExceeded as failure:
            raise HTTPException(status_code=422, detail="文档片段过多，请提高切分长度或缩短正文") from failure

    @app.post("/internal/embedding")
    def embed_texts(request: EmbeddingRequest) -> EmbeddingBatch:
        """按配置向量化文章或查询，保持输入顺序。"""
        try:
            return embedding.embed(request.texts, request.purpose)
        except EmbeddingBudgetExceeded as failure:
            raise HTTPException(status_code=422, detail="文本超出完整向量化预算，请缩短后重试") from failure
        except EmbeddingUnavailable as failure:
            raise HTTPException(status_code=503, detail="本地向量模型暂时不可用", headers={"Retry-After": "2"}) from failure

    return app
