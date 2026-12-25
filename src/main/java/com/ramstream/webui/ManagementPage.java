package com.ramstream.webui;

/**
 * 离线单文件本机 Web 管理控制台（零外部 CDN 依赖）。
 */
final class ManagementPage {

    private ManagementPage() {
    }

    static String html() {
        return """
                <!DOCTYPE html>
                <html lang="zh-CN">
                <head>
                  <meta charset="UTF-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
                  <title>Salt RAMStream 控制台</title>
                  <style>
                    :root {
                      --bg: #0f1117;
                      --panel: rgba(26, 30, 41, 0.92);
                      --panel-2: #1f2432;
                      --border: rgba(255, 255, 255, 0.1);
                      --text: #eef1f7;
                      --muted: #98a2b3;
                      --accent: #5b8cff;
                      --accent-hover: #739dff;
                      --danger: #ff5c6c;
                      --ok: #3ad29f;
                      --warn: #f5b942;
                    }
                    * { box-sizing: border-box; }
                    body {
                      margin: 0; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", "Microsoft YaHei", sans-serif;
                      background: radial-gradient(circle at top left, #1c2438 0%, var(--bg) 55%);
                      color: var(--text); min-height: 100vh; padding: 20px;
                    }
                    .wrap { max-width: 1180px; margin: 0 auto; display: grid; gap: 16px; }
                    header {
                      display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 12px;
                      background: var(--panel); border: 1px solid var(--border); border-radius: 14px; padding: 14px 18px;
                    }
                    header h1 { margin: 0; font-size: 18px; font-weight: 600; }
                    .badges { display: flex; flex-wrap: wrap; gap: 8px; font-size: 12px; color: var(--muted); }
                    .badge { background: var(--panel-2); border: 1px solid var(--border); border-radius: 999px; padding: 4px 10px; }
                    .badge b { color: var(--text); }
                    .grid { display: grid; grid-template-columns: 340px 1fr; gap: 16px; align-items: start; }
                    @media (max-width: 860px) { .grid { grid-template-columns: 1fr; } }
                    .card {
                      background: var(--panel); border: 1px solid var(--border); border-radius: 14px; padding: 16px;
                    }
                    .card h2 { margin: 0 0 12px; font-size: 15px; display: flex; justify-content: space-between; align-items: center; }
                    label { display: block; font-size: 12px; color: var(--muted); margin: 10px 0 4px; }
                    input, select {
                      width: 100%; background: var(--panel-2); color: var(--text);
                      border: 1px solid var(--border); border-radius: 8px; padding: 8px 10px; font-size: 13px;
                    }
                    input:focus, select:focus { outline: none; border-color: var(--accent); }
                    button {
                      background: var(--accent); color: #fff; border: none; border-radius: 8px;
                      padding: 8px 12px; font-size: 13px; cursor: pointer; font-weight: 500;
                    }
                    button:hover { background: var(--accent-hover); }
                    button.ghost { background: transparent; border: 1px solid var(--border); color: var(--text); }
                    button.ghost:hover { background: var(--panel-2); }
                    button.danger {
                      background: rgba(255, 92, 108, 0.16); color: var(--danger);
                      border: 1px solid rgba(255, 92, 108, 0.35);
                      flex-shrink: 0; white-space: nowrap;
                    }
                    .source-list { display: grid; gap: 8px; margin-bottom: 14px; }
                    .source-item {
                      background: var(--panel-2); border: 1px solid var(--border); border-radius: 10px;
                      padding: 10px 12px; cursor: pointer; display: flex; justify-content: space-between; align-items: center; gap: 8px;
                    }
                    .source-item.active { border-color: var(--accent); }
                    .source-meta { min-width: 0; }
                    .source-meta .name { font-size: 13px; font-weight: 600; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
                    .source-meta .sub { font-size: 11px; color: var(--muted); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
                    .warn {
                      margin-top: 8px; font-size: 12px; color: var(--warn);
                      background: rgba(245, 185, 66, 0.1); border: 1px solid rgba(245, 185, 66, 0.3);
                      border-radius: 8px; padding: 8px 10px;
                    }
                    .breadcrumb { display: flex; gap: 8px; align-items: center; margin-bottom: 10px; font-size: 13px; color: var(--muted); }
                    .entries { display: grid; gap: 6px; max-height: 440px; overflow-y: auto; }
                    .entry {
                      display: flex; justify-content: space-between; align-items: center; gap: 10px;
                      padding: 9px 12px; background: var(--panel-2); border: 1px solid var(--border);
                      border-radius: 9px; font-size: 13px;
                    }
                    .entry:hover { border-color: var(--accent); }
                    .entry-name { cursor: pointer; flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
                    .entry-size { font-size: 12px; color: var(--muted); white-space: nowrap; }
                    .player-bar {
                      margin-top: 14px; padding-top: 12px; border-top: 1px solid var(--border);
                      display: grid; gap: 8px;
                    }
                    audio { width: 100%; height: 38px; }
                    .msg { font-size: 12px; color: var(--muted); min-height: 18px; }
                    .msg.err { color: var(--danger); }
                    .msg.ok { color: var(--ok); }
                    .row { display: flex; gap: 8px; }
                    .row > * { flex: 1; }
                    .hidden { display: none; }
                  </style>
                </head>
                <body>
                  <div class="wrap">
                    <header>
                      <div>
                        <h1>Salt RAMStream 本机控制台</h1>
                        <div class="msg" id="globalMsg">纯内存分块缓存 · 仅绑定 127.0.0.1 · 零临时文件</div>
                      </div>
                      <div class="badges" id="statsBadges">
                        <span class="badge">SPW <b id="stSpw">-</b></span>
                        <span class="badge">端口 <b id="stPort">-</b></span>
                        <span class="badge">缓存 <b id="stMem">-</b></span>
                        <span class="badge">命中/未命中 <b id="stHit">-</b></span>
                        <span class="badge">合并请求 <b id="stCoal">-</b></span>
                      </div>
                    </header>

                    <div class="grid">
                      <section class="card">
                        <h2>
                          <span>远程数据源</span>
                          <button class="ghost" type="button" onclick="resetForm()">新建</button>
                        </h2>
                        <div class="source-list" id="sourceList"></div>

                        <form id="sourceForm" onsubmit="saveSource(event)">
                          <label>数据源 ID（英文/数字）</label>
                          <input id="fId" required placeholder="home-nas" />
                          <label>显示名称</label>
                          <input id="fName" placeholder="家庭 NAS" />
                          <label>协议类型</label>
                          <select id="fType" onchange="toggleProtocolFields()">
                            <option value="webdav">WebDAV (HTTP/HTTPS)</option>
                            <option value="smb">SMB2/3</option>
                          </select>

                          <div id="webdavFields">
                            <label>WebDAV 地址</label>
                            <input id="fUrl" placeholder="https://nas.local:5006/music/" />
                            <label>TLS 证书校验策略</label>
                            <select id="fTls" onchange="toggleTlsFields()">
                              <option value="insecure" selected>忽略证书校验（默认，适配 SPW 精简运行时）</option>
                              <option value="strict">严格校验</option>
                              <option value="custom_ca">自定义 CA PEM 证书</option>
                              <option value="cert_pin">证书 SHA-256 指纹钉扎</option>
                            </select>
                            <div id="caField" class="hidden">
                              <label>CA PEM 文件路径</label>
                              <input id="fCa" placeholder="C:\\certs\\nas-ca.pem" />
                            </div>
                            <div id="pinField" class="hidden">
                              <label>证书 SHA-256 指纹（64 位 hex）</label>
                              <input id="fPin" placeholder="AA:BB:CC:..." />
                            </div>
                            <div id="insecureWarn" class="warn">
                              提示：当前已跳过 TLS 证书校验以兼容 SPW 精简 JVM 运行时；如需严格校验请切换上方策略。
                            </div>
                          </div>

                          <div id="smbFields" class="hidden">
                            <div class="row">
                              <div>
                                <label>主机 / IP</label>
                                <input id="fHost" placeholder="192.168.1.10" />
                              </div>
                              <div style="max-width: 96px;">
                                <label>端口</label>
                                <input id="fPort" type="number" value="445" />
                              </div>
                            </div>
                            <label>共享名</label>
                            <input id="fShare" placeholder="Music" />
                            <label>域（可选）</label>
                            <input id="fDomain" placeholder="" />
                          </div>

                          <div class="row">
                            <div>
                              <label>用户名（可选）</label>
                              <input id="fUser" autocomplete="off" />
                            </div>
                            <div>
                              <label>密码（留空则保留）</label>
                              <input id="fPass" type="password" autocomplete="new-password" />
                            </div>
                          </div>

                          <div style="margin-top: 12px;" class="row">
                            <button type="submit">保存数据源</button>
                          </div>
                        </form>
                      </section>

                      <section class="card">
                        <h2>
                          <span id="browseTitle">目录浏览（懒加载）</span>
                          <button class="ghost" type="button" onclick="refreshDir()">刷新</button>
                        </h2>
                        <div class="breadcrumb">
                          <button class="ghost" type="button" onclick="goParent()">上级</button>
                          <span id="currentPath">/</span>
                        </div>
                        <div class="entries" id="entries">
                          <div class="msg">请先在左侧选择或添加一个 WebDAV / SMB 数据源。</div>
                        </div>

                        <div class="player-bar">
                          <div class="row" style="align-items: center;">
                            <div class="msg" id="nowPlaying">未播放</div>
                            <button class="ghost" style="max-width: 140px;" type="button" onclick="copyStreamUrl()">复制回环链接</button>
                          </div>
                          <audio id="audioPlayer" controls preload="metadata"></audio>
                        </div>
                      </section>
                    </div>
                  </div>

                  <script>
                    const base = location.pathname.replace(/\\/ui\\/?$/, '');
                    let sources = [];
                    let activeSourceId = null;
                    let currentPath = '/';
                    let currentStreamUrl = '';

                    function apiUrl(path) { return base + path; }
                    function setMsg(text, cls = '') {
                      const el = document.getElementById('globalMsg');
                      el.textContent = text;
                      el.className = 'msg ' + cls;
                    }
                    function formatBytes(bytes) {
                      if (bytes == null || bytes < 0) return '-';
                      if (bytes < 1024) return bytes + ' B';
                      if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB';
                      return (bytes / (1024 * 1024)).toFixed(2) + ' MB';
                    }
                    function toggleProtocolFields() {
                      const t = document.getElementById('fType').value;
                      document.getElementById('webdavFields').classList.toggle('hidden', t !== 'webdav');
                      document.getElementById('smbFields').classList.toggle('hidden', t !== 'smb');
                    }
                    function toggleTlsFields() {
                      const p = document.getElementById('fTls').value;
                      document.getElementById('caField').classList.toggle('hidden', p !== 'custom_ca');
                      document.getElementById('pinField').classList.toggle('hidden', p !== 'cert_pin');
                      document.getElementById('insecureWarn').classList.toggle('hidden', p !== 'insecure');
                    }
                    function resetForm() {
                      document.getElementById('sourceForm').reset();
                      document.getElementById('fPort').value = '445';
                      toggleProtocolFields();
                      toggleTlsFields();
                    }
                    function fillForm(s) {
                      document.getElementById('fId').value = s.id || '';
                      document.getElementById('fName').value = s.name || '';
                      document.getElementById('fType').value = s.type || 'webdav';
                      document.getElementById('fUrl').value = s.url || '';
                      document.getElementById('fTls').value = s.tlsPolicy || 'insecure';
                      document.getElementById('fCa').value = s.caPemPath || '';
                      document.getElementById('fPin').value = s.certPinSha256 || '';
                      document.getElementById('fHost').value = s.host || '';
                      document.getElementById('fPort').value = String(s.port || 445);
                      document.getElementById('fShare').value = s.share || '';
                      document.getElementById('fDomain').value = s.domain || '';
                      document.getElementById('fUser').value = s.username || '';
                      document.getElementById('fPass').value = '';
                      toggleProtocolFields();
                      toggleTlsFields();
                    }

                    async function loadStats() {
                      try {
                        const res = await fetch(apiUrl('/api/status'));
                        const s = await res.json();
                        document.getElementById('stSpw').textContent = s.spwHookStatus || '-';
                        document.getElementById('stPort').textContent = s.port;
                        document.getElementById('stMem').textContent = formatBytes(s.currentBytes) + ' / ' + formatBytes(s.maxMemoryBytes);
                        document.getElementById('stHit').textContent = s.hits + ' / ' + s.misses;
                        document.getElementById('stCoal').textContent = s.coalesced;
                      } catch (_) {}
                    }

                    async function loadSources() {
                      const res = await fetch(apiUrl('/api/sources'));
                      const data = await res.json();
                      sources = data.sources || [];
                      renderSources();
                    }

                    function renderSources() {
                      const list = document.getElementById('sourceList');
                      list.innerHTML = '';
                      if (!sources.length) {
                        list.innerHTML = '<div class="msg">暂无数据源，请在下方添加 WebDAV 或 SMB。</div>';
                        return;
                      }
                      for (const s of sources) {
                        const item = document.createElement('div');
                        item.className = 'source-item' + (s.id === activeSourceId ? ' active' : '');
                        const meta = document.createElement('div');
                        meta.className = 'source-meta';
                        meta.innerHTML = `<div class="name">${escapeHtml(s.name)}</div><div class="sub">${escapeHtml(s.type.toUpperCase())} · ${escapeHtml(s.type === 'webdav' ? s.url : s.host + '/' + s.share)}</div>`;
                        meta.onclick = () => {
                          activeSourceId = s.id;
                          currentPath = '/';
                          fillForm(s);
                          renderSources();
                          browse(s.id, '/');
                        };
                        const del = document.createElement('button');
                        del.className = 'danger';
                        del.type = 'button';
                        del.textContent = '删除';
                        del.onclick = async (e) => {
                          e.stopPropagation();
                          await fetch(apiUrl('/api/sources/' + encodeURIComponent(s.id)), { method: 'DELETE' });
                          if (activeSourceId === s.id) {
                            activeSourceId = null;
                            document.getElementById('entries').innerHTML = '<div class="msg">数据源已删除。</div>';
                          }
                          await loadSources();
                          setMsg('已删除数据源 ' + s.id, 'ok');
                        };
                        item.append(meta, del);
                        list.appendChild(item);
                      }
                    }

                    async function saveSource(ev) {
                      ev.preventDefault();
                      const payload = {
                        id: document.getElementById('fId').value.trim(),
                        name: document.getElementById('fName').value.trim(),
                        type: document.getElementById('fType').value,
                        url: document.getElementById('fUrl').value.trim(),
                        tls_policy: document.getElementById('fTls').value,
                        ca_pem_path: document.getElementById('fCa').value.trim(),
                        cert_pin_sha256: document.getElementById('fPin').value.trim(),
                        host: document.getElementById('fHost').value.trim(),
                        port: Number(document.getElementById('fPort').value || 445),
                        share: document.getElementById('fShare').value.trim(),
                        domain: document.getElementById('fDomain').value.trim(),
                        username: document.getElementById('fUser').value,
                        password: document.getElementById('fPass').value
                      };
                      const res = await fetch(apiUrl('/api/sources'), {
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify(payload)
                      });
                      const data = await res.json();
                      if (!res.ok) {
                        setMsg(data.error || '保存失败', 'err');
                        return;
                      }
                      setMsg('数据源已保存并写入 sources.json', 'ok');
                      activeSourceId = data.source.id;
                      currentPath = '/';
                      await loadSources();
                      await browse(activeSourceId, '/');
                    }

                    async function browse(sourceId, path) {
                      document.getElementById('browseTitle').textContent = '目录浏览 · ' + sourceId;
                      document.getElementById('currentPath').textContent = path;
                      const el = document.getElementById('entries');
                      el.innerHTML = '<div class="msg">正在懒加载目录...</div>';
                      const res = await fetch(apiUrl('/api/browse?sourceId=' + encodeURIComponent(sourceId) + '&path=' + encodeURIComponent(path)));
                      const data = await res.json();
                      if (!res.ok) {
                        el.innerHTML = `<div class="msg err">${escapeHtml(data.error || '加载失败')}</div>`;
                        return;
                      }
                      const items = data.entries || [];
                      if (!items.length) {
                        el.innerHTML = '<div class="msg">空目录。</div>';
                        return;
                      }
                      items.sort((a, b) => (b.directory - a.directory) || a.name.localeCompare(b.name));
                      el.innerHTML = '';
                      for (const entry of items) {
                        const row = document.createElement('div');
                        row.className = 'entry';
                        const name = document.createElement('div');
                        name.className = 'entry-name';
                        name.textContent = (entry.directory ? '📁 ' : '🎵 ') + entry.name;
                        name.onclick = () => {
                          if (entry.directory) {
                            currentPath = entry.path;
                            browse(sourceId, entry.path);
                          } else {
                            playEntry(sourceId, entry);
                          }
                        };
                        const size = document.createElement('div');
                        size.className = 'entry-size';
                        size.textContent = entry.directory ? '目录' : formatBytes(entry.contentLength);
                        row.append(name, size);
                        el.appendChild(row);
                      }
                    }

                    async function playEntry(sourceId, entry) {
                      setMsg('正在通过内存缓存打开: ' + entry.name);
                      const res = await fetch(apiUrl('/api/play'), {
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify({
                          sourceId,
                          name: entry.name,
                          path: entry.path,
                          contentLength: entry.contentLength,
                          contentType: entry.contentType
                        })
                      });
                      const data = await res.json();
                      if (!res.ok) {
                        setMsg(data.error || '打开失败', 'err');
                        return;
                      }
                      currentStreamUrl = data.streamUrl;
                      const m = data.metadata || {};
                      document.getElementById('nowPlaying').textContent =
                        (m.title || entry.name) + (m.artist ? ' — ' + m.artist : '');
                      const audio = document.getElementById('audioPlayer');
                      if (data.playedInSpw) {
                        audio.pause();
                        audio.removeAttribute('src');
                        audio.load();
                        setMsg('已推送至 SPW 原生播放队列与 Pisces 引擎（不写 Temp）', 'ok');
                      } else {
                        audio.src = data.streamUrl;
                        audio.play().catch(() => {});
                        setMsg('SPW Hook 未激活（' + (data.spwHookStatus || '未知') + '），已回退浏览器试播', 'ok');
                      }
                      loadStats();
                    }

                    function refreshDir() {
                      if (activeSourceId) browse(activeSourceId, currentPath);
                    }
                    function goParent() {
                      if (!activeSourceId) return;
                      const normalized = currentPath.replace(/\\\\/g, '/').replace(/\\/+$/, '');
                      const idx = normalized.lastIndexOf('/');
                      currentPath = idx <= 0 ? '/' : normalized.slice(0, idx);
                      browse(activeSourceId, currentPath);
                    }
                    async function copyStreamUrl() {
                      if (!currentStreamUrl) return;
                      try {
                        await navigator.clipboard.writeText(currentStreamUrl);
                        setMsg('已复制当前回环流链接', 'ok');
                      } catch (_) {
                        setMsg('复制失败，请手动查看控制台', 'err');
                      }
                    }
                    function escapeHtml(str) {
                      return String(str).replace(/[&<>"']/g, c => ({
                        '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
                      }[c]));
                    }

                    loadSources();
                    loadStats();
                    setInterval(loadStats, 3000);
                  </script>
                </body>
                </html>
                """;
    }
}
