"""运行前停止知识服务；避免导入与查询同时改写同一持久化目录。"""
import argparse
from store import KnowledgeStore, ROOT
if __name__ == "__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--documents",default=str(ROOT/"documents"))
    args=parser.parse_args()
    count=KnowledgeStore().ingest(args.documents)
    print(f"Imported chunks: {count}")

