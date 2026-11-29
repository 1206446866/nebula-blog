from dataclasses import dataclass
from hashlib import file_digest
import os
from pathlib import Path
from threading import BoundedSemaphore
from typing import Any

from nebula_ai.embedding import EmbeddingBatch, EmbeddingBudgetExceeded, EmbeddingPurpose, EmbeddingUnavailable

MODEL = "bge-small-zh-v1.5-onnx-int8-v1"
DIMENSIONS = 512
QUERY_INSTRUCTION = "为这个句子生成表示以用于检索相关文章："
WEIGHT_SHA256 = "b9837c19ce154ff0726d398ee77abbc03a7faf0476c6f93016c84e531be7ebb5"
TOKENIZER_SHA256 = "48cea5d44424912a6fd1ea647bf4fe50b55ab8b1e5879c3275f80e339e8fae26"
MAX_WINDOWS = 48


@dataclass(frozen=True)
class BgeSettings:
    model_dir: Path
    max_tokens: int = 512
    mini_batch: int = 4
    threads: int = 2

    def __post_init__(self) -> None:
        if not 64 <= self.max_tokens <= 512 or not 1 <= self.mini_batch <= 4 or not 1 <= self.threads <= 4:
            raise ValueError("BGE 推理参数超出允许范围")

    @classmethod
    def from_env(cls) -> "BgeSettings":
        return cls(
            Path(os.environ.get("NEBULA_EMBEDDING_MODEL_DIR", "")),
            int(os.environ.get("NEBULA_EMBEDDING_MAX_TOKENS", "512")),
            int(os.environ.get("NEBULA_EMBEDDING_MINI_BATCH", "4")),
            int(os.environ.get("NEBULA_EMBEDDING_CPU_THREADS", "2")),
        )


class BgeEmbedding:
    """按固定版本在 CPU 上推理，每进程最多执行一个向量请求。"""

    def __init__(self, settings: BgeSettings):
        self.settings = settings
        self._slot = BoundedSemaphore(value=1)
        self._model: _BgeModel | None = None

    def embed(self, texts: list[str], purpose: EmbeddingPurpose = "document") -> EmbeddingBatch:
        if not self._slot.acquire(blocking=False):
            raise EmbeddingUnavailable("向量服务正在处理其他请求")
        try:
            if self._model is None:
                self._model = _BgeModel(self.settings)
            vectors = self._model.vectors(texts, purpose)
            return EmbeddingBatch(provider="bge-onnx", model=MODEL, dimensions=DIMENSIONS, vectors=vectors)
        except EmbeddingBudgetExceeded:
            raise
        except Exception as failure:
            raise EmbeddingUnavailable("本地向量模型暂时不可用") from failure
        finally:
            self._slot.release()


class _BgeModel:
    """以窗口为单位执行 ONNX，保留整段文字的 Token 顺序与覆盖范围。"""

    def __init__(self, settings: BgeSettings):
        # 开发机只需要 ONNX 的计算线程，避免普通数组操作启动额外的 BLAS 线程。
        os.environ.setdefault("OPENBLAS_NUM_THREADS", "1")
        import numpy as np
        import onnxruntime as ort
        from tokenizers import Tokenizer

        weights = settings.model_dir / "model_int8.onnx"
        vocabulary = settings.model_dir / "tokenizer.json"
        for path, expected in ((weights, WEIGHT_SHA256), (vocabulary, TOKENIZER_SHA256)):
            with path.open("rb") as artifact:
                if file_digest(artifact, "sha256").hexdigest() != expected:
                    raise ValueError("模型文件和预期版本不匹配")
        tokenizer = Tokenizer.from_file(str(vocabulary))
        tokenizer.no_truncation()
        tokenizer.no_padding()
        self._cls, self._sep, self._pad = (tokenizer.token_to_id(token) for token in ("[CLS]", "[SEP]", "[PAD]"))
        if None in (self._cls, self._sep, self._pad):
            raise ValueError("BGE 分词器缺少特殊标识")

        options = ort.SessionOptions()
        options.intra_op_num_threads = settings.threads
        options.inter_op_num_threads = 1
        options.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
        options.add_session_config_entry("session.intra_op.allow_spinning", "0")
        options.enable_mem_pattern = False
        self._session = ort.InferenceSession(str(weights), sess_options=options, providers=["CPUExecutionProvider"])
        if {value.name for value in self._session.get_inputs()} != {"input_ids", "attention_mask", "token_type_ids"}:
            raise ValueError("BGE ONNX 输入结构不匹配")
        self._tokenizer = tokenizer
        self._np = np
        self._settings = settings

    def vectors(self, texts: list[str], purpose: EmbeddingPurpose) -> list[list[float]]:
        """按原顺序聚合所有窗口的 CLS 向量，超过预算时拒绝整批。"""
        limit = self._settings.max_tokens - 2
        prefix = QUERY_INSTRUCTION if purpose == "query" else ""
        windows: list[tuple[int, list[int]]] = []
        for position, text in enumerate(texts):
            ids = self._tokenizer.encode(prefix + text, add_special_tokens=False).ids
            count = max(1, (len(ids) + limit - 1) // limit)
            if len(windows) + count > MAX_WINDOWS:
                raise EmbeddingBudgetExceeded("文本需要的完整推理窗口过多")
            windows.extend((position, ids[start:start + limit]) for start in range(0, max(1, len(ids)), limit))

        np = self._np
        sums = np.zeros((len(texts), DIMENSIONS), dtype=np.float64)
        stride = self._settings.mini_batch
        for start in range(0, len(windows), stride):
            batch = windows[start:start + stride]
            outputs = self._encode_windows(batch)
            for (position, tokens), vector in zip(batch, outputs, strict=True):
                sums[position] += vector * max(1, len(tokens))
        norms = np.linalg.norm(sums, axis=1, keepdims=True)
        if not np.isfinite(norms).all() or (norms <= 0).any():
            raise ValueError("BGE 返回无效向量")
        return (sums / norms).tolist()

    def _encode_windows(self, windows: list[tuple[int, list[int]]]) -> Any:
        """仅对当前小批次填充，使用每个窗口的首位 CLS 输出。"""
        np = self._np
        width = max(len(tokens) for _, tokens in windows) + 2
        ids = np.full((len(windows), width), self._pad, dtype=np.int64)
        mask = np.zeros_like(ids)
        for row, (_, tokens) in enumerate(windows):
            tagged = [self._cls, *tokens, self._sep]
            ids[row, :len(tagged)] = tagged
            mask[row, :len(tagged)] = 1
        hidden = self._session.run(None, {"input_ids": ids, "attention_mask": mask, "token_type_ids": np.zeros_like(ids)})[0]
        if hidden.shape != (len(windows), width, DIMENSIONS):
            raise ValueError("BGE ONNX 输出结构不匹配")
        return hidden[:, 0, :].astype(np.float64)
