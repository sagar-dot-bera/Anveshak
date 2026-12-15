"""Measure retrieval against pinned ONNX; optionally replay turns through a running app."""
import argparse
import json
import math
import os
from pathlib import Path
from statistics import mean, median
from time import perf_counter
from urllib.request import Request, urlopen

DATA = Path(__file__).with_name("cedar.json")


def http(base, path, body=None, token=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    payload = None if body is None else json.dumps(body).encode()
    with urlopen(Request(base.rstrip("/") + path, data=payload, headers=headers), timeout=240) as response:
        return json.load(response)


def batches(encoder, passages):
    vectors = []
    for i in range(0, len(passages), 16):
        batch = [text for _, text in passages[i:i + 16]]
        items = http(encoder, "/embed/batch", {"texts": batch})["items"]
        assert [item["index"] for item in items] == list(range(len(batch)))
        vectors.extend(item["embedding"] for item in items)
    return vectors


def rank(vector, passages, vectors, top_k, threshold):
    hits = sorted(
        ((sum(x * y for x, y in zip(vector, other)), page, text)
         for (page, text), other in zip(passages, vectors)),
        reverse=True,
    )
    selected, seen, remaining = [], set(), 10000
    for score, page, text in hits[:3 * top_k]:
        normalized = " ".join(text.lower().split())
        cost = len(json.dumps({"id": f"S{len(selected) + 1}", "passage": text},
                              ensure_ascii=False).encode() + b"\n")
        if score < threshold or normalized in seen or cost > remaining:
            continue
        seen.add(normalized)
        selected.append((score, page, text))
        remaining -= cost
        if len(selected) == top_k:
            break
    return selected


def latency(times):
    return {"p50_ms": round(median(times), 2), "p95_ms": round(sorted(times)[math.ceil(.95 * len(times)) - 1], 2)}


def retrieval(args, fixture):
    questions = fixture["questions"]
    pages = list(enumerate(fixture["pages"], 1))
    for question in questions:
        if question["answer"] is not None:
            assert question["support"] in fixture["pages"][question["page"] - 1], question["id"]

    current = [(page, chunk) for page, text in pages
               for chunk in http(args.embedding, "/chunk", {"text": text})["chunks"]]
    baseline = [(page, text[start:start + 2000]) for page, text in pages
                for start in range(0, len(text), 2000)]
    for name, passages, top_k, threshold, oracle in [
        ("fixed-character baseline proxy", baseline, 5, -1, False),
        ("token-aware, original question", current, args.top_k, args.threshold, False),
        ("token-aware, manually resolved follow-ups", current, args.top_k, args.threshold, True),
    ]:
        vectors = batches(args.embedding, passages)
        ranks, rejected, times, misses = [], [], [], []
        for case in questions:
            start = perf_counter()
            query = case.get("standalone", case["question"]) if oracle else case["question"]
            vector = http(args.embedding, "/embed", {"text": query})["embedding"]
            hits = rank(vector, passages, vectors, top_k, threshold)
            times.append(1000 * (perf_counter() - start))
            if case["answer"] is None:
                rejected.append(not hits)
                continue
            hit = next((i for i, (_, page, text) in enumerate(hits, 1)
                        if page == case["page"] and case["support"] in text), 0)
            ranks.append(hit)
            if not hit:
                misses.append(case["id"])
        print(json.dumps({"mode": name, "chunks": len(passages), "k": top_k,
                          "threshold": threshold, "answerable_cases": len(ranks),
                          "recall_at_k": round(mean(r > 0 for r in ranks), 3),
                          "mrr": round(mean(1 / r if r else 0 for r in ranks), 3),
                          "unanswerable_retrieval_rejection": round(mean(rejected), 3),
                          "query_embedding_and_retrieval": latency(times), "misses": misses}))


def live(args, fixture):
    token = os.environ["ANVESHAK_EVAL_TOKEN"]
    scored = json.loads(Path(args.human_scores).read_text(encoding="utf-8")) if args.human_scores else {}
    times, rejections, supported, citation_precision = [], [], [], []
    answers = []
    for case in fixture["questions"]:
        session = http(args.api, "/chat-sessions", {"paperId": args.paper}, token)["sessionId"]
        path = f"/chat-sessions/{session}/messages"
        if case.get("preceding"):
            http(args.api, path, {"message": case["preceding"]}, token)
        start = perf_counter()
        result = http(args.api, path, {"message": case["question"]}, token)
        elapsed = 1000 * (perf_counter() - start)
        times.append(elapsed)
        pages = [s["pageNumber"] for s in result["sources"] if s["paperId"] == args.paper]
        complete = result["status"] == "ANSWERED"
        if case["answer"] is None:
            rejections.append(result["status"] == "INSUFFICIENT_EVIDENCE")
        else:
            gold_hits = sum(page == case["page"] for page in pages)
            supported.append(complete and gold_hits > 0)
            if result["sources"]:
                citation_precision.append(gold_hits / len(result["sources"]))
        answers.append({"id": case["id"], "answer": result["message"], "status": result["status"],
                        "expected_answer": case["answer"], "support": case.get("support"),
                        "cited_pages": pages, "latency_ms": round(elapsed, 2)})
    answerable_ids = {case["id"] for case in fixture["questions"] if case["answer"] is not None}
    human = [value for key, value in scored.items() if key in answerable_ids and isinstance(value, bool)]
    print(json.dumps({"cases": answers, "page_citation_precision_when_cited": mean(citation_precision)
                      if citation_precision else None, "support_coverage": mean(supported),
                      "unanswerable_abstention": mean(rejections), "end_to_end": latency(times),
                      "human_answer_correctness": mean(human) if human else None,
                      "human_answer_count": len(human)}, indent=2))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--embedding", default="http://localhost:8001")
    parser.add_argument("--top-k", default=8, type=int)
    parser.add_argument("--threshold", default=.25, type=float)
    parser.add_argument("--api", help="Run live through the Spring API instead of measuring retrieval")
    parser.add_argument("--paper", help="ID of the six-page Cedar fixture in the current user's library")
    parser.add_argument("--human-scores", help="Optional JSON mapping answerable case IDs to reviewer decisions")
    options = parser.parse_args()
    fixture = json.loads(DATA.read_text(encoding="utf-8"))
    if options.api:
        if not options.paper or not os.getenv("ANVESHAK_EVAL_TOKEN"):
            parser.error("--api requires --paper and ANVESHAK_EVAL_TOKEN")
        live(options, fixture)
    else:
        retrieval(options, fixture)
