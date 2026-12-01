import { consume } from './sse.mjs';
const $ = id => document.getElementById(id);
let sessionId = crypto.randomUUID(), controller = null, busy = false;
const welcomeTemplate = $('welcome').cloneNode(true);
const status = text => { $('status').textContent = text; };
function lock(value) {
 busy = value;
 for (const id of ['send','new-session','clear']) $(id).disabled = value;
 $('stop').hidden = !value;
 $('stop').disabled = !value;
}
function bubble(role, text) {
 $('welcome')?.remove();
 const node = document.createElement('div'); node.className = 'bubble ' + role;
 const label = document.createElement('span'); label.className = 'label'; label.textContent = role === 'user' ? '你' : '心语';
 if (role === 'assistant') {
  const avatar = document.createElement('span'); avatar.className = 'calico-avatar'; avatar.setAttribute('aria-hidden','true');
  label.prepend(avatar);
 }
 const content = document.createElement('div'); content.textContent = text;
 node.append(label, content); $('messages').append(node); return content;
}
function renderReply(node, text) {
 const fragment = document.createDocumentFragment();
 let offset = 0;
 for (const match of text.matchAll(/\*\*([^*\r\n]+)\*\*/g)) {
  fragment.append(text.slice(offset, match.index));
  const strong = document.createElement('strong');
  strong.textContent = match[1];
  fragment.append(strong);
  offset = match.index + match[0].length;
 }
 fragment.append(text.slice(offset));
 node.replaceChildren(fragment);
}
function scroll() { $('messages').scrollTop = $('messages').scrollHeight; }
$('composer').addEventListener('submit', async event => {
 event.preventDefault(); const message = $('message').value.trim(); if (!message || busy) return;
 lock(true); controller = new AbortController(); $('notice').textContent = ''; $('request-id').textContent = '';
 let timedOut=false;
 const timeout=setTimeout(()=>{timedOut=true;controller?.abort();},45000);
 bubble('user',message); const answer = bubble('assistant','正在倾听……'); let text = '', terminal = false;
 let degraded = false;
 $('message').value = ''; status('正在连接'); scroll();
 try {
  const response = await fetch('/api/chat/stream', {method:'POST',headers:{'Content-Type':'application/json','X-App-Request':'1'},body:JSON.stringify({sessionId,message}),signal:controller.signal});
  $('request-id').textContent = '请求 ID：' + (response.headers.get('X-Request-ID') || '未知');
  if (!response.ok) {
   const error = await response.json(); throw new Error(error.code || 'HTTP_' + response.status);
  }
  status('正在回复');
  await consume(response, event => {
   if (terminal) return;
   if (event.type === 'token') { text += event.payload.text; renderReply(answer, text); scroll(); }
   if (event.type === 'assessment' && event.payload.risk === 'UNKNOWN') $('notice').textContent = '当前风险评级未知，正在生成支持性回应。';
   if (event.type === 'alert') {
    const status = event.payload.status;
    $('notice').textContent = {
     PENDING: '预警已记录，正在等待处理。',
     TOOL_ACCEPTED: '预警工具已受理，送达状态待确认。',
     ALERT_QUEUE_UNAVAILABLE: '暂时无法确认预警是否已记录。',
     ALERT_QUEUE_REQUIRED: '当前实例未启用预警队列。'
    }[status] ?? '预警状态：' + status;
   }
   if (event.type === 'retrieval' || event.type === 'memory') $('notice').textContent = '部分服务不可用：' + event.code;
   if (event.type === 'sources' && event.payload.length) {
    $('notice').textContent = '参考来源：' + event.payload.map(source => source.source).join('、');
   }
   if (event.type === 'error') { terminal = true; throw new Error(event.code); }
   if (event.type === 'response_degraded') degraded = true;
   if (event.type === 'done') { terminal = true; status(degraded ? '已返回基础支持' : '回复完成'); }
  }, {signal:controller.signal});
  if (!terminal) throw new Error('STREAM_INTERRUPTED');
 } catch (error) {
  if (!text) answer.textContent = controller.signal.aborted ? '已停止回复。' : '本次回复未完成。';
  status(timedOut ? '请求超时' : controller.signal.aborted ? '已停止' : '请求失败');
  $('notice').textContent = timedOut ? '请求超过 45 秒，已停止等待，请稍后重试。' : controller.signal.aborted ? '回复已停止，未完成的回复可能不会保存。' : '请求未完成（' + error.message + '），请稍后重试。';
 } finally { clearTimeout(timeout); controller = null; lock(false); $('message').focus(); }
});
$('stop').onclick = () => {
 if (!controller || controller.signal.aborted) return;
 $('stop').disabled = true;
 status('正在停止');
 controller.abort();
};
$('message').addEventListener('keydown', event => {
 if (event.key === 'Enter' && !event.shiftKey && !event.isComposing && event.keyCode !== 229) { event.preventDefault(); $('composer').requestSubmit(); }
});
$('messages').addEventListener('click', event => {
 const button = event.target.closest('[data-prompt]');
 if (button) { $('message').value = button.dataset.prompt; $('message').focus(); }
});
async function reset() {
 if (busy) return;
 lock(true); status('正在清除');
 try {
  const response = await fetch('/api/sessions/' + encodeURIComponent(sessionId),{method:'DELETE',headers:{'X-App-Request':'1'},signal:AbortSignal.timeout(10000)});
  if (!response.ok) throw new Error('CLEAR_FAILED');
 sessionId = crypto.randomUUID(); $('messages').replaceChildren(welcomeTemplate.cloneNode(true)); $('message').value = '';
  $('notice').textContent = '旧会话已清除，可以开始新的对话。'; $('request-id').textContent = ''; status('准备就绪');
 } catch { status('清除失败'); $('notice').textContent = '无法确认服务端记录已清除，请稍后重试。'; }
 finally { lock(false); }
}
$('new-session').onclick = reset; $('clear').onclick = reset;


async function authPost(action, body) {
 return fetch('/api/auth/' + action, {
  method: 'POST', headers: {'Content-Type': 'application/json', 'X-App-Request': '1'}, body: JSON.stringify(body)
 });
}

function showAccount(account) {
 const passwordMode = account.mode === 'password';
 $('auth-status-error').hidden = true;
 $('login-form').hidden = passwordMode;
 $('password-form').hidden = !passwordMode;
 $('register-account').hidden = !account.registration;
 $('account-memory').hidden = !account.memory;
 $('login-panel').hidden = !account.required || account.loggedIn;
 $('chat-app').hidden = account.required && !account.loggedIn;
 $('logout').hidden = !account.loggedIn;
 $('account-label').textContent = account.loggedIn
  ? passwordMode ? account.username : '手机号尾号 ' + account.phone.slice(-4)
  : '免登录模式';
}

async function loadAccount() {
 try {
  const response = await fetch('/api/auth/status', {cache: 'no-store'});
  if (!response.ok) throw new Error();
  showAccount(await response.json());
 } catch {
  $('login-panel').hidden = false;
  $('login-form').hidden = true;
  $('password-form').hidden = true;
  $('chat-app').hidden = true;
  $('auth-status-error').hidden = false;
 }
}

$('get-code').onclick = async () => {
 const phone = $('phone');
 if (!phone.reportValidity()) return;
 $('get-code').disabled = true;
 try {
  const response = await authPost('code', {phone: phone.value});
  $('login-notice').textContent = response.ok ? '验证码已生成，请查看服务端日志。'
   : response.status === 429 ? '请等 30 秒后再获取验证码。' : '暂时无法生成验证码。';
 } catch {
  $('login-notice').textContent = '暂时无法连接登录服务。';
 } finally {
  $('get-code').disabled = false;
 }
};

$('login-form').onsubmit = async event => {
 event.preventDefault();
 const submit = event.submitter;
 if (submit) submit.disabled = true;
 try {
  const response = await authPost('login', {phone: $('phone').value, code: $('code').value});
  if (response.ok) {
   $('code').value = '';
   await loadAccount();
  } else {
   $('login-notice').textContent = '验证码错误、已过期或尝试次数用完，请检查后重试。';
  }
 } catch {
  $('login-notice').textContent = '暂时无法连接登录服务。';
 } finally {
  if (submit) submit.disabled = false;
 }
};

$('password-form').onsubmit = async event => {
 event.preventDefault();
 const submit = event.submitter;
 if (submit) submit.disabled = true;
 const password = $('password');
 try {
  const response = await authPost('login', {username: $('username').value, password: password.value});
  if (response.ok) {
   $('password-notice').textContent = '';
   await loadAccount();
  } else {
   $('password-notice').textContent = response.status === 429 ? '尝试次数过多，请稍后再试。' : '无法登录，请检查账号和密码。';
  }
 } catch {
  $('password-notice').textContent = '暂时无法连接登录服务。';
 } finally {
  password.value = '';
  if (submit) submit.disabled = false;
 }
};

$('register-account').onclick = async () => {
 const username = $('username');
 const password = $('password');
 if (!username.reportValidity() || !password.reportValidity()) return;
 $('register-account').disabled = true;
 try {
  const response = await authPost('register', {username: username.value, password: password.value});
  $('password-notice').textContent = response.ok ? '注册成功，请点击登录。'
   : response.status === 409 ? '该账号已存在。'
   : response.status === 429 ? '请求过多，请稍后再试。'
   : '注册失败，请检查账号格式及密码长度。';
 } catch {
  $('password-notice').textContent = '暂时无法连接登录服务。';
 } finally {
  $('register-account').disabled = false;
 }
};

$('account-memory').ontoggle = async () => {
 if (!$('account-memory').open) return;
 $('save-memory').disabled = true;
 $('memory-notice').textContent = '';
 try {
  const response = await fetch('/api/auth/memory', {cache: 'no-store'});
  if (!response.ok) throw new Error();
  $('memory-note').value = (await response.json()).note;
  $('save-memory').disabled = false;
 } catch {
  $('memory-notice').textContent = '暂时无法读取长期记忆。';
 }
};

$('save-memory').onclick = async () => {
 $('save-memory').disabled = true;
 try {
  const response = await authPost('memory', {note: $('memory-note').value});
  $('memory-notice').textContent = response.ok ? '已保存。' : '保存失败，请重试。';
 } catch {
  $('memory-notice').textContent = '保存失败，请重试。';
 } finally {
  $('save-memory').disabled = false;
 }
};

$('logout').onclick = async () => {
 try {
  const response = await authPost('logout', {});
  if (response.ok) {
   window.location.reload();
   return;
  }
 } catch {
 }
 $('notice').textContent = '退出登录失败，请稍后重试。';
};

loadAccount();
