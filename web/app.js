(() => {
  'use strict';

  const $ = (id) => document.getElementById(id);
  const params = new URLSearchParams(location.search);
  const IS_APP = params.get('app') === '1';
  const ALL_CAT = 'すべて';
  const AUTH_RE = /auth|oauth|token|device|invalid_grant|HTTP 403/i;
  const STATE_LABEL = {
    OFFLINE: '停止中', STARTING: '起動中', ONLINE: '稼働中', AUTH_NEEDED: '要認証',
    STOPPING: '停止処理中', ERROR: '異常終了', EXTERNAL: '外部稼働'
  };
  const PALETTE = ['#2EE59D', '#F472B6', '#60A5FA', '#FB7185', '#FACC15', '#2DD4BF'];
  const acc = (s) => s.accent || '#A1A1AA';
  const ic = (n, cls) => '<svg class="i' + (cls ? ' ' + cls : '') + '" aria-hidden="true"><use href="#i-' + n + '"/></svg>';
  const HIST_MAX = 30;
  const ramHist = new Map();
  let hostInfo = { hostCpuPct: 0, fleetCpuPct: 0, cpuCores: 0 };

  const DEFAULT_APP_TITLE = 'Server Manager for Hytale';
  const DEFAULT_QUICK_COMMANDS = ['/auth login device', '/auth status', '/help', '/stop'];
  let appTitle = DEFAULT_APP_TITLE;
  let servers = [];
  let schedules = [];
  let javaRuntimes = [];
  let defaultJavaPath = '';
  let build = { running: false };
  let buildAvailable = false;
  let buildLabel = 'Mod ビルド';
  let quickCommands = DEFAULT_QUICK_COMMANDS.slice();
  let lastCmdChipsKey = '';
  let nextPort = 5520;
  let fetchedAt = Date.now();
  let selectedId = localStorage.getItem('hsm.sel') || null;
  let openTabs = loadOpenTabs();
  let layoutMode = (params.get('layout') === 'multi' ? 'multi' : (params.get('layout') === 'tabs' ? 'tabs' : (localStorage.getItem('hsm.layout') === 'multi' ? 'multi' : 'tabs')));
  let multiCols = ['auto', '2', '3'].includes(localStorage.getItem('hsm.multiCols')) ? localStorage.getItem('hsm.multiCols') : 'auto';
  let filterCat = ALL_CAT;
  let tab = 'live';
  let mode = 'compact';
  let pinned = localStorage.getItem('hsm.pin') === '1';
  let lastSig = '';
  let modalEditId = null;
  let deleteArmTimer = null;
  let isRemoteMode = false;
  let remoteDevice = null;
  let remoteAdmin = null;
  let lastRemotePollAt = 0;

  const cfgState = {
    loadedForId: null,
    dirtyLaunch: false,
    dirtyJson: false,
    mode: 'form',
    previewTimer: 0
  };
  let schedEditId = null;

  function loadOpenTabs() {
    try {
      const raw = JSON.parse(localStorage.getItem('hsm.openTabs') || 'null');
      if (Array.isArray(raw)) {
        return raw.filter((x) => typeof x === 'string' && x.trim());
      }
    } catch (e) { /* ignore */ }
    return null;
  }

  function saveOpenTabs() {
    localStorage.setItem('hsm.openTabs', JSON.stringify(openTabs || []));
  }

  function normalizeOpenTabs() {
    const validIds = new Set(servers.map((s) => s.id));
    if (!Array.isArray(openTabs)) {
      const prov = servers.filter((s) => s.provisioned).map((s) => s.id);
      openTabs = prov.length ? prov.slice(0, 4) : servers.slice(0, 2).map((s) => s.id);
      saveOpenTabs();
    } else {
      const filtered = [];
      for (const id of openTabs) {
        if (validIds.has(id) && !filtered.includes(id)) filtered.push(id);
      }
      openTabs = filtered;
    }
    if (!openTabs.length && servers.length) {
      openTabs = [servers[0].id];
      saveOpenTabs();
    }
    if (selectedId && !validIds.has(selectedId)) {
      selectedId = openTabs[0] || (servers[0] ? servers[0].id : null);
    }
    if (!selectedId && servers.length) {
      selectedId = openTabs[0] || servers[0].id;
    }
  }

  // ------------------------------------------------------------------ helpers
  async function api(path, opts = {}) {
    const o = { method: opts.method || 'GET', headers: {} };
    if (opts.body !== undefined) {
      o.body = JSON.stringify(opts.body);
      o.headers['Content-Type'] = 'application/json';
    }
    const res = await fetch(path, o);
    let data = null;
    try { data = await res.json(); } catch (e) { data = null; }
    if (res.status === 401 && data && data.authRequired) {
      location.replace('/auth');
      throw new Error(data.error || '認証が必要です');
    }
    if (!res.ok) throw new Error((data && data.error) || ('HTTP ' + res.status));
    return data;
  }

  function toast(msg, kind) {
    const el = document.createElement('div');
    el.className = 'toast ' + (kind || '');
    el.innerHTML = '<span class="toast-ic">' + ic(kind === 'err' ? 'alert' : (kind === 'ok' ? 'check' : 'info')) + '</span><span class="toast-msg"></span>';
    el.querySelector('.toast-msg').textContent = msg;
    $('toasts').appendChild(el);
    setTimeout(() => el.remove(), kind === 'err' ? 6000 : 3200);
  }

  async function act(fn, okMsg) {
    try {
      const r = await fn();
      if (okMsg) toast(okMsg, 'ok');
      await refresh(true);
      return r;
    } catch (e) {
      toast(e.message, 'err');
      return null;
    }
  }

  const esc = (s) => String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
  const enc = encodeURIComponent;
  const sel = () => servers.find((s) => s.id === selectedId) || null;
  const fmtMb = (n) => n.toLocaleString('ja-JP') + ' MB';

  function fmtUptime(sec) {
    sec = Math.max(0, Math.floor(sec));
    if (sec < 60) return sec + '秒';
    const m = Math.floor(sec / 60);
    if (m < 60) return m + '分';
    const h = Math.floor(m / 60);
    if (h < 24) return h + '時間' + (m % 60) + '分';
    return Math.floor(h / 24) + '日' + (h % 24) + '時間';
  }

  function fmtClock(tsMs) {
    if (!tsMs) return '-';
    const d = new Date(tsMs);
    const now = new Date();
    const sameDay = d.getFullYear() === now.getFullYear() && d.getMonth() === now.getMonth() && d.getDate() === now.getDate();
    const hh = String(d.getHours()).padStart(2, '0');
    const mm = String(d.getMinutes()).padStart(2, '0');
    if (sameDay) return '今日 ' + hh + ':' + mm;
    const tmr = new Date(now.getFullYear(), now.getMonth(), now.getDate() + 1);
    if (d.getFullYear() === tmr.getFullYear() && d.getMonth() === tmr.getMonth() && d.getDate() === tmr.getDate()) {
      return '明日 ' + hh + ':' + mm;
    }
    return (d.getMonth() + 1) + '/' + d.getDate() + ' ' + hh + ':' + mm;
  }

  function fmtIntervalMin(min) {
    if (min < 60) return min + '分ごと';
    if (min % 60 === 0) return (min / 60) + '時間ごと';
    return Math.floor(min / 60) + '時間' + (min % 60) + '分ごと';
  }

  const liveUptime = (s) => s.uptimeSec + (Date.now() - fetchedAt) / 1000;
  const isRunning = (s) => s.state === 'ONLINE' || s.state === 'EXTERNAL' || s.state === 'AUTH_NEEDED' || s.state === 'STARTING' || s.state === 'STOPPING';
  const isLive = (s) => !!s.provisioned && isRunning(s);
  const byId = (id) => servers.find((s) => s.id === id) || null;
  const num = (n) => Math.round(n).toLocaleString('ja-JP');
  const ramPct = (s) => (s.maxRamMb > 0 ? Math.max(0, Math.min(100, (s.ramMb || 0) / s.maxRamMb * 100)) : 0);
  const ramLvl = (p) => (p >= 85 ? 'hot' : (p >= 65 ? 'warm' : 'ok'));
  const cpuLvl = (p) => (p >= 90 ? 'hot' : (p >= 70 ? 'warm' : 'ok'));
  const fin = (n) => (Number.isFinite(n) ? n : 0);
  const pct1 = (n) => Math.max(0, Math.min(100, fin(n))).toFixed(1);
  const cpuOf = (s) => (isLive(s) ? Math.max(0, Math.min(100, fin(s.cpuPct))) : 0);
  const setLabel = (btn, text) => { const sp = btn.querySelector('span'); (sp || btn).textContent = text; };

  function applyAppTitle(raw) {
    const clean = (typeof raw === 'string' && raw.trim()) ? raw.trim() : DEFAULT_APP_TITLE;
    appTitle = clean;
    if (document.title !== clean) document.title = clean;
    const sideTitle = $('side-brand-title');
    if (sideTitle) {
      sideTitle.textContent = clean;
      sideTitle.title = clean;
    }
    const dockLogo = $('dock-logo');
    if (dockLogo) dockLogo.title = clean;
  }

  // ------------------------------------------------------------------ live telemetry (RAM bars / sparkline / fleet)
  function sparkSvg(s, w, h, uid, kind) {
    const cpu = kind === 'cpu';
    const col = cpu ? '#A1A1AA' : (s.state === 'EXTERNAL' ? '#06B6D4' : (s.state === 'ONLINE' ? '#22C55E' : '#EAB308'));
    const hist = ramHist.get(s.id);
    const pts = hist ? (cpu ? hist.c : hist.v) : [];
    const pad = 4;
    const head = '<svg class="spark-svg" viewBox="0 0 ' + w + ' ' + h + '" width="' + w + '" height="' + h + '" aria-hidden="true">';
    if (pts.length < 2) {
      return head + '<line x1="0" y1="' + (h - pad) + '" x2="' + w + '" y2="' + (h - pad) + '" stroke="#3F3F46" stroke-width="1" stroke-dasharray="3 4"/></svg>';
    }
    let lo;
    let hi;
    if (cpu) {
      lo = 0;
      hi = Math.max(10, Math.max(...pts) * 1.3);
    } else {
      lo = Math.min(...pts);
      hi = Math.max(...pts);
      const span = Math.max(hi - lo, 96);
      const mid = (hi + lo) / 2;
      lo = mid - span * 0.6;
      hi = mid + span * 0.6;
    }
    const step = w / (HIST_MAX - 1);
    const n = pts.length;
    const xy = pts.map((v, i) => [w - (n - 1 - i) * step, pad + (1 - (v - lo) / (hi - lo)) * (h - pad * 2)]);
    const last = xy[n - 1];
    const line = xy.map((p) => p[0].toFixed(1) + ',' + p[1].toFixed(1)).join(' ');
    return head +
      '<polyline points="' + line + '" fill="none" stroke="' + col + '" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"/>' +
      '<circle cx="' + last[0].toFixed(1) + '" cy="' + last[1].toFixed(1) + '" r="2" fill="' + col + '"/></svg>';
  }

  function setHtml(el, html) {
    if (el._h !== html) { el._h = html; el.innerHTML = html; }
  }

  function pillTitle(s) {
    let t = s.name + ' - ' + (s.provisioned ? STATE_LABEL[s.state] : '未セットアップ');
    if (isLive(s) && s.ramMb > 0) t += ' / RAM ' + num(s.ramMb) + ' MB / CPU ' + pct1(s.cpuPct) + '%';
    if (s.autoRestartPending && s.autoRestartAtMs > Date.now()) {
      t += ' / 自動再起動あと ' + Math.max(1, Math.ceil((s.autoRestartAtMs - Date.now()) / 1000)) + '秒';
    }
    return t;
  }

  function updateLive() {
    const now = Date.now();
    for (const s of servers) {
      if (isLive(s) && s.ramMb > 0) {
        let h = ramHist.get(s.id);
        if (!h) { h = { t: 0, v: [], c: [] }; ramHist.set(s.id, h); }
        if (now - h.t >= 1500) {
          h.t = now;
          h.v.push(s.ramMb);
          h.c.push(cpuOf(s));
          if (h.v.length > HIST_MAX) { h.v.shift(); h.c.shift(); }
        }
      } else {
        ramHist.delete(s.id);
      }
    }
    for (const el of document.querySelectorAll('.pill[data-id]')) {
      const s = byId(el.dataset.id);
      if (s && el.title !== pillTitle(s)) el.title = pillTitle(s);
    }
    for (const el of document.querySelectorAll('[data-rid]')) {
      const s = byId(el.dataset.rid);
      if (!s) continue;
      const live = isLive(s);
      const measured = live && s.ramMb > 0;
      const p = ramPct(s);
      const cp = cpuOf(s);
      switch (el.dataset.ram) {
        case 'bar':
          el.style.width = (measured ? p : 0).toFixed(1) + '%';
          el.dataset.lvl = ramLvl(p);
          break;
        case 'cpubar':
          el.style.width = (live ? cp : 0).toFixed(1) + '%';
          el.dataset.lvl = cpuLvl(cp);
          break;
        case 'card':
          setHtml(el, measured
            ? '<span class="cpu-t">CPU ' + pct1(cp) + '%</span><b>' + Math.round(p) + '%</b><span>' + num(s.ramMb) + ' / ' + num(s.maxRamMb) + ' MB</span>'
            : '<span>' + (live ? 'RAM 計測中' : '割当 ' + num(s.maxRamMb) + ' MB') + '</span>');
          break;
        case 'gauge':
          setHtml(el, measured ? '<b>' + num(s.ramMb) + ' MB</b><em>' + Math.round(p) + '%</em>' : '<b>計測中</b>');
          break;
        case 'cpugauge':
          setHtml(el, live ? '<b>' + pct1(cp) + '%</b>' : '<b>-</b>');
          break;
        case 'cpupane':
          setHtml(el, live ? '<b>' + pct1(cp) + '%</b>' : '-');
          break;
        case 'pane':
          setHtml(el, measured ? '<b>' + Math.round(p) + '%</b> ' + num(s.ramMb) + ' MB' : (live ? '計測中' : '割当 ' + num(s.maxRamMb) + ' MB'));
          break;
        case 'spark':
          setHtml(el, sparkSvg(s, parseInt(el.dataset.w, 10) || 160, parseInt(el.dataset.h, 10) || 34, el.dataset.uid || s.id));
          break;
        case 'cpuspark':
          setHtml(el, sparkSvg(s, parseInt(el.dataset.w, 10) || 160, parseInt(el.dataset.h, 10) || 34, el.dataset.uid || s.id, 'cpu'));
          break;
        default:
          break;
      }
    }
    let used = 0;
    let cap = 0;
    for (const s of servers) {
      if (isLive(s)) used += s.ramMb || 0;
      if (s.provisioned) cap += s.maxRamMb || 0;
    }
    const ramEl = $('dock-ram');
    if (ramEl) ramEl.querySelector('b').textContent = (used / 1024).toFixed(1);
    $('fleet-ram-text').textContent = (used / 1024).toFixed(1) + ' / ' + (cap / 1024).toFixed(1) + ' GB';
    const fp = cap > 0 ? Math.min(100, used / cap * 100) : 0;
    const fb = $('fleet-ram-bar');
    fb.style.width = fp.toFixed(1) + '%';
    fb.dataset.lvl = ramLvl(fp);

    const fleetCpu = Math.max(0, Math.min(100, fin(hostInfo.fleetCpuPct)));
    const hostCpu = Math.max(0, Math.min(100, fin(hostInfo.hostCpuPct)));
    const cpuEl = $('dock-cpu');
    if (cpuEl) {
      cpuEl.querySelector('b').textContent = fleetCpu.toFixed(1);
      cpuEl.title = '稼働中サーバーの合計CPU使用率 (全体 ' + hostCpu.toFixed(1) + '% / ' + (hostInfo.cpuCores || '-') + 'コア)';
    }
    setHtml($('fleet-cpu-text'), fleetCpu.toFixed(1) + '%<em>全体 ' + hostCpu.toFixed(1) + '%</em>');
    const fcb = $('fleet-cpu-bar');
    fcb.style.width = fleetCpu.toFixed(1) + '%';
    fcb.dataset.lvl = cpuLvl(Math.max(fleetCpu, hostCpu));
  }

  // ------------------------------------------------------------------ status polling
  async function refresh(force) {
    let data;
    try {
      data = await api('/api/status');
    } catch (e) {
      return;
    }
    servers = data.servers || [];
    isRemoteMode = !!data.remote;
    remoteDevice = data.remoteDevice || null;
    document.body.dataset.remote = isRemoteMode ? '1' : '0';
    schedules = Array.isArray(data.schedules) ? data.schedules : [];
    if (data.defaultJavaPath) defaultJavaPath = data.defaultJavaPath;
    applyAppTitle(data.appTitle);
    build = data.build || { running: false };
    buildAvailable = !!data.buildAvailable;
    buildLabel = (typeof data.buildLabel === 'string' && data.buildLabel.trim()) ? data.buildLabel.trim() : 'Mod ビルド';
    if (Array.isArray(data.quickCommands) && data.quickCommands.length) {
      quickCommands = data.quickCommands.filter((c) => typeof c === 'string' && c.trim());
    } else {
      quickCommands = DEFAULT_QUICK_COMMANDS.slice();
    }
    nextPort = data.nextPort || 5520;
    hostInfo = { hostCpuPct: fin(data.hostCpuPct), fleetCpuPct: fin(data.fleetCpuPct), cpuCores: data.cpuCores || 0 };
    fetchedAt = Date.now();
    normalizeOpenTabs();
    const sig = JSON.stringify([
      servers.map((s) => [s.id, s.name, s.category, s.state, s.provisioned, s.port, Math.round(s.ramMb / 50),
        (s.pending || []).join(), s.authUrl, s.pid, s.managed, s.accent, s.minRamMb, s.maxRamMb, s.folder, s.profile,
        s.javaPath, s.jvmArgs, s.serverArgs, s.allowOp, s.autoRestart, s.autoRestartDelaySec, s.autoRestartMaxRetries,
        s.autoRestartPending, s.autoRestartAtMs, s.crashStreak, s.hasConfig]),
      schedules.map((sc) => [sc.id, sc.name, sc.enabled, sc.kind, sc.time, sc.intervalMinutes, sc.targetMode,
        (sc.serverIds || []).join(), sc.onlyIfRunning, sc.staggerSeconds, sc.warnSeconds, sc.nextRunAtMs, sc.warningActive, sc.lastStatus]),
      appTitle, selectedId, openTabs, layoutMode, multiCols, filterCat, tab, mode, build.running, buildAvailable, buildLabel, quickCommands, isRemoteMode, remoteDevice ? remoteDevice.id : ''
    ]);
    if (force || sig !== lastSig) {
      lastSig = sig;
      render();
    }
    renderRemoteNav();
    if (!isRemoteMode && (force || Date.now() - lastRemotePollAt > 5000 || !$('remote-modal').hidden)) {
      loadRemoteAdminStatus(false);
    }
    updateLive();
    tickUptime();
  }

  function render() {
    document.body.dataset.layout = layoutMode;
    renderSummary();
    renderDock();
    renderSidebar();
    renderTabBar();
    renderHeader();
    renderAutoRestartBanner();
    renderScheduleBanner();
    renderAuth();
    renderCmdbar();
    if (mode === 'panel' && layoutMode === 'tabs' && tab === 'config') {
      syncConfigRunningNotice();
    }
    if (mode === 'panel' && layoutMode === 'multi') {
      updateMultiPaneHeaders();
    }
    if (!$('schedule-modal').hidden) {
      renderScheduleModalList();
    }
    refreshLiveEmpty();
    updateLive();
  }

  function renderTabBar() {
    const strip = $('server-tabs');
    let h = '';
    for (const id of (openTabs || [])) {
      const s = servers.find((x) => x.id === id);
      if (!s) continue;
      const isActive = layoutMode === 'tabs' && s.id === selectedId;
      const alert = !isActive && (s.state === 'ERROR' || s.state === 'AUTH_NEEDED' || s.authUrl || s.autoRestartPending);
      const canClose = openTabs.length > 1;
      h += '<div class="stab' + (isActive ? ' is-active' : '') + '" role="tab" aria-selected="' + String(isActive) +
        '" data-id="' + esc(s.id) + '" style="--tab-accent:' + esc(acc(s)) + '" title="' + esc(s.name) + ' :' + s.port + '">' +
        '<span class="dot s-' + stateOf(s) + '"></span>' +
        '<span>' + esc(s.name) + '</span>' +
        '<span class="stab-port">:' + s.port + '</span>' +
        (alert ? '<span class="stab-alert" title="確認が必要"></span>' : '') +
        (canClose ? '<button class="stab-close" type="button" data-close="' + esc(s.id) + '" aria-label="タブを閉じる" title="タブを閉じる">' + ic('x') + '</button>' : '') +
        '</div>';
    }
    const closedCount = servers.filter((s) => !(openTabs || []).includes(s.id)).length;
    if (closedCount > 0) {
      h += '<button class="stab-add" type="button" id="btn-tab-add" title="サーバータブを追加" aria-label="サーバータブを追加">' + ic('plus') + '</button>';
    }
    strip.innerHTML = h;

    for (const b of $('layout-seg').querySelectorAll('.seg-btn')) {
      b.classList.toggle('is-active', b.dataset.layout === layoutMode);
    }
    const isMulti = layoutMode === 'multi';
    $('multi-cols-wrap').hidden = !isMulti;
    $('act-mini-multi').hidden = !isMulti;
    $('multi-cols').value = multiCols;
    $('multi-grid').dataset.cols = multiCols;
    $('multi-grid').hidden = !isMulti;
    if (isMulti) {
      $('file-bar').hidden = true;
      $('config-view').hidden = true;
    }
  }

  function renderSummary() {
    const up = servers.filter((s) => s.state === 'ONLINE' || s.state === 'EXTERNAL' || s.state === 'AUTH_NEEDED').length;
    $('dock-summary').innerHTML = '<span class="beacon' + (up > 0 ? ' is-on' : '') + '"></span>稼働 <b>' + up + '</b> / ' + servers.length;
    $('panel-summary').textContent = '稼働 ' + up + ' / ' + servers.length;
  }

  function stateOf(s) {
    return s.provisioned ? s.state : 'NONE';
  }

  function renderDock() {
    const row = $('pill-row');
    let h = '';
    for (const s of servers) {
      h += '<button class="pill' + (isLive(s) ? ' is-live' : '') + '" type="button" data-id="' + esc(s.id) + '" data-st="' + stateOf(s) + '" style="--pill-accent:' + esc(acc(s)) + '" title="' + esc(pillTitle(s)) + '">' +
        '<span class="dot s-' + stateOf(s) + '"></span><span class="pill-name">' + esc(s.name) + '</span><span class="port">' + s.port + '</span>' +
        '<span class="pill-ram"><i data-rid="' + esc(s.id) + '" data-ram="bar"></i></span></button>';
    }
    h += '<button class="pill pill-add" type="button" id="pill-add" title="サーバー追加" aria-label="サーバー追加">' + ic('plus') + '</button>';
    row.innerHTML = h;
  }

  function cardButtons(s) {
    if (!s.provisioned) return '<button class="btn" data-act="provision" type="button">' + ic('gear') + '<span>セットアップ</span></button>';
    if (s.state === 'EXTERNAL') return '<button class="btn" data-act="logs" type="button">' + ic('terminal') + '<span>ログ</span></button>';
    if (s.managed) {
      const dis = s.state === 'STOPPING' ? ' disabled' : '';
      return '<button class="btn btn-warn" data-act="stop" type="button"' + dis + '>' + ic('stop') + '<span>停止</span></button><button class="btn btn-icon" data-act="restart" type="button" title="再起動" aria-label="再起動"' + dis + '>' + ic('restart') + '</button>';
    }
    return '<button class="btn btn-ok" data-act="start" type="button">' + ic('play') + '<span>起動</span></button>';
  }

  function renderSidebar() {
    const cats = [ALL_CAT];
    for (const s of servers) if (!cats.includes(s.category)) cats.push(s.category);
    if (!cats.includes(filterCat)) filterCat = ALL_CAT;
    const catAcc = (c) => {
      const f = servers.find((x) => x.category === c);
      return (f && f.accent) || '#A1A1AA';
    };
    $('cat-pills').innerHTML = cats.map((c) => '<button class="cat-pill' + (c === filterCat ? ' is-active' : '') + '" type="button" data-cat="' + esc(c) + '"' + (c === ALL_CAT ? '' : ' style="--acc:' + esc(catAcc(c)) + '"') + '>' + (c === ALL_CAT ? '' : '<i class="cat-dot"></i>') + esc(c) + '</button>').join('');

    let h = '';
    for (const c of cats.slice(1)) {
      if (filterCat !== ALL_CAT && filterCat !== c) continue;
      const group = servers.filter((s) => s.category === c);
      if (!group.length) continue;
      h += '<div class="group-title" style="--acc:' + esc(catAcc(c)) + '"><i class="cat-dot"></i>' + esc(c) + ' (' + group.length + ')</div>';
      for (const s of group) {
        const st = stateOf(s);
        const stText = s.provisioned
          ? '<span class="st st-' + s.state + '">' + STATE_LABEL[s.state] + '</span>'
          : '<span class="st">未セットアップ</span>';
        const live = isLive(s);
        const up = live ? '<span title="稼働時間" data-uptime="' + esc(s.id) + '">' + fmtUptime(liveUptime(s)) + '</span>' : '';
        const pend = (s.pending && s.pending.length) ? '<span class="st st-PEND" title="' + esc(s.pending.join(', ')) + '">更新待ち</span>' : '';
        const autoTag = s.autoRestartPending && s.autoRestartAtMs > Date.now()
          ? '<span class="st st-PEND" data-auto-rem="' + esc(s.id) + '">自動復旧 ' + Math.max(1, Math.ceil((s.autoRestartAtMs - Date.now()) / 1000)) + '秒</span>'
          : (s.autoRestart ? '<span class="card-auto-tag" title="クラッシュ時自動再起動 ON">自動復旧</span>' : '');
        const inMulti = (openTabs || []).includes(s.id);
        const multiChip = layoutMode === 'multi'
          ? '<button class="card-multi-chip' + (inMulti ? ' is-shown' : '') + '" type="button" data-act="toggle-multi" title="' + (inMulti ? '同時表示から外す' : '同時表示に追加') + '">' + ic(inMulti ? 'check' : 'plus') + '<span>' + (inMulti ? '表示中' : '同時') + '</span></button>'
          : '';
        h += '<div class="card' + (s.id === selectedId ? ' is-selected' : '') + (live ? ' is-live' : '') + '" data-id="' + esc(s.id) + '" data-st="' + st + '" style="--acc:' + esc(acc(s)) + '">' +
          '<span class="dot s-' + st + '"></span>' +
          '<div class="card-main"><div class="card-line"><span class="card-name">' + esc(s.name) + '</span><span class="card-port">' + s.port + '</span></div>' +
          '<div class="card-sub">' + stText + up + pend + autoTag + '</div></div>' +
          '<div class="card-actions">' + cardButtons(s) + multiChip + '</div>' +
          '<div class="card-ram"><div class="ram-bar"><i data-rid="' + esc(s.id) + '" data-ram="bar"></i></div><span class="card-ram-txt" data-rid="' + esc(s.id) + '" data-ram="card"></span></div></div>';
      }
    }
    if (!h) h = '<div class="empty-note">サーバーがありません。「サーバー追加」から作成できます。</div>';
    $('server-list').innerHTML = h;
    const buildBtn = $('btn-build');
    buildBtn.hidden = !buildAvailable;
    buildBtn.disabled = !!build.running || !buildAvailable;
    setLabel(buildBtn, build.running ? 'ビルド実行中…' : buildLabel);
    const buildTab = $('tabs').querySelector('.tab[data-tab="build"]');
    if (buildTab) buildTab.hidden = !buildAvailable && tab !== 'build';

    const schedBtn = $('btn-schedules');
    if (schedBtn) {
      const hasCountdown = schedules.some((sc) => sc.warningActive);
      const hasEnabled = schedules.some((sc) => sc.enabled);
      schedBtn.classList.toggle('is-countdown', hasCountdown);
      schedBtn.classList.toggle('is-scheduled', !hasCountdown && hasEnabled);
    }
    const restartAllBtn = $('btn-restart-all');
    if (restartAllBtn) {
      restartAllBtn.disabled = !servers.some((s) => s.managed);
    }
  }

  function renderHeader() {
    const s = sel();
    const main = $('main');
    main.dataset.st = s ? stateOf(s) : 'NONE';
    main.style.setProperty('--acc', s ? acc(s) : '#A1A1AA');
    if (!s) {
      $('mh-title').textContent = 'サーバー未選択';
      $('mh-cat').textContent = '';
      $('mh-meta').textContent = '';
      $('mh-dot').className = 'dot s-NONE';
      $('mh-title').title = '';
      for (const id of ['act-start', 'act-stop', 'act-restart', 'act-folder', 'act-edit']) $(id).disabled = true;
      return;
    }
    $('mh-dot').className = 'dot s-' + stateOf(s);
    $('mh-title').textContent = s.name;
    $('mh-cat').textContent = s.category;
    const parts = ['<span class="mchip"><span class="k">ポート</span><b>' + s.port + '</b></span>'];
    if (!s.provisioned) {
      parts.push('<span class="mchip"><span class="k">未セットアップ フォルダ</span><b>' + esc(s.folder) + '</b></span>');
    } else if (isRunning(s)) {
      parts.push('<span class="mchip"><span class="k">PID</span><b>' + s.pid + '</b></span>');
      parts.push('<span class="mgauge"><span class="k">' + ic('ram') + 'RAM</span><span class="ram-bar"><i data-rid="' + esc(s.id) + '" data-ram="bar"></i></span><span class="mgauge-txt" data-rid="' + esc(s.id) + '" data-ram="gauge"></span></span>');
      parts.push('<span class="mspark" title="RAM使用量の推移" data-rid="' + esc(s.id) + '" data-ram="spark" data-w="120" data-h="30" data-uid="hd-' + esc(s.id) + '"></span>');
      parts.push('<span class="mgauge mgauge-cpu"><span class="k">' + ic('cpu') + 'CPU</span><span class="ram-bar cpu-bar"><i data-rid="' + esc(s.id) + '" data-ram="cpubar"></i></span><span class="mgauge-txt" data-rid="' + esc(s.id) + '" data-ram="cpugauge"></span></span>');
      parts.push('<span class="mspark" title="CPU使用率の推移" data-rid="' + esc(s.id) + '" data-ram="cpuspark" data-w="120" data-h="30" data-uid="hc-' + esc(s.id) + '"></span>');
      parts.push('<span class="mchip">' + ic('clock') + '<span class="k">稼働</span><b data-uptime="' + esc(s.id) + '">' + fmtUptime(liveUptime(s)) + '</b></span>');
      if (s.state === 'EXTERNAL') parts.push('<span class="mnote">外部起動のため停止・コマンド送信は不可</span>');
    } else {
      parts.push('<span class="mchip"><span class="k">' + STATE_LABEL[s.state] + '</span></span>');
      parts.push('<span class="mchip"><span class="k">割当</span><b>' + fmtMb(s.maxRamMb) + '</b></span>');
    }
    if (s.autoRestart) parts.push('<span class="badge">自動復旧 ON</span>');
    if (s.pending && s.pending.length) parts.push('<span class="badge b-PENDING">更新待ち: ' + esc(s.pending.join(', ')) + '</span>');
    $('mh-meta').innerHTML = parts.join('');

    const start = $('act-start');
    start.innerHTML = ic(s.provisioned ? 'play' : 'gear') + '<span>' + (s.provisioned ? '起動' : 'セットアップ') + '</span>';
    start.className = 'btn ' + (s.provisioned ? 'btn-ok' : 'btn-primary');
    start.disabled = s.provisioned ? !(s.state === 'OFFLINE' || s.state === 'ERROR') : false;
    $('act-stop').disabled = !(s.managed && s.state !== 'STOPPING');
    $('act-restart').disabled = !(s.managed && s.state !== 'STOPPING');
    $('act-folder').disabled = !s.provisioned;
    $('act-edit').disabled = false;
  }

  function renderAutoRestartBanner() {
    const s = sel();
    const banner = $('autorestart-banner');
    const show = !!s && !!s.autoRestartPending && s.autoRestartAtMs > Date.now();
    banner.hidden = !show;
    if (!show) return;
    const rem = Math.max(1, Math.ceil((s.autoRestartAtMs - Date.now()) / 1000));
    $('autorestart-title').textContent = '異常終了後の自動再起動を待機中 (' + (s.crashStreak || 1) + '回目)';
    $('autorestart-desc').textContent = 'あと ' + rem + ' 秒で自動的に再起動します。';
  }

  function renderScheduleBanner() {
    const active = schedules.find((sc) => sc.warningActive && sc.nextRunAtMs > Date.now());
    const banner = $('schedule-banner');
    banner.hidden = !active;
    if (!active) return;
    banner.dataset.schedId = active.id;
    const rem = Math.max(1, Math.ceil((active.nextRunAtMs - Date.now()) / 1000));
    $('schedule-banner-title').textContent = '定期再起動カウントダウン中: ' + active.name;
    $('schedule-banner-desc').textContent = 'あと ' + rem + ' 秒で再起動を実行します。';
  }

  function renderAuth() {
    const s = sel();
    const show = !!s && s.provisioned && (s.authUrl || s.state === 'AUTH_NEEDED' || s.authNeeded);
    $('auth-banner').hidden = !show;
    if (!show) return;
    $('auth-url-text').textContent = s.authUrl || '認証URLの取得待ちです。下のボタンで認証を開始してください。';
    $('auth-open').hidden = !s.authUrl;
    $('auth-login').disabled = !s.managed;
  }

  function renderCmdbar() {
    const s = sel();
    const can = !!s && s.managed;
    const key = quickCommands.join('\n');
    if (key !== lastCmdChipsKey) {
      lastCmdChipsKey = key;
      $('cmd-chips').innerHTML = quickCommands.map((cmd) => {
        const isDanger = cmd === '/stop' || cmd === 'stop';
        return '<button class="chip-btn' + (isDanger ? ' chip-danger' : '') + '" data-cmd="' + esc(cmd) + '" type="button">' + esc(cmd) + '</button>';
      }).join('');
    }
    $('cmd-input').disabled = !can;
    $('cmd-send').disabled = !can;
    for (const b of $('cmd-chips').querySelectorAll('button')) b.disabled = !can;
    $('cmd-input').placeholder = can ? 'コマンドを入力 (Enterで送信 / ↑↓で履歴)'
      : (s && s.state === 'EXTERNAL' ? '外部で起動中のサーバーにはコマンドを送れません' : 'サーバー起動中のみコマンドを送信できます');
    $('cmdbar').hidden = layoutMode === 'multi' || tab !== 'live';
  }

  function tickUptime() {
    const now = Date.now();
    for (const el of document.querySelectorAll('[data-uptime]')) {
      const s = servers.find((x) => x.id === el.dataset.uptime);
      if (s) el.textContent = fmtUptime(liveUptime(s));
    }
    for (const el of document.querySelectorAll('[data-auto-rem]')) {
      const s = servers.find((x) => x.id === el.dataset.autoRem);
      if (s && s.autoRestartPending && s.autoRestartAtMs > now) {
        el.textContent = '自動復旧 ' + Math.max(1, Math.ceil((s.autoRestartAtMs - now) / 1000)) + '秒';
      }
    }
    const selSrv = sel();
    if (selSrv && selSrv.autoRestartPending && !$('autorestart-banner').hidden) {
      const rem = Math.max(0, Math.ceil((selSrv.autoRestartAtMs - now) / 1000));
      $('autorestart-desc').textContent = rem > 0 ? ('あと ' + rem + ' 秒で自動的に再起動します。') : '再起動を開始しています…';
    }
    const activeSched = schedules.find((sc) => sc.warningActive);
    if (activeSched && !$('schedule-banner').hidden) {
      const rem = Math.max(0, Math.ceil((activeSched.nextRunAtMs - now) / 1000));
      $('schedule-banner-desc').textContent = rem > 0 ? ('あと ' + rem + ' 秒で再起動を実行します。') : '定期再起動を実行しています…';
    }
    if (!$('schedule-modal').hidden) {
      for (const el of document.querySelectorAll('[data-sched-next]')) {
        const sc = schedules.find((x) => x.id === el.dataset.schedNext);
        if (sc && sc.enabled && sc.nextRunAtMs > 0) {
          const diff = Math.max(0, Math.floor((sc.nextRunAtMs - now) / 1000));
          el.textContent = fmtClock(sc.nextRunAtMs) + ' (あと ' + fmtUptime(diff) + ')';
        }
      }
    }
    if (!$('remote-modal').hidden && remoteAdmin && remoteAdmin.pairing && remoteAdmin.pairing.active) {
      const rem = Math.max(0, Math.ceil((remoteAdmin.pairing.expiresAtMs - now) / 1000));
      $('rem-pair-rem').textContent = rem > 0 ? ('残り ' + rem + ' 秒') : '期限切れ';
      if (rem === 0) {
        loadRemoteAdminStatus(false);
      }
    }
  }

  // ------------------------------------------------------------------ console
  const con = { entries: [], pending: [], level: 'ALL', search: '', auto: true, es: null, max: 3000, raf: 0, history: false, lastSeq: 0 };
  const consoleEl = $('console');

  function passes(e) {
    if (con.level !== 'ALL') {
      if (con.level === 'AUTH') {
        if (!AUTH_RE.test(e.text)) return false;
      } else if (con.level === 'INFO') {
        if (e.level !== 'INFO' && e.level !== 'CMD') return false;
      } else if (e.level !== con.level) {
        return false;
      }
    }
    if (con.search && !e.text.toLowerCase().includes(con.search)) return false;
    return true;
  }

  function msgHtml(text) {
    let h = esc(text);
    h = h.replace(/^(\[[^\]]+\])/, (m) => '<span class="src">' + m + '</span>');
    h = h.replace(/https?:\/\/[^\s<>"']+/g, (u) => {
      const clean = u.replace(/[.,;)\]]+$/, '');
      return '<a class="lnk" data-url="' + clean + '">' + clean + '</a>' + u.slice(clean.length);
    });
    return h;
  }

  const LV_TAG = { INFO: 'INFO', WARN: 'WARN', ERROR: 'ERR', DEBUG: 'DBG', CMD: 'CMD' };

  function lineEl(e) {
    const d = document.createElement('div');
    let cls = 'ln lv-' + e.level;
    let tag = LV_TAG[e.level] || String(e.level || 'LOG').slice(0, 4).toUpperCase();
    if (e.text.startsWith('[Manager]')) { cls += ' is-mgr'; tag = 'MGR'; }
    else if (/Booted!|Authentication successful/.test(e.text)) { cls += ' is-ok'; tag = 'OK'; }
    else if (e.level === 'INFO' && /No server tokens|oauth2\/device|invalid_grant|serverAuthUnavailable/.test(e.text)) { cls += ' is-auth'; tag = 'AUTH'; }
    let ts = '';
    let when = '';
    let body = e.text;
    const m = /^\[(\d{4}\/\d\d\/\d\d) ([\d:]+)\s+\w+\]\s*/.exec(body);
    if (m) { ts = m[2]; when = m[1] + ' ' + m[2]; body = body.slice(m[0].length); }
    d.className = cls;
    d.innerHTML = '<span class="ts"' + (when ? ' title="' + when + '"' : '') + '>' + ts + '</span><span class="lvtag">' + tag + '</span><span class="msg">' + msgHtml(body) + '</span>';
    return d;
  }

  function atBottom() {
    return consoleEl.scrollHeight - consoleEl.scrollTop - consoleEl.clientHeight < 24;
  }

  function scrollEnd() {
    consoleEl.scrollTop = consoleEl.scrollHeight;
  }

  function flush() {
    con.raf = 0;
    if (!con.pending.length) return;
    const batch = con.pending;
    con.pending = [];
    const frag = document.createDocumentFragment();
    let added = 0;
    for (const e of batch) {
      con.entries.push(e);
      if (passes(e)) {
        frag.appendChild(lineEl(e));
        added++;
      }
    }
    if (con.entries.length > con.max + 500) con.entries.splice(0, con.entries.length - con.max);
    if (added) {
      const note = consoleEl.querySelector('.empty-note');
      if (note) note.remove();
      consoleEl.appendChild(frag);
      while (consoleEl.childElementCount > con.max) consoleEl.firstElementChild.remove();
      if (con.auto) scrollEnd();
    }
  }

  function enqueue(e) {
    if (e && typeof e.seq === 'number') {
      if (e.seq <= con.lastSeq) return;
      con.lastSeq = e.seq;
    }
    con.pending.push(e);
    if (!con.raf) con.raf = setTimeout(flush, 60);
  }

  function repaint() {
    consoleEl.textContent = '';
    const frag = document.createDocumentFragment();
    for (const e of con.entries.filter(passes).slice(-con.max)) frag.appendChild(lineEl(e));
    consoleEl.appendChild(frag);
    if (!consoleEl.childElementCount) {
      if (con.entries.length) emptyNote('条件に一致するログがありません');
      else if (!con.history && tab === 'live') emptyNote('ログはまだありません', sel());
      else emptyNote('ログはまだありません');
    }
    if (con.auto) scrollEnd();
  }

  // Rich offline / waiting empty state (server summary + one-click CTA)
  function esTitle(s) {
    return isLive(s) ? 'ログを待っています…' : 'ログはまだありません';
  }

  function emptyStateEl(s, title) {
    const d = document.createElement('div');
    d.className = 'empty-note empty-state';
    d.dataset.es = 'live';
    const stBadge = s.provisioned
      ? '<span class="badge b-' + s.state + '">' + STATE_LABEL[s.state] + '</span>'
      : '<span class="badge b-SETUP">未セットアップ</span>';
    let cta = '';
    if (!s.provisioned) cta = '<button class="btn btn-primary" type="button" data-es-act="provision" data-m-act="provision">' + ic('gear') + '<span>セットアップ</span></button>';
    else if (s.state === 'OFFLINE' || s.state === 'ERROR') cta = '<button class="btn btn-ok" type="button" data-es-act="start" data-m-act="start">' + ic('play') + '<span>起動</span></button>';
    d.innerHTML =
      '<div class="es-ic">' + ic('server') + '<span class="dot s-' + stateOf(s) + '"></span></div>' +
      '<div class="es-title">' + esc(title || esTitle(s)) + '</div>' +
      '<div class="es-sub">' + stBadge + '<span class="mono">:' + s.port + '</span><span>割当 ' + num(s.maxRamMb) + ' MB</span></div>' +
      (cta ? '<div class="es-cta">' + cta + '</div>' : '');
    return d;
  }

  function refreshLiveEmpty() {
    if (mode !== 'panel') return;
    if (layoutMode === 'tabs' && tab === 'live') {
      const es = consoleEl.querySelector('[data-es="live"]');
      const s = sel();
      if (es && s) {
        const ne = emptyStateEl(s);
        if (es.innerHTML !== ne.innerHTML) es.replaceWith(ne);
      }
    }
  }

  function emptyNote(text, s) {
    if (s) { consoleEl.appendChild(emptyStateEl(s)); return; }
    const d = document.createElement('div');
    d.className = 'empty-note';
    d.textContent = text;
    consoleEl.appendChild(d);
  }

  function closeES() {
    if (con.es) { con.es.close(); con.es = null; }
  }

  // ------------------------------------------------------------------ multiplexed multi-pane engine
  const multiState = { es: null, idsKey: '', panes: new Map(), max: 800 };

  function closeMultiES() {
    if (multiState.es) { multiState.es.close(); multiState.es = null; }
    for (const p of multiState.panes.values()) {
      if (p.raf) { clearTimeout(p.raf); p.raf = 0; }
    }
  }

  function closeAllStreams() {
    closeES();
    closeMultiES();
  }

  function buildMultiPaneEl(id) {
    const el = document.createElement('section');
    el.className = 'mpane';
    el.dataset.id = id;
    el.innerHTML =
      '<div class="mpane-head">' +
        '<div class="mpane-title"><span class="dot" data-m="dot"></span><span class="mpane-name" data-m="name"></span><span class="mpane-port" data-m="port"></span></div>' +
        '<span class="badge" data-m="badge"></span>' +
        '<div class="mpane-actions">' +
          '<span data-m="btns" style="display:inline-flex;gap:4px;"></span>' +
          '<button class="btn btn-icon" type="button" data-m-act="expand" title="タブ表示で拡大" aria-label="拡大">' + ic('maximize') + '</button>' +
          '<button class="btn btn-icon mpane-close" type="button" data-m-act="close" title="同時表示から外す" aria-label="閉じる">' + ic('x') + '</button>' +
        '</div>' +
      '</div>' +
      '<div class="mpane-ram"><span class="mpane-cpu"><span class="k">' + ic('cpu') + 'CPU</span><span class="mpane-ram-txt" data-rid="' + esc(id) + '" data-ram="cpupane"></span></span><span class="mpane-sep"></span><span class="k">' + ic('ram') + 'RAM</span><span class="ram-bar"><i data-rid="' + esc(id) + '" data-ram="bar"></i></span><span class="mpane-ram-txt" data-rid="' + esc(id) + '" data-ram="pane"></span></div>' +
      '<div class="mpane-auth" data-m="auth" hidden>' +
        '<span class="auth-ic">' + ic('key') + '</span>' +
        '<span class="mpane-auth-text" data-m="authText"></span>' +
        '<button class="btn btn-primary" type="button" data-m-act="authOpen" hidden>' + ic('external') + '<span>開く</span></button>' +
        '<button class="btn" type="button" data-m-act="authLogin">' + ic('shield') + '<span>/auth login</span></button>' +
        '<button class="btn btn-icon" type="button" data-m-act="authDismiss" title="認証バナーを閉じる" aria-label="認証バナーを閉じる">' + ic('x') + '</button>' +
      '</div>' +
      '<div class="mpane-console" data-m="console"><div class="empty-note">ログを待っています…</div></div>' +
      '<div class="mpane-cmd">' +
        '<span class="prompt">' + ic('terminal') + '</span>' +
        '<input class="input" data-m="cmdInput" type="text" placeholder="コマンドを入力" autocomplete="off" spellcheck="false">' +
        '<button class="btn btn-primary" type="button" data-m-act="send">' + ic('send') + '<span>送信</span></button>' +
      '</div>';

    const consoleNode = el.querySelector('[data-m="console"]');
    const cmdInput = el.querySelector('[data-m="cmdInput"]');
    const cmdSend = el.querySelector('[data-m-act="send"]');
    const pane = { id, entries: [], pending: [], auto: con.auto, raf: 0, lastSeq: 0, el, consoleEl: consoleNode, cmdInput, cmdSend };

    consoleNode.addEventListener('wheel', (ev) => {
      if (ev.deltaY < 0 && pane.auto) pane.auto = false;
    }, { passive: true });
    consoleNode.addEventListener('scroll', () => {
      if (!pane.auto && (consoleNode.scrollHeight - consoleNode.scrollTop - consoleNode.clientHeight < 24)) {
        pane.auto = true;
      }
    });
    consoleNode.addEventListener('click', (ev) => {
      const a = ev.target.closest('a.lnk');
      if (a) { ev.preventDefault(); openExternal(a.dataset.url); }
    });
    el.addEventListener('click', async (ev) => {
      const b = ev.target.closest('[data-m-act]');
      if (!b) return;
      const a = b.dataset.mAct;
      const s = servers.find((x) => x.id === id);
      if (a === 'expand') {
        selectedId = id;
        localStorage.setItem('hsm.sel', id);
        tab = 'live';
        for (const tb of $('tabs').querySelectorAll('.tab')) tb.classList.toggle('is-active', tb.dataset.tab === 'live');
        setLayout('tabs');
      } else if (a === 'close') {
        closeServerTab(id);
      } else if (a === 'send') {
        const v = cmdInput.value.trim();
        if (v) {
          await sendCommandTo(id, v);
          cmdInput.value = '';
        }
      } else if (a === 'authOpen' && s && s.authUrl) {
        openExternal(s.authUrl);
      } else if (a === 'authLogin') {
        await sendCommandTo(id, '/auth login device');
      } else if (a === 'authDismiss') {
        await serverAction(id, 'auth-dismiss');
      } else if (a === 'start' || a === 'stop' || a === 'restart' || a === 'provision') {
        await serverAction(id, a);
      }
    });
    cmdInput.addEventListener('keydown', (ev) => {
      if (ev.key === 'Enter') {
        ev.preventDefault();
        cmdSend.click();
      }
    });
    return pane;
  }

  function updateMultiPaneHeader(pane) {
    const s = servers.find((x) => x.id === pane.id);
    if (!s) return;
    pane.el.dataset.st = stateOf(s);
    pane.el.style.setProperty('--acc', acc(s));
    pane.el.querySelector('[data-m="dot"]').className = 'dot s-' + stateOf(s);
    pane.el.querySelector('[data-m="name"]').textContent = s.name;
    pane.el.querySelector('[data-m="port"]').textContent = ':' + s.port;
    const badge = pane.el.querySelector('[data-m="badge"]');
    if (s.provisioned) {
      badge.className = 'badge b-' + s.state;
      badge.textContent = STATE_LABEL[s.state];
    } else {
      badge.className = 'badge b-SETUP';
      badge.textContent = '未セットアップ';
    }
    const btns = pane.el.querySelector('[data-m="btns"]');
    let btnHtml = '';
    if (!s.provisioned) {
      btnHtml = '<button class="btn btn-primary" type="button" data-m-act="provision">' + ic('gear') + '<span>構築</span></button>';
    } else if (s.managed) {
      const dis = s.state === 'STOPPING' ? ' disabled' : '';
      btnHtml = '<button class="btn btn-warn" type="button" data-m-act="stop"' + dis + '>' + ic('stop') + '<span>停止</span></button>' +
                '<button class="btn btn-icon" type="button" data-m-act="restart" title="再起動" aria-label="再起動"' + dis + '>' + ic('restart') + '</button>';
    } else if (s.state !== 'EXTERNAL') {
      btnHtml = '<button class="btn btn-ok" type="button" data-m-act="start">' + ic('play') + '<span>起動</span></button>';
    }
    if (btns.dataset.sig !== btnHtml) {
      btns.innerHTML = btnHtml;
      btns.dataset.sig = btnHtml;
    }
    const closeBtn = pane.el.querySelector('[data-m-act="close"]');
    if (closeBtn) closeBtn.disabled = (openTabs || []).length <= 1;

    const showAuth = s.provisioned && (s.authUrl || s.state === 'AUTH_NEEDED' || s.authNeeded);
    const authEl = pane.el.querySelector('[data-m="auth"]');
    authEl.hidden = !showAuth;
    if (showAuth) {
      pane.el.querySelector('[data-m="authText"]').textContent = s.authUrl || '認証URLの取得待ち';
      pane.el.querySelector('[data-m-act="authOpen"]').hidden = !s.authUrl;
      pane.el.querySelector('[data-m-act="authLogin"]').disabled = !s.managed;
    }

    const canCmd = !!s.managed;
    pane.cmdInput.disabled = !canCmd;
    pane.cmdSend.disabled = !canCmd;
    pane.cmdInput.placeholder = canCmd ? 'コマンドを入力 (Enter)' : (s.state === 'EXTERNAL' ? '外部稼働中 (送信不可)' : '起動中のみ送信可');

    if (!pane.entries.length && !pane.pending.length) {
      const cur = pane.consoleEl.firstElementChild;
      const ne = emptyStateEl(s);
      if (pane.consoleEl.childElementCount <= 1 && (!cur || cur.classList.contains('empty-note')) && (!cur || cur.innerHTML !== ne.innerHTML)) {
        pane.consoleEl.textContent = '';
        pane.consoleEl.appendChild(ne);
      }
    }
  }

  function updateMultiPaneHeaders() {
    for (const pane of multiState.panes.values()) {
      updateMultiPaneHeader(pane);
    }
  }

  function enqueueMulti(serverId, e) {
    const pane = multiState.panes.get(serverId);
    if (!pane) return;
    if (e && typeof e.seq === 'number') {
      if (e.seq <= pane.lastSeq) return;
      pane.lastSeq = e.seq;
    }
    pane.pending.push(e);
    if (!pane.raf) {
      pane.raf = setTimeout(() => flushPane(pane), 60);
    }
  }

  function flushPane(pane) {
    pane.raf = 0;
    if (!pane.pending.length) return;
    const batch = pane.pending;
    pane.pending = [];
    const frag = document.createDocumentFragment();
    let added = 0;
    for (const e of batch) {
      pane.entries.push(e);
      if (passes(e)) {
        frag.appendChild(lineEl(e));
        added++;
      }
    }
    if (pane.entries.length > multiState.max + 200) {
      pane.entries.splice(0, pane.entries.length - multiState.max);
    }
    if (added) {
      const note = pane.consoleEl.querySelector('.empty-note');
      if (note) note.remove();
      pane.consoleEl.appendChild(frag);
      while (pane.consoleEl.childElementCount > multiState.max) {
        pane.consoleEl.firstElementChild.remove();
      }
      if (pane.auto) pane.consoleEl.scrollTop = pane.consoleEl.scrollHeight;
    }
  }

  function repaintPane(pane) {
    pane.consoleEl.textContent = '';
    const frag = document.createDocumentFragment();
    for (const e of pane.entries.filter(passes).slice(-multiState.max)) {
      frag.appendChild(lineEl(e));
    }
    pane.consoleEl.appendChild(frag);
    if (!pane.consoleEl.childElementCount) {
      const d = document.createElement('div');
      d.className = 'empty-note';
      d.textContent = pane.entries.length ? '条件に一致するログがありません' : 'ログはまだありません';
      pane.consoleEl.appendChild(d);
    }
    if (pane.auto) pane.consoleEl.scrollTop = pane.consoleEl.scrollHeight;
  }

  function repaintAllPanes() {
    for (const pane of multiState.panes.values()) repaintPane(pane);
  }

  function connectMulti(forceRebuild) {
    const ids = (openTabs || []).filter((id) => servers.some((s) => s.id === id));
    const key = ids.join(',');
    const grid = $('multi-grid');
    if (!ids.length) {
      closeMultiES();
      multiState.panes.clear();
      multiState.idsKey = '';
      grid.innerHTML = '<div class="empty-note">表示中のサーバーがありません。左の一覧またはタブバーの「＋」から追加してください。</div>';
      return;
    }
    if (forceRebuild || key !== multiState.idsKey || !multiState.es) {
      closeMultiES();
      multiState.idsKey = key;
      multiState.panes.clear();
      grid.textContent = '';
      for (const id of ids) {
        const pane = buildMultiPaneEl(id);
        multiState.panes.set(id, pane);
        grid.appendChild(pane.el);
        updateMultiPaneHeader(pane);
      }
      const es = new EventSource('/api/logs/stream-multi?ids=' + ids.map(enc).join(','));
      multiState.es = es;
      es.onmessage = (ev) => {
        try {
          const msg = JSON.parse(ev.data);
          if (msg && msg.serverId) enqueueMulti(msg.serverId, msg);
        } catch (e) { /* ignore malformed */ }
      };
    } else {
      updateMultiPaneHeaders();
    }
  }

  function connectConsole() {
    if (layoutMode === 'multi') {
      closeES();
      $('toolbar').hidden = true;
      $('file-bar').hidden = true;
      $('console').hidden = true;
      $('config-view').hidden = true;
      $('cmdbar').hidden = true;
      connectMulti(false);
      return;
    }
    closeMultiES();
    multiState.idsKey = '';
    closeES();
    con.entries = [];
    con.pending = [];
    con.lastSeq = 0;
    consoleEl.textContent = '';

    const isConfig = tab === 'config';
    const isHistory = tab === 'history';
    $('toolbar').hidden = isConfig;
    $('file-bar').hidden = !isHistory;
    $('console').hidden = isConfig;
    $('config-view').hidden = !isConfig;
    $('cmdbar').hidden = tab !== 'live';

    if (isConfig) {
      loadServerConfigTab();
      return;
    }
    if (isHistory) {
      loadFiles();
      return;
    }
    let url;
    if (tab === 'build') {
      url = '/api/logs/stream?id=__build__';
    } else {
      const s = sel();
      if (!s) { emptyNote('サーバーを選択してください'); return; }
      url = '/api/logs/stream?id=' + enc(s.id);
    }
    emptyNote('ログを待っています…', tab === 'live' ? sel() : null);
    const es = new EventSource(url);
    con.es = es;
    es.onmessage = (ev) => {
      try { enqueue(JSON.parse(ev.data)); } catch (e) { /* ignore malformed */ }
    };
  }

  async function loadFiles() {
    const s = sel();
    const selEl = $('file-select');
    selEl.innerHTML = '';
    $('file-note').textContent = '';
    if (!s) { emptyNote('サーバーを選択してください'); return; }
    try {
      const data = await api('/api/logs/files?id=' + enc(s.id));
      if (!data.files.length) {
        emptyNote('過去ログファイルがありません');
        return;
      }
      for (const f of data.files) {
        const o = document.createElement('option');
        o.value = f.name;
        o.textContent = f.name + '  (' + Math.max(1, Math.round(f.size / 1024)).toLocaleString('ja-JP') + ' KB)';
        selEl.appendChild(o);
      }
      loadFile(data.files[0].name);
    } catch (e) {
      emptyNote(e.message);
    }
  }

  async function loadFile(name) {
    const s = sel();
    if (!s) return;
    consoleEl.textContent = '';
    emptyNote('読み込み中…');
    try {
      const data = await api('/api/logs/file?id=' + enc(s.id) + '&name=' + enc(name));
      con.lastSeq = 0;
      con.entries = data.lines.map((l, i) => ({ seq: i + 1, level: l.level, text: l.text }));
      $('file-note').textContent = data.truncated ? '末尾2MBのみ表示しています' : '';
      con.max = 5000;
      repaint();
      con.max = 3000;
      con.auto = true;
      setAutoUi();
      scrollEnd();
    } catch (e) {
      consoleEl.textContent = '';
      emptyNote(e.message);
    }
  }

  function setAutoUi() {
    const b = $('btn-autoscroll');
    b.classList.toggle('is-on', con.auto);
    b.setAttribute('aria-pressed', String(con.auto));
  }

  // ------------------------------------------------------------------ server config & launch args tab
  async function loadJavaRuntimes() {
    try {
      const data = await api('/api/java-runtimes');
      javaRuntimes = Array.isArray(data.runtimes) ? data.runtimes : [];
      if (data.defaultJavaPath) defaultJavaPath = data.defaultJavaPath;
      const pick = $('cfg-java-pick');
      const dl = $('java-runtime-list');
      if (pick) {
        pick.innerHTML = '<option value="">検出済み Java から選択…</option>' +
          javaRuntimes.map((rt) => '<option value="' + esc(rt.path) + '">' + esc(rt.label || rt.path) + '</option>').join('');
      }
      if (dl) {
        dl.innerHTML = javaRuntimes.map((rt) => '<option value="' + esc(rt.path) + '" label="' + esc(rt.label || rt.path) + '"></option>').join('');
      }
    } catch (e) { /* ignore */ }
  }

  function syncConfigRunningNotice() {
    const s = sel();
    const running = !!(s && isRunning(s));
    const managed = !!(s && s.managed);
    $('cfg-running-note').hidden = !running;
    $('cfg-launch-save-restart').hidden = !managed;
    $('cfg-json-save-restart').hidden = !managed;
  }

  function syncAutoRestartInputs() {
    $('cfg-auto-restart-opts').classList.toggle('is-disabled', !$('cfg-auto-restart').checked);
  }

  function syncFallbackInputs() {
    $('cj-fb-opts').classList.toggle('is-disabled', !$('cj-fb-enabled').checked);
  }

  function loadLaunchForm(s) {
    $('cfg-launch-error').hidden = true;
    $('cfg-java-path').value = s.javaPath || '';
    $('cfg-java-pick').value = javaRuntimes.some((r) => r.path === (s.javaPath || '')) ? s.javaPath : '';
    $('cfg-min-ram').value = s.minRamMb || 3072;
    $('cfg-max-ram').value = s.maxRamMb || 3072;
    $('cfg-jvm-args').value = s.jvmArgs || '';
    $('cfg-server-args').value = s.serverArgs || '';
    $('cfg-allow-op').checked = s.allowOp !== false;
    $('cfg-auto-restart').checked = !!s.autoRestart;
    $('cfg-auto-delay').value = s.autoRestartDelaySec || 5;
    $('cfg-auto-retries').value = s.autoRestartMaxRetries ?? 3;
    cfgState.dirtyLaunch = false;
    syncAutoRestartInputs();
    updateCommandPreview(s);
  }

  function collectLaunchPayload(s) {
    return {
      port: s.port,
      javaPath: $('cfg-java-path').value.trim(),
      minRamMb: parseInt($('cfg-min-ram').value, 10) || s.minRamMb || 3072,
      maxRamMb: parseInt($('cfg-max-ram').value, 10) || s.maxRamMb || 3072,
      jvmArgs: $('cfg-jvm-args').value.trim(),
      serverArgs: $('cfg-server-args').value.trim(),
      allowOp: $('cfg-allow-op').checked,
      autoRestart: $('cfg-auto-restart').checked,
      autoRestartDelaySec: Math.max(1, Math.min(300, parseInt($('cfg-auto-delay').value, 10) || 5)),
      autoRestartMaxRetries: Math.max(0, Math.min(20, parseInt($('cfg-auto-retries').value, 10) ?? 3))
    };
  }

  function scheduleCommandPreview() {
    clearTimeout(cfgState.previewTimer);
    cfgState.previewTimer = setTimeout(() => {
      const s = sel();
      if (s && tab === 'config') updateCommandPreview(s);
    }, 120);
  }

  async function updateCommandPreview(s) {
    const payload = collectLaunchPayload(s);
    try {
      const r = await api('/api/preview-command', { method: 'POST', body: payload });
      $('cfg-cmd-preview').textContent = r.command || '';
      const stEl = $('cfg-java-status');
      if (!payload.javaPath) {
        stEl.textContent = '既定 Java を使用';
        stEl.className = 'cfg-java-status is-ok';
      } else if (r.javaValid) {
        stEl.textContent = 'Java パス有効';
        stEl.className = 'cfg-java-status is-ok';
      } else {
        stEl.textContent = '指定パスが見つかりません';
        stEl.className = 'cfg-java-status is-err';
      }
    } catch (e) { /* ignore */ }
  }

  function populateConfigJsonUI(data) {
    const badge = $('cfg-file-badge');
    badge.textContent = data.exists ? '保存済み' : '未作成 (保存で作成)';
    badge.className = 'badge ' + (data.exists ? 'b-ONLINE' : 'b-SETUP');
    $('cfg-file-path').textContent = data.path || '';
    const warn = $('cfg-parse-warning');
    if (data.parseError) {
      warn.textContent = 'config.json の解析警告: ' + data.parseError + '（「JSON 直接編集」から修正してください）';
      warn.hidden = false;
    } else {
      warn.hidden = true;
    }
    $('cfg-json-error').hidden = true;

    const f = data.fields || {};
    $('cj-name').value = f.ServerName ?? '';
    $('cj-motd').value = f.MOTD ?? '';
    $('cj-password').value = f.Password ?? '';
    $('cj-max-players').value = f.MaxPlayers ?? 20;
    $('cj-view-radius').value = f.MaxViewRadius ?? 16;
    $('cj-world').value = f.World ?? 'default';
    $('cj-gamemode').value = f.GameMode ?? 'Adventure';
    $('cj-hardcore').value = f.HardcoreMode ?? 'None';
    $('cj-req-perm').checked = !!f.RequireJoinPermission;
    $('cj-tmp-tags').checked = !!f.DisplayTmpTagsInStrings;
    $('cj-fb-enabled').checked = !!f.FallbackEnabled;
    $('cj-fb-host').value = f.FallbackHost ?? '127.0.0.1';
    $('cj-fb-port').value = f.FallbackPort ?? 5520;
    syncFallbackInputs();

    $('cfg-json-raw').value = data.rawJson || '';
    cfgState.dirtyJson = false;
    if (data.parseError) setConfigEditorMode('raw');
  }

  function setConfigEditorMode(m) {
    cfgState.mode = m === 'raw' ? 'raw' : 'form';
    for (const b of $('cfg-mode-seg').querySelectorAll('.seg-btn')) {
      b.classList.toggle('is-active', b.dataset.cfgMode === cfgState.mode);
    }
    $('cfg-json-form').hidden = cfgState.mode === 'raw';
    $('cfg-json-raw-wrap').hidden = cfgState.mode !== 'raw';
  }

  async function loadServerConfigTab(forceReload) {
    const s = sel();
    if (!s) return;
    syncConfigRunningNotice();
    if (!javaRuntimes.length) {
      loadJavaRuntimes();
    }
    if (forceReload || cfgState.loadedForId !== s.id || !cfgState.dirtyLaunch) {
      loadLaunchForm(s);
    }
    if (forceReload || cfgState.loadedForId !== s.id || !cfgState.dirtyJson) {
      try {
        const data = await api('/api/servers/' + enc(s.id) + '/config');
        populateConfigJsonUI(data);
        cfgState.loadedForId = s.id;
      } catch (e) {
        $('cfg-json-error').textContent = e.message;
        $('cfg-json-error').hidden = false;
      }
    }
  }

  async function saveLaunchSettings(andRestart) {
    const s = sel();
    if (!s) return;
    const errEl = $('cfg-launch-error');
    errEl.hidden = true;
    const payload = collectLaunchPayload(s);
    delete payload.port;
    try {
      await api('/api/servers/' + enc(s.id), { method: 'PUT', body: payload });
      cfgState.dirtyLaunch = false;
      toast('起動設定を保存しました', 'ok');
      if (andRestart && s.managed) {
        await api('/api/servers/' + enc(s.id) + '/restart', { method: 'POST' });
        toast('サーバーを再起動しています', 'ok');
      }
      await refresh(true);
    } catch (e) {
      errEl.textContent = e.message;
      errEl.hidden = false;
    }
  }

  async function saveConfigJson(andRestart) {
    const s = sel();
    if (!s) return;
    const errEl = $('cfg-json-error');
    errEl.hidden = true;
    let body;
    if (cfgState.mode === 'raw') {
      body = { rawJson: $('cfg-json-raw').value };
    } else {
      body = {
        fields: {
          ServerName: $('cj-name').value,
          MOTD: $('cj-motd').value,
          Password: $('cj-password').value,
          MaxPlayers: parseInt($('cj-max-players').value, 10) || 20,
          MaxViewRadius: parseInt($('cj-view-radius').value, 10) || 16,
          World: $('cj-world').value.trim() || 'default',
          GameMode: $('cj-gamemode').value.trim() || 'Adventure',
          HardcoreMode: $('cj-hardcore').value.trim() || 'None',
          RequireJoinPermission: $('cj-req-perm').checked,
          DisplayTmpTagsInStrings: $('cj-tmp-tags').checked,
          FallbackEnabled: $('cj-fb-enabled').checked,
          FallbackHost: $('cj-fb-host').value.trim() || '127.0.0.1',
          FallbackPort: parseInt($('cj-fb-port').value, 10) || 5520
        }
      };
    }
    try {
      const r = await api('/api/servers/' + enc(s.id) + '/config', { method: 'PUT', body });
      populateConfigJsonUI(r);
      toast('config.json を保存しました' + (r.restartRequired && !andRestart ? ' (次回起動時に反映)' : ''), 'ok');
      if (andRestart && s.managed) {
        await api('/api/servers/' + enc(s.id) + '/restart', { method: 'POST' });
        toast('サーバーを再起動しています', 'ok');
      }
      await refresh(true);
    } catch (e) {
      errEl.textContent = e.message;
      errEl.hidden = false;
    }
  }

  // ------------------------------------------------------------------ selection / navigation / tabs
  function openServerTab(id, activate) {
    if (!servers.some((s) => s.id === id)) return;
    if (!Array.isArray(openTabs)) openTabs = [];
    if (!openTabs.includes(id)) {
      openTabs.push(id);
      saveOpenTabs();
    }
    if (activate) {
      selectedId = id;
      localStorage.setItem('hsm.sel', id);
    }
  }

  function closeServerTab(id) {
    if (!Array.isArray(openTabs) || openTabs.length <= 1) return;
    const idx = openTabs.indexOf(id);
    if (idx < 0) return;
    openTabs.splice(idx, 1);
    saveOpenTabs();
    if (selectedId === id) {
      selectedId = openTabs[Math.min(idx, openTabs.length - 1)] || openTabs[0];
      localStorage.setItem('hsm.sel', selectedId);
    }
    lastSig = '';
    render();
    if (mode === 'panel') {
      if (layoutMode === 'multi') connectMulti(true);
      else connectConsole();
    }
  }

  function setLayout(nextLayout, resizeWin) {
    layoutMode = nextLayout === 'multi' ? 'multi' : 'tabs';
    localStorage.setItem('hsm.layout', layoutMode);
    document.body.dataset.layout = layoutMode;
    hideTabPicker();
    if (resizeWin !== false && mode === 'panel') fitWindow('panel');
    lastSig = '';
    render();
    if (mode === 'panel') {
      if (layoutMode === 'multi') {
        closeES();
        connectMulti(true);
      } else {
        closeMultiES();
        multiState.idsKey = '';
        connectConsole();
      }
    }
  }

  function selectServer(id, openDetail) {
    const changed = selectedId !== id;
    openServerTab(id, true);
    if (openDetail) document.body.dataset.view = 'detail';
    if (changed) {
      cfgState.loadedForId = null;
      cfgState.dirtyLaunch = false;
      cfgState.dirtyJson = false;
    }
    if (tab === 'build') {
      tab = 'live';
      for (const b of $('tabs').querySelectorAll('.tab')) b.classList.toggle('is-active', b.dataset.tab === 'live');
    }
    lastSig = '';
    render();
    if (layoutMode === 'tabs') connectConsole();
    refresh(true);
  }

  function setTab(t) {
    tab = t;
    for (const b of $('tabs').querySelectorAll('.tab')) b.classList.toggle('is-active', b.dataset.tab === t);
    con.history = t === 'history';
    renderCmdbar();
    connectConsole();
  }

  function fitWindow(m) {
    if (!IS_APP) return;
    const w = m === 'compact' ? 560 : (layoutMode === 'multi' ? 1280 : 1180);
    const h = m === 'compact' ? 140 : (layoutMode === 'multi' ? 760 : 740);
    try {
      window.resizeTo(w + (window.outerWidth - window.innerWidth), h + (window.outerHeight - window.innerHeight));
    } catch (e) { /* ignored */ }
    setTimeout(() => {
      if (Math.abs(window.innerWidth - w) > 8 || Math.abs(window.innerHeight - h) > 8) {
        api('/api/window/resize', { method: 'POST', body: { w, h } }).catch(() => {});
      }
    }, 450);
  }

  function setMode(m, fit) {
    mode = m;
    document.body.dataset.mode = m;
    hideTabPicker();
    if (fit !== false) fitWindow(m);
    if (m === 'panel') {
      if (!document.body.dataset.view) document.body.dataset.view = 'list';
      lastSig = '';
      render();
      if (layoutMode === 'multi') {
        closeES();
        connectMulti(true);
      } else {
        closeMultiES();
        connectConsole();
      }
    } else {
      closeAllStreams();
      multiState.idsKey = '';
    }
    refresh(true);
  }

  function hideTabPicker() {
    $('tab-picker').hidden = true;
  }

  function toggleTabPicker(anchorBtn) {
    const picker = $('tab-picker');
    if (!picker.hidden) {
      picker.hidden = true;
      return;
    }
    const closed = servers.filter((s) => !(openTabs || []).includes(s.id));
    if (!closed.length) {
      toast('すべてのサーバーが既に開いています');
      return;
    }
    picker.innerHTML = closed.map((s) =>
      '<button class="tab-picker-item" type="button" data-pick="' + esc(s.id) + '">' +
      '<span class="dot s-' + stateOf(s) + '"></span><span>' + esc(s.name) + '</span>' +
      '<span class="tp-port">:' + s.port + '</span></button>'
    ).join('');
    const r = anchorBtn.getBoundingClientRect();
    picker.style.left = Math.max(8, Math.min(window.innerWidth - 220, r.left)) + 'px';
    picker.style.top = (r.bottom + 6) + 'px';
    picker.hidden = false;
  }

  // ------------------------------------------------------------------ events: dock
  $('pill-row').addEventListener('click', (ev) => {
    if (ev.target.closest('#pill-add')) {
      setMode('panel');
      openModal(null);
      return;
    }
    const p = ev.target.closest('.pill[data-id]');
    if (!p) return;
    openServerTab(p.dataset.id, true);
    document.body.dataset.view = 'detail';
    tab = 'live';
    for (const b of $('tabs').querySelectorAll('.tab')) b.classList.toggle('is-active', b.dataset.tab === 'live');
    layoutMode = 'tabs';
    localStorage.setItem('hsm.layout', 'tabs');
    setMode('panel');
  });
  $('btn-expand').addEventListener('click', () => { document.body.dataset.view = 'list'; setMode('panel'); });
  $('btn-expand-multi').addEventListener('click', () => {
    layoutMode = 'multi';
    localStorage.setItem('hsm.layout', 'multi');
    document.body.dataset.view = 'detail';
    setMode('panel');
  });
  $('act-mini').addEventListener('click', () => setMode('compact'));
  $('act-mini-multi').addEventListener('click', () => setMode('compact'));
  $('btn-back-multi').addEventListener('click', () => { document.body.dataset.view = 'list'; });

  // ------------------------------------------------------------------ events: server tabbar & layout
  $('server-tabs').addEventListener('click', (ev) => {
    const addBtn = ev.target.closest('#btn-tab-add');
    if (addBtn) {
      ev.stopPropagation();
      toggleTabPicker(addBtn);
      return;
    }
    const closeBtn = ev.target.closest('.stab-close[data-close]');
    if (closeBtn) {
      ev.stopPropagation();
      closeServerTab(closeBtn.dataset.close);
      return;
    }
    const st = ev.target.closest('.stab[data-id]');
    if (!st) return;
    const id = st.dataset.id;
    if (layoutMode === 'multi') {
      const pane = multiState.panes.get(id);
      if (pane) {
        pane.el.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
        pane.el.classList.add('is-flash');
        setTimeout(() => pane.el.classList.remove('is-flash'), 650);
      }
      return;
    }
    selectServer(id, true);
  });

  $('tab-picker').addEventListener('click', (ev) => {
    const btn = ev.target.closest('[data-pick]');
    if (!btn) return;
    const id = btn.dataset.pick;
    hideTabPicker();
    openServerTab(id, layoutMode === 'tabs');
    lastSig = '';
    render();
    if (layoutMode === 'multi') connectMulti(true);
    else connectConsole();
  });

  document.addEventListener('click', (ev) => {
    if (!$('tab-picker').hidden && !ev.target.closest('#tab-picker') && !ev.target.closest('#btn-tab-add')) {
      hideTabPicker();
    }
  });

  $('layout-seg').addEventListener('click', (ev) => {
    const b = ev.target.closest('.seg-btn[data-layout]');
    if (!b || b.dataset.layout === layoutMode) return;
    setLayout(b.dataset.layout);
  });

  $('multi-cols').addEventListener('change', (ev) => {
    multiCols = ['auto', '2', '3'].includes(ev.target.value) ? ev.target.value : 'auto';
    localStorage.setItem('hsm.multiCols', multiCols);
    $('multi-grid').dataset.cols = multiCols;
  });

  $('btn-multi-running').addEventListener('click', () => {
    let target = servers.filter((s) => isRunning(s) && s.provisioned).map((s) => s.id);
    if (!target.length) {
      target = servers.filter((s) => s.provisioned).map((s) => s.id);
    }
    if (!target.length && servers.length) {
      target = servers.map((s) => s.id);
    }
    if (!target.length) return;
    openTabs = target;
    saveOpenTabs();
    lastSig = '';
    render();
    connectMulti(true);
    toast(target.length + ' 台を同時表示に切り替えました', 'ok');
  });

  const startAll = () => act(() => api('/api/start-all', { method: 'POST' }), '全起動を要求しました');
  const stopAll = () => {
    if (!servers.some((s) => s.managed)) { toast('管理画面から起動したサーバーはありません'); return; }
    if (confirm('管理画面から起動中のサーバーをすべて停止します。よろしいですか？')) {
      act(() => api('/api/stop-all', { method: 'POST' }), '全停止を要求しました');
    }
  };
  const restartAll = async (opts = {}) => {
    const pendingOnly = !!opts.pendingOnly;
    const staggerSeconds = opts.staggerSeconds || 0;
    const targets = servers.filter((s) => s.managed && (!pendingOnly || (s.pending && s.pending.length)));
    if (!targets.length) {
      toast(pendingOnly ? '更新待ちの稼働中サーバーはありません' : '管理画面から起動中のサーバーはありません');
      return;
    }
    const label = pendingOnly ? '更新待ちの稼働中サーバー (' + targets.length + '台)' : '管理画面から起動中のサーバー (' + targets.length + '台)';
    if (!confirm(label + ' を再起動します。よろしいですか？')) return;
    const r = await act(() => api('/api/restart-all', { method: 'POST', body: { staggerSeconds, pendingOnly } }));
    if (r && r.restartResult) {
      toast(r.restartResult.count + ' 台の再起動を要求しました' + (staggerSeconds > 0 ? ' (' + staggerSeconds + '秒間隔)' : ''), 'ok');
    }
  };
  $('btn-start-all').addEventListener('click', startAll);
  $('btn-start-all-2').addEventListener('click', startAll);
  $('btn-stop-all').addEventListener('click', stopAll);
  $('btn-stop-all-2').addEventListener('click', stopAll);
  $('btn-restart-all').addEventListener('click', () => restartAll());

  function applyPinUi() {
    const b = $('btn-pin');
    b.setAttribute('aria-pressed', String(pinned));
  }
  $('btn-pin').addEventListener('click', async () => {
    pinned = !pinned;
    localStorage.setItem('hsm.pin', pinned ? '1' : '0');
    applyPinUi();
    if (!IS_APP) { toast('最前面固定はアプリウィンドウでのみ有効です'); return; }
    try { await api('/api/window/topmost', { method: 'POST', body: { on: pinned } }); } catch (e) { toast(e.message, 'err'); }
  });

  // ------------------------------------------------------------------ events: sidebar
  $('cat-pills').addEventListener('click', (ev) => {
    const b = ev.target.closest('.cat-pill');
    if (!b) return;
    filterCat = b.dataset.cat;
    render();
  });

  $('server-list').addEventListener('click', async (ev) => {
    const card = ev.target.closest('.card');
    if (!card) return;
    const id = card.dataset.id;
    const btn = ev.target.closest('button[data-act]');
    if (!btn) {
      if (layoutMode === 'multi') {
        if ((openTabs || []).includes(id)) {
          const pane = multiState.panes.get(id);
          if (pane) {
            pane.el.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
            pane.el.classList.add('is-flash');
            setTimeout(() => pane.el.classList.remove('is-flash'), 650);
          }
          document.body.dataset.view = 'detail';
        } else {
          openServerTab(id, false);
          document.body.dataset.view = 'detail';
          lastSig = '';
          render();
          connectMulti(true);
        }
        return;
      }
      selectServer(id, true);
      return;
    }
    ev.stopPropagation();
    const a = btn.dataset.act;
    if (a === 'toggle-multi') {
      if ((openTabs || []).includes(id)) {
        if (openTabs.length <= 1) {
          toast('少なくとも 1 サーバーは必要です');
          return;
        }
        closeServerTab(id);
      } else {
        openServerTab(id, false);
        lastSig = '';
        render();
        connectMulti(true);
      }
      return;
    }
    if (a === 'logs') { selectServer(id, true); return; }
    if (id !== selectedId && layoutMode === 'tabs') selectServer(id, true);
    await serverAction(id, a);
  });

  async function serverAction(id, a) {
    if (a === 'start') await act(() => api('/api/servers/' + enc(id) + '/start', { method: 'POST' }), '起動を開始しました');
    else if (a === 'stop') await act(() => api('/api/servers/' + enc(id) + '/stop', { method: 'POST' }), '停止を要求しました');
    else if (a === 'restart') await act(() => api('/api/servers/' + enc(id) + '/restart', { method: 'POST' }), '再起動を要求しました');
    else if (a === 'cancel-auto-restart') await act(() => api('/api/servers/' + enc(id) + '/cancel-auto-restart', { method: 'POST' }), '自動再起動を中止しました');
    else if (a === 'auth-dismiss') await act(() => api('/api/servers/' + enc(id) + '/auth-dismiss', { method: 'POST' }), '認証表示を閉じました');
    else if (a === 'provision') {
      const r = await act(() => api('/api/servers/' + enc(id) + '/provision', { method: 'POST' }));
      if (r) toast('セットアップ完了: ' + r.actions.length + ' 件' + (r.warnings.length ? ' (警告 ' + r.warnings.length + ' 件)' : ''), r.warnings.length ? '' : 'ok');
    }
  }

  $('btn-back').addEventListener('click', () => { document.body.dataset.view = 'list'; });
  $('btn-add').addEventListener('click', () => openModal(null));
  $('btn-build').addEventListener('click', async () => {
    const r = await act(() => api('/api/build', { method: 'POST' }), 'ビルドを開始しました');
    if (r) {
      document.body.dataset.view = 'detail';
      setTab('build');
    }
  });

  // ------------------------------------------------------------------ events: header, banners, tabs
  $('act-start').addEventListener('click', () => { const s = sel(); if (s) serverAction(s.id, s.provisioned ? 'start' : 'provision'); });
  $('act-stop').addEventListener('click', () => { const s = sel(); if (s) serverAction(s.id, 'stop'); });
  $('act-restart').addEventListener('click', () => { const s = sel(); if (s) serverAction(s.id, 'restart'); });
  $('act-folder').addEventListener('click', () => { const s = sel(); if (s) act(() => api('/api/servers/' + enc(s.id) + '/open-folder', { method: 'POST' })); });
  $('act-edit').addEventListener('click', () => { const s = sel(); if (s) openModal(s.id); });

  $('autorestart-now').addEventListener('click', () => { const s = sel(); if (s) serverAction(s.id, 'start'); });
  $('autorestart-cancel').addEventListener('click', () => { const s = sel(); if (s) serverAction(s.id, 'cancel-auto-restart'); });
  $('schedule-banner-open').addEventListener('click', () => openScheduleModal());
  $('schedule-banner-cancel').addEventListener('click', async () => {
    const id = $('schedule-banner').dataset.schedId;
    if (id) {
      await act(() => api('/api/schedules/' + enc(id) + '/cancel', { method: 'POST' }), '今回の定期再起動をスキップしました');
    }
  });

  $('tabs').addEventListener('click', (ev) => {
    const b = ev.target.closest('.tab');
    if (b) setTab(b.dataset.tab);
  });

  $('auth-open').addEventListener('click', () => {
    const s = sel();
    if (s && s.authUrl) openExternal(s.authUrl);
  });
  $('auth-login').addEventListener('click', () => sendCommand('/auth login device'));
  $('auth-dismiss').addEventListener('click', () => {
    const s = sel();
    if (s) serverAction(s.id, 'auth-dismiss');
  });

  function openExternal(url) {
    api('/api/open-url', { method: 'POST', body: { url } }).catch(() => window.open(url, '_blank', 'noopener'));
  }
  consoleEl.addEventListener('click', (ev) => {
    const es = ev.target.closest('[data-es-act]');
    if (es) {
      const s = sel();
      if (s) serverAction(s.id, es.dataset.esAct);
      return;
    }
    const a = ev.target.closest('a.lnk');
    if (a) { ev.preventDefault(); openExternal(a.dataset.url); }
  });

  // ------------------------------------------------------------------ events: config view
  $('cfg-java-pick').addEventListener('change', (ev) => {
    if (ev.target.value) {
      $('cfg-java-path').value = ev.target.value;
      cfgState.dirtyLaunch = true;
      scheduleCommandPreview();
    }
  });
  $('cfg-java-reset').addEventListener('click', () => {
    $('cfg-java-path').value = '';
    $('cfg-java-pick').value = '';
    cfgState.dirtyLaunch = true;
    scheduleCommandPreview();
  });
  for (const id of ['cfg-java-path', 'cfg-min-ram', 'cfg-max-ram', 'cfg-jvm-args', 'cfg-server-args', 'cfg-auto-delay', 'cfg-auto-retries']) {
    $(id).addEventListener('input', () => {
      cfgState.dirtyLaunch = true;
      scheduleCommandPreview();
    });
  }
  $('cfg-allow-op').addEventListener('change', () => {
    cfgState.dirtyLaunch = true;
    scheduleCommandPreview();
  });
  $('cfg-auto-restart').addEventListener('change', () => {
    cfgState.dirtyLaunch = true;
    syncAutoRestartInputs();
  });
  $('cfg-launch-reload').addEventListener('click', () => {
    const s = sel();
    if (s) loadLaunchForm(s);
  });
  $('cfg-launch-save').addEventListener('click', () => saveLaunchSettings(false));
  $('cfg-launch-save-restart').addEventListener('click', () => saveLaunchSettings(true));

  $('cfg-mode-seg').addEventListener('click', (ev) => {
    const b = ev.target.closest('[data-cfg-mode]');
    if (!b) return;
    setConfigEditorMode(b.dataset.cfgMode);
  });
  $('cj-fb-enabled').addEventListener('change', () => {
    cfgState.dirtyJson = true;
    syncFallbackInputs();
  });
  for (const id of ['cj-name', 'cj-motd', 'cj-password', 'cj-max-players', 'cj-view-radius', 'cj-world', 'cj-gamemode', 'cj-hardcore', 'cj-fb-host', 'cj-fb-port', 'cfg-json-raw']) {
    $(id).addEventListener('input', () => { cfgState.dirtyJson = true; });
  }
  for (const id of ['cj-req-perm', 'cj-tmp-tags']) {
    $(id).addEventListener('change', () => { cfgState.dirtyJson = true; });
  }
  $('cfg-json-reload').addEventListener('click', () => {
    cfgState.dirtyJson = false;
    loadServerConfigTab(true);
  });
  $('cfg-json-format').addEventListener('click', () => {
    const errEl = $('cfg-json-error');
    errEl.hidden = true;
    try {
      const parsed = JSON.parse($('cfg-json-raw').value);
      $('cfg-json-raw').value = JSON.stringify(parsed, null, 2) + '\n';
    } catch (e) {
      errEl.textContent = 'JSON 構文エラー: ' + e.message;
      errEl.hidden = false;
    }
  });
  $('cfg-json-save').addEventListener('click', () => saveConfigJson(false));
  $('cfg-json-save-restart').addEventListener('click', () => saveConfigJson(true));

  // ------------------------------------------------------------------ events: console toolbar
  $('lv-seg').addEventListener('click', (ev) => {
    const b = ev.target.closest('.seg-btn');
    if (!b) return;
    con.level = b.dataset.lv;
    for (const x of $('lv-seg').children) x.classList.toggle('is-active', x === b);
    if (layoutMode === 'multi') repaintAllPanes();
    else repaint();
  });
  $('log-search').addEventListener('input', (ev) => {
    con.search = ev.target.value.trim().toLowerCase();
    if (layoutMode === 'multi') repaintAllPanes();
    else repaint();
  });
  $('btn-autoscroll').addEventListener('click', () => {
    con.auto = !con.auto;
    setAutoUi();
    if (layoutMode === 'multi') {
      for (const p of multiState.panes.values()) {
        p.auto = con.auto;
        if (con.auto) p.consoleEl.scrollTop = p.consoleEl.scrollHeight;
      }
    } else if (con.auto) {
      scrollEnd();
    }
  });
  consoleEl.addEventListener('wheel', (ev) => { if (ev.deltaY < 0 && con.auto) { con.auto = false; setAutoUi(); } }, { passive: true });
  consoleEl.addEventListener('scroll', () => { if (!con.auto && atBottom()) { con.auto = true; setAutoUi(); } });
  $('btn-clear').addEventListener('click', () => {
    if (layoutMode === 'multi') {
      for (const p of multiState.panes.values()) {
        p.entries = [];
        p.pending = [];
        p.consoleEl.innerHTML = '<div class="empty-note">クリアしました</div>';
      }
      return;
    }
    con.entries = [];
    con.pending = [];
    consoleEl.textContent = '';
    emptyNote('クリアしました');
  });
  $('btn-copy').addEventListener('click', async () => {
    let text;
    if (layoutMode === 'multi') {
      const chunks = [];
      for (const id of (openTabs || [])) {
        const p = multiState.panes.get(id);
        const s = servers.find((x) => x.id === id);
        if (!p || !s) continue;
        const lines = p.entries.filter(passes).map((e) => e.text);
        chunks.push('=== ' + s.name + ' (:' + s.port + ') ===\n' + lines.join('\n'));
      }
      text = chunks.join('\n\n');
    } else {
      text = con.entries.filter(passes).map((e) => e.text).join('\n');
    }
    try {
      await navigator.clipboard.writeText(text);
      toast('表示中のログをコピーしました', 'ok');
    } catch (e) {
      const ta = document.createElement('textarea');
      ta.value = text;
      document.body.appendChild(ta);
      ta.select();
      document.execCommand('copy');
      ta.remove();
      toast('表示中のログをコピーしました', 'ok');
    }
  });
  $('file-select').addEventListener('change', (ev) => loadFile(ev.target.value));
  $('btn-files-refresh').addEventListener('click', loadFiles);

  // ------------------------------------------------------------------ commands
  const hist = JSON.parse(localStorage.getItem('hsm.hist') || '[]');
  let histPos = hist.length;

  async function sendCommandTo(targetId, cmd) {
    if (!targetId) return;
    try {
      await api('/api/servers/' + enc(targetId) + '/command', { method: 'POST', body: { command: cmd } });
      if (hist[hist.length - 1] !== cmd) hist.push(cmd);
      if (hist.length > 60) hist.shift();
      localStorage.setItem('hsm.hist', JSON.stringify(hist));
      histPos = hist.length;
      refresh(true);
    } catch (e) {
      toast(e.message, 'err');
    }
  }

  async function sendCommand(cmd) {
    const s = sel();
    if (!s) return;
    await sendCommandTo(s.id, cmd);
  }

  $('cmd-chips').addEventListener('click', (ev) => {
    const b = ev.target.closest('button[data-cmd]');
    if (!b) return;
    if (b.dataset.cmd === '/stop' && !confirm('このサーバーを停止します。よろしいですか？')) return;
    sendCommand(b.dataset.cmd);
  });
  $('cmd-send').addEventListener('click', () => {
    const v = $('cmd-input').value.trim();
    if (v) { sendCommand(v); $('cmd-input').value = ''; }
  });
  $('cmd-input').addEventListener('keydown', (ev) => {
    if (ev.key === 'Enter') {
      ev.preventDefault();
      $('cmd-send').click();
    } else if (ev.key === 'ArrowUp') {
      ev.preventDefault();
      if (histPos > 0) { histPos--; ev.target.value = hist[histPos] || ''; }
    } else if (ev.key === 'ArrowDown') {
      ev.preventDefault();
      if (histPos < hist.length - 1) { histPos++; ev.target.value = hist[histPos]; } else { histPos = hist.length; ev.target.value = ''; }
    }
  });

  // ------------------------------------------------------------------ add / edit modal
  const CUSTOM = '__custom';

  function fillCategories(selected) {
    const cats = [];
    for (const s of servers) if (s.category && !cats.includes(s.category)) cats.push(s.category);
    if (!cats.length) cats.push('Default', 'SubWorld');
    const el = $('f-cat');
    el.innerHTML = cats.map((c) => '<option value="' + esc(c) + '">' + esc(c) + '</option>').join('') + '<option value="' + CUSTOM + '">カスタム…</option>';
    el.value = cats.includes(selected) ? selected : cats[0];
    $('f-cat-custom-wrap').hidden = true;
  }

  function ensureProfileOption(profile) {
    const el = $('f-profile');
    if (!profile) return;
    const exists = Array.from(el.options).some((o) => o.value === profile);
    if (!exists) {
      const opt = document.createElement('option');
      opt.value = profile;
      opt.textContent = profile;
      opt.dataset.dyn = '1';
      el.appendChild(opt);
    }
  }

  function defaultRam(profile) { return (profile === 'default' || profile === 'lobby') ? 4096 : 3072; }

  function setAccentInputs(hex) {
    const clean = /^#[0-9A-Fa-f]{6}$/.test(hex || '') ? hex : '#38BDF8';
    $('f-accent').value = clean;
    $('f-accent-text').value = clean.toUpperCase();
  }

  function openModal(id) {
    modalEditId = id;
    if (!javaRuntimes.length) loadJavaRuntimes();
    const s = id ? servers.find((x) => x.id === id) : null;
    for (const opt of Array.from($('f-profile').querySelectorAll('option[data-dyn="1"]'))) opt.remove();
    $('modal-title').textContent = s ? 'サーバー編集 - ' + s.name : 'サーバー追加';
    fillCategories(s ? s.category : (servers[0] ? servers[0].category : 'Default'));
    $('f-name').value = s ? s.name : '';
    const profileVal = s ? s.profile : 'custom';
    ensureProfileOption(profileVal);
    $('f-profile').value = profileVal;
    setAccentInputs(s ? s.accent : accentFor($('f-cat').value, profileVal));
    const locked = !!(s && isRunning(s));
    $('f-folder').value = s ? s.folder : '';
    $('f-folder').placeholder = '空欄で自動';
    $('f-folder').disabled = locked;
    $('f-folder').title = locked ? '稼働中は変更できません' : '';
    $('f-port').value = s ? s.port : nextPort;
    $('f-port').disabled = locked;
    $('f-port').title = locked ? '稼働中は変更できません' : '';
    $('f-min').value = s ? s.minRamMb : defaultRam(profileVal);
    $('f-max').value = s ? s.maxRamMb : defaultRam(profileVal);
    $('f-prov-wrap').hidden = !!s;
    $('f-prov').checked = true;

    $('f-java-path').value = s ? (s.javaPath || '') : '';
    $('f-jvm-args').value = s ? (s.jvmArgs || '') : '';
    $('f-server-args').value = s ? (s.serverArgs || '') : '';
    $('f-allow-op').checked = s ? (s.allowOp !== false) : true;
    $('f-auto-restart').checked = s ? !!s.autoRestart : false;
    $('f-auto-delay').value = s ? (s.autoRestartDelaySec || 5) : 5;
    $('f-auto-retries').value = s ? (s.autoRestartMaxRetries ?? 3) : 3;
    $('f-adv-details').open = !!(s && (s.javaPath || s.jvmArgs || s.serverArgs || s.autoRestart || s.allowOp === false));

    $('f-delete').hidden = !s;
    $('f-open-cfg').hidden = !s;
    setLabel($('f-delete'), '削除');
    $('f-delete').classList.remove('is-armed');
    $('modal-error').hidden = true;
    $('modal').hidden = false;
    $('f-name').focus();
  }

  function closeModal() {
    $('modal').hidden = true;
    modalEditId = null;
  }

  $('f-accent').addEventListener('input', (ev) => {
    $('f-accent-text').value = ev.target.value.toUpperCase();
  });
  $('f-accent-text').addEventListener('input', (ev) => {
    if (/^#[0-9A-Fa-f]{6}$/.test(ev.target.value.trim())) {
      $('f-accent').value = ev.target.value.trim();
    }
  });

  $('f-cat').addEventListener('change', () => {
    const v = $('f-cat').value;
    $('f-cat-custom-wrap').hidden = v !== CUSTOM;
    if (!modalEditId) {
      const same = servers.find((s) => s.category === v);
      const p = same ? same.profile : (v.toLowerCase() === 'lobby' ? 'lobby' : 'custom');
      ensureProfileOption(p);
      $('f-profile').value = p;
      $('f-min').value = defaultRam(p);
      $('f-max').value = defaultRam(p);
      setAccentInputs(accentFor(v === CUSTOM ? 'custom' : v, p));
    }
  });
  $('f-open-cfg').addEventListener('click', () => {
    const id = modalEditId;
    closeModal();
    if (id) {
      openServerTab(id, true);
      document.body.dataset.view = 'detail';
      layoutMode = 'tabs';
      localStorage.setItem('hsm.layout', 'tabs');
      setTab('config');
    }
  });
  $('f-cancel').addEventListener('click', closeModal);
  $('modal').addEventListener('mousedown', (ev) => { if (ev.target === $('modal')) closeModal(); });
  document.addEventListener('keydown', (ev) => { if (ev.key === 'Escape' && !$('modal').hidden) closeModal(); });

  $('f-delete').addEventListener('click', async () => {
    const b = $('f-delete');
    if (!b.classList.contains('is-armed')) {
      b.classList.add('is-armed');
      setLabel(b, '設定のみ削除する (本当に削除)');
      clearTimeout(deleteArmTimer);
      deleteArmTimer = setTimeout(() => { b.classList.remove('is-armed'); setLabel(b, '削除'); }, 4000);
      return;
    }
    try {
      await api('/api/servers/' + enc(modalEditId), { method: 'DELETE' });
      toast('設定を削除しました (フォルダ・ワールドは残ります)', 'ok');
      closeModal();
      await refresh(true);
      connectConsole();
    } catch (e) {
      showModalError(e.message);
    }
  });

  function showModalError(msg) {
    const el = $('modal-error');
    el.textContent = msg;
    el.hidden = false;
  }

  function accentFor(category, profile) {
    const same = servers.find((s) => s.category === category);
    if (same) return same.accent;
    if (profile === 'default' || profile === 'lobby') return '#38BDF8';
    if (profile === 'survival') return '#22C55E';
    if (profile === 'arena') return '#F59E0B';
    const customCats = new Set(servers.filter((s) => s.profile === 'custom').map((s) => s.category));
    return PALETTE[customCats.size % PALETTE.length];
  }

  $('modal-form').addEventListener('submit', async (ev) => {
    ev.preventDefault();
    let category = $('f-cat').value;
    if (category === CUSTOM) category = $('f-cat-custom').value.trim();
    if (!category) { showModalError('カテゴリ名を入力してください'); return; }
    const profile = $('f-profile').value;
    const accentRaw = $('f-accent-text').value.trim();
    const accent = /^#[0-9A-Fa-f]{6}$/.test(accentRaw) ? accentRaw.toUpperCase() : accentFor(category, profile);
    const body = {
      name: $('f-name').value.trim(),
      category,
      profile,
      port: parseInt($('f-port').value, 10),
      minRamMb: parseInt($('f-min').value, 10),
      maxRamMb: parseInt($('f-max').value, 10),
      accent,
      javaPath: $('f-java-path').value.trim(),
      jvmArgs: $('f-jvm-args').value.trim(),
      serverArgs: $('f-server-args').value.trim(),
      allowOp: $('f-allow-op').checked,
      autoRestart: $('f-auto-restart').checked,
      autoRestartDelaySec: Math.max(1, Math.min(300, parseInt($('f-auto-delay').value, 10) || 5)),
      autoRestartMaxRetries: Math.max(0, Math.min(20, parseInt($('f-auto-retries').value, 10) ?? 3))
    };
    const folder = $('f-folder').value.trim();
    if (folder) body.folder = folder;
    if (modalEditId) {
      const orig = servers.find((x) => x.id === modalEditId);
      if (orig && isRunning(orig)) {
        delete body.folder;
        delete body.port;
      }
    }
    try {
      if (modalEditId) {
        await api('/api/servers/' + enc(modalEditId), { method: 'PUT', body });
        cfgState.loadedForId = null;
        toast('保存しました', 'ok');
      } else {
        body.provision = $('f-prov').checked;
        const r = await api('/api/servers', { method: 'POST', body });
        selectedId = r.server.id;
        localStorage.setItem('hsm.sel', selectedId);
        if (!Array.isArray(openTabs)) openTabs = [];
        if (!openTabs.includes(selectedId)) {
          openTabs.push(selectedId);
          saveOpenTabs();
        }
        toast('サーバーを追加しました' + (r.provision ? ' (セットアップ済み)' : ''), 'ok');
      }
      closeModal();
      await refresh(true);
      connectConsole();
    } catch (e) {
      showModalError(e.message);
    }
  });

  // ------------------------------------------------------------------ schedules & bulk restart modal
  function openScheduleModal() {
    $('sched-form').hidden = true;
    $('sched-error').hidden = true;
    renderScheduleModalList();
    $('schedule-modal').hidden = false;
  }

  function closeScheduleModal() {
    $('schedule-modal').hidden = true;
    schedEditId = null;
  }

  function renderScheduleModalList() {
    const listEl = $('sched-list');
    if (!schedules.length) {
      listEl.innerHTML = '<div class="empty-note" style="padding:12px;">スケジュールは未登録です。「スケジュール追加」から毎日定時または一定間隔の自動再起動を作成できます。</div>';
      return;
    }
    const now = Date.now();
    let h = '';
    for (const sc of schedules) {
      const kindTxt = sc.kind === 'interval' ? fmtIntervalMin(sc.intervalMinutes) : ('毎日 ' + sc.time);
      let targetTxt = '稼働中の全サーバー';
      if (sc.targetMode === 'selected') {
        const names = (sc.serverIds || []).map((id) => {
          const sv = servers.find((x) => x.id === id);
          return sv ? sv.name : id;
        });
        targetTxt = names.length ? names.join(', ') : '未選択';
      }
      const nextTxt = (sc.enabled && sc.nextRunAtMs > 0)
        ? (fmtClock(sc.nextRunAtMs) + ' (あと ' + fmtUptime(Math.max(0, Math.floor((sc.nextRunAtMs - now) / 1000))) + ')')
        : '無効';
      const warnTxt = sc.warnSeconds > 0 ? (sc.warnSeconds + '秒前通知') : '通知なし';
      const staggerTxt = sc.staggerSeconds > 0 ? (sc.staggerSeconds + '秒順次') : '同時';

      h += '<div class="sched-item' + (sc.warningActive ? ' is-countdown' : '') + '" data-sched-id="' + esc(sc.id) + '">' +
        '<div class="sched-item-top">' +
          '<input type="checkbox" data-s-act="toggle" ' + (sc.enabled ? 'checked' : '') + ' aria-label="有効化">' +
          '<span class="sched-item-name">' + esc(sc.name) + '</span>' +
          '<span class="badge ' + (sc.warningActive ? 'b-PENDING' : (sc.enabled ? 'b-ONLINE' : '')) + '">' +
            (sc.warningActive ? 'カウントダウン中' : (sc.enabled ? '有効' : '停止中')) +
          '</span>' +
          '<div class="sched-item-actions">' +
            (sc.warningActive ? '<button class="btn btn-sm btn-warn" type="button" data-s-act="cancel">スキップ</button>' : '') +
            '<button class="btn btn-sm" type="button" data-s-act="run">' + ic('play') + '<span>今すぐ実行</span></button>' +
            '<button class="btn btn-sm" type="button" data-s-act="edit">' + ic('gear') + '<span>編集</span></button>' +
            '<button class="btn btn-sm btn-danger" type="button" data-s-act="delete">' + ic('trash') + '</button>' +
          '</div>' +
        '</div>' +
        '<div class="sched-item-meta">' +
          '<span>周期: <b class="mono">' + esc(kindTxt) + '</b></span>' +
          '<span>対象: <b>' + esc(targetTxt) + '</b></span>' +
          '<span>' + esc(warnTxt) + ' / ' + esc(staggerTxt) + '</span>' +
          '<span>次回: <b class="mono" data-sched-next="' + esc(sc.id) + '">' + esc(nextTxt) + '</b></span>' +
          (sc.lastStatus ? '<span>結果: ' + esc(sc.lastStatus) + '</span>' : '') +
        '</div>' +
      '</div>';
    }
    listEl.innerHTML = h;
  }

  function syncScheduleFormFields() {
    const isInterval = $('sf-kind').value === 'interval';
    $('sf-time-wrap').hidden = isInterval;
    $('sf-interval-wrap').hidden = !isInterval;
    $('sf-servers-wrap').hidden = $('sf-target-mode').value !== 'selected';
  }

  function openScheduleEditor(sc) {
    schedEditId = sc ? sc.id : null;
    $('sched-form-title').textContent = sc ? ('スケジュール編集 - ' + sc.name) : '新しいスケジュール';
    $('sf-name').value = sc ? sc.name : '深夜定期再起動';
    $('sf-kind').value = sc ? sc.kind : 'daily';
    $('sf-time').value = sc ? sc.time : '04:00';
    $('sf-interval').value = sc ? sc.intervalMinutes : 360;
    $('sf-target-mode').value = sc ? sc.targetMode : 'all-running';
    $('sf-only-running').checked = sc ? sc.onlyIfRunning !== false : true;
    $('sf-warn-sec').value = sc ? sc.warnSeconds : 60;
    $('sf-stagger').value = sc ? sc.staggerSeconds : 0;
    $('sf-warn-cmd').value = sc ? sc.warnCommand : '/say サーバーは {sec} 秒後に定期再起動します';
    $('sf-enabled').checked = sc ? !!sc.enabled : true;

    const picked = new Set(sc && Array.isArray(sc.serverIds) ? sc.serverIds : []);
    $('sf-servers-list').innerHTML = servers.map((sv) =>
      '<label><input type="checkbox" value="' + esc(sv.id) + '" ' + (picked.has(sv.id) ? 'checked' : '') + '><span>' + esc(sv.name) + ' (:' + sv.port + ')</span></label>'
    ).join('');
    syncScheduleFormFields();
    $('sched-error').hidden = true;
    $('sched-form').hidden = false;
    $('sf-name').focus();
  }

  $('btn-schedules').addEventListener('click', openScheduleModal);
  $('sched-close').addEventListener('click', closeScheduleModal);
  $('schedule-modal').addEventListener('mousedown', (ev) => {
    if (ev.target === $('schedule-modal')) closeScheduleModal();
  });
  document.addEventListener('keydown', (ev) => {
    if (ev.key === 'Escape' && !$('schedule-modal').hidden) closeScheduleModal();
  });

  $('bulk-start-all').addEventListener('click', startAll);
  $('bulk-stop-all').addEventListener('click', stopAll);
  $('bulk-restart-all').addEventListener('click', () => {
    restartAll({ staggerSeconds: parseInt($('bulk-stagger').value, 10) || 0, pendingOnly: false });
  });
  $('bulk-restart-pending').addEventListener('click', () => {
    restartAll({ staggerSeconds: parseInt($('bulk-stagger').value, 10) || 0, pendingOnly: true });
  });

  $('sched-new-btn').addEventListener('click', () => openScheduleEditor(null));
  $('sched-form-cancel').addEventListener('click', () => { $('sched-form').hidden = true; schedEditId = null; });
  $('sched-form-reset').addEventListener('click', () => { $('sched-form').hidden = true; schedEditId = null; });
  $('sf-kind').addEventListener('change', syncScheduleFormFields);
  $('sf-target-mode').addEventListener('change', syncScheduleFormFields);

  $('sched-list').addEventListener('click', async (ev) => {
    const item = ev.target.closest('.sched-item[data-sched-id]');
    if (!item) return;
    const id = item.dataset.schedId;
    const sc = schedules.find((x) => x.id === id);
    if (!sc) return;

    if (ev.target.matches('input[data-s-act="toggle"]')) {
      const enabled = ev.target.checked;
      await act(() => api('/api/schedules/' + enc(id), { method: 'PUT', body: { enabled } }), enabled ? 'スケジュールを有効化しました' : 'スケジュールを停止しました');
      return;
    }
    const btn = ev.target.closest('button[data-s-act]');
    if (!btn) return;
    const a = btn.dataset.sAct;
    if (a === 'edit') {
      openScheduleEditor(sc);
    } else if (a === 'run') {
      if (confirm('スケジュール「' + sc.name + '」を今すぐ実行しますか？')) {
        const r = await act(() => api('/api/schedules/' + enc(id) + '/run', { method: 'POST' }));
        if (r) toast('実行しました: ' + (r.status || ''), 'ok');
      }
    } else if (a === 'cancel') {
      await act(() => api('/api/schedules/' + enc(id) + '/cancel', { method: 'POST' }), '今回の実行をスキップしました');
    } else if (a === 'delete') {
      if (confirm('スケジュール「' + sc.name + '」を削除しますか？')) {
        await act(() => api('/api/schedules/' + enc(id), { method: 'DELETE' }), 'スケジュールを削除しました');
        if (schedEditId === id) {
          $('sched-form').hidden = true;
          schedEditId = null;
        }
      }
    }
  });

  $('sched-form').addEventListener('submit', async (ev) => {
    ev.preventDefault();
    const errEl = $('sched-error');
    errEl.hidden = true;
    const targetMode = $('sf-target-mode').value;
    const serverIds = Array.from($('sf-servers-list').querySelectorAll('input[type="checkbox"]:checked')).map((el) => el.value);
    if (targetMode === 'selected' && !serverIds.length) {
      errEl.textContent = '対象サーバーを 1 つ以上選択してください';
      errEl.hidden = false;
      return;
    }
    const body = {
      name: $('sf-name').value.trim() || '定期再起動',
      kind: $('sf-kind').value,
      time: $('sf-time').value || '04:00',
      intervalMinutes: Math.max(5, Math.min(10080, parseInt($('sf-interval').value, 10) || 360)),
      targetMode,
      serverIds,
      onlyIfRunning: $('sf-only-running').checked,
      warnSeconds: Math.max(0, Math.min(600, parseInt($('sf-warn-sec').value, 10) || 0)),
      staggerSeconds: Math.max(0, Math.min(600, parseInt($('sf-stagger').value, 10) || 0)),
      warnCommand: $('sf-warn-cmd').value.trim(),
      enabled: $('sf-enabled').checked
    };
    try {
      if (schedEditId) {
        await api('/api/schedules/' + enc(schedEditId), { method: 'PUT', body });
        toast('スケジュールを更新しました', 'ok');
      } else {
        await api('/api/schedules', { method: 'POST', body });
        toast('スケジュールを追加しました', 'ok');
      }
      $('sched-form').hidden = true;
      schedEditId = null;
      await refresh(true);
    } catch (e) {
      errEl.textContent = e.message;
      errEl.hidden = false;
    }
  });

  // ------------------------------------------------------------------ remote access & device pairing
  function copyText(text, okMsg) {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(text).then(() => toast(okMsg || 'コピーしました', 'ok')).catch(() => fallbackCopy(text, okMsg));
    } else {
      fallbackCopy(text, okMsg);
    }
  }

  function fallbackCopy(text, okMsg) {
    const ta = document.createElement('textarea');
    ta.value = text;
    document.body.appendChild(ta);
    ta.select();
    document.execCommand('copy');
    ta.remove();
    toast(okMsg || 'コピーしました', 'ok');
  }

  function renderRemoteNav() {
    const btnRem = $('btn-remote');
    const btnLogout = $('btn-remote-logout');
    if (isRemoteMode) {
      btnRem.hidden = true;
      btnLogout.hidden = false;
      btnLogout.title = (remoteDevice && remoteDevice.name ? ('接続中: ' + remoteDevice.name + ' — ') : '') + 'ログアウト';
      return;
    }
    btnRem.hidden = false;
    btnLogout.hidden = true;
    const on = !!(remoteAdmin && remoteAdmin.enabled && remoteAdmin.running);
    const pairing = !!(remoteAdmin && remoteAdmin.pairing && remoteAdmin.pairing.active);
    btnRem.classList.toggle('is-on', on && !pairing);
    btnRem.classList.toggle('is-pairing', pairing);
    $('btn-remote-label').textContent = pairing ? '登録待機' : (on ? 'リモート ON' : 'リモート');
  }

  async function loadRemoteAdminStatus(populateForm) {
    if (isRemoteMode) return;
    lastRemotePollAt = Date.now();
    try {
      const st = await api('/api/local/remote/status');
      remoteAdmin = st;
      renderRemoteNav();
      if (!$('remote-modal').hidden) {
        if (populateForm) populateRemoteConfigForm(st);
        renderRemoteModalDynamic(st);
      }
    } catch (e) { /* ignore background poll failure */ }
  }

  function populateRemoteConfigForm(st) {
    $('rem-enabled').checked = !!st.enabled;
    $('rem-port').value = st.port || 18761;
    $('rem-bind').value = st.bindAddress || '0.0.0.0';
    $('rem-tls').value = st.tlsMode || 'self-signed';
    $('rem-rpid').value = st.rpIdOverride || '';
  }

  function renderRemoteModalDynamic(st) {
    const badge = $('rem-status-badge');
    if (st.lastError) {
      badge.textContent = 'エラー';
      badge.className = 'badge b-ERROR';
      $('rem-error').textContent = st.lastError;
      $('rem-error').hidden = false;
    } else if (st.enabled && st.running) {
      badge.textContent = '稼働中 :' + st.port;
      badge.className = 'badge b-ONLINE';
      $('rem-error').hidden = true;
    } else {
      badge.textContent = '停止中';
      badge.className = 'badge';
      $('rem-error').hidden = true;
    }

    const scheme = st.tlsMode === 'http' ? 'http' : 'https';
    const urls = [];
    for (const d of (st.dnsNames || [])) {
      if (d !== 'localhost' || st.bindAddress === '127.0.0.1') {
        const tag = d.endsWith('.local') ? 'mDNS (パスキー推奨)' : 'ホスト名';
        urls.push({ url: scheme + '://' + d + ':' + st.port, tag });
      }
    }
    if (st.bindAddress !== '127.0.0.1') {
      for (const ip of (st.lanIps || [])) {
        urls.push({ url: scheme + '://' + ip + ':' + st.port, tag: 'LAN IP (代替パスコード可)' });
      }
    }
    if (!urls.length) {
      urls.push({ url: scheme + '://127.0.0.1:' + st.port, tag: 'ローカル / トンネル転送先' });
    }
    $('rem-url-list').innerHTML = urls.map((u) =>
      '<div class="rem-url-row">' +
        '<span class="rem-url-val">' + esc(u.url) + '</span>' +
        '<span class="badge">' + esc(u.tag) + '</span>' +
        '<button class="btn btn-sm" type="button" data-copy-url="' + esc(u.url) + '">' + ic('copy') + '<span>コピー</span></button>' +
      '</div>'
    ).join('');
    $('rem-fw-cmd').value = 'netsh advfirewall firewall add rule name="Server Manager for Hytale Remote" dir=in action=allow protocol=TCP localport=' + (st.port || 18761);

    const p = st.pairing || { active: false };
    $('rem-pair-active').hidden = !p.active;
    $('rem-pair-controls').hidden = !!p.active;
    if (p.active) {
      $('rem-pair-code').textContent = p.code || '';
      const rem = Math.max(0, Math.ceil((p.expiresAtMs - Date.now()) / 1000));
      $('rem-pair-rem').textContent = '残り ' + rem + ' 秒' + (p.hint ? (' · ' + p.hint) : '');
    }

    const devs = Array.isArray(st.devices) ? st.devices : [];
    $('rem-dev-count').textContent = String(devs.length);
    $('rem-revoke-all').disabled = !(st.activeSessions > 0);
    if (!devs.length) {
      $('rem-dev-list').innerHTML = '<div class="empty-note" style="padding:10px;">登録済みの端末はまだありません。上の「登録コードを発行」から別パソコンを追加できます。</div>';
    } else {
      $('rem-dev-list').innerHTML = devs.map((d) => {
        const kindLabel = d.kind === 'passkey' ? 'パスキー' : '代替パスコード';
        const usedStr = d.lastUsedAtMs ? fmtClock(d.lastUsedAtMs) : '未使用';
        return '<div class="rem-dev-item">' +
          '<div class="rem-dev-info">' +
            '<div class="rem-dev-title">' +
              '<span>' + esc(d.name) + '</span>' +
              '<span class="badge">' + kindLabel + '</span>' +
              (d.activeSession ? '<span class="badge b-ONLINE">接続中</span>' : '') +
            '</div>' +
            '<div class="rem-dev-meta">最終アクセス: ' + esc(usedStr) + (d.lastIp ? (' (' + esc(d.lastIp) + ')') : '') + (d.rpId ? (' · RP: ' + esc(d.rpId)) : '') + '</div>' +
          '</div>' +
          '<button class="btn btn-sm btn-danger" type="button" data-rem-del="' + esc(d.id) + '">' + ic('trash') + '<span>削除</span></button>' +
        '</div>';
      }).join('');
    }
  }

  async function openRemoteModal() {
    if (isRemoteMode) return;
    $('rem-error').hidden = true;
    $('remote-modal').hidden = false;
    await loadRemoteAdminStatus(true);
  }

  function closeRemoteModal() {
    $('remote-modal').hidden = true;
  }

  $('btn-remote').addEventListener('click', openRemoteModal);
  $('rem-close').addEventListener('click', closeRemoteModal);
  $('remote-modal').addEventListener('mousedown', (ev) => {
    if (ev.target === $('remote-modal')) closeRemoteModal();
  });
  document.addEventListener('keydown', (ev) => {
    if (ev.key === 'Escape' && !$('remote-modal').hidden) closeRemoteModal();
  });

  $('btn-remote-logout').addEventListener('click', async () => {
    if (!confirm('リモートセッションからログアウトしますか？')) return;
    try {
      await api('/api/remote/logout', { method: 'POST', body: {} });
    } catch (e) { /* ignore */ }
    location.replace('/auth');
  });

  $('rem-save-cfg').addEventListener('click', async () => {
    $('rem-error').hidden = true;
    try {
      const body = {
        enabled: $('rem-enabled').checked,
        port: parseInt($('rem-port').value, 10) || 18761,
        bindAddress: $('rem-bind').value,
        tlsMode: $('rem-tls').value,
        rpIdOverride: $('rem-rpid').value.trim()
      };
      const st = await api('/api/local/remote/config', { method: 'POST', body });
      remoteAdmin = st;
      populateRemoteConfigForm(st);
      renderRemoteModalDynamic(st);
      renderRemoteNav();
      toast(st.enabled ? 'リモートアクセスを有効化しました' : 'リモートアクセスを停止しました', 'ok');
    } catch (e) {
      $('rem-error').textContent = e.message;
      $('rem-error').hidden = false;
    }
  });

  $('rem-regen-cert').addEventListener('click', async () => {
    if (!confirm('自己署名証明書を再生成します。既に別PCにインストール済みの証明書は再登録が必要になります。よろしいですか？')) return;
    try {
      const st = await api('/api/local/remote/regen-cert', { method: 'POST', body: {} });
      remoteAdmin = st;
      renderRemoteModalDynamic(st);
      toast('証明書を再生成しました', 'ok');
    } catch (e) {
      toast(e.message, 'err');
    }
  });

  $('rem-url-list').addEventListener('click', (ev) => {
    const b = ev.target.closest('[data-copy-url]');
    if (b) copyText(b.dataset.copyUrl, '接続 URL をコピーしました');
  });
  $('rem-fw-copy').addEventListener('click', () => copyText($('rem-fw-cmd').value, 'ファイアウォール設定コマンドをコピーしました'));

  $('rem-pair-issue').addEventListener('click', async () => {
    try {
      await api('/api/local/remote/pairing', {
        method: 'POST',
        body: { hint: $('rem-pair-hint').value.trim(), ttlSec: parseInt($('rem-pair-ttl').value, 10) || 180 }
      });
      await loadRemoteAdminStatus(false);
      toast('登録コードを発行しました', 'ok');
    } catch (e) {
      toast(e.message, 'err');
    }
  });
  $('rem-pair-copy').addEventListener('click', () => {
    const code = $('rem-pair-code').textContent.trim();
    if (code) copyText(code, '登録コードをコピーしました');
  });
  $('rem-pair-cancel').addEventListener('click', async () => {
    try {
      await api('/api/local/remote/pairing', { method: 'DELETE' });
      await loadRemoteAdminStatus(false);
      toast('登録コードを無効化しました');
    } catch (e) {
      toast(e.message, 'err');
    }
  });

  $('rem-dev-list').addEventListener('click', async (ev) => {
    const b = ev.target.closest('[data-rem-del]');
    if (!b) return;
    const devId = b.dataset.remDel;
    if (!confirm('この端末の登録を削除し、接続中のセッションを切断しますか？')) return;
    try {
      const st = await api('/api/local/remote/devices/' + enc(devId), { method: 'DELETE' });
      remoteAdmin = st;
      renderRemoteModalDynamic(st);
      toast('端末を削除しました', 'ok');
    } catch (e) {
      toast(e.message, 'err');
    }
  });
  $('rem-revoke-all').addEventListener('click', async () => {
    if (!confirm('現在接続中のすべてのリモート端末を強制ログアウトしますか？')) return;
    try {
      const st = await api('/api/local/remote/revoke-all', { method: 'POST', body: {} });
      remoteAdmin = st;
      renderRemoteModalDynamic(st);
      toast('全リモートセッションを切断しました', 'ok');
    } catch (e) {
      toast(e.message, 'err');
    }
  });

  // ------------------------------------------------------------------ manager settings modal
  function openAppSettings() {
    $('f-app-title').value = appTitle;
    $('app-settings-error').hidden = true;
    $('app-settings-modal').hidden = false;
    $('f-app-title').focus();
    $('f-app-title').select();
  }

  function closeAppSettings() {
    $('app-settings-modal').hidden = true;
  }

  $('btn-app-settings').addEventListener('click', openAppSettings);
  $('f-app-settings-cancel').addEventListener('click', closeAppSettings);
  $('f-app-title-reset').addEventListener('click', () => {
    $('f-app-title').value = DEFAULT_APP_TITLE;
    $('app-settings-error').hidden = true;
    $('f-app-title').focus();
  });
  $('app-settings-modal').addEventListener('mousedown', (ev) => {
    if (ev.target === $('app-settings-modal')) closeAppSettings();
  });
  document.addEventListener('keydown', (ev) => {
    if (ev.key === 'Escape' && !$('app-settings-modal').hidden) closeAppSettings();
  });
  $('app-settings-form').addEventListener('submit', async (ev) => {
    ev.preventDefault();
    const raw = $('f-app-title').value.trim();
    if (raw.length > 60) {
      const errEl = $('app-settings-error');
      errEl.textContent = 'タイトルは60文字以内で入力してください';
      errEl.hidden = false;
      return;
    }
    try {
      const r = await api('/api/settings', { method: 'POST', body: { appTitle: raw } });
      applyAppTitle(r.appTitle);
      closeAppSettings();
      toast('設定を保存しました', 'ok');
      await refresh(true);
    } catch (e) {
      const errEl = $('app-settings-error');
      errEl.textContent = e.message;
      errEl.hidden = false;
    }
  });

  // ------------------------------------------------------------------ boot
  function connectEvents() {
    const es = new EventSource('/api/events' + (IS_APP ? '?app=1' : ''));
    es.addEventListener('mode', (ev) => {
      if (!IS_APP) return;
      try { setMode(JSON.parse(ev.data).mode); } catch (e) { /* ignore */ }
    });
    es.addEventListener('status', (ev) => {
      try {
        const d = JSON.parse(ev.data);
        if (d && typeof d.appTitle === 'string') {
          applyAppTitle(d.appTitle);
        }
        if (d && Array.isArray(d.schedules)) {
          schedules = d.schedules;
          renderScheduleBanner();
          if (!$('schedule-modal').hidden) renderScheduleModalList();
        }
      } catch (e) { /* ignore */ }
    });
  }

  async function boot() {
    applyPinUi();
    const isLocalHost = location.hostname === '127.0.0.1' || location.hostname === 'localhost';
    const wanted = params.get('mode')
      ? (params.get('mode') === 'panel' ? 'panel' : 'compact')
      : ((!IS_APP && !isLocalHost) ? 'panel' : 'compact');
    if (params.get('server')) {
      selectedId = params.get('server');
      openServerTab(selectedId, true);
    }
    const qView = params.get('view');
    document.body.dataset.view = qView === 'list' ? 'list' : ((qView === 'detail' || params.get('server') || layoutMode === 'multi') ? 'detail' : 'list');
    if (params.get('tab') === 'history' || params.get('tab') === 'build' || params.get('tab') === 'config') tab = params.get('tab');
    await refresh(true);
    const effectiveMode = isRemoteMode && !params.get('mode') ? 'panel' : wanted;
    if (params.get('server') && servers.some((s) => s.id === params.get('server'))) {
      selectedId = params.get('server');
      openServerTab(selectedId, true);
    }
    for (const b of $('tabs').querySelectorAll('.tab')) b.classList.toggle('is-active', b.dataset.tab === tab);
    setMode(effectiveMode, true);
    loadJavaRuntimes();
    if (IS_APP && pinned) api('/api/window/topmost', { method: 'POST', body: { on: true } }).catch(() => {});
    connectEvents();
    setInterval(() => refresh(false), 2000);
    setInterval(tickUptime, 1000);
  }

  boot();
})();
