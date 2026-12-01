"""同源 Java 后端通过 HTTP 调用；仅在本机监听，不开放远程管理入库接口。"""
from contextlib import asynccontextmanager
import logging
import os
from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field
from store import KnowledgeStore

def create_app(store=None):
    @asynccontextmanager
    async def lifespan(app):
        app.state.store = store if store is not None else KnowledgeStore()
        yield
    app = FastAPI(title="心语本地知识服务",lifespan=lifespan)
    class Search(BaseModel):
        query: str = Field(min_length=1,max_length=4000)
        topK: int = Field(default=4,ge=1,le=20)
    @app.get("/health")
    def health():
        return {"status":"UP","chunks":app.state.store.collection.count()}
    @app.post("/search")
    def search(body: Search):
        if not body.query.strip():
            return JSONResponse(status_code=422,content={"code":"INVALID_QUERY"})
        return {"hits":app.state.store.search(body.query,body.topK,float(os.getenv("MIN_SCORE","0.7")))}
    @app.exception_handler(Exception)
    async def error(request:Request,exc:Exception):
        logging.getLogger("knowledge").error("code=KNOWLEDGE_FAILED exceptionType=%s",type(exc).__name__)
        return JSONResponse(status_code=503,content={"code":"KNOWLEDGE_FAILED"})
    return app

app=create_app()

