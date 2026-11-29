from collections import Counter
from hashlib import blake2s
from math import sqrt
import re
import unicodedata
from typing import Annotated, Literal, Protocol

from pydantic import BaseModel, ConfigDict, Field, StringConstraints, field_validator

MAX_TEXTS = 16
MAX_TOTAL_CHARACTERS = 360_000
_WORDS = re.compile(r"[^\W_]+")
EmbeddingText = Annotated[str, StringConstraints(strict=True, min_length=1, max_length=MAX_TOTAL_CHARACTERS)]
EmbeddingPurpose = Literal["document", "query"]


class EmbeddingUnavailable(RuntimeError):
    """模型未就绪、推理失败或当前并发已满。"""


class EmbeddingBudgetExceeded(ValueError):
    """完整文本需要的模型窗口数超出单次推理预算。"""


class EmbeddingRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    texts: Annotated[list[EmbeddingText], Field(min_length=1, max_length=MAX_TEXTS)]
    purpose: EmbeddingPurpose = "document"

    @field_validator("texts")
    @classmethod
    def check_texts(cls, texts: list[str]) -> list[str]:
        if sum(len(text) for text in texts) > MAX_TOTAL_CHARACTERS:
            raise ValueError("同一批次合计最多 36 万个字符")
        for text in texts:
            if not text.strip():
                raise ValueError("向量化文本不能为空白")
            try:
                text.encode("utf-8")
            except UnicodeEncodeError as failure:
                raise ValueError("文本包含无效的 Unicode 字符") from failure
        return texts


class EmbeddingBatch(BaseModel):
    provider: str
    model: str
    dimensions: int
    vectors: list[list[float]]


class EmbeddingProvider(Protocol):
    """为文章片段和检索文本提供同一向量空间。"""

    def embed(self, texts: list[str], purpose: EmbeddingPurpose = "document") -> EmbeddingBatch:
        """按输入顺序返回一组固定维数的向量及模型标识。"""
        ...


class MockEmbedding:
    """用稳定的词与相邻字符对生成向量，供跨进程接口和检索流程测试。"""

    dimensions = 128
    model = "mock-feature-hash-v1"

    def embed(self, texts: list[str], purpose: EmbeddingPurpose = "document") -> EmbeddingBatch:
        return EmbeddingBatch(
            provider="mock",
            model=self.model,
            dimensions=self.dimensions,
            vectors=[self._vector(text) for text in texts],
        )

    def _vector(self, text: str) -> list[float]:
        canonical = unicodedata.normalize("NFC", text).casefold()
        bins = [0] * self.dimensions
        words = Counter(match.group() for match in _WORDS.finditer(canonical))
        for word, count in words.items():
            self._add(bins, "word", word, 3 * count)
            for first, second in zip(word, word[1:]):
                self._add(bins, "pair", first + second, count)
        if not any(bins):
            # 纯标点输入或哈希正负抵消时，仍返回由文本决定的单位向量。
            self._add(bins, "fallback", " ".join(canonical.split()), 1)
        norm = sqrt(sum(value * value for value in bins))
        return [value / norm for value in bins]

    @staticmethod
    def _add(bins: list[int], kind: str, feature: str, weight: int) -> None:
        digest = blake2s(f"{kind}\0{feature}".encode("utf-8"), digest_size=8, person=b"nebmock1").digest()
        position = int.from_bytes(digest[:4], "big") % len(bins)
        bins[position] += -weight if digest[4] & 1 else weight
