package webui

// pageHTML 是面板的全部前端代码（无外部依赖，离线可用）。
//
// 日志区的滚动规则与 Windows / Android 版完全一致：
//  1. 默认粘底，新日志到达时自动滚到最新；
//  2. 用户手动滚动后，只要下方还有内容就停止跟随；
//  3. 用户滚回底部，自动恢复跟随；
//  4. 程序自己发起的滚动不计入，否则一次自动滚动就会把跟随关掉。
//
// 另外两条是为"日志量大"准备的（对应 Windows 版的 LogWindow）：
//  5. DOM 最多保留 3000 行，超出就丢掉最上面的（数据仍在服务端）；
//  6. 滚到顶部时向服务端按 before 取更早的一页，插入后补偿 scrollTop，
//     让视口停在原来那一行，不会瞬移。
const pageHTML = `<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>FastGithub for Linux</title>
<style>
  :root {
    --bg: #0d1117; --card: #161b22; --line: #21262d;
    --fg: #e6edf3; --muted: #8b949e; --ok: #3fb950; --warn: #e3b341; --accent: #1f6feb;
  }
  * { box-sizing: border-box; }
  body { margin: 0; background: var(--bg); color: var(--fg);
         font-family: -apple-system, "Segoe UI", "Microsoft YaHei UI", sans-serif; }
  header { padding: 20px 24px 12px; }
  h1 { margin: 0; font-size: 22px; font-weight: 600; }
  .sub { color: var(--muted); font-size: 13px; margin-top: 6px; }
  .ver { display: inline-block; margin-left: 8px; padding: 2px 9px; border-radius: 6px;
         background: var(--card); border: 1px solid var(--line); color: var(--fg);
         font-size: 13px; font-weight: 600; vertical-align: middle; }
  .row { display: flex; gap: 12px; padding: 0 24px; flex-wrap: wrap; }
  .card { background: var(--card); border: 1px solid var(--line); border-radius: 8px;
          padding: 12px 14px; font-size: 13px; color: var(--muted); }
  .card b { color: var(--fg); font-weight: 600; }
  .dot { display: inline-block; width: 8px; height: 8px; border-radius: 50%; margin-right: 6px; }
  .dot.on { background: var(--ok); } .dot.off { background: #6e7681; }
  button { background: var(--card); color: var(--fg); border: 1px solid #30363d;
           border-radius: 6px; padding: 8px 14px; font-size: 13px; cursor: pointer; }
  button:hover { border-color: var(--accent); }
  button.primary { background: var(--accent); border-color: var(--accent); color: #fff; }

  /* 日志区 */
  #logWrap { position: relative; margin: 16px 24px 24px; border: 1px solid var(--line);
             border-radius: 8px; background: #0b0f14; overflow: hidden; }
  #log { height: calc(100vh - 300px); min-height: 260px; overflow-y: auto;
         font-family: ui-monospace, Consolas, "Cascadia Mono", monospace;
         font-size: 12px; line-height: 1.55; padding: 10px 12px; white-space: pre-wrap;
         word-break: break-word; color: #c9d1d9; }
  .ln { padding: 1px 0; }
  .ln .seq { color: #40464d; margin-right: 8px; user-select: none; }
  .tip { position: absolute; top: 8px; right: 14px; font-size: 11px; color: var(--muted);
         background: rgba(13,17,23,.85); padding: 2px 8px; border-radius: 10px;
         pointer-events: none; opacity: 0; transition: opacity .2s; }
  .tip.show { opacity: 1; }
  #paused { position: sticky; top: 0; display: none; text-align: center; font-size: 12px;
            color: #0d1117; background: var(--warn); padding: 4px 8px; border-radius: 6px;
            margin-bottom: 6px; cursor: pointer; }
</style>
</head>
<body>
<header>
  <h1>GitHub 加速 <span style="font-size:13px;color:var(--muted)">Linux 版</span>
    <span id="ver" class="ver">v…</span></h1>
  <div class="sub">只接管 DNS · 最优 IP 选路 · 不改 TLS</div>
</header>

<div class="row">
  <div class="card">状态：<span id="state"><span class="dot off"></span>读取中…</span></div>
  <div class="card">缓存域名数：<b id="cache">-</b></div>
  <div class="card">上游 DNS：<b id="upstream">-</b></div>
  <div class="card">日志：<b id="total">-</b> 行</div>
  <div style="flex:1"></div>
  <button class="primary" id="refresh">重新测速</button>
  <button id="copy">复制全部日志</button>
</div>

<div class="row" title="只统计探测真正收发的字节；链路上还有 TLS 记录头与 TCP/IP 头，实际多 5% 上下">
  <div class="card">探测流量：移动数据 <b id="tmobile">-</b> · WiFi <b id="twifi">-</b> · 合计 <b id="ttotal">-</b>
    <span id="tnet" style="color:var(--muted)"></span></div>
</div>

<div class="row" title="可控层的连通率：每轮探测给出的首选 IP 有没有被坐实（内容指纹 + 证书 SAN）">
  <div class="card">首选可用 <b id="hpref">-</b> · <span id="hrounds">-</span></div>
</div>

<div id="logWrap">
  <div id="log"><div id="paused">↓ 已暂停跟随，点击回到最新</div></div>
  <div class="tip" id="tip"></div>
</div>

<script>
(function () {
  var logEl = document.getElementById('log');
  var tipEl = document.getElementById('tip');
  var pausedEl = document.getElementById('paused');
  var totalEl = document.getElementById('total');

  var following = true;      // 是否粘底跟随最新
  var programmatic = false;  // 程序自己正在滚动
  var loadingOlder = false;
  var hasOlder = false;
  var firstSeq = 0, lastSeq = 0;

  var IDLE_BACK_MS = 10000; // 上翻后静止多久自动回到底部
  var lastInteract = Date.now();

  var MAX_DOM = 3000;        // DOM 最多保留的行数
  var PAGE = 200;            // 每次向上懒加载的行数

  // ---- 基础判定
  function atBottom() {
    return logEl.scrollHeight - logEl.scrollTop - logEl.clientHeight < 24;
  }
  function atTop() { return logEl.scrollTop <= 0; }

  function scrollToBottom() {
    programmatic = true;
    logEl.scrollTop = logEl.scrollHeight;
    // 滚动事件是异步派发的，等到下一帧再解除，避免把自己的滚动判成用户操作
    requestAnimationFrame(function () { programmatic = false; });
  }

  function updatePausedBanner() {
    pausedEl.style.display = following ? 'none' : 'block';
  }

  // ---- 渲染
  function makeLine(item) {
    var d = document.createElement('div');
    d.className = 'ln';
    d.dataset.seq = item.seq;
    var s = document.createElement('span');
    s.className = 'seq';
    s.textContent = item.seq;
    d.appendChild(s);
    d.appendChild(document.createTextNode(item.text));
    return d;
  }

  function appendLines(lines) {
    if (!lines || !lines.length) return;
    var frag = document.createDocumentFragment();
    for (var i = 0; i < lines.length; i++) frag.appendChild(makeLine(lines[i]));
    logEl.appendChild(frag);
    lastSeq = lines[lines.length - 1].seq;
    if (!firstSeq) firstSeq = lines[0].seq;
  }

  function trimDom() {
    var kids = logEl.querySelectorAll('.ln');
    if (kids.length <= MAX_DOM) return;
    var drop = kids.length - MAX_DOM;
    var removed = 0;
    for (var i = 0; i < drop; i++) {
      var node = kids[i];
      if (!node) break;
      logEl.removeChild(node);
      removed++;
    }
    var first = logEl.querySelector('.ln');
    if (first) firstSeq = Number(first.dataset.seq);
    // 用户停在历史里时，移除顶部会让内容上移；把滚动位置补回来
    if (!following && removed > 0) {
      logEl.scrollTop = Math.max(0, logEl.scrollTop - removed * 18);
    }
  }

  // ---- 向上懒加载
  function loadOlder() {
    if (loadingOlder || !hasOlder || firstSeq <= 1) return;
    loadingOlder = true;
    var prevHeight = logEl.scrollHeight;
    var prevTop = logEl.scrollTop;

    fetch('/api/logs?before=' + firstSeq + '&limit=' + PAGE)
      .then(function (r) { return r.json(); })
      .then(function (d) {
        if (!d.lines || !d.lines.length) { hasOlder = false; return; }
        var frag = document.createDocumentFragment();
        for (var i = 0; i < d.lines.length; i++) frag.appendChild(makeLine(d.lines[i]));
        logEl.insertBefore(frag, logEl.firstChild);
        firstSeq = d.lines[0].seq;
        hasOlder = d.hasOlder;
        // 关键：前部插入了内容，把 scrollTop 加上同样的高度，视口才不会跳
        var grew = logEl.scrollHeight - prevHeight;
        logEl.scrollTop = prevTop + grew;
        showTip('已加载更早的 ' + d.lines.length + ' 行');
      })
      .catch(function () {})
      .then(function () { loadingOlder = false; });
  }

  var tipTimer = null;
  function showTip(text) {
    tipEl.textContent = text;
    tipEl.classList.add('show');
    if (tipTimer) clearTimeout(tipTimer);
    tipTimer = setTimeout(function () { tipEl.classList.remove('show'); }, 1600);
  }

  // ---- 用户滚动
  logEl.addEventListener('scroll', function () {
    if (programmatic) return;           // 程序滚动不计入
    lastInteract = Date.now();
    following = atBottom();
    updatePausedBanner();
    if (atTop()) loadOlder();
  }, { passive: true });

  // 滚轮、按住拖动、触摸、按键：都算"人还在看"，静止计时从此刻重新开始
  ['wheel', 'mousedown', 'touchstart', 'touchmove', 'keydown'].forEach(function (ev) {
    logEl.addEventListener(ev, function () { lastInteract = Date.now(); }, { passive: true });
  });

  // 静止 10 秒仍停在历史里 → 自动回到底部继续跟随（只补"人已经走了"，不改变手动暂停的语义）
  setInterval(function () {
    if (following) return;
    if (Date.now() - lastInteract < IDLE_BACK_MS) return;
    following = true;
    updatePausedBanner();
    scrollToBottom();
  }, 1000);

  pausedEl.addEventListener('click', function () {
    following = true;
    updatePausedBanner();
    scrollToBottom();
  });

  // 页面重新可见（切回标签页、浏览器冻结后恢复、前进后退缓存命中）时一律复位为粘底。
  // 与 Android 端 onResume / Windows 端最小化恢复同一口径：
  // 离开期间可能发生重排或内容补齐，回来时停在中间只会让人以为"日志卡住了"。
  document.addEventListener('visibilitychange', function () {
    if (document.visibilityState !== 'visible') return;
    following = true;
    updatePausedBanner();
    scrollToBottom();
  });

  window.addEventListener('pageshow', function (e) {
    if (!e.persisted) return;   // 正常加载由首屏逻辑负责，只有 bfcache 复活才需要补
    following = true;
    updatePausedBanner();
    scrollToBottom();
  });

  // ---- 轮询
  function poll() {
    fetch('/api/logs?after=' + lastSeq)
      .then(function (r) { return r.json(); })
      .then(function (d) {
        totalEl.textContent = d.total;
        if (d.lines && d.lines.length) {
          appendLines(d.lines);
          if (following) scrollToBottom();
          trimDom();
        }
      })
      .catch(function () {});
  }

  function pollState() {
    fetch('/api/state')
      .then(function (r) { return r.json(); })
      .then(function (s) {
        document.getElementById('state').innerHTML =
          '<span class="dot ' + (s.running ? 'on' : 'off') + '"></span>' +
          (s.running ? '运行中 · ' + s.listen : '未运行');
        document.getElementById('ver').textContent = 'v' + (s.version || '?');
        document.getElementById('cache').textContent = s.cacheSize;
        document.getElementById('upstream').textContent =
          (s.upstream && s.upstream.length) ? s.upstream.join(', ') : '-';
        if (s.traffic) {
          document.getElementById('tmobile').textContent = s.traffic.mobile;
          document.getElementById('twifi').textContent = s.traffic.wifi;
          document.getElementById('ttotal').textContent = s.traffic.total;
          document.getElementById('tnet').textContent = '（' + s.traffic.detail + '）';
        }
        if (s.health) {
          document.getElementById('hpref').textContent = s.health.preferred;
          document.getElementById('hrounds').textContent =
            '首选坐实 ' + s.health.preferredOk + ' / 给出答案 ' + s.health.served + ' 轮（共探测 ' + s.health.rounds + ' 轮）';
        }
      })
      .catch(function () {});
  }

  // ---- 首屏
  fetch('/api/logs')
    .then(function (r) { return r.json(); })
    .then(function (d) {
      totalEl.textContent = d.total;
      hasOlder = d.hasOlder;
      firstSeq = d.firstSeq;
      appendLines(d.lines);
      // 首次进入直接贴底（等一帧让布局完成，否则算的是旧高度）
      requestAnimationFrame(function () { scrollToBottom(); });
      // 等宽字体加载完行高会变，再补一次；否则首屏会停在倒数第二屏
      setTimeout(function () { if (following) scrollToBottom(); }, 120);
    })
    .catch(function () {});

  setInterval(poll, 800);
  setInterval(pollState, 1000);
  pollState();

  document.getElementById('refresh').addEventListener('click', function () {
    fetch('/api/refresh', { method: 'POST' })
      .then(function () { showTip('已开始重新测速'); })
      .catch(function () {});
  });

  document.getElementById('copy').addEventListener('click', function () {
    var text = logEl.innerText;
    navigator.clipboard.writeText(text).then(function () {
      showTip('已复制到剪贴板');
    }).catch(function () { showTip('复制失败，请手动选择'); });
  });
})();
</script>
</body>
</html>`
