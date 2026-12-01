"""先停止知识服务，再预览或删除数据库中的一个来源；不会删除源文件。"""
import argparse
import json
from store import KnowledgeStore

if __name__ == "__main__":
    p=argparse.ArgumentParser()
    p.add_argument("action",choices=["delete"])
    p.add_argument("--source",required=True,help="例如 subdir/example.md，必须匹配入库来源")
    p.add_argument("--apply",action="store_true",help="实际删除；不加则仅预览")
    args=p.parse_args()
    print(json.dumps(KnowledgeStore().delete_document(args.source,args.apply),ensure_ascii=False))
