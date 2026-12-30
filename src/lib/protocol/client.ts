import type { Transport } from "../transport/types";
import { parseAnswer, type Answer } from "./answer";
import { getLine, setLine, setLineRaw, type LineOptions, type Target, type Value } from "./request";

/** what reading and writing a device needs */
export interface ForgeLink {
  get(reg: string, o?: LineOptions): Promise<Answer[]>;
  set(reg: string, v: Value, o?: LineOptions): Promise<Answer[]>;
  setRaw(reg: string, valueText: string, o?: LineOptions): Promise<Answer[]>;
  readonly garbled: number;
}

/**
 * One request at a time, as the firmware handles one line after another. A request is done on
 * the first answer for its register (or an error); wildcard requests (`.*`) collect lines until
 * the device is quiet for `quietMs`. Events and unrelated lines go to the listeners.
 */
export class ForgeClient {
  private queue: Promise<unknown> = Promise.resolve();
  private pending: { fn: (a: Answer) => void; device: number | null } | null = null;
  /** the device in the RS485 chain the requests go to (1 = the one at this port, #15) */
  target: Target = 1;
  private listeners = new Set<(a: Answer) => void>();
  private rawListeners = new Set<(line: string, dir: "rx" | "tx") => void>();

  /** quietMs: a wildcard answer is complete after this long without a line (shorter at a fast rate) */
  constructor(private t: Transport, private timeoutMs = 1500, public quietMs = 200) {
    t.onLine((l) => this.onLine(l));
  }

  onAnswer(fn: (a: Answer) => void) { this.listeners.add(fn); return () => this.listeners.delete(fn); }
  /** requests in a row that got no line at all (reset by any answer): the line may be at another rate */
  misses = 0;
  /** lines so far that are no answer of the protocol: disturbed on the way */
  garbled = 0;
  private missListeners = new Set<(n: number) => void>();
  onMiss(fn: (n: number) => void) { this.missListeners.add(fn); return () => this.missListeners.delete(fn); }
  onRaw(fn: (line: string, dir: "rx" | "tx") => void) { this.rawListeners.add(fn); return () => this.rawListeners.delete(fn); }

  get(reg: string, o?: LineOptions) { const x = this.opts(o); return this.request(getLine(reg, x), reg, o?.timeoutMs, x.target, o?.until); }
  set(reg: string, v: Value, o?: LineOptions) { const x = this.opts(o); return this.request(setLine(reg, v, x), reg, o?.timeoutMs, x.target); }
  setRaw(reg: string, valueText: string, o?: LineOptions) { const x = this.opts(o); return this.request(setLineRaw(reg, valueText, x), reg, o?.timeoutMs, x.target); }
  /** the same line, spoken to one Forge of the chain (#30) */
  at(target: Target): ForgeLink {
    const c = this;
    return {
      get: (reg, o) => c.get(reg, { ...o, target }), set: (reg, v, o) => c.set(reg, v, { ...o, target }), setRaw: (reg, v, o) => c.setRaw(reg, v, { ...o, target }),
      get garbled() { return c.garbled; },
    };
  }
  /** raw line from a console; resolves with the answers seen until quiet */
  send(line: string) { return this.request(line.endsWith("\n") ? line : line + "\r\n", "*"); }
  private opts(o?: LineOptions): LineOptions & { target: Target } { return { ...o, target: o?.target ?? this.target }; }

  private onLine(line: string) {
    for (const f of this.rawListeners) f(line, "rx");
    const a = parseAnswer(line);
    if (!a) { if (line.trim()) this.garbled++; return; }
    this.misses = 0;
    // an answer of another device of the chain (or an event) does not end the request
    if (this.pending && a.kind !== "event" && (this.pending.device === null || a.device === this.pending.device)) this.pending.fn(a);
    else for (const f of this.listeners) f(a);
  }

  private request(line: string, reg: string, timeoutMs = this.timeoutMs, target?: Target, until?: string): Promise<Answer[]> {
    const device = typeof target === "number" ? target : null;
    const run = () =>
      new Promise<Answer[]>((resolve, reject) => {
        const got: Answer[] = [];
        const wild = reg.includes("*");
        let timer = setTimeout(() => finish(new Error(`timeout: ${line.trim()}`)), timeoutMs);
        const finish = (err?: Error) => {
          clearTimeout(timer);
          this.pending = null;
          if (err && got.length === 0 && /^timeout/.test(err.message)) {
            this.misses++;
            for (const f of this.missListeners) f(this.misses);
          }
          if (err && got.length === 0) reject(err);
          else resolve(got);
        };
        this.pending = { device, fn: (a) => {
          // a line for another register (left over from before: the answer to an earlier request
          // that timed out, lines of a page that was reloaded) does not end a single request; taking
          // it would shift every following answer by one
          // the same for an error line of another register (#42: while the Android app connected, the Forge
          // answered garbled lines with "unknown command"; such a line ended whatever request was
          // waiting, which then counted as "not known" and was not asked again)
          const prefix = reg.endsWith("*") ? reg.slice(0, -1) : reg;
          const foreignError = a.kind === "error" && a.register !== "" && a.register !== reg && !a.register.startsWith(prefix)
            && !(until && a.register === until);
          if ((!wild && !until && a.kind !== "error" && a.register !== reg) || foreignError) {
            for (const f of this.listeners) f(a);
            return;
          }
          got.push(a);
          if (a.kind === "error") return finish();
          if (!wild && a.register === reg) return finish();
          if (until) {   // ends with that line; meanwhile each line may take up to timeoutMs
            if (a.register === until) return finish();
            clearTimeout(timer);
            timer = setTimeout(() => finish(), timeoutMs);
            return;
          }
          clearTimeout(timer);
          timer = setTimeout(() => finish(), this.quietMs);
        } };
        for (const f of this.rawListeners) f(line, "tx");
        this.t.write(line).catch((e) => finish(e instanceof Error ? e : new Error(String(e))));
      });
    const p = this.queue.then(run, run);
    this.queue = p.catch(() => undefined);
    return p;
  }
}
