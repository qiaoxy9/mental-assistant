import sys
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
from fastapi.testclient import TestClient
from store import KnowledgeStore
from app import create_app

def embedding(texts):
    # 故障隔离用确定性向量：只有 alpha 与 beta 两类，不下载真实模型。
    return [[1.,0.,0.] if "alpha" in text else [0.,1.,0.] for text in texts]

def test_idempotent_persistent_update_and_unrelated(tmp_path):
    docs=tmp_path/"docs";docs.mkdir()
    file=docs/"demo.txt";file.write_text("alpha "*50,encoding="utf-8")
    path=tmp_path/"db";store=KnowledgeStore(path,embedding)
    store.ingest(docs);n=store.collection.count();store.ingest(docs)
    assert store.collection.count()==n
    assert store.search("alpha")[0]["source"]=="demo.txt"
    assert store.search("beta")==[]
    reloaded=KnowledgeStore(path,embedding)
    assert reloaded.search("alpha")
    file.write_text("alpha",encoding="utf-8");reloaded.ingest(docs)
    assert reloaded.collection.count()==1

def test_http_contract_and_validation(tmp_path):
    store=KnowledgeStore(tmp_path/"db",embedding)
    with TestClient(create_app(store)) as client:
        assert client.post("/search",json={"query":"alpha","topK":4}).json()=={"hits":[]}
        assert client.post("/search",json={"query":"","topK":0}).status_code==422
        assert client.post("/search",json={"query":"   "}).status_code==422
        assert client.get("/health").json()["status"]=="UP"

def test_lexical_recall_and_reranking_promote_a_passage_missing_from_dense_candidates(tmp_path):
    from hybrid import reciprocal_rank_fusion

    docs = tmp_path / "docs"
    docs.mkdir()
    for index in range(12):
        (docs / f"noise-{index}.txt").write_text("alpha 语义干扰", encoding="utf-8")
    (docs / "exact.txt").write_text("期末考试复习计划", encoding="utf-8")

    def rerank(_, passages):
        return [0.95 if "期末考试" in passage else 0.72 for passage in passages]

    store = KnowledgeStore(tmp_path / "db", embedding, rerank)
    store.ingest(docs)
    assert reciprocal_rank_fusion(["dense", "both"], ["keyword", "both"])[0] == "both"
    hits = store.search("alpha 期末考试", top_k=4)
    assert len(hits) == 4
    assert hits[0]["source"] == "exact.txt"
    assert hits[0]["score"] == 0.95
    store.delete_document("exact.txt", apply=True)
    assert all(hit["source"] != "exact.txt" for hit in store.search("alpha 期末考试"))

