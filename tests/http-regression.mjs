import {test} from 'node:test';
import assert from 'node:assert/strict';
import {consume} from '../src/main/resources/static/sse.mjs';
const base=process.env.TEST_BASE_URL||'http://127.0.0.1:18082';
const post=(body,signal=AbortSignal.timeout(5000))=>fetch(base+'/api/chat/stream',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body),signal});
test('invalid input returns HTTP 400 JSON envelope',async()=>{
 const r=await post({sessionId:'',message:''});assert.equal(r.status,400);const e=await r.json();assert.equal(e.code,'INVALID_REQUEST');assert.equal(e.requestId,r.headers.get('x-request-id'));
});
test('non-200 body is rejected by HTTP caller',async()=>{
 const r=await fetch(base+'/missing-route',{signal:AbortSignal.timeout(5000)});assert.equal(r.status,404);assert.equal(r.ok,false);
});
test('cancel pending generation then reuse session',async()=>{
 const id='script-cancel-'+crypto.randomUUID(),controller=new AbortController();
 const timer=setTimeout(()=>controller.abort(),5000);
 try {
  const r=await post({sessionId:id,message:'[CHAT] [HOLD] test'},controller.signal);
  await assert.rejects(consume(r,e=>{if(e.type==='token')controller.abort();},{signal:controller.signal}),{name:'AbortError'});
  const deadline=Date.now()+5000;let completed=false;
  while(Date.now()<deadline&&!completed){
   const next=await post({sessionId:id,message:'[CHAT] next'});const data=await next.text();completed=data.includes('event:done');
   if(!completed) assert.ok(data.includes('SESSION_BUSY'));
  }
  assert.ok(completed);
 }finally{clearTimeout(timer);await fetch(base+'/api/sessions/'+id,{method:'DELETE',signal:AbortSignal.timeout(5000)});}
});
