<script lang="ts">
  import { t } from "../lib/i18n/index.svelte";
  import { saveFile } from "../lib/saveFile";
  import { allDevices, app, comparePreset, inName, loadPreset, outName, restoreTuning, saveTuningFile, reloadQuiet, writeAll } from "../lib/app.svelte";
  import { compareRows, entriesToWrite, inPreset, parseCfg, restorable, stateToEntries, type CompareRow, type Entry } from "../lib/device";
  import CompareTable from "../components/CompareTable.svelte";

  const d = $derived(app.device);
  // the chain has one preset (#30): load, copy, erase and start act on every Forge. Comparison and files
  // belong to the one chosen in the header.
  const devs = $derived(allDevices());
  const count = $derived(Math.min(...devs.map((n) => app.devices[n].identity.presets || 4)));
  const loaded = $derived(devs.every((n) => app.devices[n].preset.loaded === d.preset.loaded) ? d.preset.loaded : null);
  const select = $derived(devs.every((n) => app.devices[n].preset.select === d.preset.select) ? d.preset.select : null);
  /** "geladen", or on which Forge when they differ */
  function where(what: "loaded" | "select", n: number): string {
    const on = devs.filter((x) => app.devices[x].preset[what] === n);
    const text = what === "loaded" ? t("presets.loaded") : t("presets.atStart");
    return !on.length ? "" : on.length === devs.length ? text : t("presets.onDevice", { text, n: on.join(", ") });
  }
  let busy = $state("");
  let note = $state("");

  const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));
  async function run(what: string, fn: () => Promise<string | void>) {
    if (busy) return;
    busy = what;
    note = "";
    try {
      note = (await fn()) ?? "";
    } finally {
      busy = "";
    }
  }
  const load = (n: number) => run(t("presets.loadingPresetN", { n: n + 1 }), async () => {
    const t0 = performance.now();
    const err = await loadPreset(n);
    if (err) return t("presets.loadRefusedErr", { err });
    return t("presets.loadedInS", { n: n + 1, s: ((performance.now() - t0) / 1000).toFixed(1) });
  });
  const copy = (n: number) => run(t("presets.copyingPresetN", { n: n + 1 }), async () => {
    if (!confirm(t("presets.copyLoadedPresetPreset", { a: loaded! + 1, b: n + 1 }))) return;
    const err = await writeAll("preset.copy", n);
    await sleep(1500);
    return err ? t("presets.copyRefusedErr", { err }) : t("presets.presetCopiedB", { a: loaded! + 1, b: n + 1 });
  });
  const erase = (n: number) => run(t("presets.erasingPresetN", { n: n + 1 }), async () => {
    if (!confirm(t("presets.erasePresetNAll", { n: n + 1 }) + (devs.length > 1 ? ` ${t("presets.onEveryForge")}` : ""))) return;
    const err = await writeAll("preset.erase", n);
    await sleep(1500);
    for (const x of devs) if (app.devices[x].preset.loaded === n) await reloadQuiet(x);
    return err ? t("presets.eraseRefusedErr", { err }) : t("presets.presetNErased", { n: n + 1 });
  });
  const startWith = (n: number) => run(t("presets.saving"), async () => {
    const err = await writeAll("preset.select", n, (x) => (app.devices[x].preset.select = n));
    return err ? t("presets.refusedErr", { err }) : t("presets.forgeNowStartsPreset", { n: n + 1 });
  });

  // --- compare (#24) ------------------------------------------------------------------------
  const names = { out: outName, in: inName };
  let cmp = $state<{ title: string; a: string; b: string; rows: CompareRow[] } | null>(null);
  const compare = (n: number) => run(t("presets.comparingAB", { a: d.preset.loaded! + 1, b: n + 1 }), async () => {
    const a = d.preset.loaded!;
    if (!app.demo && !confirm(t("presets.compareConfirm", { a: a + 1, b: n + 1 }))) return;
    cmp = null;
    const r = await comparePreset(n);
    if (r.back) return t("presets.compareBackFailed", { a: a + 1, err: r.err });
    if (r.err) return t("presets.compareFailed", { err: r.err });
    cmp = { title: t("presets.presetsAB", { a: a + 1, b: n + 1 }), a: t("presets.presetN", { n: a + 1 }), b: t("presets.presetN", { n: n + 1 }),
      rows: compareRows(r.a, r.b, d, names, inPreset) };
  });
  let showFileDiff = $state(false);
  // only what the file sets: a restore leaves the other registers as they are
  const fileRows = $derived.by(() => {
    if (!file || !showFileDiff) return [];
    const regs = new Set(file.entries.map(([r]) => r));
    return compareRows(stateToEntries(d), file.entries, d, names, (r) => regs.has(r));
  });

  // --- file ---------------------------------------------------------------------------------
  const save = saveTuningFile;

  let file = $state<{ name: string; model: string | null; entries: Entry[]; todo: Entry[]; refused: number } | null>(null);
  let progress = $state<{ done: number; total: number } | null>(null);
  async function pick(e: Event) {
    const f = (e.currentTarget as HTMLInputElement).files?.[0];
    (e.currentTarget as HTMLInputElement).value = "";
    if (!f) return;
    const { model, entries } = parseCfg(await f.text());
    const ok = entries.filter(([r]) => restorable(r));
    file = { name: f.name, model, entries: ok, todo: entriesToWrite(ok, d), refused: entries.length - ok.length };
    showFileDiff = false;
    note = "";
  }
  const modelFits = $derived(!file || !file.model || file.model === d.identity.model);
  const restore = () => run("Schreibe Abstimmung …", async () => {
    if (!file) return;
    const todo = file.todo, n = todo.length;
    progress = { done: 0, total: n };
    let errors: number, muted: boolean;
    try {
      ({ bad: errors, muted } = await restoreTuning(todo, (done) => { if (progress) progress.done = done; }));
    } finally {
      progress = null;
    }
    file = null;
    if (muted) return t("presets.restoreMuted", { ok: n - errors, n, bad: errors });
    return errors ? t("presets.okNValuesWritten", { ok: n - errors, n, bad: errors }) : t("presets.nValuesWritten", { n });
  });
</script>

<header class="head">
  <div>
    <h2>{t("common.presets")}</h2>
    <p class="muted">{t("presets.presetCompleteTuningDevice")}</p>
  </div>
</header>

{#if busy || note}
  <div class="panel msg" class:busy={!!busy} role="status">{busy || note}
    {#if progress}<progress value={progress.done} max={progress.total}></progress>{/if}</div>
{/if}

{#if devs.length > 1}
  <p class="muted chain">{t("presets.chain", { model: `${app.target}: ${d.identity.model || "?"}` })}</p>
  {#if loaded === null}
    <div class="panel msg differ" role="alert" data-testid="presets-differ">{t("presets.differ", { list: devs.map((n) => t("presets.differEntry", { n, p: app.devices[n].preset.loaded !== null ? app.devices[n].preset.loaded! + 1 : "–" })).join(", ") })}</div>
  {/if}
{/if}

<div class="cards">
  {#each Array.from({ length: count }, (_, i) => i) as n}
    <section class="panel card" class:on={loaded === n}>
      <div class="cardhead">
        <span class="big num">{n + 1}</span>
        <div>
          <strong>Preset {n + 1}</strong>
          <span class="muted small">{[where("loaded", n), where("select", n)].filter(Boolean).join(" · ") || " "}</span>
        </div>
      </div>
      <div class="btns">
        {#if loaded === n}
          <button disabled={!!busy || select === n} onclick={() => startWith(n)}>{t("presets.loadAtStart")}</button>
        {:else}
          <button class="primary" disabled={!!busy} onclick={() => load(n)}>{t("common.load")}</button>
          <button disabled={!!busy || loaded === null} title={t("presets.copyLoadedPresetHere")} onclick={() => copy(n)}>{t("presets.copyHere")}</button>
          <button disabled={!!busy || d.preset.loaded === null || d.preset.loaded === n} title={t("presets.compareTitle")} onclick={() => compare(n)}>{t("presets.compare")}</button>
        {/if}
        <button class="ghost danger" disabled={!!busy} onclick={() => erase(n)}>{t("presets.erase")}</button>
      </div>
    </section>
  {/each}
</div>

{#if cmp}
  <section class="panel box"><CompareTable title={cmp.title} a={cmp.a} b={cmp.b} rows={cmp.rows} onclose={() => (cmp = null)} /></section>
{/if}

<section class="panel box">
  <h3>{t("presets.tuningAsFile")}</h3>
  <p class="muted">{t("presets.savesLoadedPresetMixer")}</p>
  <div class="btns">
    <button onclick={save} disabled={!!busy}>{t("presets.saveAsFile")}</button>
    <label class="filebtn" class:disabled={!!busy}>{t("presets.loadFile")}<input type="file" accept=".cfg,.txt" onchange={pick} disabled={!!busy} /></label>
  </div>
  {#if file}
    <div class="restore">
      <p><strong>{file.name}</strong>{#if file.model} {t("presets.for")} <span class="num">{file.model}</span>{/if}:
        {t("presets.nValuesMThem", { n: file.entries.length, m: file.todo.length })}
        {#if file.refused}<span class="warn">{t("presets.nLinesOtherCommands", { n: file.refused })}</span>{/if}</p>
      {#if !modelFits}
        <p class="warn">{t("presets.fileBConnectedIt", { a: file.model ?? "", b: d.identity.model })}</p>
      {:else if file.todo.length}
        <p class="muted">{t("presets.itWrittenIntoLoaded", { n: loaded !== null ? loaded + 1 : "" })}</p>
        <div class="btns">
          <button class="primary" disabled={!!busy} onclick={restore}>{t("presets.writeNValues", { n: file.todo.length })}</button>
          <button disabled={!!busy} onclick={() => (showFileDiff = !showFileDiff)} aria-pressed={showFileDiff}>{t("presets.showDifferences")}</button>
          <button disabled={!!busy} onclick={() => (file = null)}>{t("common.cancel")}</button>
        </div>
        {#if showFileDiff}
          <CompareTable title={t("presets.deviceAgainstFile", { name: file.name })} a={t("presets.device")} b={t("presets.file")} rows={fileRows} />
        {/if}
      {:else}
        <p class="muted">{t("presets.deviceAlreadyHasExactly")}</p>
      {/if}
    </div>
  {/if}
</section>

<style>
  .chain { margin: 0 0 .75rem; font-size: .85rem; }
  .differ { color: var(--warn); margin-bottom: .75rem; }
  .head { margin-bottom: 1rem; }
  .msg { padding: .6rem 1rem; margin-bottom: .75rem; display: grid; gap: .4rem; }
  .msg.busy { border-color: color-mix(in srgb, var(--accent) 50%, transparent); }
  progress { width: 100%; accent-color: var(--accent); }
  .cards { display: grid; gap: .75rem; grid-template-columns: repeat(auto-fill, minmax(15rem, 1fr)); margin-bottom: .75rem; }
  .card { padding: .9rem 1rem; display: grid; gap: .8rem; }
  .card.on { border-color: color-mix(in srgb, var(--accent) 60%, transparent); background: color-mix(in srgb, var(--accent) 8%, var(--panel)); }
  .cardhead { display: flex; align-items: center; gap: .8rem; }
  .cardhead div { display: grid; }
  .big { width: 2.6rem; height: 2.6rem; display: grid; place-items: center; border-radius: 10px; background: var(--raised); font-size: 1.3rem; font-weight: 650; }
  .card.on .big { background: var(--accent); color: var(--accent-ink); }
  .small { font-size: .8rem; min-height: 1.2em; display: block; }
  .btns { display: flex; gap: .5rem; flex-wrap: wrap; align-items: center; }
  .danger { color: var(--err); margin-left: auto; }
  .box { padding: .9rem 1rem; display: grid; gap: .7rem; }
  .filebtn { padding: .42rem .85rem; border-radius: 8px; border: 1px solid var(--line-strong); background: var(--raised); cursor: pointer; }
  .filebtn.disabled { opacity: .45; cursor: default; }
  .filebtn input { position: absolute; width: 1px; height: 1px; opacity: 0; }
  .filebtn:focus-within { outline: 2px solid var(--accent); outline-offset: 2px; }
  .restore { border-top: 1px solid var(--line); padding-top: .7rem; display: grid; gap: .5rem; }
  .warn { color: var(--warn); }
</style>
