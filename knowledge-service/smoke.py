"""使用临时虚构资料验证真实 Embedding、混合召回和重排。"""
from pathlib import Path
from tempfile import TemporaryDirectory
from store import KnowledgeStore

if __name__ == "__main__":
    with TemporaryDirectory(ignore_cleanup_errors=True) as temp:
        root=Path(temp)
        docs=root/"docs"
        docs.mkdir()
        content="虚构联调：蓝色纸船放在书架第三层。"
        (docs/"fiction.txt").write_text(content,encoding="utf-8")
        store=KnowledgeStore(root/"db")
        store.ingest(docs)
        before=store.collection.count()
        store.ingest(docs)
        assert store.collection.count()==before
        result=store.search(content)
        assert result and result[0]["source"]=="fiction.txt"
        assert 0.7 <= result[0]["score"] <= 1
        print("PASS real embedding, hybrid retrieval, reranking and idempotent ingestion")
        # Windows 上 Chroma 可能仍持有文件句柄，退出时临时目录清理忽略占用。
