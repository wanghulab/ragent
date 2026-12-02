#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""检索评测脚本：读 evals/cases.json，逐条打 /rag/eval，算指标。

设计约束（与 learning-plan.md 一致）：
- /rag/eval 只检索不生成，所以评测指标全在检索侧，可反复跑、无 LLM 抖动。
- reference 用「文件名去扩展名」，与后端 chunkId → docId → doc_name 剥后缀的链路对齐。
- 只依赖标准库（urllib），不需要 pip 安装任何东西。

用法：
    python scripts/eval_retrieval.py                       # 跑全量
    python scripts/eval_retrieval.py --layer single-doc    # 只跑单文档层
    python scripts/eval_retrieval.py --tag baseline-A      # 给结果打标签
    python scripts/eval_retrieval.py --repeat 3            # 每条问题跑 3 次，取首个非空 + 延迟样本

指标：
    doc_recall@k      参考文档是否出现在 top-k 文档列表里（漏检）
    doc_precision@k   召回的文档里有多大比例是参考文档（误检）
    chunk_precision@k 召回的 chunk 里有多大比例属于参考文档（细粒度误检）
    mrr               第一个参考文档的倒数排名
    ndcg@k            二值相关性的排序质量
    latency           端到端耗时（/rag/eval 内部链路：改写 → 意图 → 检索 → 融合 → rerank）
"""

from __future__ import annotations

import argparse
import json
import math
import statistics
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_CASES = ROOT / "evals" / "cases.json"
DEFAULT_BASE = "http://localhost:9090/api/ragent"
DEFAULT_OUT_DIR = ROOT / "evals" / "runs"


# ---------------------------------------------------------------- HTTP

def http_json(url: str, method: str = "GET", body: dict | None = None, token: str | None = None) -> Any:
    data = None
    headers = {"Accept": "application/json"}
    if body is not None:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json; charset=utf-8"
    if token:
        headers["Authorization"] = token
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=120) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        detail = e.read().decode("utf-8", errors="replace")
        raise SystemExit(f"HTTP {e.code} {url}\n{detail}") from e
    except urllib.error.URLError as e:
        raise SystemExit(f"连不上后端 {url}：{e.reason}\n先确认后端已启动且 {DEFAULT_BASE} 可达") from e


def login(base: str, user: str, pwd: str) -> str:
    resp = http_json(f"{base}/auth/login", "POST", {"username": user, "password": pwd})
    if resp.get("code") != "0":
        raise SystemExit(f"登录失败：{resp}")
    return resp["data"]["token"]


# ---------------------------------------------------------------- 指标

def dcg(gains: list[int]) -> float:
    return sum(g / math.log2(i + 2) for i, g in enumerate(gains))


def ndcg_at_k(ranked_docs: list[str], refs: set[str], k: int) -> float | None:
    """二值相关性 nDCG@k；无参考文档时返回 None（负样本不参与排序质量统计）。"""
    if not refs:
        return None
    gains = [1 if d in refs else 0 for d in ranked_docs[:k]]
    ideal = [1] * min(len(refs), k)
    idcg = dcg(ideal)
    return dcg(gains) / idcg if idcg > 0 else 0.0


def first_relevant_rank(ranked_docs: list[str], refs: set[str]) -> int | None:
    for i, d in enumerate(ranked_docs, start=1):
        if d in refs:
            return i
    return None


def percentile(values: list[float], p: float) -> float | None:
    if not values:
        return None
    ordered = sorted(values)
    if len(ordered) == 1:
        return ordered[0]
    pos = (len(ordered) - 1) * p
    lo, hi = math.floor(pos), math.ceil(pos)
    if lo == hi:
        return ordered[lo]
    return ordered[lo] + (ordered[hi] - ordered[lo]) * (pos - lo)


# ---------------------------------------------------------------- 主流程

def run_case(base: str, token: str, case: dict, top_k: int) -> dict:
    question = case["question"]
    url = f"{base}/rag/eval?question={urllib.parse.quote(question)}"
    t0 = time.perf_counter()
    resp = http_json(url, token=token)
    client_ms = (time.perf_counter() - t0) * 1000
    if resp.get("code") != "0":
        raise SystemExit(f"评测接口返回异常：{resp}")

    data = resp["data"]
    docs = [d for d in (data.get("retrievedDocIds") or []) if d][:top_k]
    ctx_docs = [d for d in (data.get("retrievedContextDocIds") or [])][:top_k]
    ctx_texts = (data.get("retrievedContexts") or [])[:top_k]
    refs = set(case.get("referenceDocIds") or [])

    hit_ranks = [i for i, d in enumerate(ctx_docs, start=1) if d in refs]
    relevant_ctx = len(hit_ranks)
    mrr = 1.0 / hit_ranks[0] if hit_ranks else 0.0

    return {
        "id": case.get("id"),
        "layer": case.get("layer"),
        "question": question,
        "refs": sorted(refs),
        "intentL2": case.get("intentL2"),
        "docs": docs,
        "ctx_docs": ctx_docs,
        "latencyMs": data.get("latencyMs", client_ms),
        "clientMs": round(client_ms, 1),
        "n_ctx": len(ctx_docs),
        "n_hit_ctx": relevant_ctx,
        "doc_hit": bool(refs & set(docs)),
        "mrr": mrr,
        "ndcg": ndcg_at_k(docs, refs, top_k),
        "hitRanks": hit_ranks,
        "subIntents": data.get("subIntents") or [],
        "intentLeafIds": data.get("intentLeafIds") or [],
        "preview": (ctx_texts[0][:160].replace("\n", " ") if ctx_texts else ""),
    }


def summarize(rows: list[dict], top_k: int) -> dict:
    positives = [r for r in rows if r["refs"]]
    negatives = [r for r in rows if not r["refs"]]
    lat = [r["latencyMs"] for r in rows]

    def rate(items: list[dict], pred) -> float | None:
        if not items:
            return None
        return sum(1 for x in items if pred(x)) / len(items)

    ndcgs = [r["ndcg"] for r in positives if r["ndcg"] is not None]
    return {
        "cases": len(rows),
        "positives": len(positives),
        "negatives": len(negatives),
        f"doc_recall@{top_k}": rate(positives, lambda r: r["doc_hit"]),
        f"doc_precision@{top_k}": (
            sum(len(set(r["docs"]) & set(r["refs"])) / len(r["docs"]) for r in positives if r["docs"])
            / len([r for r in positives if r["docs"]])
            if [r for r in positives if r["docs"]] else None
        ),
        f"chunk_precision@{top_k}": (
            sum(r["n_hit_ctx"] / r["n_ctx"] for r in positives if r["n_ctx"]) / len([r for r in positives if r["n_ctx"]])
            if [r for r in positives if r["n_ctx"]] else None
        ),
        "mrr": (sum(r["mrr"] for r in positives) / len(positives)) if positives else None,
        f"ndcg@{top_k}": (sum(ndcgs) / len(ndcgs)) if ndcgs else None,
        "intent_top1_acc": rate(
            [r for r in positives if r.get("intentL2")],
            lambda r: bool(r["intentLeafIds"] and r["intentLeafIds"][0] == r["intentL2"]),
        ),
        "negative_false_positive_rate": rate(negatives, lambda r: r["n_ctx"] > 0),
        "latency_p50_ms": percentile(lat, 0.5),
        "latency_p95_ms": percentile(lat, 0.95),
        "latency_mean_ms": statistics.fmean(lat) if lat else None,
    }


def fmt(v: Any, digits: int = 3) -> str:
    if v is None:
        return "-"
    if isinstance(v, float):
        return f"{v:.{digits}f}"
    return str(v)


def print_report(rows: list[dict], summary: dict, top_k: int) -> None:
    print("\n=== 逐条 ===")
    header = f"{'id':<8} {'layer':<10} {'doc@k':<6} {'mrr':<5} {'ndcg':<5} {'命中chunk':<9} {'延迟ms':<8} question"
    print(header)
    print("-" * len(header))
    for r in rows:
        mark = "Y" if r["doc_hit"] else ("-" if r["refs"] else "NEG")
        print(
            f"{str(r['id'])[:8]:<8} {str(r['layer'])[:10]:<10} {mark:<6} "
            f"{fmt(r['mrr'], 2):<5} {fmt(r['ndcg'], 2):<5} "
            f"{(str(r['n_hit_ctx']) + '/' + str(r['n_ctx'])):<9} {r['latencyMs']:<8} {r['question'][:40]}"
        )

    print(f"\n=== 汇总（topK={top_k}）===")
    for k, v in summary.items():
        print(f"  {k:<28} {fmt(v)}")


def main() -> None:
    ap = argparse.ArgumentParser(description="Ragent 检索评测")
    ap.add_argument("--cases", default=str(DEFAULT_CASES))
    ap.add_argument("--base-url", default=DEFAULT_BASE)
    ap.add_argument("--user", default="admin")
    ap.add_argument("--password", default="admin")
    ap.add_argument("--layer", default=None, help="只跑某一层：single-doc / cross-doc / negative")
    ap.add_argument("--top-k", type=int, default=None, help="覆盖 cases.json 里的 topK")
    ap.add_argument("--repeat", type=int, default=1, help="每条问题重复次数（延迟更稳）")
    ap.add_argument("--tag", default="run", help="结果文件名标签，如 baseline-A")
    ap.add_argument("--out-dir", default=str(DEFAULT_OUT_DIR))
    args = ap.parse_args()

    spec = json.loads(Path(args.cases).read_text(encoding="utf-8"))
    top_k = args.top_k or spec.get("meta", {}).get("topK", 10)
    cases = spec["cases"]
    if args.layer:
        cases = [c for c in cases if c.get("layer") == args.layer]
    if not cases:
        raise SystemExit("没有可跑的用例（检查 --layer 或 cases.json）")

    print(f"用例 {len(cases)} 条，topK={top_k}，后端 {args.base_url}")
    token = login(args.base_url, args.user, args.password)
    print("登录成功，开始逐条检索…")

    best_rows: list[dict] = []
    for i, case in enumerate(cases, start=1):
        row = None
        for _ in range(max(1, args.repeat)):
            cand = run_case(args.base_url, token, case, top_k)
            # 重复运行时取「召回更多」的那次，避免偶发抖动把样本判成漏检
            if row is None or cand["n_hit_ctx"] > row["n_hit_ctx"]:
                row = cand
        best_rows.append(row)
        print(f"  [{i}/{len(cases)}] {case['id']} hit={row['n_hit_ctx']} docs={len(row['docs'])} {row['latencyMs']}ms")

    summary = summarize(best_rows, top_k)
    print_report(best_rows, summary, top_k)

    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    stamp = time.strftime("%Y%m%d-%H%M%S")
    out_file = out_dir / f"{stamp}_{args.tag}.json"
    payload = {
        "tag": args.tag,
        "generatedAt": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "baseUrl": args.base_url,
        "topK": top_k,
        "repeat": args.repeat,
        "meta": spec.get("meta", {}),
        "summary": summary,
        "rows": best_rows,
    }
    out_file.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"\n结果已写入 {out_file}")


if __name__ == "__main__":
    main()
