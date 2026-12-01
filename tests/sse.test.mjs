import {test} from 'node:test';
import assert from 'node:assert/strict';
import {consume} from '../src/main/resources/static/sse.mjs';
const event=(type='done',payload={})=>JSON.stringify({requestId:'test',type,code:type==='error'?'TEST_ERROR':'OK',payload});
const frame=(type,payload)=>'data:'+event(type,payload)+'\n\n';
function response(chunks,hang=false) {
 let cancelled=false;
 const stream=new ReadableStream({start(c){for(const chunk of chunks)c.enqueue(typeof chunk==='string'?new TextEncoder().encode(chunk):chunk);if(!hang)c.close();},cancel(){cancelled=true;}});
 return {response:{body:stream},cancelled:()=>cancelled};
}
test('Chinese UTF-8 split at every byte',async()=>{
 const bytes=new TextEncoder().encode(frame('token',{text:'你好猫咪'})+frame('done',{})), events=[];
 await consume(response([...bytes].map(b=>Uint8Array.of(b))).response,e=>events.push(e));
 assert.equal(events[0].payload.text,'你好猫咪');assert.equal(events.length,2);
});
test('CRLF split across chunks',async()=>{
 const wire=(frame('token',{text:'x'})+frame('done',{})).replaceAll('\n','\r\n'),events=[];
 await consume(response([...wire]).response,e=>events.push(e));assert.equal(events.length,2);
});
test('multiple events in one chunk, ignores events after done',async()=>{
 const events=[];await consume(response([frame('token',{text:'x'})+frame('done',{})+frame('token',{text:'late'})]).response,e=>events.push(e));
 assert.deepEqual(events.map(e=>e.type),['token','done']);
});
test('multiline data and comments',async()=>{
 const wire=': heartbeat\ndata: {"requestId":"test","type":"done",\ndata: "code":"OK","payload":{}}\n\n';
 const events=[];await consume(response([wire]).response,e=>events.push(e));assert.equal(events[0].type,'done');
});
test('invalid JSON cancels pending reader',async()=>{
 const r=response(['data:{bad}\n\n'],true);await assert.rejects(consume(r.response,()=>{}));assert.ok(r.cancelled());
});
test('invalid envelope rejected',async()=>{
 await assert.rejects(consume(response(['data:{}\n\n']).response,()=>{}),/INVALID_SSE_EVENT/);
});
test('unexpected EOF is not successful',async()=>{
 await assert.rejects(consume(response([frame('token',{text:'partial'})]).response,()=>{}),/STREAM_INTERRUPTED/);
});
test('error terminates and cancels reader',async()=>{
 const events=[],r=response([frame('error',{})+frame('done',{})],true);
 await assert.rejects(consume(r.response,e=>events.push(e)),/TEST_ERROR/);assert.equal(events.length,1);assert.ok(r.cancelled());
});
test('abort during pending read',async()=>{
 const r=response([],true),c=new AbortController();const promise=consume(r.response,()=>{},{signal:c.signal});c.abort();
 await assert.rejects(promise,{name:'AbortError'});assert.ok(r.cancelled());
});
test('already aborted signal',async()=>{
 const c=new AbortController();c.abort();await assert.rejects(consume(response([],true).response,()=>{},{signal:c.signal}),{name:'AbortError'});
});

