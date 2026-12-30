// CamillaDSP (#48): the websocket API of camilladsp (JSON, https://github.com/HEnquist/camilladsp,
// websocket.md, version 4.x). A command without argument goes as a JSON string ("GetState"), one with
// argument as an object with one key ({"SetConfigJson": "…"}); every reply is {"<Command>": {result,
// value?}}, result "Ok" or an error (a string or {"ConfigValidationError": "text"}). camilladsp answers
// in order, so replies are matched to the oldest open request of the same command.

/** the part of WebSocket the client needs (a mock in the tests) */
export interface WsLike {
  readyState: number;
  send(data: string): void;
  close(): void;
  onopen: ((ev: unknown) => void) | null;
  onclose: ((ev: unknown) => void) | null;
  onerror: ((ev: unknown) => void) | null;
  onmessage: ((ev: { data: unknown }) => void) | null;
}
export type WsFactory = (url: string) => WsLike;

/** the port of camilladsp on the head unit (the ROM starts it with "-a 127.0.0.1 -p 1234") */
export const CAMILLA_PORT = 1234;
export const camillaUrl = (port = CAMILLA_PORT) => `ws://127.0.0.1:${port}`;

export class CamillaError extends Error {
  constructor(public command: string, public reason: string) { super(`${command}: ${reason}`); }
}

/** text of a non-Ok result: "InvalidFaderError" or {"ConfigValidationError": "…"} */
export function resultText(r: unknown): string {
  if (typeof r === "string") return r;
  if (r && typeof r === "object") {
    const [k, v] = Object.entries(r as Record<string, unknown>)[0] ?? ["?", ""];
    return v ? `${k}: ${String(v)}` : k;
  }
  return String(r);
}

interface Pending { resolve(v: unknown): void; reject(e: Error): void; timer: ReturnType<typeof setTimeout> }

export class CamillaClient {
  private ws: WsLike | null = null;
  private pending = new Map<string, Pending[]>();
  private closeFns: (() => void)[] = [];

  constructor(private url: string, private factory: WsFactory = (u) => new WebSocket(u) as unknown as WsLike, private timeoutMs = 3000) {}

  get open() { return this.ws?.readyState === 1; }

  /** opens the socket; rejects if nothing answers within the timeout (camilladsp not running) */
  connect(): Promise<void> {
    return new Promise((resolve, reject) => {
      let done = false;
      const ws = this.factory(this.url);
      this.ws = ws;
      const timer = setTimeout(() => { if (!done) { done = true; try { ws.close(); } catch { /* gone */ } reject(new Error("timeout")); } }, this.timeoutMs);
      ws.onopen = () => { if (!done) { done = true; clearTimeout(timer); resolve(); } };
      ws.onerror = () => { if (!done) { done = true; clearTimeout(timer); reject(new Error("no connection")); } };
      ws.onclose = () => {
        if (!done) { done = true; clearTimeout(timer); reject(new Error("closed")); }
        if (this.ws === ws) this.ws = null;
        this.failAll("closed");
        const f = [...this.closeFns];
        f.forEach((x) => x());
      };
      ws.onmessage = (ev) => this.onMessage(ev.data);
    });
  }

  onClose(fn: () => void) { this.closeFns.push(fn); }

  close() {
    const ws = this.ws;
    this.ws = null;
    this.closeFns = [];
    this.failAll("closed");
    try { ws?.close(); } catch { /* gone */ }
  }

  private failAll(why: string) {
    for (const [cmd, list] of this.pending) for (const p of list) { clearTimeout(p.timer); p.reject(new CamillaError(cmd, why)); }
    this.pending.clear();
  }

  private onMessage(data: unknown) {
    let msg: Record<string, { result?: unknown; value?: unknown }>;
    try { msg = JSON.parse(String(data)); } catch { return; }
    if (!msg || typeof msg !== "object") return;
    for (const [cmd, body] of Object.entries(msg)) {
      const list = this.pending.get(cmd);
      const p = list?.shift();
      if (!p) continue;
      if (!list!.length) this.pending.delete(cmd);
      clearTimeout(p.timer);
      if (body?.result === "Ok") p.resolve(body.value);
      else p.reject(new CamillaError(cmd, resultText(body?.result)));
    }
  }

  /** one command; resolves with its value (undefined for commands without one) */
  request<T = unknown>(command: string, arg?: unknown): Promise<T> {
    const ws = this.ws;
    if (!ws || ws.readyState !== 1) return Promise.reject(new CamillaError(command, "not connected"));
    return new Promise<T>((resolve, reject) => {
      const timer = setTimeout(() => {
        const list = this.pending.get(command);
        const i = list?.indexOf(p) ?? -1;
        if (i >= 0) list!.splice(i, 1);
        reject(new CamillaError(command, "timeout"));
      }, this.timeoutMs);
      const p: Pending = { resolve: resolve as (v: unknown) => void, reject, timer };
      const list = this.pending.get(command) ?? [];
      list.push(p);
      this.pending.set(command, list);
      ws.send(JSON.stringify(arg === undefined ? command : { [command]: arg }));
    });
  }
}

/** what the status part of the page shows */
export interface CamillaStatus {
  version: string;
  state: string;
  stopReason: string;
  rate: number;
  configRate: number;
  buffer: number;
  clipped: number;
  load: number;
  rateAdjust: number;
  volume: number;
  mute: boolean;
  levels: { capture_peak: number[]; capture_rms: number[]; playback_peak: number[]; playback_rms: number[] } | null;
}

/** the state, read in one round (the requests go out together, camilladsp answers in order) */
export async function readStatus(c: CamillaClient, version = ""): Promise<Omit<CamillaStatus, "configRate">> {
  const opt = <T,>(p: Promise<T>, d: T) => p.catch(() => d);
  const [v, state, stopReason, rate, buffer, clipped, load, rateAdjust, volume, mute, levels] = await Promise.all([
    version ? Promise.resolve(version) : opt(c.request<string>("GetVersion"), ""),
    c.request<string>("GetState"),
    opt(c.request<unknown>("GetStopReason"), "None"),
    opt(c.request<number>("GetCaptureRate"), 0),
    opt(c.request<number>("GetBufferLevel"), 0),
    opt(c.request<number>("GetClippedSamples"), 0),
    opt(c.request<number>("GetProcessingLoad"), 0),
    opt(c.request<number>("GetRateAdjust"), 0),
    opt(c.request<number>("GetVolume"), 0),
    opt(c.request<boolean>("GetMute"), false),
    opt(c.request<CamillaStatus["levels"]>("GetSignalLevelsSinceLast"), null),
  ]);
  return { version: v, state, stopReason: resultText(stopReason), rate, buffer, clipped, load, rateAdjust, volume, mute, levels };
}
