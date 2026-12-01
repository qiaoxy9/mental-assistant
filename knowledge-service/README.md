# 本地 Chroma 知识服务

Python 3.12，本地 CPU 推理。默认使用 Qwen3-Embedding-0.6B 与 Qwen3-Reranker-0.6B。首次需要下载模型，之后可从本机缓存加载。服务兼容 Java 的 POST /search。

## 安装与启动（CMD）

```cmd
cd /d "C:\Users\Qiaoxy\Documents\ChatGPT\心理助手\knowledge-service"
python -m venv .venv
.venv\Scripts\activate
python -m pip install -r requirements.lock.txt
```

如果已创建虚拟环境，只需激活。把允许使用的 UTF-8 TXT/MD 放到 documents，先入库再启动；入库时停止知识服务：

requirements.lock.txt 记录本次 Windows/Python 3.12 验证的依赖；requirements.txt 是升级时的版本范围。模型缓存默认位于 data/model-cache，可通过 HF_HOME 改变。

```cmd
python ingest.py
python -m uvicorn app:app --host 127.0.0.1 --port 9002 --workers 1
```

浏览 http://127.0.0.1:9002/docs 测试接口；GET /health 返回就绪状态和片段数量。首次加载模型可能较慢。没有文档时 /search 返回空数组，不编造知识。

```json
{"query":"你的检索问题","topK":4}
```

响应为 {"hits":[{"id":"...","text":"...","source":"...","score":0.9}]}。向量路使用 Chroma HNSW 余弦检索，关键词路使用 BM25，中文按相邻双字切分。默认两路各取最多 12 个候选，以 RRF（k=60）按片段 ID 融合，取前 12 个交给重排模型。最终按重排分降序返回最多 Top 4。score 是重排 logit 经 Sigmoid 转换的相关性分数，默认门槛 0.7，Java 仍执行 0.7 的最低门槛。

## 持久化与配置

直接启动服务时 CHROMA_PATH 默认本目录 data。EMBEDDING_MODEL 和 RERANKER_MODEL 可指定模型 ID 或本地路径。关键词索引从 Chroma 文档在进程中重建。切换 Embedding 后必须重新入库，旧向量不可跨模型复用。项目启动脚本默认使用独立的 data/project-knowledge-qwen3。

按 token 窗口切片，保留重叠与来源、片段序号、原文哈希。相对文件路径决定文档 ID，重复导入不重复新增，同路径文件缩短时删除多余片段。源文件从 documents 移除不会自动删除数据库内容；当前也没有对外删除/入库管理 API。空文件再导入可清除该来源片段。请勿将不同文档根目录的相同相对路径用于同一集合。

批量写入不是整文档事务，中途失败可能留下部分更新；修复后重新导入。仅单进程运行，不与入库脚本同时使用。迁移/备份请先停止进程并保留整个 data 目录；持久化不是备份。


从项目根目录迁移现有项目知识文档并启动：

```powershell
$env:CHROMA_PATH = Join-Path $PWD 'knowledge-service/data/project-knowledge-qwen3'
knowledge-service/.venv/Scripts/python.exe knowledge-service/ingest.py --documents knowledge
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/start-knowledge.ps1
```

Java 端设置 `KNOWLEDGE_URL=http://127.0.0.1:9002`。两个模型已缓存时可设置 `HF_HUB_OFFLINE=1`。重排模型首次有候选结果时加载。

## 来源、删除和评估

每份 TXT/MD 可配同名 sidecar，例如 example.md.meta.json：

```json
{"title":"资料标题","url":"https://example.com/source","published_at":"","revision":"v1"}
```

仅接受以上四个字符串字段；url 可为空，否则必须 HTTP(S)。缺省标题使用文件名。每个检索 hit 新增 metadata（兼容保留 id/text/source/score）：文档 ID、标题、链接、发布日期、修订号、内容 SHA256、片段序号、char_start/char_end。位置为去 BOM 和首尾空白后的 Unicode 原文字符区间，end 不包含在内。更新 sidecar 后需重新入库，旧条目不会自动补字段。Java 当前只展示 source，尚未展示新增 metadata。

先停止知识服务。按精确相对来源预览删除，确认匹配数量后加 --apply：

```cmd
python manage.py delete --source subdir/example.md
python manage.py delete --source subdir/example.md --apply
```

只删除当前集合中该来源的所有片段，不删除源文件，不影响其他文档；再次导入仍会恢复该文档。未匹配返回 0，可重复运行。禁止使用绝对路径和父目录跳转。没有新增公开删除 HTTP 接口。

评估采用 JSONL，每行 {id,query,expected_sources}，来源必须与入库相对路径完全一致；无关问题用空数组。examples 包含虚构资料和两个演示问题，不能用于领域效果结论。将虚构资料单独导入隔离库并评估（CMD）：

```cmd
set CHROMA_PATH=./data/eval-demo
python ingest.py --documents examples
python evaluate.py --cases examples/eval.jsonl --output data/eval-report.json --top-k 4 --threshold 0.7
set CHROMA_PATH=
```

指标：正例 Hit Rate（是否命中任一预期文档）、平均 Recall（命中的预期文档比例）、MRR（按返回顺序去重文档后的首个相关排名倒数）、负例误命中率（无关问题却有返回）。某类样本不存在时该类指标为 null。topK 限制检索片段数，并非去重后的文档数；重复片段可能减少来源覆盖。报告含模型、集合、片段数、阈值和逐题来源，不保存问题正文；输出报告仍可能包含私有文件名，不要直接公开。

阈值仅作用于本脚本/Python 检索；Java 仍有 0.7 过滤。评估不是生成质量或风险识别准确率。若自建测试集，建议加入同义问题、多个预期来源和无关问题；真实效果需要人工标注，不能只测原文复述。

## Java 接入

另开 CMD，在 Java 项目根目录运行：

```cmd
set KNOWLEDGE_URL=http://127.0.0.1:9002
mvn spring-boot:run "-Dspring-boot.run.profiles=local-mock"
```

输入 [CONSULT] 问题进入真实检索；正常回复还需可用生成模型。不要用 full-mock，它会改回模拟知识服务。当前没有“模拟生成+真实知识”的专用 profile，可以先通过 /docs 单独验证知识库。

## 测试

新增验证：5 项自动测试通过，覆盖来源/位置元数据、按来源精确删除、非法 sidecar 不覆盖旧数据、评估指标与重复样本校验。另用缓存中的真实模型在隔离 data/eval-demo 完成虚构资料入库、报告输出、删除预览和实际删除；正式知识库未被写入。报告位于 data/eval-report.json，仅两个演示问题，不代表领域质量。

本机验证：已安装锁定依赖、下载 CPU 多语言模型并初始化空库；两项 Chroma/FastAPI 测试通过；smoke.py 的真实向量生成、重复入库和相同文本检索通过。尚未验证实际心理知识的语义检索效果或 Java 生成链路。

运行真实模型冒烟测试（使用临时虚构文档）：python smoke.py。缓存齐全后可设置 HF_HUB_OFFLINE=1 离线运行。模型下载若卡在 Xet 传输，可临时设置 HF_HUB_DISABLE_XET=1 再重试；无需为此提供 API Key。

```cmd
python -m pytest tests -q
```

测试使用真实 Chroma 临时数据库和确定性测试向量，不下载 Embedding；覆盖重复入库、同目录重新打开、文档缩短清理、无关向量过滤、HTTP 契约、空库和校验。真实模型语义效果、跨进程重启与 Java 联调需另行验证。requirements 使用兼容范围，安装后可用 pip freeze 保存当前环境锁定文件。

参考：[Chroma 配置](https://cookbook.chromadb.dev/core/configuration/)、[嵌入模型说明](https://huggingface.co/sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2)。
