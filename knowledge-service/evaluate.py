"""JSONL 检索评估：按文档来源去重，报告命中、召回、MRR 和无关误命中。"""
import argparse
import json
from pathlib import Path
from store import KnowledgeStore

def evaluate(store, cases, top_k=4, threshold=0.7):
    if not 1<=top_k<=20 or not 0<=threshold<=1:
        raise ValueError("Invalid evaluation parameters")
    rows=[]; seen=set()
    for case in cases:
        if not isinstance(case,dict) or not isinstance(case.get("id"),str) or not case["id"] or case["id"] in seen:
            raise ValueError("Case IDs must be unique nonempty strings")
        seen.add(case["id"])
        expected=case.get("expected_sources")
        if not isinstance(case.get("query"),str) or not case["query"].strip() or not isinstance(expected,list) or any(not isinstance(s,str) or not s for s in expected):
            raise ValueError("Invalid evaluation case")
        sources=list(dict.fromkeys(h["source"] for h in store.search(case["query"],top_k,threshold)))
        relevant=set(expected)
        matching=relevant.intersection(sources)
        rank=next((i for i,s in enumerate(sources,1) if s in relevant),None)
        rows.append({"id":case["id"],"sources":sources,"expected_sources":sorted(relevant),
            "hit":bool(matching),"recall":len(matching)/len(relevant) if relevant else None,
            "reciprocal_rank":1/rank if rank else 0,"false_positive":bool(sources) if not relevant else None})
    if not rows:
        raise ValueError("Evaluation set is empty")
    positive=[r for r in rows if r["expected_sources"]];negative=[r for r in rows if not r["expected_sources"]]
    average=lambda values:sum(values)/len(values) if values else None
    return {"topK":top_k,"threshold":threshold,"cases":len(rows),"positive_cases":len(positive),"negative_cases":len(negative),
        "hit_rate":average([r["hit"] for r in positive]),"mean_recall":average([r["recall"] for r in positive]),
        "mrr":average([r["reciprocal_rank"] for r in positive]),
        "negative_false_positive_rate":average([r["false_positive"] for r in negative]),"results":rows}

if __name__ == "__main__":
    p=argparse.ArgumentParser()
    p.add_argument("--cases",required=True)
    p.add_argument("--output",required=True)
    p.add_argument("--top-k",type=int,default=4)
    p.add_argument("--threshold",type=float,default=0.7)
    args=p.parse_args()
    cases=[json.loads(line) for line in Path(args.cases).read_text(encoding="utf-8-sig").splitlines() if line.strip()]
    store=KnowledgeStore()
    report=evaluate(store,cases,args.top_k,args.threshold)
    report["embedding_model"]=store.model_name
    report["reranker_model"]=store.reranker_name
    report["collection"]=store.collection.name
    report["chunks"]=store.collection.count()
    Path(args.output).write_text(json.dumps(report,ensure_ascii=False,indent=2),encoding="utf-8")
    print("Evaluation complete; report saved (queries are omitted).")
