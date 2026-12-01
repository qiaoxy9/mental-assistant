import json
import pytest
from store import KnowledgeStore
from evaluate import evaluate

def embed(texts):
    return [[1.,0.] if "alpha" in t else [0.,1.] for t in texts]

def test_metadata_and_precise_delete(tmp_path):
    docs=tmp_path/"docs";docs.mkdir()
    text="alpha "*40
    (docs/"first.md").write_text(text,encoding="utf-8")
    (docs/"other.txt").write_text("beta",encoding="utf-8")
    meta=docs/"first.md.meta.json"
    meta.write_text(json.dumps({"title":"虚构来源","url":"https://example.com/fiction","published_at":"","revision":"v1"}),encoding="utf-8")
    store=KnowledgeStore(tmp_path/"db",embed);store.ingest(docs)
    hit=store.search("alpha")[0]
    assert hit["metadata"]["title"]=="虚构来源"
    assert hit["metadata"]["revision"]=="v1"
    for h in store.search("alpha"):
        m=h["metadata"]; assert text.strip()[m["char_start"]:m["char_end"]]==h["text"]
    preview=store.delete_document("first.md");assert preview["matched_chunks"]>0 and not preview["deleted"]
    assert store.search("alpha")
    assert store.delete_document("first.md",True)["deleted"]
    assert not store.search("alpha") and store.search("beta")
    assert not store.delete_document("first.md",True)["deleted"]
    assert (docs/"first.md").exists()
    with pytest.raises(ValueError):store.delete_document("../first.md",True)

def test_invalid_metadata_does_not_overwrite(tmp_path):
    docs=tmp_path/"docs";docs.mkdir();(docs/"x.txt").write_text("alpha",encoding="utf-8")
    store=KnowledgeStore(tmp_path/"db",embed);store.ingest(docs)
    (docs/"x.txt.meta.json").write_text('{"url":"javascript:bad"}',encoding="utf-8")
    with pytest.raises(ValueError):store.ingest(docs)
    assert store.search("alpha")

def test_metrics_are_document_deduplicated_and_negative_separate():
    class Fake:
        def search(self,query,k,threshold):
            return [{"source":s} for s in {"hit":["a","a","b"],"miss":["x"],"empty":[],"false":["x"]}[query]]
    cases=[{"id":"1","query":"hit","expected_sources":["b"]},
           {"id":"2","query":"miss","expected_sources":["a"]},
           {"id":"3","query":"empty","expected_sources":[]},
           {"id":"4","query":"false","expected_sources":[]}]
    report=evaluate(Fake(),cases)
    assert report["hit_rate"]==.5 and report["mean_recall"]==.5
    assert report["mrr"]==.25 and report["negative_false_positive_rate"]==.5
    assert "query" not in report["results"][0]
    with pytest.raises(ValueError):evaluate(Fake(),[cases[0],cases[0]])
    with pytest.raises(ValueError):evaluate(Fake(),[])
