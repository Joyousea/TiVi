export interface SourceStatusOption {
  index: number;
  label: string;
  engine: string;
  health: string;
}

export interface PlayerStatusSnapshot {
  channelId: string;
  channelName: string;
  channelGroup: string;
  channelNumber: number;
  totalChannels: number;
  favoriteCount: number;
  isFavorite: boolean;
  sourceIndex: number;
  sourceTotal: number;
  sourceLabel: string;
  sourceHealth: string;
  engineType: string;
  quality: string;
  isPaused: boolean;
  isMuted: boolean;
  isRawMode: boolean;
  volumePercent: number;
  brightnessPercent: number;
  resizeModeLabel: string;
  decoderLabel: string;
  webRenderLabel: string;
  autoTakeoverLabel: string;
  sleepTimerRemainingMinutes: number;
  currentProgram: string;
  nextProgram: string;
  previousChannelId: string;
  previousChannelName: string;
  previousChannelNumber: number;
  isRecording: boolean;
  recordingChannelId: string;
  recordingChannelName: string;
  recordingDurationSec: number;
  recordingBytes: number;
  recordingReconnectCount: number;
  recordingFormat: string;
  sources: SourceStatusOption[];
}

export interface StatusResponse {
  ok: boolean;
  engine?: string;
  wsEnabled?: boolean;
  wsClients?: number;
  status: PlayerStatusSnapshot;
  channelCount: number;
  sourceCount: number;
  favoriteCount: number;
  favorites: string[];
  lastSyncTimestampMs: number;
  subscriptionCount: number;
  dismissedBuiltinChannels: number;
  dismissedBuiltinSources: number;
  activeClients: number;
  uptimeSec: number;
  port: number;
}

export interface ChannelSourceItem {
  url: string;
  engine: string;
  userAgent: string;
  referer: string;
  label: string;
  health?: string;
}

export interface ChannelItem {
  number: number;
  id: string;
  name: string;
  group: string;
  logo: string;
  sourceType: string;
  isFavorite: boolean;
  currentProgram: string;
  sources: ChannelSourceItem[];
}

export interface ScriptItem {
  id: string;
  name: string;
  matchPattern: string;
  jsCode: string;
  enabled: boolean;
}

export interface RecordingEntry {
  id: string;
  channelName: string;
  status?: string;
  durationSec?: number;
  fileSizeBytes?: number;
  format?: string;
  createdAtMs?: number;
}

export interface DvrSettings {
  format?: string;
  keepOriginalAfterRemux?: boolean;
  qualityPolicy?: string;
  reconnectPolicy?: string;
  minFreeSpaceMb?: number;
}

export async function apiFetch<T = Record<string, unknown>>(
  path: string,
  options?: RequestInit
): Promise<T> {
  const res = await fetch(path, {
    ...options,
    headers: {
      Accept: 'application/json',
      ...(options?.body ? { 'Content-Type': 'application/json' } : {}),
      ...(options?.headers ?? {})
    }
  });
  const text = await res.text();
  let data: Record<string, unknown> = {};
  try {
    data = text ? JSON.parse(text) : {};
  } catch {
    throw new Error(`HTTP ${res.status}`);
  }
  if (!res.ok && data.ok === undefined) {
    throw new Error(String(data.error ?? `HTTP ${res.status}`));
  }
  return data as T;
}

export class RealtimeClient {
  private ws: WebSocket | null = null;
  private reconnectTimer: number | null = null;
  private pingTimer: number | null = null;
  private closed = false;
  public connected = false;
  public rttMs: number | null = null;

  constructor(
    private readonly onStatus: (status: StatusResponse) => void,
    private readonly onEvent: (event: string, message?: string) => void,
    private readonly onConnectionChange: (connected: boolean, rttMs: number | null) => void
  ) {}

  start(): void {
    this.closed = false;
    this.connect();
  }

  stop(): void {
    this.closed = true;
    if (this.reconnectTimer !== null) window.clearTimeout(this.reconnectTimer);
    if (this.pingTimer !== null) window.clearInterval(this.pingTimer);
    this.ws?.close();
    this.ws = null;
  }

  private connect(): void {
    if (this.closed) return;
    const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
    const wsUrl = `${proto}//${location.host}/ws`;
    try {
      const ws = new WebSocket(wsUrl);
      this.ws = ws;
      ws.onopen = () => {
        this.connected = true;
        this.onConnectionChange(true, this.rttMs);
        this.sendPing();
        if (this.pingTimer !== null) window.clearInterval(this.pingTimer);
        this.pingTimer = window.setInterval(() => this.sendPing(), 8000);
      };
      ws.onmessage = (ev) => {
        try {
          const msg = JSON.parse(String(ev.data)) as {
            type?: string;
            payload?: StatusResponse;
            event?: string;
            message?: string;
            clientTs?: number;
          };
          if (msg.type === 'status' && msg.payload) {
            this.onStatus(msg.payload);
          } else if (msg.type === 'pong' && typeof msg.clientTs === 'number') {
            this.rttMs = Math.max(0, Date.now() - msg.clientTs);
            this.onConnectionChange(true, this.rttMs);
          } else if (msg.type === 'event' && msg.event) {
            this.onEvent(msg.event, msg.message);
          }
        } catch {
          // ignore malformed frame
        }
      };
      ws.onerror = () => {
        ws.close();
      };
      ws.onclose = () => {
        this.connected = false;
        if (this.pingTimer !== null) {
          window.clearInterval(this.pingTimer);
          this.pingTimer = null;
        }
        this.onConnectionChange(false, this.rttMs);
        if (!this.closed) {
          this.reconnectTimer = window.setTimeout(() => this.connect(), 2500);
        }
      };
    } catch {
      this.connected = false;
      this.onConnectionChange(false, null);
      this.reconnectTimer = window.setTimeout(() => this.connect(), 3000);
    }
  }

  private sendPing(): void {
    if (this.ws?.readyState === WebSocket.OPEN) {
      this.ws.send(JSON.stringify({ type: 'ping', clientTs: Date.now() }));
    }
  }

  sendCommand(command: string, extra?: { channelId?: string; value?: number }): boolean {
    if (this.ws?.readyState === WebSocket.OPEN) {
      this.ws.send(
        JSON.stringify({
          type: 'command',
          command,
          ...(extra?.channelId ? { channelId: extra.channelId } : {}),
          ...(extra?.value !== undefined ? { value: extra.value } : {})
        })
      );
      return true;
    }
    return false;
  }
}
