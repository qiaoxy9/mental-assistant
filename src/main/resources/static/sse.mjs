/** 独立的 POST SSE 消费器：支持跨块 UTF-8、CR/LF，并在终止或失败后取消读取。 */
export async function consume(response, onEvent, {signal} = {}) {
 const reader=response.body.getReader(), decoder=new TextDecoder();
 let buffer='', terminal=false;
 const abort=()=>{ reader.cancel().catch(()=>{}); };
 signal?.addEventListener('abort',abort,{once:true});
 function checkAbort() { if(signal?.aborted) throw new DOMException('Aborted','AbortError'); }
 function drain(final=false) {
  // CR 在块尾时保留，避免 CRLF 被拆成两个换行。
  buffer=buffer.replace(/\r\n/g,'\n').replace(/\r(?!$)/g,'\n');
  if(final) buffer=buffer.replace(/\r$/,'\n');
  let end;
  while(!terminal && (end=buffer.indexOf('\n\n'))!==-1) {
   const frame=buffer.slice(0,end); buffer=buffer.slice(end+2);
   const values=frame.split('\n').filter(l=>l.startsWith('data:')).map(l=>l.slice(5).replace(/^ /,''));
   if(!values.length) continue;
   const event=JSON.parse(values.join('\n'));
   if(!event || typeof event.requestId!=='string' || typeof event.type!=='string' || typeof event.code!=='string' || !Object.hasOwn(event,'payload')) throw new Error('INVALID_SSE_EVENT');
   onEvent(event);
   if(event.type==='error') throw new Error(event.code);
   terminal=event.type==='done';
  }
 }
 try {
  checkAbort();
  while(!terminal) {
   const {value,done}=await reader.read(); checkAbort();
   buffer+=done?decoder.decode():decoder.decode(value,{stream:true}); drain(done);
   if(done) { if(!terminal) throw new Error('STREAM_INTERRUPTED'); break; }
  }
 } finally {
  signal?.removeEventListener('abort',abort);
  try { await reader.cancel(); } catch {} reader.releaseLock();
 }
}
