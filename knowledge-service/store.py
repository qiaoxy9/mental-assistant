"""本地向量库；所有路径相对本服务目录，可用环境变量覆盖。"""
import hashlib
import json
import math
import os
from pathlib import Path
from threading import Lock
import chromadb
from hybrid import KeywordIndex, reciprocal_rank_fusion

ROOT = Path(__file__).resolve().parent
os.environ.setdefault("HF_HOME", str(ROOT / "data" / "model-cache"))

class KnowledgeStore:
    def __init__(self, path=None, embedder=None, reranker=None):
        # 默认 CPU，避免和对话模型争抢 8GB 显存。
        self.model_name = os.getenv("EMBEDDING_MODEL", "Qwen/Qwen3-Embedding-0.6B")
        self.reranker_name = os.getenv("RERANKER_MODEL", "Qwen/Qwen3-Reranker-0.6B")
        self._keyword_index = None
        self._rerank = reranker
        self._rerank_lock = Lock()
        if embedder is None:
            from sentence_transformers import SentenceTransformer
            self.model = SentenceTransformer(self.model_name, device="cpu")
            self.encode = lambda texts: self.model.encode(texts, normalize_embeddings=True).tolist()
            self.encode_query = lambda query: self.model.encode(
                [query], normalize_embeddings=True,
                prompt="Instruct: Retrieve relevant passages for the user's question.\nQuery:",
            ).tolist()
            self.tokenizer = self.model.tokenizer
            self.window = min(128, self.model.max_seq_length) - 2
        else:
            # 测试注入只用于验证存储，不代表真实语义检索能力。
            self.encode = embedder
            self.encode_query = lambda query: embedder([query])
            self.tokenizer = None
            self.window = 100
        self.client = chromadb.PersistentClient(path=str(path or os.getenv("CHROMA_PATH", ROOT / "data")))
        identity = self.model_name if embedder is None else "test-embedding-v1"
        self.collection = self.client.get_or_create_collection(
            name="knowledge_" + hashlib.sha256(identity.encode()).hexdigest()[:16],
            embedding_function=None, configuration={"hnsw": {"space": "cosine"}},
            metadata={"embedding_model": identity, "chunk_version": "token-window-v1"})
        if self.collection.metadata.get("embedding_model") != identity:
            raise RuntimeError("Embedding configuration mismatch")

    def chunks(self, text):
        if self.tokenizer:
            # 按 token 切分，避免中文片段被嵌入模型静默截断。
            tokens = self.tokenizer(text, add_special_tokens=False, return_offsets_mapping=True)
            offsets = tokens["offset_mapping"]
            for start in range(0, len(offsets), max(1, self.window - 20)):
                part = offsets[start:start+self.window]
                if part:
                    yield text[part[0][0]:part[-1][1]]
                if start+self.window >= len(offsets):
                    break
        else:
            for start in range(0, len(text), 80):
                yield text[start:start+100]

    def ingest(self, directory):
        """仅显式导入 TXT/MD；更新同来源时删除多余旧片段，不同步删除失踪文件。"""
        directory = Path(directory).resolve()
        if not directory.is_dir():
            raise ValueError("Documents directory does not exist")
        self._keyword_index = None
        count = 0
        for file in sorted(directory.rglob("*")):
            if not file.is_file() or file.suffix.lower() not in {".txt", ".md"}:
                continue
            text = file.read_text(encoding="utf-8-sig").strip()
            source = file.relative_to(directory).as_posix()
            # 可选 sidecar：example.md.meta.json，不作为知识正文入库。
            sidecar = file.with_name(file.name + ".meta.json")
            details = json.loads(sidecar.read_text(encoding="utf-8-sig")) if sidecar.exists() else {}
            allowed = {"title", "url", "published_at", "revision"}
            if not isinstance(details, dict) or set(details) - allowed or any(not isinstance(v,str) for v in details.values()):
                raise ValueError("Invalid source metadata")
            if details.get("url") and not details["url"].startswith(("https://", "http://")):
                raise ValueError("Source URL must use HTTP(S)")
            details = {"title":file.stem,"url":"","published_at":"","revision":"",**details}
            parts = list(self.chunks(text)) if text else []
            # Unicode 字符位置，end 为开区间；指向去除 BOM/首尾空白后的原文。
            if self.tokenizer and parts:
                offsets=self.tokenizer(text,add_special_tokens=False,return_offsets_mapping=True)["offset_mapping"]
                positions=[]
                for index in range(0,len(offsets),max(1,self.window-20)):
                    span=offsets[index:index+self.window]
                    positions.append((span[0][0],span[-1][1]))
                    if index+self.window>=len(offsets): break
            else:
                positions=[(index,min(index+100,len(text))) for index in range(0,len(text),80)]
            document_id = hashlib.sha256(source.encode()).hexdigest()
            ids = [f"{document_id}:{i}" for i in range(len(parts))]
            version = hashlib.sha256(text.encode()).hexdigest()
            # 先完成嵌入，再变更已有记录，模型故障不会先删旧内容。
            for start in range(0,len(parts),32):
                batch = parts[start:start+32]
                self.collection.upsert(ids=ids[start:start+32], documents=batch,
                    embeddings=self.encode(batch),
                    metadatas=[{"source":source,"document_id":document_id,"version":version,"chunk":start+i,
                        "char_start":positions[start+i][0],"char_end":positions[start+i][1],**details} for i in range(len(batch))])
            old = self.collection.get(where={"document_id":document_id},include=[])["ids"]
            stale = sorted(set(old)-set(ids))
            if stale:
                self.collection.delete(ids=stale)
            count += len(parts)
        return count

    def delete_document(self, source, apply=False):
        """默认预览；只删除精确相对来源的向量，保留源文件。不提供无鉴权 HTTP 删除。"""
        from pathlib import PurePosixPath
        if not isinstance(source,str) or not source or "\\" in source or source.startswith("/") or ":" in source or ".." in PurePosixPath(source).parts:
            raise ValueError("Use an exact relative source path")
        document_id=hashlib.sha256(source.encode()).hexdigest()
        ids=self.collection.get(where={"document_id":document_id},include=[])["ids"]
        if apply and ids:
            self.collection.delete(ids=ids)
            self._keyword_index = None
        return {"source":source,"matched_chunks":len(ids),"deleted":bool(apply and ids)}

    def search(self, query, top_k=4, threshold=0.7):
        size = self.collection.count()
        if not size:
            return []
        depth = min(size, max(12, top_k))
        result = self.collection.query(query_embeddings=self.encode_query(query), n_results=depth, include=["distances"])
        if self._keyword_index is None:
            documents = self.collection.get(include=["documents"])
            self._keyword_index = KeywordIndex(zip(documents["ids"], documents["documents"]))
        vector = {identity: max(0.0, min(1.0, 1.0 - distance))
                  for identity, distance in zip(result["ids"][0], result["distances"][0])
                  if math.isfinite(distance)}
        ranked = reciprocal_rank_fusion(vector, self._keyword_index.search(query, depth))[:depth]
        if not ranked:
            return []
        rows = self.collection.get(ids=ranked, include=["documents", "metadatas"])
        passages = dict(zip(rows["ids"], zip(rows["documents"], rows["metadatas"])))
        ranked = [identity for identity in ranked if identity in passages]
        if not ranked:
            return []
        scores = self._score(query, [passages[identity][0] for identity in ranked]) if (
            self.tokenizer is not None or self._rerank is not None
        ) else [vector.get(identity, 0.0) for identity in ranked]
        hits = []
        for id_, score in sorted(zip(ranked, scores, strict=True), key=lambda pair: -pair[1]):
            text, meta = passages[id_]
            if math.isfinite(score) and threshold <= score <= 1:
                hits.append({"id":id_,"text":text,"source":meta["source"],"score":float(score),
                    "metadata":{key:meta.get(key, "") for key in ("document_id","title","url","published_at","revision","version","chunk","char_start","char_end")}})
        return hits[:top_k]

    def _score(self, query, passages):
        with self._rerank_lock:
            if self._rerank is None:
                from sentence_transformers import CrossEncoder
                from torch.nn import Sigmoid
                model = CrossEncoder(self.reranker_name, device="cpu", max_length=2048)
                self._rerank = lambda question, texts: model.predict(
                    [(question, text) for text in texts], batch_size=2,
                    activation_fn=Sigmoid(), show_progress_bar=False,
                )
            return self._rerank(query, passages)

