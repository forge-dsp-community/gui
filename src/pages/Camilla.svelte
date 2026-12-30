<script lang="ts">
  // CamillaDSP on the head unit (#48, Android app only): state, levels, the FIR phase correction per
  // sample rate or a configuration file, bypass. Never louder: every configuration goes through
  // checkSafe (gains <= 0 dB, volume_limit <= 0 dB); the volume stays at the Forge.
  import { onDestroy } from "svelte";
  import { t, tk, tx } from "../lib/i18n/index.svelte";
  import { apply, camilla, refreshConfig, resetClipped, setCamillaPort, setKept, setProblemsText, validate, viewCamilla } from "../lib/camilla/state.svelte";
  import { atRate, convFiles, FIR_DEFAULT, firParamsOf, firProcessing, isBypassed, mergeProcessing, parseProcessing, processingOf,
    RATES, resolveName, withBypass, type FirParams, type Obj, type Problem } from "../lib/camilla/config";
  import { CAMILLA_PORT } from "../lib/camilla/client";

  setProblemsText((ps: Problem[]) => ps.map((p) => t(p.key, { at: p.at, v: p.value === undefined ? "–" : String(p.value).replace(".", ",") })).join(" "));
  viewCamilla(true);
  onDestroy(() => viewCamilla(false));

  const st = $derived(camilla.status);
  const cfg = $derived(camilla.config);
  const bypassed = $derived(cfg ? isBypassed(cfg) : null);
  const convs = $derived(cfg ? convFiles(cfg) : []);
  const activeFir = $derived(cfg ? firParamsOf(cfg) : null);
  const kind = $derived(!cfg ? "" : !(Array.isArray(cfg.pipeline) && cfg.pipeline.length) ? "pass" : activeFir ? "fir" : "own");
  const dec = (n: number, d = 1) => (Number.isFinite(n) ? n.toFixed(d).replace(".", ",") : "−∞");
  const khz = (r: number) => dec(r / 1000, r % 1000 ? 1 : 0);

  let fir = $state<FirParams>({ ...(firParamsOf(camilla.kept ?? {}) ?? FIR_DEFAULT) });
  let keep = $state(true);
  let msg = $state("");
  let busy = $state(false);
  let perRate = $state<Record<number, string>>({});
  let filed = $state<{ name: string; proc: Obj } | null>(null);

  async function run(f: () => Promise<string>, ok: string) {
    busy = true; msg = "";
    try { const e = await f(); msg = e ? t("camilla.failed", { e }) : ok; } catch (e) { msg = t("camilla.failed", { e: (e as Error).message }); } finally { busy = false; }
  }
  const setBypass = (on: boolean) => run(async () => (cfg ? apply(processingOf(withBypass(cfg, on)), keep) : "not connected"), on ? t("camilla.bypassOn") : t("camilla.bypassOff"));
  const loadFir = () => run(() => apply(firProcessing(fir), keep), t("camilla.loaded"));
  const passThrough = () => run(async () => { const e = await apply({ pipeline: [] }, false); if (!e) setKept(null); return e; }, t("camilla.passLoaded"));
  async function checkRates() {
    if (!cfg) return;
    busy = true; msg = ""; perRate = {};
    const full = mergeProcessing(cfg, firProcessing(fir));
    for (const r of RATES) perRate[r] = (await validate(atRate(full, r))) || "ok";
    busy = false;
  }
  async function pick(e: Event) {
    const f = (e.currentTarget as HTMLInputElement).files?.[0];
    (e.currentTarget as HTMLInputElement).value = "";
    if (!f) return;
    const r = parseProcessing(await f.text());
    if ("error" in r) { filed = null; msg = t("camilla.fileBad", { e: r.error }); return; }
    filed = { name: f.name, proc: r.proc };
    msg = "";
  }
  const loadFile = () => filed && run(() => apply(filed!.proc, keep), t("camilla.loaded"));
  const STATE: Record<string, string> = { Running: tk("camilla.stRunning"), Paused: tk("camilla.stPaused"), Inactive: tk("camilla.stInactive"),
    Starting: tk("camilla.stStarting"), Stalled: tk("camilla.stStalled") };
  const pct = (db: number) => `${Math.max(0, Math.min(100, ((db + 60) / 60) * 100))}%`;
</script>

<header class="head">
  <h2>CamillaDSP</h2>
  <p class="muted">{t("camilla.intro")}</p>
</header>

<section class="panel box" data-testid="camilla-status">
  <h3>{t("camilla.status")}</h3>
  {#if !camilla.connected || !st}
    <p class="small">{camilla.connected ? t("camilla.reading") : t("camilla.notReachable", { port: camilla.port })}</p>
  {:else}
    <div class="facts">
      <span>{t("camilla.state")} <b class:warn={st.state !== "Running"}>{tx(STATE[st.state] ?? st.state)}</b></span>
      <span>{t("camilla.rate")} <b class="num">{khz(st.configRate)} kHz</b>{#if st.rate && Math.abs(st.rate - st.configRate) > st.configRate * 0.01}<i class="warn"> ({t("camilla.measured")} {khz(st.rate)} kHz)</i>{/if}</span>
      <span>{t("camilla.buffer")} <b class="num">{st.buffer}</b></span>
      <span>{t("camilla.load")} <b class="num">{dec(st.load)} %</b></span>
      <span>{t("camilla.clipped")} <b class="num" class:warn={st.clipped > 0}>{st.clipped}</b>
        {#if st.clipped > 0}<button class="mini" onclick={resetClipped}>{t("camilla.reset")}</button>{/if}</span>
      <span>{t("camilla.volume")} <b class="num" class:warn={st.volume > 0 || st.mute}>{st.mute ? t("camilla.muted") : `${dec(st.volume)} dB`}</b></span>
      {#if st.version}<span class="muted">{t("camilla.version", { v: st.version })}</span>{/if}
    </div>
    {#if st.stopReason && st.stopReason !== "None"}<p class="small muted">{t("camilla.stopReason", { r: st.stopReason })}</p>{/if}
    {#if st.levels}
      <div class="levels">
        {#each [["capture", t("camilla.in")], ["playback", t("camilla.out")]] as [side, label]}
          {@const peak = st.levels[`${side}_peak` as "capture_peak"]}
          {@const rms = st.levels[`${side}_rms` as "capture_rms"]}
          {#each rms as r, i}
            <div class="lv"><span class="muted">{label} {i + 1}</span>
              <div class="bar" role="meter" aria-label="{label} {i + 1}" aria-valuemin={-60} aria-valuemax={0} aria-valuenow={Math.max(-60, Math.round(r))}>
                <div class="fill" style="width:{pct(r)}"></div><div class="pk" class:hot={peak[i] > -0.5} style="left:{pct(peak[i])}"></div></div>
              <span class="num db">{dec(r, 0)}</span></div>
          {/each}
        {/each}
      </div>
    {/if}
  {/if}
  {#if camilla.error}<p class="warn small">{camilla.error}</p>{/if}
</section>

{#if camilla.connected && cfg}
  <section class="panel box" data-testid="camilla-proc">
    <h3>{t("camilla.processing")}</h3>
    <p class="small">{kind === "pass" ? t("camilla.kindPass") : kind === "fir" ? t("camilla.kindFir") : t("camilla.kindOwn")}
      {#if camilla.kept}· <span class="muted">{t("camilla.kept")}</span>{/if}</p>
    {#if convs.length}
      <ul class="files small">{#each convs as c}<li><code>{c.name}</code>: <code>{resolveName(c.filename, Number(cfg.devices.samplerate) || 0)}</code></li>{/each}</ul>
    {/if}
    {#if bypassed !== null}
      <label class="row"><span><strong>{t("camilla.bypass")}</strong><small class="muted">{t("camilla.bypassHint")}</small></span>
        <input type="checkbox" class="toggle" checked={bypassed} disabled={busy} onchange={(e) => setBypass(e.currentTarget.checked)} /></label>
    {/if}
    <div class="btns">
      {#if kind !== "pass"}<button disabled={busy} onclick={passThrough}>{t("camilla.passThrough")}</button>{/if}
      <button disabled={busy} onclick={refreshConfig}>{t("camilla.reread")}</button>
    </div>
  </section>

  <section class="panel box" data-testid="camilla-fir">
    <h3>{t("camilla.fir")}</h3>
    <p class="muted small">{t("camilla.firHint")}</p>
    <div class="fields">
      <label class="fld"><span>{t("camilla.firLeft")}</span><input bind:value={fir.left} spellcheck="false" /></label>
      <label class="fld"><span>{t("camilla.firRight")}</span><input bind:value={fir.right} spellcheck="false" /></label>
      <label class="fld"><span>{t("camilla.headroom")}</span>
        <span class="unit"><input class="num short" type="number" max="0" min="-20" step="0.5" bind:value={fir.headroom}
          onchange={() => (fir.headroom = Math.min(0, Number(fir.headroom) || 0))} /><i>dB</i><em>{t("camilla.headroomHint")}</em></span></label>
      <label class="row"><span><strong>{t("camilla.limiter")}</strong><small class="muted">{t("camilla.limiterHint")}</small></span>
        <input type="checkbox" class="toggle" bind:checked={fir.limiter} /></label>
    </div>
    <table class="small">
      <thead><tr><th>{t("camilla.rate")}</th><th>{t("camilla.files")}</th><th></th></tr></thead>
      <tbody>{#each RATES as r}<tr class:now={Number(cfg.devices.samplerate) === r}>
        <td class="num">{khz(r)} kHz</td><td><code>{resolveName(fir.left, r)}</code><br /><code>{resolveName(fir.right, r)}</code></td>
        <td>{#if perRate[r] === "ok"}<span class="ok">{t("camilla.fileOk")}</span>{:else if perRate[r]}<span class="warn">{perRate[r]}</span>{/if}</td></tr>{/each}</tbody>
    </table>
    <label class="row"><span><strong>{t("camilla.keep")}</strong><small class="muted">{t("camilla.keepHint")}</small></span>
      <input type="checkbox" class="toggle" bind:checked={keep} /></label>
    <div class="btns">
      <button disabled={busy} onclick={checkRates}>{t("camilla.check")}</button>
      <button class="primary" disabled={busy} onclick={loadFir}>{t("camilla.apply")}</button>
    </div>
  </section>

  <section class="panel box" data-testid="camilla-file">
    <h3>{t("camilla.file")}</h3>
    <p class="muted small">{t("camilla.fileHint")}</p>
    <div class="btns">
      <label class="filebtn"><input type="file" accept=".json,application/json" onchange={pick} />{t("camilla.pick")}</label>
      {#if filed}<button class="primary" disabled={busy} onclick={loadFile}>{t("camilla.loadFile", { name: filed.name })}</button>{/if}
    </div>
  </section>
{/if}

{#if msg}<p class="small msg" aria-live="polite">{msg}</p>{/if}

<section class="panel box">
  <h3>{t("camilla.safety")}</h3>
  <p class="muted small">{t("camilla.safetyHint")}</p>
  <label class="fld"><span>{t("camilla.port")}</span>
    <span class="unit"><input class="num short" inputmode="numeric" value={camilla.port} onchange={(e) => setCamillaPort(Number(e.currentTarget.value))} />
      <em>{t("camilla.portHint", { port: CAMILLA_PORT })}</em></span></label>
</section>

<style>
  .box { padding: .9rem 1rem; display: grid; gap: .7rem; margin-bottom: .75rem; max-width: 52rem; }
  h3 { margin: 0; }
  .small { font-size: .85rem; margin: 0; }
  small { font-size: .78rem; }
  .warn { color: var(--warn); }
  .ok { color: var(--ok); }
  .facts { display: flex; flex-wrap: wrap; gap: .4rem 1.4rem; font-size: .9rem; color: var(--muted); align-items: center; }
  .facts b { color: var(--fg); font-weight: 600; }
  .facts b.warn { color: var(--warn); }
  .mini { padding: .1rem .45rem; font-size: .75rem; margin-left: .3rem; }
  .levels { display: grid; gap: .3rem; grid-template-columns: repeat(auto-fit, minmax(min(100%, 16rem), 1fr)); }
  .lv { display: grid; grid-template-columns: 4.5rem 1fr 2.2rem; gap: .5rem; align-items: center; font-size: .8rem; }
  .bar { position: relative; height: .55rem; border-radius: 4px; background: var(--raised); overflow: hidden; }
  .fill { height: 100%; background: var(--accent); transition: width .15s; }
  .pk { position: absolute; top: 0; bottom: 0; width: 2px; background: var(--fg); opacity: .7; }
  .pk.hot { background: var(--warn); opacity: 1; }
  .db { text-align: right; }
  .files { margin: 0; padding-left: 1.1rem; }
  code { font-size: .78rem; word-break: break-all; }
  .row { display: flex; justify-content: space-between; align-items: center; gap: 1rem; }
  .row span { display: grid; gap: .1rem; }
  .toggle { width: 1.2rem; height: 1.2rem; accent-color: var(--accent); flex: none; }
  .fields { display: grid; gap: .6rem 1.25rem; grid-template-columns: repeat(auto-fill, minmax(min(100%, 20rem), 1fr)); }
  .fld { display: grid; gap: .15rem; font-size: .8rem; color: var(--muted); }
  .unit { display: flex; align-items: baseline; gap: .4rem; flex-wrap: wrap; }
  .unit i { font-style: normal; color: var(--muted); }
  .unit em { font-style: normal; color: var(--faint); font-size: .75rem; flex-basis: 100%; }
  .short { width: 5.5rem; }
  table { border-collapse: collapse; width: 100%; }
  th, td { text-align: left; padding: .25rem .4rem; border-bottom: 1px solid var(--line); vertical-align: top; }
  tr.now td { background: color-mix(in srgb, var(--accent) 8%, transparent); }
  .btns { display: flex; gap: .5rem; flex-wrap: wrap; align-items: center; }
  .filebtn { display: inline-flex; align-items: center; padding: .4rem .8rem; border: 1px solid var(--line); border-radius: 8px; cursor: pointer; font-size: .9rem; }
  .filebtn input { display: none; }
  .msg { max-width: 52rem; margin-bottom: .75rem; }
</style>
