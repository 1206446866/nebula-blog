import argparse
import json
import math
from pathlib import Path
import platform
import statistics
import time

from nebula_ai.bge import BgeEmbedding, BgeSettings
from nebula_ai.embedding import MAX_TEXTS, MockEmbedding


def peak_rss_mib() -> float | None:
    """读取本进程的峰值常驻内存，Linux 系统以 KiB 报告。"""
    if platform.system() != "Linux":
        return None
    import resource
    return round(resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / 1024, 2)


def run(args: argparse.Namespace) -> dict:
    """逐进程测试一个模型，使用相同语料和精确余弦排序。"""
    dataset = json.loads(Path(__file__).with_name("chinese_tech.json").read_text(encoding="utf-8"))
    documents = dataset["documents"]
    labels = list(documents)
    texts = list(documents.values())
    queries = dataset["queries"]
    provider = MockEmbedding() if args.provider == "mock" else BgeEmbedding(BgeSettings(args.model_dir, threads=args.threads))
    baseline_rss = peak_rss_mib()
    started = time.perf_counter()
    vectors = []
    for offset in range(0, len(texts), MAX_TEXTS):
        batch = provider.embed(texts[offset:offset + MAX_TEXTS])
        vectors.extend(batch.vectors)
    index_ms = (time.perf_counter() - started) * 1000

    times = []
    recalls = {k: [] for k in (1, 3, 5)}
    reciprocal = []
    for iteration in range(args.repeats):
        for query in queries:
            started = time.perf_counter()
            value = provider.embed([query["text"]], "query").vectors[0]
            scores = [math.fsum(x * y for x, y in zip(row, value, strict=True)) for row in vectors]
            ordered = [labels[i] for i in sorted(range(len(scores)), key=lambda i: -scores[i])]
            times.append((time.perf_counter() - started) * 1000)
            if iteration == 0:
                relevant = set(query["relevant"])
                for k, matches in recalls.items():
                    matches.append(len(relevant.intersection(ordered[:k])) / len(relevant))
                reciprocal.append(1 / min(i for i, doc in enumerate(ordered, start=1) if doc in relevant))
    times.sort()
    return {
        "provider": batch.provider,
        "model": batch.model,
        "dimensions": batch.dimensions,
        "documents": len(documents),
        "queries": len(queries),
        "repeats": args.repeats,
        "recall": {f"@{k}": round(statistics.mean(scores), 4) for k, scores in recalls.items()},
        "mrr": round(statistics.mean(reciprocal), 4),
        "cold_document_batch_ms": round(index_ms, 2),
        "warm_query_p50_ms": round(statistics.median(times), 2),
        "warm_query_p95_ms": round(times[math.ceil(len(times) * 0.95) - 1], 2),
        "baseline_peak_rss_mib": baseline_rss,
        "peak_rss_mib": peak_rss_mib(),
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="用固定中文技术语料对比向量检索")
    parser.add_argument("--provider", choices=("mock", "bge-onnx"), required=True)
    parser.add_argument("--model-dir", type=Path)
    parser.add_argument("--threads", type=int, choices=range(1, 5), default=2)
    parser.add_argument("--repeats", type=int, choices=range(1, 11), default=3)
    options = parser.parse_args()
    if options.provider == "bge-onnx" and options.model_dir is None:
        parser.error("BGE 需要本地模型目录")
    print(json.dumps(run(options), ensure_ascii=False, indent=2))
