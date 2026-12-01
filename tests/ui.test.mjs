import {test} from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import vm from 'node:vm';
// DOM 边界替身：验证输入事件和网络失败状态，不代替真实浏览器排版验收。
function setup(fetchImpl, consume = async () => {}, accountStatus = () => ({required: false, loggedIn: false})) {
 const nodes=new Map();
 function element(){return {value:'',textContent:'',disabled:false,handlers:{},children:[],
  addEventListener(type,fn){this.handlers[type]=fn;},cloneNode(){return element();},remove(){},focus(){},
  append(...children){this.children.push(...children);},prepend(){},replaceChildren(...children){this.children=children;},setAttribute(){},requestSubmit(){this.submits=(this.submits||0)+1;}};}
 const document={getElementById(id){if(!nodes.has(id))nodes.set(id,element());return nodes.get(id);},createElement:element};
 const source=readFileSync(new URL('../src/main/resources/static/app.js',import.meta.url),'utf8').replace(/^import.*\n/,'');
 async function fetchStub(url, options) {
  if (url === '/api/auth/status') {
   return {ok: true, json: async () => accountStatus()};
  }
  if (url === '/api/chat/stream' || url === '/api/auth/login') {
   assert.equal(options?.method, 'POST');
   return fetchImpl(url, options);
  }
  assert.equal(options?.method, 'DELETE');
  assert.match(url, /^\/api\/sessions\//);
  return fetchImpl(url, options);
 }
 vm.runInNewContext(source,{document,crypto:{randomUUID:()=> 'fake-'+Math.random()},AbortController,AbortSignal,setTimeout,clearTimeout,fetch:fetchStub,consume});
 return id=>document.getElementById(id);
}
test('IME composing Enter and legacy keyCode 229 never send',()=>{
 const $=setup();const key=$('message').handlers.keydown;
 key({key:'Enter',isComposing:true});key({key:'Enter',keyCode:229});assert.equal($('composer').submits,undefined);
});
test('Shift Enter keeps newline, regular Enter submits',()=>{
 const $=setup();let prevented=0;const key=$('message').handlers.keydown;
 key({key:'Enter',shiftKey:true,preventDefault(){prevented++;}});assert.equal(prevented,0);
 key({key:'Enter',preventDefault(){prevented++;}});assert.equal(prevented,1);assert.equal($('composer').submits,1);
});
test('delete failure retains transcript and retries same session URL',async()=>{
 const urls=[];let succeeds=false;
 const $=setup(async url=>{urls.push(url);return {ok:succeeds};});
 $('messages').children=['existing transcript'];
 await $('clear').onclick();assert.equal($('status').textContent,'清除失败');assert.deepEqual($('messages').children,['existing transcript']);assert.equal($('clear').disabled,false);
 succeeds=true;await $('clear').onclick();assert.equal(urls.length,2);assert.equal(urls[0],urls[1]);assert.equal($('status').textContent,'准备就绪');assert.notDeepEqual($('messages').children,['existing transcript']);
});
test('network deletion failure is handled without unhandled rejection',async()=>{
 const $=setup(async()=>{throw new Error('offline');});await $('new-session').onclick();assert.equal($('status').textContent,'清除失败');assert.equal($('new-session').disabled,false);
});
test('queued and accepted alerts do not report delivery', async () => {
 let alertStatus = 'PENDING';
 const $ = setup(async () => ({ok: true, headers: new Headers()}), async (_response, onEvent) => {
  onEvent({type: 'alert', payload: {status: alertStatus}});
  onEvent({type: 'done', payload: {}});
 });
 $('message').value = '虚构测试消息';
 await $('composer').handlers.submit({preventDefault() {}});
 assert.equal($('notice').textContent, '预警已记录，正在等待处理。');
 alertStatus = 'TOOL_ACCEPTED';
 $('message').value = '虚构测试消息';
 await $('composer').handlers.submit({preventDefault() {}});
 assert.equal($('notice').textContent, '预警工具已受理，送达状态待确认。');
});
test('production login uses account credentials and the same-origin request header', async () => {
 let loggedIn = false;
 const $ = setup(async (url, options) => {
  assert.equal(url, '/api/auth/login');
  assert.equal(options.headers['X-App-Request'], '1');
  assert.deepEqual(JSON.parse(options.body), {username: 'test-account', password: 'test-only'});
  loggedIn = true;
  return {ok: true};
 }, undefined, () => ({required: true, loggedIn, mode: 'password', username: 'test-account'}));
 $('username').value = 'test-account';
 $('password').value = 'test-only';
 await $('password-form').onsubmit({preventDefault() {}});
 assert.equal($('login-form').hidden, true);
 assert.equal($('chat-app').hidden, false);
 assert.equal($('account-label').textContent, 'test-account');
 assert.equal($('password').value, '');
});
test('stop aborts the active request and unlocks the composer', async () => {
 let started;
 const streaming = new Promise(resolve => { started = resolve; });
 const $ = setup(async () => ({ok: true, headers: new Headers()}), async (_response, _event, {signal}) => {
  await new Promise((resolve, reject) => {
   signal.addEventListener('abort', () => reject(signal.reason), {once: true});
   started(signal);
  });
 });
 $('message').value = '中断测试';
 const pending = $('composer').handlers.submit({preventDefault() {}});
 const signal = await streaming;
 $('stop').onclick();
 assert.equal(signal.aborted, true);
 await pending;
 assert.equal($('status').textContent, '已停止');
 assert.equal($('send').disabled, false);
 assert.equal($('stop').hidden, true);
});
