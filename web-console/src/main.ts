import './styles.css';
import {
  apiFetch,
  ChannelItem,
  DvrSettings,
  RealtimeClient,
  RecordingEntry,
  ScriptItem,
  StatusResponse
} from './api';

type TabKey = 'remote' | 'cast' | 'channels' | 'dvr' | 'system';

const state: {
  tab: TabKey;
  status: StatusResponse | null;
  channels: ChannelItem[];
  groups: string[];
  scripts: ScriptItem[];
  recordings: RecordingEntry[];
  dvrSettings: DvrSettings;
  subscriptions: string[];
  autoRefreshMinutes: number;
  search: string;
  selectedGroup: string;
  selectedIds: Set<string>;
  wsConnected: boolean;
  wsRttMs: number | null;
  numBuffer: string;
  modal: null | { kind: 'channel'; item?: ChannelItem } | { kind: 'script'; item?: ScriptItem };
} = {
  tab: 'remote',
  status: null,
  channels: [],
  groups: [],
  scripts: [],
  recordings: [],
  dvrSettings: {},
  subscriptions: [],
  autoRefreshMinutes: 360,
  search: '',
  selectedGroup: '',
  selectedIds: new Set<string>(),
  wsConnected: false,
  wsRttMs: null,
  numBuffer: '',
  modal: null
};

const appRoot = document.getElementById('app')!;
let toastTimer: number | null = null;
let fallbackPollTimer: number | null = null;

function esc(raw: unknown): string {
  return String(raw ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function fmtBytes(bytes = 0): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
  return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`;
}

function fmtDur(sec = 0): string {
  const s = Math.max(0, Math.floor(sec));
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  const r = s % 60;
  return h > 0
    ? `${h}:${String(m).padStart(2, '0')}:${String(r).padStart(2, '0')}`
    : `${String(m).padStart(2, '0')}:${String(r).padStart(2, '0')}`;
}

function showToast(msg: string): void {
  const old = document.querySelector('.toast');
  if (old) old.remove();
  const el = document.createElement('div');
  el.className = 'toast';
  el.textContent = msg;
  document.body.appendChild(el);
  if (toastTimer !== null) window.clearTimeout(toastTimer);
  toastTimer = window.setTimeout(() => el.remove(), 2200);
}

const realtime = new RealtimeClient(
  (status) => {
    state.status = status;
    renderHeaderAndNow();
    if (state.tab === 'remote') renderTabBody();
  },
  (event) => {
    if (event === 'channels_updated' || event === 'favorites_updated') {
      void loadChannels();
    } else if (event === 'scripts_updated') {
      void loadScripts();
    } else if (event === 'recordings_updated') {
      void loadRecordings();
    } else if (event === 'subscription_updated') {
      void loadSubscription();
      void loadChannels();
    }
  },
  (connected, rttMs) => {
    state.wsConnected = connected;
    state.wsRttMs = rttMs;
    renderHeaderAndNow();
  }
);

async function sendRemote(command: string, extra?: { channelId?: string; value?: number }): Promise<void> {
  if (realtime.sendCommand(command, extra)) {
    return;
  }
  try {
    const res = await apiFetch<{ ok: boolean; error?: string }>('/api/remote', {
      method: 'POST',
      body: JSON.stringify({ command, ...extra })
    });
    if (!res.ok) showToast(res.error ?? '指令执行失败');
    await loadStatus();
  } catch (e) {
    showToast(e instanceof Error ? e.message : '指令发送失败');
  }
}

async function loadStatus(): Promise<void> {
  try {
    state.status = await apiFetch<StatusResponse>('/api/status');
    renderHeaderAndNow();
  } catch {
    // ignore transient poll error
  }
}

async function loadChannels(): Promise<void> {
  try {
    const res = await apiFetch<{ ok: boolean; channels: ChannelItem[]; groups: string[] }>('/api/channels');
    if (res.ok) {
      state.channels = res.channels ?? [];
      state.groups = res.groups ?? [];
      if (state.tab === 'channels' || state.tab === 'dvr') renderTabBody();
    }
  } catch (e) {
    showToast(e instanceof Error ? e.message : '加载频道失败');
  }
}

async function loadScripts(): Promise<void> {
  try {
    const res = await apiFetch<{ ok: boolean; scripts: ScriptItem[] }>('/api/scripts');
    if (res.ok) {
      state.scripts = res.scripts ?? [];
      if (state.tab === 'system') renderTabBody();
    }
  } catch {
    // ignore
  }
}

async function loadRecordings(): Promise<void> {
  try {
    const res = await apiFetch<{ ok: boolean; recordings: RecordingEntry[] }>('/api/recordings');
    if (res.ok) {
      state.recordings = res.recordings ?? [];
      if (state.tab === 'dvr') renderTabBody();
    }
  } catch {
    // ignore
  }
}

async function loadDvrSettings(): Promise<void> {
  try {
    const res = await apiFetch<{ ok: boolean; settings: DvrSettings }>('/api/dvr/settings');
    if (res.ok) {
      state.dvrSettings = res.settings ?? {};
      if (state.tab === 'dvr') renderTabBody();
    }
  } catch {
    // ignore
  }
}

async function loadSubscription(): Promise<void> {
  try {
    const res = await apiFetch<{
      ok: boolean;
      config?: { subscriptions?: string[]; autoRefreshMinutes?: number };
    }>('/api/subscription');
    if (res.ok && res.config) {
      state.subscriptions = res.config.subscriptions ?? [];
      state.autoRefreshMinutes = res.config.autoRefreshMinutes ?? 360;
      if (state.tab === 'system') renderTabBody();
    }
  } catch {
    // ignore
  }
}

function buildShell(): void {
  appRoot.innerHTML = `
    <div class="shell">
      <header class="glass header" id="hdr"></header>
      <section class="glass now-card" id="now"></section>
      <main id="body"></main>
    </div>
    <nav class="glass tabbar" id="tabs">
      <button data-tab="remote" class="${state.tab === 'remote' ? 'active' : ''}">遥控</button>
      <button data-tab="cast" class="${state.tab === 'cast' ? 'active' : ''}">投屏</button>
      <button data-tab="channels" class="${state.tab === 'channels' ? 'active' : ''}">频道</button>
      <button data-tab="dvr" class="${state.tab === 'dvr' ? 'active' : ''}">录像</button>
      <button data-tab="system" class="${state.tab === 'system' ? 'active' : ''}">系统</button>
    </nav>
    <div id="modal-root"></div>
  `;

  document.querySelectorAll<HTMLButtonElement>('#tabs button').forEach((btn) => {
    btn.addEventListener('click', () => {
      const next = btn.dataset.tab as TabKey;
      state.tab = next;
      document.querySelectorAll('#tabs button').forEach((b) => b.classList.toggle('active', b === btn));
      renderTabBody();
      if (next === 'channels') void loadChannels();
      if (next === 'dvr') {
        void loadRecordings();
        void loadDvrSettings();
        if (state.channels.length === 0) void loadChannels();
      }
      if (next === 'system') {
        void loadScripts();
        void loadSubscription();
      }
    });
  });

  renderHeaderAndNow();
  renderTabBody();
}

function renderHeaderAndNow(): void {
  const hdr = document.getElementById('hdr');
  const now = document.getElementById('now');
  if (!hdr || !now) return;

  const st = state.status;
  const eng = st?.engine ?? 'ktor-cio';
  const rtt = state.wsConnected && state.wsRttMs !== null ? ` · ${state.wsRttMs}ms` : '';
  const wsLabel = state.wsConnected ? `WS 实时${rtt}` : 'HTTP 回退';

  hdr.innerHTML = `
    <div class="brand">
      <h1>TiviAuto Pro 控制台</h1>
      <div class="sub">${esc(eng)} · 频道 ${st?.channelCount ?? '-'} · 线路 ${st?.sourceCount ?? '-'} · 在线 ${st?.activeClients ?? 1}</div>
    </div>
    <div class="ws-badge">
      <span class="dot ${state.wsConnected ? 'ws' : ''}"></span>
      <span>${esc(wsLabel)}</span>
    </div>
  `;

  const p = st?.status;
  const title = p?.channelName ? `${p.channelNumber ? `#${p.channelNumber} ` : ''}${p.channelName}` : '等待播放状态…';
  const epg = p?.currentProgram ? `正在播出：${p.currentProgram}${p.nextProgram ? ` ｜ 接下来：${p.nextProgram}` : ''}` : '暂无 EPG 节目信息';

  now.innerHTML = `
    <div class="now-top">
      <div class="now-name">${esc(title)}</div>
      <div class="muted">${esc(p?.quality || p?.decoderLabel || '')}</div>
    </div>
    <div class="now-epg">${esc(epg)}</div>
    <div class="chips">
      ${p?.engineType ? `<span class="chip accent">${esc(p.engineType)}</span>` : ''}
      ${p?.sourceLabel ? `<span class="chip">${esc(p.sourceLabel)}${p.sourceTotal ? ` (${p.sourceIndex + 1}/${p.sourceTotal})` : ''}</span>` : ''}
      ${p?.sourceHealth ? `<span class="chip ok">${esc(p.sourceHealth)}</span>` : ''}
      ${p?.resizeModeLabel ? `<span class="chip">${esc(p.resizeModeLabel)}</span>` : ''}
      ${p?.sleepTimerRemainingMinutes ? `<span class="chip">定时 ${p.sleepTimerRemainingMinutes} 分钟</span>` : ''}
      ${p?.isRecording ? `<span class="chip rec">● REC ${esc(p.recordingChannelName)} ${fmtDur(p.recordingDurationSec)} · ${fmtBytes(p.recordingBytes)}</span>` : ''}
    </div>
  `;
}

function renderTabBody(): void {
  const body = document.getElementById('body');
  if (!body) return;
  switch (state.tab) {
    case 'remote':
      renderRemoteTab(body);
      break;
    case 'cast':
      renderCastTab(body);
      break;
    case 'channels':
      renderChannelsTab(body);
      break;
    case 'dvr':
      renderDvrTab(body);
      break;
    case 'system':
      renderSystemTab(body);
      break;
  }
}

function renderRemoteTab(body: HTMLElement): void {
  const p = state.status?.status;
  const vol = p?.volumePercent ?? 50;
  const bright = p?.brightnessPercent ?? 50;
  const sources = p?.sources ?? [];

  body.innerHTML = `
    <div class="glass card">
      <h2>方向与确认键 <span class="muted">${p?.previousChannelName ? `回看: ${esc(p.previousChannelName)}` : ''}</span></h2>
      <div class="dpad-wrap">
        <button class="btn" data-cmd="BACK">返回</button>
        <button class="btn primary" data-cmd="DPAD_UP">▲ 上</button>
        <button class="btn" data-cmd="MENU">菜单</button>
        <button class="btn" data-cmd="DPAD_LEFT">◀ 左</button>
        <button class="btn primary" data-cmd="OK">OK</button>
        <button class="btn" data-cmd="DPAD_RIGHT">右 ▶</button>
        <button class="btn" data-cmd="TOGGLE_DRAWER">列表</button>
        <button class="btn primary" data-cmd="DPAD_DOWN">▼ 下</button>
        <button class="btn" data-cmd="LAST_CHANNEL">回看</button>
      </div>
      <div class="grid-3">
        <button class="btn" data-cmd="UP">上一台</button>
        <button class="btn" data-cmd="PLAY_PAUSE">${p?.isPaused ? '继续播放' : '暂停'}</button>
        <button class="btn" data-cmd="DOWN">下一台</button>
        <button class="btn" data-cmd="NEXT_SOURCE">切换线路</button>
        <button class="btn" data-cmd="RELOAD">刷新重连</button>
        <button class="btn" data-cmd="FAV_CURRENT">${p?.isFavorite ? '取消收藏' : '收藏当前'}</button>
        <button class="btn" data-cmd="CYCLE_RATIO">画面比例</button>
        <button class="btn" data-cmd="TOGGLE_DECODER">硬/软解</button>
        <button class="btn" data-cmd="RAW_MODE">${p?.isRawMode ? '退出纯净' : '纯净网页'}</button>
        <button class="btn" data-cmd="OPEN_SOURCES">线路弹窗</button>
        <button class="btn" data-cmd="PIP">画中画</button>
        <button class="btn ${p?.isRecording ? 'danger' : ''}" data-cmd="RECORD_TOGGLE">${p?.isRecording ? '停止录像' : '开始录像'}</button>
      </div>
    </div>

    ${sources.length > 0 ? `
      <div class="glass card">
        <h2>当前频道线路 (${sources.length})</h2>
        <div class="grid-2">
          ${sources.map((s) => `
            <button class="btn sm ${s.index === p?.sourceIndex ? 'primary' : ''}" data-src-idx="${s.index}">
              ${esc(s.label || `线路${s.index + 1}`)} · ${esc(s.engine)} ${s.health ? `(${esc(s.health)})` : ''}
            </button>
          `).join('')}
        </div>
      </div>
    ` : ''}

    <div class="glass card">
      <h2>音量 · 亮度 · 睡眠定时</h2>
      <div class="row">
        <span class="muted" style="width:48px;">音量 ${vol}%</span>
        <input id="vol-slider" class="grow" type="range" min="0" max="100" value="${vol}" />
        <button class="btn sm" data-cmd="MUTE">${p?.isMuted ? '取消静音' : '静音'}</button>
      </div>
      <div class="row" style="margin-top:8px;">
        <span class="muted" style="width:48px;">亮度 ${bright}%</span>
        <input id="br-slider" class="grow" type="range" min="0" max="100" value="${bright}" />
        <button class="btn sm" data-cmd="VOL_DOWN">音量-</button>
        <button class="btn sm" data-cmd="VOL_UP">音量+</button>
      </div>
      <div class="grid-4" style="margin-top:10px;">
        <button class="btn sm" data-sleep="0">关定时</button>
        <button class="btn sm" data-sleep="15">15分钟</button>
        <button class="btn sm" data-sleep="30">30分钟</button>
        <button class="btn sm" data-sleep="60">60分钟</button>
      </div>
    </div>

    <div class="glass card">
      <h2>数字直达台号 <span id="num-display" class="chip accent">${esc(state.numBuffer || '输入台号')}</span></h2>
      <div class="numpad">
        ${['1', '2', '3', '4', '5', '6', '7', '8', '9', 'C', '0', 'GO'].map((k) => `<button class="btn" data-num="${k}">${k === 'GO' ? '跳转' : k}</button>`).join('')}
      </div>
    </div>
  `;

  body.querySelectorAll<HTMLButtonElement>('[data-cmd]').forEach((b) =>
    b.addEventListener('click', () => void sendRemote(b.dataset.cmd!))
  );
  body.querySelectorAll<HTMLButtonElement>('[data-src-idx]').forEach((b) =>
    b.addEventListener('click', () => void sendRemote('SELECT_SOURCE', { value: Number(b.dataset.srcIdx) }))
  );
  body.querySelectorAll<HTMLButtonElement>('[data-sleep]').forEach((b) =>
    b.addEventListener('click', () => void sendRemote('SET_SLEEP', { value: Number(b.dataset.sleep) }))
  );
  body.querySelector<HTMLInputElement>('#vol-slider')?.addEventListener('change', (e) => {
    void sendRemote('SET_VOLUME', { value: Number((e.target as HTMLInputElement).value) });
  });
  body.querySelector<HTMLInputElement>('#br-slider')?.addEventListener('change', (e) => {
    void sendRemote('SET_BRIGHTNESS', { value: Number((e.target as HTMLInputElement).value) });
  });
  body.querySelectorAll<HTMLButtonElement>('[data-num]').forEach((b) => {
    b.addEventListener('click', () => {
      const k = b.dataset.num!;
      if (k === 'C') state.numBuffer = '';
      else if (k === 'GO') {
        const n = Number(state.numBuffer);
        if (n >= 1 && n <= 9999) {
          void sendRemote('JUMP_NUMBER', { value: n });
          showToast(`跳转至 #${n}`);
        }
        state.numBuffer = '';
      } else if (state.numBuffer.length < 4) {
        state.numBuffer += k;
      }
      const disp = document.getElementById('num-display');
      if (disp) disp.textContent = state.numBuffer || '输入台号';
    });
  });
}

function renderCastTab(body: HTMLElement): void {
  body.innerHTML = `
    <div class="glass card">
      <h2>手机一键投屏到电视</h2>
      <p class="muted" style="margin:0 0 8px;">支持粘贴直播流（m3u8/mp4/flv/rtsp/rtmp）、网页或包含 YouTube/分享链接的整段文字。</p>
      <label>链接或分享文本</label>
      <textarea id="cast-url" placeholder="例如：https://www.youtube.com/live/... 或整段微信分享文本"></textarea>
      <label>频道名称（可选）</label>
      <input id="cast-name" placeholder="留空自动识别域名" />
      <div class="grid-2">
        <div>
          <label>播放引擎</label>
          <select id="cast-engine">
            <option value="AUTO">自动识别</option>
            <option value="EXO">ExoPlayer 直连</option>
            <option value="WEB">WebView 内核</option>
          </select>
        </div>
        <div style="display:flex;align-items:flex-end;gap:8px;padding-bottom:8px;">
          <input id="cast-fav" type="checkbox" />
          <span class="muted">同时保存到收藏频道</span>
        </div>
      </div>
      <label>自定义 User-Agent（可选）</label>
      <input id="cast-ua" placeholder="留空使用默认 UA" />
      <label>自定义 Referer（可选）</label>
      <input id="cast-ref" placeholder="https://..." />
      <div class="row" style="margin-top:14px;">
        <button id="cast-submit" class="btn primary grow">立即投屏播放</button>
      </div>
    </div>
  `;
  body.querySelector('#cast-submit')?.addEventListener('click', async () => {
    const url = (body.querySelector('#cast-url') as HTMLTextAreaElement).value.trim();
    const name = (body.querySelector('#cast-name') as HTMLInputElement).value.trim();
    const engine = (body.querySelector('#cast-engine') as HTMLSelectElement).value;
    const saveFavorite = (body.querySelector('#cast-fav') as HTMLInputElement).checked;
    const userAgent = (body.querySelector('#cast-ua') as HTMLInputElement).value.trim();
    const referer = (body.querySelector('#cast-ref') as HTMLInputElement).value.trim();
    if (!url) return showToast('请先输入播放链接');
    try {
      const res = await apiFetch<{ ok: boolean; error?: string; channelName?: string }>('/api/cast', {
        method: 'POST',
        body: JSON.stringify({ url, name, engine, saveFavorite, userAgent, referer })
      });
      if (res.ok) showToast(`已投屏：${res.channelName ?? '直播'}`);
      else showToast(res.error ?? '投屏失败');
    } catch (e) {
      showToast(e instanceof Error ? e.message : '投屏失败');
    }
  });
}

function renderChannelsTab(body: HTMLElement): void {
  const q = state.search.trim().toLowerCase();
  const filtered = state.channels.filter((ch) => {
    if (state.selectedGroup && ch.group !== state.selectedGroup) return false;
    if (!q) return true;
    return ch.name.toLowerCase().includes(q) || ch.group.toLowerCase().includes(q) || String(ch.number).includes(q);
  });

  body.innerHTML = `
    <div class="glass card">
      <h2>频道管理 (${filtered.length}/${state.channels.length})
        <button id="ch-add" class="btn sm primary">+ 新增频道</button>
      </h2>
      <div class="row">
        <input id="ch-search" class="grow" placeholder="搜索频道名称 / 分组 / 台号" value="${esc(state.search)}" />
        <select id="ch-group" style="width:auto;min-width:120px;">
          <option value="">全部分组</option>
          ${state.groups.map((g) => `<option value="${esc(g)}" ${g === state.selectedGroup ? 'selected' : ''}>${esc(g)}</option>`).join('')}
        </select>
      </div>
      ${state.selectedIds.size > 0 ? `
        <div class="row" style="margin-top:8px;">
          <span class="chip accent">已选 ${state.selectedIds.size} 个</span>
          <button id="ch-batch-del" class="btn sm danger">批量删除</button>
          <button id="ch-clear-sel" class="btn sm">清空选择</button>
        </div>
      ` : ''}
    </div>

    <div class="glass card">
      <h2>快速导入文本 / 链接</h2>
      <textarea id="imp-text" placeholder='支持 TVAuto、M3U、TXT 或 JSON 播放列表'></textarea>
      <div class="row" style="margin-top:8px;">
        <input id="imp-group" class="grow" placeholder="导入分组（可选）" />
        <button id="imp-text-btn" class="btn sm primary">导入文本</button>
      </div>
      <div class="row" style="margin-top:8px;">
        <input id="imp-url" class="grow" placeholder="输入远程 M3U/TXT 或 YouTube 链接" />
        <button id="imp-url-btn" class="btn sm ok">导入链接</button>
      </div>
    </div>

    <div id="ch-list">
      ${filtered.map((ch) => `
        <div class="glass list-item">
          <input type="checkbox" data-sel="${esc(ch.id)}" ${state.selectedIds.has(ch.id) ? 'checked' : ''} />
          <div class="meta">
            <div class="title">#${ch.number} ${esc(ch.name)} ${ch.isFavorite ? '★' : ''}</div>
            <div class="desc">${esc(ch.group)} · ${ch.sources.length} 条线路 ${ch.currentProgram ? `· ${esc(ch.currentProgram)}` : ''}</div>
          </div>
          <div class="row" style="flex-wrap:nowrap;">
            <button class="btn sm primary" data-play="${esc(ch.id)}">播</button>
            <button class="btn sm" data-fav="${esc(ch.id)}">${ch.isFavorite ? '★' : '☆'}</button>
            <button class="btn sm" data-edit="${esc(ch.id)}">改</button>
            <button class="btn sm danger" data-del="${esc(ch.id)}">删</button>
          </div>
        </div>
      `).join('')}
    </div>
  `;

  body.querySelector('#ch-search')?.addEventListener('input', (e) => {
    state.search = (e.target as HTMLInputElement).value;
    renderChannelsTab(body);
  });
  body.querySelector('#ch-group')?.addEventListener('change', (e) => {
    state.selectedGroup = (e.target as HTMLSelectElement).value;
    renderChannelsTab(body);
  });
  body.querySelector('#ch-add')?.addEventListener('click', () => {
    state.modal = { kind: 'channel' };
    renderModal();
  });
  body.querySelector('#ch-clear-sel')?.addEventListener('click', () => {
    state.selectedIds.clear();
    renderChannelsTab(body);
  });
  body.querySelector('#ch-batch-del')?.addEventListener('click', async () => {
    const ids = Array.from(state.selectedIds);
    const res = await apiFetch<{ ok: boolean; deletedCount?: number }>('/api/channels', {
      method: 'POST',
      body: JSON.stringify({ action: 'batch_delete', ids })
    });
    state.selectedIds.clear();
    showToast(res.ok ? `已删除 ${res.deletedCount ?? 0} 个频道` : '批量删除失败');
    await loadChannels();
  });
  body.querySelector('#imp-text-btn')?.addEventListener('click', async () => {
    const content = (body.querySelector('#imp-text') as HTMLTextAreaElement).value.trim();
    const group = (body.querySelector('#imp-group') as HTMLInputElement).value.trim();
    if (!content) return showToast('请先粘贴导入内容');
    const res = await apiFetch<{ ok: boolean; channels?: number; sources?: number; error?: string }>('/api/import/text', {
      method: 'POST',
      body: JSON.stringify({ content, group })
    });
    showToast(res.ok ? `导入 ${res.channels ?? 0} 频道 / ${res.sources ?? 0} 线路` : (res.error ?? '导入失败'));
    await loadChannels();
  });
  body.querySelector('#imp-url-btn')?.addEventListener('click', async () => {
    const url = (body.querySelector('#imp-url') as HTMLInputElement).value.trim();
    const group = (body.querySelector('#imp-group') as HTMLInputElement).value.trim();
    if (!url) return showToast('请输入链接');
    const res = await apiFetch<{ ok: boolean; channels?: number; name?: string; error?: string }>('/api/import/url', {
      method: 'POST',
      body: JSON.stringify({ url, group, subscribe: true })
    });
    showToast(res.ok ? `导入成功：${res.name ?? `${res.channels ?? 0} 频道`}` : (res.error ?? '导入失败'));
    await loadChannels();
  });
  body.querySelectorAll<HTMLInputElement>('[data-sel]').forEach((cb) => {
    cb.addEventListener('change', () => {
      if (cb.checked) state.selectedIds.add(cb.dataset.sel!);
      else state.selectedIds.delete(cb.dataset.sel!);
      renderChannelsTab(body);
    });
  });
  body.querySelectorAll<HTMLButtonElement>('[data-play]').forEach((b) =>
    b.addEventListener('click', () => {
      void sendRemote('PLAY_ID', { channelId: b.dataset.play! });
      showToast('已切换播放');
    })
  );
  body.querySelectorAll<HTMLButtonElement>('[data-fav]').forEach((b) =>
    b.addEventListener('click', async () => {
      await apiFetch('/api/favorites', { method: 'POST', body: JSON.stringify({ channelId: b.dataset.fav! }) });
      await loadChannels();
    })
  );
  body.querySelectorAll<HTMLButtonElement>('[data-edit]').forEach((b) =>
    b.addEventListener('click', () => {
      const item = state.channels.find((c) => c.id === b.dataset.edit);
      if (item) {
        state.modal = { kind: 'channel', item };
        renderModal();
      }
    })
  );
  body.querySelectorAll<HTMLButtonElement>('[data-del]').forEach((b) =>
    b.addEventListener('click', async () => {
      const res = await apiFetch<{ ok: boolean }>('/api/channels', {
        method: 'POST',
        body: JSON.stringify({ action: 'delete', id: b.dataset.del! })
      });
      showToast(res.ok ? '已删除' : '删除失败');
      await loadChannels();
    })
  );
}

function renderDvrTab(body: HTMLElement): void {
  const p = state.status?.status;
  const ds = state.dvrSettings;
  body.innerHTML = `
    <div class="glass card">
      <h2>实时录像控制</h2>
      <div class="row">
        <select id="rec-ch" class="grow">
          <option value="">当前播放频道</option>
          ${state.channels.slice(0, 120).map((c) => `<option value="${esc(c.id)}">#${c.number} ${esc(c.name)}</option>`).join('')}
        </select>
        <input id="rec-min" type="number" min="0" max="720" value="0" style="width:92px;" title="分钟(0=手动停止)" />
      </div>
      <div class="grid-2" style="margin-top:10px;">
        <button id="rec-start" class="btn primary">开始录像</button>
        <button id="rec-stop" class="btn danger">${p?.isRecording ? '停止录像' : '停止'}</button>
      </div>
    </div>

    <div class="glass card">
      <h2>DVR 录像设置</h2>
      <div class="grid-2">
        <div>
          <label>封装格式</label>
          <select id="dvr-fmt">
            <option value="TS" ${ds.format === 'TS' ? 'selected' : ''}>TS</option>
            <option value="MP4" ${ds.format === 'MP4' ? 'selected' : ''}>MP4</option>
          </select>
        </div>
        <div>
          <label>最小剩余空间 (MB)</label>
          <input id="dvr-space" type="number" min="100" max="50000" value="${ds.minFreeSpaceMb ?? 512}" />
        </div>
      </div>
      <div class="row" style="margin-top:10px;">
        <input id="dvr-keep" type="checkbox" ${ds.keepOriginalAfterRemux ? 'checked' : ''} />
        <span class="muted">转封装 MP4 后保留原始 TS 文件</span>
      </div>
      <button id="dvr-save" class="btn ok" style="margin-top:10px;width:100%;">保存 DVR 设置</button>
    </div>

    <div class="glass card">
      <h2>录像列表 (${state.recordings.length})
        <button id="rec-refresh" class="btn sm">刷新</button>
      </h2>
      ${state.recordings.length === 0 ? '<p class="muted">暂无录像记录</p>' : state.recordings.map((r) => `
        <div class="list-item">
          <div class="meta">
            <div class="title">${esc(r.channelName || r.id)}</div>
            <div class="desc">${esc(r.format ?? 'TS')} · ${fmtDur(r.durationSec ?? 0)} · ${fmtBytes(r.fileSizeBytes ?? 0)} ${r.status ? `· ${esc(r.status)}` : ''}</div>
          </div>
          <div class="row" style="flex-wrap:nowrap;">
            <button class="btn sm" data-mp4="${esc(r.id)}">MP4</button>
            <button class="btn sm danger" data-rdel="${esc(r.id)}">删</button>
          </div>
        </div>
      `).join('')}
    </div>
  `;

  body.querySelector('#rec-start')?.addEventListener('click', async () => {
    const channelId = (body.querySelector('#rec-ch') as HTMLSelectElement).value;
    const durationMinutes = Number((body.querySelector('#rec-min') as HTMLInputElement).value) || 0;
    const res = await apiFetch<{ ok: boolean }>('/api/record/start', {
      method: 'POST',
      body: JSON.stringify({ channelId, durationMinutes })
    });
    showToast(res.ok ? '录像已开始' : '当前无法开始录像');
    await loadRecordings();
  });
  body.querySelector('#rec-stop')?.addEventListener('click', async () => {
    const res = await apiFetch<{ ok: boolean }>('/api/record/stop', { method: 'POST' });
    showToast(res.ok ? '已停止录像' : '当前无进行中录像');
    await loadRecordings();
  });
  body.querySelector('#dvr-save')?.addEventListener('click', async () => {
    const format = (body.querySelector('#dvr-fmt') as HTMLSelectElement).value;
    const minFreeSpaceMb = Number((body.querySelector('#dvr-space') as HTMLInputElement).value) || 512;
    const keepOriginalAfterRemux = (body.querySelector('#dvr-keep') as HTMLInputElement).checked;
    const res = await apiFetch<{ ok: boolean }>('/api/dvr/settings', {
      method: 'POST',
      body: JSON.stringify({ format, minFreeSpaceMb, keepOriginalAfterRemux })
    });
    showToast(res.ok ? 'DVR 设置已保存' : '保存失败');
    await loadDvrSettings();
  });
  body.querySelector('#rec-refresh')?.addEventListener('click', () => void loadRecordings());
  body.querySelectorAll<HTMLButtonElement>('[data-mp4]').forEach((b) =>
    b.addEventListener('click', async () => {
      const res = await apiFetch<{ ok: boolean }>('/api/record/export-mp4', {
        method: 'POST',
        body: JSON.stringify({ id: b.dataset.mp4!, replaceOriginal: false })
      });
      showToast(res.ok ? '已启动 MP4 导出' : '导出失败');
    })
  );
  body.querySelectorAll<HTMLButtonElement>('[data-rdel]').forEach((b) =>
    b.addEventListener('click', async () => {
      const res = await apiFetch<{ ok: boolean }>('/api/record/delete', {
        method: 'POST',
        body: JSON.stringify({ id: b.dataset.rdel! })
      });
      showToast(res.ok ? '录像已删除' : '删除失败');
      await loadRecordings();
    })
  );
}

function renderSystemTab(body: HTMLElement): void {
  const st = state.status;
  body.innerHTML = `
    <div class="glass card">
      <h2>订阅源与 EPG 同步</h2>
      <label>订阅链接（每行一条）</label>
      <textarea id="sub-urls">${esc(state.subscriptions.join('\n'))}</textarea>
      <div class="row" style="margin-top:8px;">
        <span class="muted">自动刷新间隔（分钟）</span>
        <input id="sub-mins" type="number" min="0" max="1440" value="${state.autoRefreshMinutes}" style="width:100px;" />
      </div>
      <div class="grid-2" style="margin-top:10px;">
        <button id="sub-sync" class="btn primary">保存并同步订阅</button>
        <button id="epg-sync" class="btn">同步 EPG 节目单</button>
      </div>
    </div>

    <div class="glass card">
      <h2>导出与备份恢复</h2>
      <div class="grid-3">
        <a class="btn sm" style="text-align:center;text-decoration:none;" href="/api/export/txt">导出 TXT</a>
        <a class="btn sm" style="text-align:center;text-decoration:none;" href="/api/export/m3u">导出 M3U</a>
        <a class="btn sm" style="text-align:center;text-decoration:none;" href="/api/export/json">导出 JSON</a>
      </div>
      <label>恢复 JSON 备份</label>
      <textarea id="backup-json" placeholder="粘贴 tiviauto-backup-v1 JSON 内容"></textarea>
      <button id="backup-restore" class="btn ok" style="margin-top:8px;width:100%;">执行备份恢复</button>
    </div>

    <div class="glass card">
      <h2>用户脚本 (${state.scripts.length})
        <button id="sc-add" class="btn sm primary">+ 新增脚本</button>
      </h2>
      ${state.scripts.length === 0 ? '<p class="muted">暂无脚本</p>' : state.scripts.map((s) => `
        <div class="list-item">
          <div class="meta">
            <div class="title">${esc(s.name)} ${s.enabled ? '✓' : '（已禁用）'}</div>
            <div class="desc">${esc(s.matchPattern)}</div>
          </div>
          <div class="row" style="flex-wrap:nowrap;">
            <button class="btn sm" data-stoggle="${esc(s.id)}" data-sen="${s.enabled ? '0' : '1'}">${s.enabled ? '禁用' : '启用'}</button>
            <button class="btn sm" data-sedit="${esc(s.id)}">改</button>
            <button class="btn sm danger" data-sdel="${esc(s.id)}">删</button>
          </div>
        </div>
      `).join('')}
    </div>

    <div class="glass card">
      <h2>系统维护 <span class="muted">运行 ${fmtDur(st?.uptimeSec ?? 0)}</span></h2>
      <p class="muted">已屏蔽内置频道 ${st?.dismissedBuiltinChannels ?? 0} 个 · 已屏蔽内置线路 ${st?.dismissedBuiltinSources ?? 0} 条</p>
      <div class="grid-2">
        <button id="sys-restore" class="btn ok">恢复内置频道源</button>
        <button id="sys-reset" class="btn danger">重置为默认配置</button>
      </div>
    </div>
  `;

  body.querySelector('#sub-sync')?.addEventListener('click', async () => {
    const subscriptions = (body.querySelector('#sub-urls') as HTMLTextAreaElement).value
      .split('\n').map((x) => x.trim()).filter(Boolean);
    const autoRefreshMinutes = Number((body.querySelector('#sub-mins') as HTMLInputElement).value) || 0;
    const res = await apiFetch<{ ok: boolean }>('/api/subscription/sync', {
      method: 'POST',
      body: JSON.stringify({ subscriptions, autoRefreshMinutes })
    });
    showToast(res.ok ? '订阅同步完成' : '订阅同步失败');
    await loadSubscription();
    await loadChannels();
  });
  body.querySelector('#epg-sync')?.addEventListener('click', async () => {
    const res = await apiFetch<{ ok: boolean }>('/api/subscription/epg', { method: 'POST' });
    showToast(res.ok ? 'EPG 同步已触发' : 'EPG 同步失败');
  });
  body.querySelector('#backup-restore')?.addEventListener('click', async () => {
    const raw = (body.querySelector('#backup-json') as HTMLTextAreaElement).value.trim();
    if (!raw) return showToast('请先粘贴备份 JSON');
    const res = await apiFetch<{ ok: boolean; restoredChannels?: number; restoredScripts?: number; error?: string }>('/api/backup/restore', {
      method: 'POST',
      body: raw
    });
    showToast(res.ok ? `已恢复 ${res.restoredChannels ?? 0} 频道 / ${res.restoredScripts ?? 0} 脚本` : (res.error ?? '恢复失败'));
    await loadChannels();
    await loadScripts();
  });
  body.querySelector('#sc-add')?.addEventListener('click', () => {
    state.modal = { kind: 'script' };
    renderModal();
  });
  body.querySelectorAll<HTMLButtonElement>('[data-stoggle]').forEach((b) =>
    b.addEventListener('click', async () => {
      await apiFetch('/api/scripts', {
        method: 'POST',
        body: JSON.stringify({ action: 'toggle', id: b.dataset.stoggle!, enabled: b.dataset.sen === '1' })
      });
      await loadScripts();
    })
  );
  body.querySelectorAll<HTMLButtonElement>('[data-sedit]').forEach((b) =>
    b.addEventListener('click', () => {
      const item = state.scripts.find((s) => s.id === b.dataset.sedit);
      if (item) {
        state.modal = { kind: 'script', item };
        renderModal();
      }
    })
  );
  body.querySelectorAll<HTMLButtonElement>('[data-sdel]').forEach((b) =>
    b.addEventListener('click', async () => {
      await apiFetch('/api/scripts', {
        method: 'POST',
        body: JSON.stringify({ action: 'delete', id: b.dataset.sdel! })
      });
      await loadScripts();
    })
  );
  body.querySelector('#sys-restore')?.addEventListener('click', async () => {
    const res = await apiFetch<{ ok: boolean; restoredChannels?: number }>('/api/system/restore-builtin', {
      method: 'POST',
      body: JSON.stringify({ syncRemote: true })
    });
    showToast(res.ok ? `已恢复内置 ${res.restoredChannels ?? 0} 个频道` : '恢复失败');
    await loadChannels();
  });
  body.querySelector('#sys-reset')?.addEventListener('click', async () => {
    if (!confirm('确认重置全部自定义配置为默认状态？')) return;
    await apiFetch('/api/system/reset', { method: 'POST' });
    showToast('已重置为默认配置');
    await loadChannels();
    await loadScripts();
  });
}

function renderModal(): void {
  const root = document.getElementById('modal-root')!;
  if (!state.modal) {
    root.innerHTML = '';
    return;
  }
  if (state.modal.kind === 'channel') {
    const ch = state.modal.item;
    const src = ch?.sources?.[0];
    root.innerHTML = `
      <div class="modal-mask">
        <div class="glass modal">
          <h2 style="margin-top:0;">${ch ? '编辑频道' : '新增频道'}</h2>
          <label>频道名称</label>
          <input id="m-name" value="${esc(ch?.name ?? '')}" />
          <label>分组</label>
          <input id="m-group" value="${esc(ch?.group ?? '我的网页台')}" />
          <label>播放地址</label>
          <input id="m-url" value="${esc(src?.url ?? '')}" placeholder="https://..." />
          <label>引擎</label>
          <select id="m-eng">
            <option value="AUTO" ${!src || src.engine === 'AUTO' ? 'selected' : ''}>AUTO</option>
            <option value="EXO" ${src?.engine === 'EXO' ? 'selected' : ''}>EXO</option>
            <option value="WEB" ${src?.engine === 'WEB' ? 'selected' : ''}>WEB</option>
          </select>
          <label>User-Agent（可选）</label>
          <input id="m-ua" value="${esc(src?.userAgent ?? '')}" />
          <label>Referer（可选）</label>
          <input id="m-ref" value="${esc(src?.referer ?? '')}" />
          <div class="grid-2" style="margin-top:14px;">
            <button id="m-cancel" class="btn">取消</button>
            <button id="m-save" class="btn primary">保存</button>
          </div>
        </div>
      </div>
    `;
    root.querySelector('#m-cancel')?.addEventListener('click', () => { state.modal = null; renderModal(); });
    root.querySelector('#m-save')?.addEventListener('click', async () => {
      const name = (root.querySelector('#m-name') as HTMLInputElement).value.trim();
      const group = (root.querySelector('#m-group') as HTMLInputElement).value.trim();
      const url = (root.querySelector('#m-url') as HTMLInputElement).value.trim();
      const engine = (root.querySelector('#m-eng') as HTMLSelectElement).value;
      const userAgent = (root.querySelector('#m-ua') as HTMLInputElement).value.trim();
      const referer = (root.querySelector('#m-ref') as HTMLInputElement).value.trim();
      const res = await apiFetch<{ ok: boolean; error?: string }>('/api/channels', {
        method: 'POST',
        body: JSON.stringify({
          action: 'upsert',
          channel: {
            id: ch?.id ?? '',
            name,
            group,
            sources: [{ url, engine, userAgent, referer, label: '线路1' }]
          }
        })
      });
      if (res.ok) {
        state.modal = null;
        renderModal();
        showToast('已保存频道');
        await loadChannels();
      } else {
        showToast(res.error ?? '保存失败');
      }
    });
  } else {
    const sc = state.modal.item;
    root.innerHTML = `
      <div class="modal-mask">
        <div class="glass modal">
          <h2 style="margin-top:0;">${sc ? '编辑脚本' : '新增脚本'}</h2>
          <label>脚本名称</label>
          <input id="ms-name" value="${esc(sc?.name ?? '')}" />
          <label>匹配规则</label>
          <input id="ms-match" value="${esc(sc?.matchPattern ?? '*')}" />
          <label>JavaScript 代码</label>
          <textarea id="ms-code" style="min-height:140px;font-family:monospace;">${esc(sc?.jsCode ?? '')}</textarea>
          <div class="grid-2" style="margin-top:14px;">
            <button id="ms-cancel" class="btn">取消</button>
            <button id="ms-save" class="btn primary">保存</button>
          </div>
        </div>
      </div>
    `;
    root.querySelector('#ms-cancel')?.addEventListener('click', () => { state.modal = null; renderModal(); });
    root.querySelector('#ms-save')?.addEventListener('click', async () => {
      const name = (root.querySelector('#ms-name') as HTMLInputElement).value.trim();
      const matchPattern = (root.querySelector('#ms-match') as HTMLInputElement).value.trim();
      const jsCode = (root.querySelector('#ms-code') as HTMLTextAreaElement).value;
      const res = await apiFetch<{ ok: boolean; error?: string }>('/api/scripts', {
        method: 'POST',
        body: JSON.stringify({
          script: { id: sc?.id ?? '', name, matchPattern, jsCode, enabled: sc?.enabled ?? true }
        })
      });
      if (res.ok) {
        state.modal = null;
        renderModal();
        showToast('脚本已保存');
        await loadScripts();
      } else {
        showToast(res.error ?? '保存失败');
      }
    });
  }
}

buildShell();
void loadStatus();
void loadChannels();
realtime.start();

fallbackPollTimer = window.setInterval(() => {
  if (!state.wsConnected) void loadStatus();
}, 4000);

window.addEventListener('beforeunload', () => {
  realtime.stop();
  if (fallbackPollTimer !== null) window.clearInterval(fallbackPollTimer);
});
