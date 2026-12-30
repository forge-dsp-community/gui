// CamillaDSP on the head unit (#48): the websocket client against a mock of camilladsp, the safety
// check (never louder), bypass, the FIR per rate and putting the processing back after a restart.
import { beforeEach, describe, expect, it } from "vitest";
import { CamillaClient, readStatus, type WsLike } from "../src/lib/camilla/client";
import { atRate, checkSafe, firParamsOf, firProcessing, FIR_DEFAULT, isBypassed, mergeProcessing, parseProcessing, processingOf,
  resolveName, withBypass, type CamillaConfig } from "../src/lib/camilla/config";
import { apply, camilla, setCamillaFactory, setKept, startCamillaWatch, stopCamillaWatch, validate } from "../src/lib/camilla/state.svelte";

const base = (rate = 48000): CamillaConfig => ({
  title: "avant4 passthrough", description: null,
  devices: { samplerate: rate, chunksize: 1024, volume_limit: 0, enable_rate_adjust: true, capture: { type: "Alsa", channels: 2, device: "hw:2,1,0", format: "S32_LE" },
    playback: { type: "Alsa", channels: 2, device: "hw:1,0", format: "S32_LE" } },
  filters: null, mixers: null, processors: null, pipeline: [],
});

/** a camilladsp in memory: answers like the websocket server of 4.1 (one reply per request, in order) */
class Mock implements WsLike {
  static all: Mock[] = [];
  static config = base();
  static files = new Set<string>();
  static up = true;
  readyState = 0;
  sent: unknown[] = [];
  onopen: ((ev: unknown) => void) | null = null;
  onclose: ((ev: unknown) => void) | null = null;
  onerror: ((ev: unknown) => void) | null = null;
  onmessage: ((ev: { data: unknown }) => void) | null = null;
  constructor(public url: string) {
    Mock.all.push(this);
    setTimeout(() => {
      if (!Mock.up) { this.readyState = 3; this.onerror?.({}); this.onclose?.({}); return; }
      this.readyState = 1; this.onopen?.({});
    }, 1);
  }
  close() { if (this.readyState === 3) return; this.readyState = 3; setTimeout(() => this.onclose?.({}), 0); }
  send(data: string) {
    const m = JSON.parse(data) as string | Record<string, unknown>;
    this.sent.push(m);
    const [cmd, arg] = typeof m === "string" ? [m, undefined] : Object.entries(m)[0];
    const ok = (value?: unknown) => ({ result: "Ok", ...(value === undefined ? {} : { value }) });
    let r: unknown;
    switch (cmd) {
      case "GetVersion": r = ok("4.1.3"); break;
      case "GetState": r = ok("Running"); break;
      case "GetStopReason": r = ok("None"); break;
      case "GetCaptureRate": r = ok(Mock.config.devices.samplerate); break;
      case "GetBufferLevel": r = ok(812); break;
      case "GetClippedSamples": r = ok(0); break;
      case "GetProcessingLoad": r = ok(3.2); break;
      case "GetRateAdjust": r = ok(1.0001); break;
      case "GetVolume": r = ok(0); break;
      case "GetMute": r = ok(false); break;
      case "GetSignalLevelsSinceLast": r = ok({ capture_peak: [-12, -13], capture_rms: [-20, -21], playback_peak: [-15, -16], playback_rms: [-23, -24] }); break;
      case "GetConfigJson": r = ok(JSON.stringify(Mock.config)); break;
      case "SetConfigJson": case "ValidateConfigJson": {
        const c = JSON.parse(String(arg)) as CamillaConfig;
        const missing = Object.values((c.filters ?? {}) as Record<string, { type: string; parameters: { filename?: string } }>)
          .filter((f) => f.type === "Conv").map((f) => resolveName(f.parameters.filename!, Number(c.devices.samplerate))).find((f) => !Mock.files.has(f));
        if (missing) r = { result: { ConfigValidationError: `Could not open coefficient file '${missing}'` } };
        else { if (cmd === "SetConfigJson") Mock.config = c; r = ok(cmd === "ValidateConfigJson" ? JSON.stringify(c) : undefined); }
        break;
      }
      default: r = { result: "InvalidRequestError" };
    }
    setTimeout(() => this.onmessage?.({ data: JSON.stringify({ [cmd]: r }) }), 0);
  }
}
const factory = (u: string) => new Mock(u);
const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));
const until = async (f: () => boolean, ms = 2000) => { const t0 = Date.now(); while (!f()) { if (Date.now() - t0 > ms) throw new Error("timeout"); await sleep(5); } };

beforeEach(() => {
  Mock.all = []; Mock.config = base(); Mock.up = true;
  Mock.files = new Set(["44100", "48000", "96000"].flatMap((r) => [`/data/vendor/camilladsp/coeffs/fir_${r}_L.wav`, `/data/vendor/camilladsp/coeffs/fir_${r}_R.wav`]));
});

describe("websocket client", () => {
  it("sends commands as JSON and matches replies in order", async () => {
    const c = new CamillaClient("ws://127.0.0.1:1234", factory);
    await c.connect();
    const [v, st] = await Promise.all([c.request("GetVersion"), c.request("GetState")]);
    expect([v, st]).toEqual(["4.1.3", "Running"]);
    await c.request("SetConfigJson", JSON.stringify(base(96000)));
    expect(Mock.all[0].sent.slice(-1)[0]).toEqual({ SetConfigJson: JSON.stringify(base(96000)) });
    const s = await readStatus(c);
    expect(s).toMatchObject({ version: "4.1.3", state: "Running", rate: 96000, buffer: 812, clipped: 0 });
    expect(s.levels?.playback_rms).toEqual([-23, -24]);
    c.close();
  });
  it("turns error results into errors", async () => {
    const c = new CamillaClient("ws://x", factory);
    await c.connect();
    await expect(c.request("Nonsense")).rejects.toThrow("InvalidRequestError");
    const bad = { ...base(), filters: { f: { type: "Conv", parameters: { type: "Wav", filename: "/none.wav" } } } };
    await expect(c.request("SetConfigJson", JSON.stringify(bad))).rejects.toThrow(/ConfigValidationError: Could not open/);
  });
  it("fails when nothing listens, and open requests fail on close", async () => {
    Mock.up = false;
    await expect(new CamillaClient("ws://x", factory, 200).connect()).rejects.toThrow();
    Mock.up = true;
    const c = new CamillaClient("ws://x", factory);
    await c.connect();
    const p = c.request("GetState");
    Mock.all.at(-1)!.close();
    // the reply may still come before the close; either way the request settles
    await p.catch(() => {});
    await expect(c.request("GetState")).rejects.toThrow("not connected");
  });
});

describe("reactive proxies", () => {
  it("copies what the page holds as $state (structuredClone refuses a proxy)", () => {
    const px = new Proxy(base(), {});
    expect(() => structuredClone(px)).toThrow();
    expect(withBypass(px, true)).toEqual(withBypass(base(), true));
    expect(mergeProcessing(px, firProcessing(FIR_DEFAULT))).toEqual(mergeProcessing(base(), firProcessing(FIR_DEFAULT)));
    expect(processingOf(px)).toEqual(processingOf(base()));
  });
});

describe("never louder (checkSafe)", () => {
  it("takes the service's pass-through and the FIR correction", () => {
    expect(checkSafe(base())).toEqual([]);
    expect(checkSafe(mergeProcessing(base(), firProcessing(FIR_DEFAULT)))).toEqual([]);
  });
  it("refuses a missing or positive volume_limit", () => {
    expect(checkSafe({ ...base(), devices: { ...base().devices, volume_limit: null } })[0].key).toBe("camilla.badLimit");
    expect(checkSafe({ ...base(), devices: { ...base().devices, volume_limit: 3 } })[0].key).toBe("camilla.badLimit");
  });
  it("refuses positive gains, boosts and loud mixer sums", () => {
    const c = (filters: object, mixers: object | null = null) => checkSafe({ ...base(), filters, mixers } as CamillaConfig).map((p) => p.key);
    expect(c({ g: { type: "Gain", parameters: { gain: 1.5, scale: "dB" } } })).toEqual(["camilla.badGain"]);
    expect(c({ g: { type: "Gain", parameters: { gain: 1.2, scale: "linear" } } })).toEqual(["camilla.badGain"]);
    expect(c({ g: { type: "Gain", parameters: { gain: 0.5, scale: "linear" } } })).toEqual([]);
    expect(c({ g: { type: "Gain", parameters: { gain: -0.5, scale: "linear" } } })).toEqual([]);
    expect(c({ eq: { type: "Biquad", parameters: { type: "Peaking", freq: 100, q: 1, gain: 4 } } })).toEqual(["camilla.badGain"]);
    expect(c({ eq: { type: "Biquad", parameters: { type: "Peaking", freq: 100, q: 1, gain: -4 } } })).toEqual([]);
    expect(c({ geq: { type: "BiquadCombo", parameters: { type: "GraphicEqualizer", gains: [0, -1, 2] } } })).toEqual(["camilla.badGain"]);
    expect(c({ l: { type: "Loudness", parameters: { reference_level: -20 } } })).toEqual(["camilla.badFilter"]);
    expect(c({ v: { type: "Volume", parameters: { fader: "Aux1" } } })).toEqual(["camilla.badFilter"]);
    expect(c({ v: { type: "Volume", parameters: { fader: "Aux1", limit: 0 } } })).toEqual([]);
    const sum = { m: { channels: { in: 2, out: 2 }, mapping: [{ dest: 0, sources: [{ channel: 0, gain: 0 }, { channel: 1, gain: 0 }] }] } };
    expect(c({}, sum)).toEqual(["camilla.badMixer"]);
    const half = { m: { channels: { in: 2, out: 2 }, mapping: [{ dest: 0, sources: [{ channel: 0, gain: -6.03 }, { channel: 1, gain: -6.03 }] }] } };
    expect(c({}, half)).toEqual([]);
    expect(checkSafe({ ...base(), processors: { c: { type: "Compressor", parameters: { makeup_gain: 3 } } } } as CamillaConfig).map((p) => p.key)).toEqual(["camilla.badGain"]);
  });
  it("never raises volume_limit when merging, and the headroom stays <= 0 dB", () => {
    const loud = { ...base(), devices: { ...base().devices, volume_limit: 6 } };
    expect(mergeProcessing(loud, {}).devices.volume_limit).toBe(0);
    expect((firProcessing({ ...FIR_DEFAULT, headroom: 4 }).filters as Record<string, { parameters: { gain: number } }>).headroom.parameters.gain).toBe(0);
  });
});

describe("configuration helpers", () => {
  it("bypass switches the filter steps only", () => {
    const c = mergeProcessing(base(), firProcessing(FIR_DEFAULT));
    expect(isBypassed(c)).toBe(false);
    const b = withBypass(c, true);
    expect(isBypassed(b)).toBe(true);
    expect(isBypassed(withBypass(b, false))).toBe(false);
    expect(isBypassed(base())).toBe(null);
    expect(isBypassed(c)).toBe(false);   // the original stays
  });
  it("FIR per rate: the placeholder, the parameters back, validation at another rate", () => {
    expect(resolveName(FIR_DEFAULT.left, 88200)).toBe("/data/vendor/camilladsp/coeffs/fir_88200_L.wav");
    const c = mergeProcessing(base(), firProcessing({ ...FIR_DEFAULT, headroom: -4.5 }));
    expect(firParamsOf(c)).toEqual({ ...FIR_DEFAULT, headroom: -4.5 });
    expect(atRate(c, 96000).devices.samplerate).toBe(96000);
    expect(c.devices.samplerate).toBe(48000);
  });
  it("keeps only the processing part of a file", () => {
    const r = parseProcessing(JSON.stringify({ ...base(96000), devices: { samplerate: 96000 }, pipeline: [{ type: "Filter", channels: [0], names: ["x"] }], filters: { x: { type: "Gain", parameters: { gain: -1 } } } }));
    expect("proc" in r && Object.keys(r.proc).sort()).toEqual(["filters", "pipeline"]);
    expect("error" in parseProcessing("{nope")).toBe(true);
    expect("error" in parseProcessing(JSON.stringify({ devices: {} }))).toBe(true);
  });
});

describe("state: detection, apply, after a restart", () => {
  beforeEach(() => { setCamillaFactory(factory); setKept(null); });
  it("is found when the websocket answers, applies only safe processing, puts it back after a restart", async () => {
    startCamillaWatch(true);
    await until(() => camilla.connected && !!camilla.config);
    expect(camilla.seen).toBe(true);
    // louder: refused, nothing sent
    const loud = { filters: { g: { type: "Gain", parameters: { gain: 2 } } }, pipeline: [{ type: "Filter", channels: [0, 1], names: ["g"] }] };
    expect(await apply(loud, true)).toMatch(/camilla.badGain/);
    expect(Mock.config.pipeline).toEqual([]);
    // the FIR: validated per rate (88.2 kHz has no files here), then applied and kept
    const fir = firProcessing(FIR_DEFAULT);
    const full = mergeProcessing(camilla.config!, fir);
    expect(await validate(atRate(full, 96000))).toBe("");
    expect(await validate(atRate(full, 88200))).toMatch(/fir_88200_L/);
    expect(await apply(fir, true)).toBe("");
    expect(processingOf(Mock.config)).toEqual(processingOf(full));
    expect(camilla.kept).toEqual(processingOf(full));
    // rate change: the service starts camilladsp again from its template (96 kHz, no filters)
    Mock.config = base(96000);
    Mock.all.forEach((m) => m.close());
    await until(() => Mock.config.devices.samplerate === 96000 && (Mock.config.pipeline as unknown[]).length === 4, 8000);
    expect(firParamsOf(Mock.config)).toEqual(FIR_DEFAULT);
    expect(Mock.config.devices.volume_limit).toBe(0);
    stopCamillaWatch();
  }, 15000);
});
