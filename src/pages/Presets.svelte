<script lang="ts">
  import { t } from "../lib/i18n/index.svelte";
  import { allDevices, app, comparePreset, inName, loadPreset, outName, reloadQuiet, writeAll } from "../lib/app.svelte";
  import { compareRows, inPreset, type CompareRow } from "../lib/device";
  import CompareTable from "../components/CompareTable.svelte";
  import PresetFile from "../components/PresetFile.svelte";

  const d = $derived(app.device);
  // the chain has one preset (#30): load, copy, erase, start and the comparison act on every Forge;
  // a tuning file belongs to one.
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
  let cmp = $state<{ title: string; a: string; b: string; rows: CompareRow[] }[]>([]);
  const compared = (n: number) => devs.filter((x) => app.devices[x].preset.loaded !== null && app.devices[x].preset.loaded !== n);
  const compare = (n: number) => run(t("presets.comparingAB", { a: app.devices[compared(n)[0]].preset.loaded! + 1, b: n + 1 }), async () => {
    const a = app.devices[compared(n)[0]].preset.loaded!;
    if (!app.demo && !confirm(t("presets.compareConfirm", { a: a + 1, b: n + 1 }))) return;
    cmp = [];
    for (const x of compared(n)) {
      const s = app.devices[x], from = s.preset.loaded!, r = await comparePreset(n, x);
      if (r.back) return t("presets.compareBackFailed", { a: from + 1, err: r.err });
      if (r.err) return t("presets.compareFailed", { err: r.err });
      const names = { out: (c: number) => outName(c, s), in: (c: number) => inName(c, s) };
      cmp.push({ title: (devs.length > 1 ? `${t("app.chainName", { n: x })}: ` : "") + t("presets.presetsAB", { a: from + 1, b: n + 1 }),
        a: t("presets.presetN", { n: from + 1 }), b: t("presets.presetN", { n: n + 1 }), rows: compareRows(r.a, r.b, s, names, inPreset) });
    }
  });
</script>

<header class="head">
  <div>
    <h2>{t("common.presets")}</h2>
    <p class="muted">{t("presets.presetCompleteTuningDevice")}</p>
  </div>
</header>

{#if busy || note}
  <div class="panel msg" class:busy={!!busy} role="status">{busy || note}</div>
{/if}

{#if devs.length > 1}
  <p class="muted chain">{t("presets.chain")}</p>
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
          <button disabled={!!busy || !compared(n).length} title={t("presets.compareTitle")} onclick={() => compare(n)}>{t("presets.compare")}</button>
        {/if}
        <button class="ghost danger" disabled={!!busy} onclick={() => erase(n)}>{t("presets.erase")}</button>
      </div>
    </section>
  {/each}
</div>

{#each cmp as c}
  <section class="panel box"><CompareTable title={c.title} a={c.a} b={c.b} rows={c.rows} onclose={() => (cmp = cmp.filter((x) => x !== c))} /></section>
{/each}

<section class="panel box">
  <h3>{t("presets.tuningAsFile")}</h3>
  <p class="muted">{t("presets.savesLoadedPresetMixer")}</p>
  {#each devs as n (n)}<PresetFile dev={n} {busy} {run} />{/each}
</section>

<style>
  .chain { margin: 0 0 .75rem; font-size: .85rem; }
  .differ { color: var(--warn); margin-bottom: .75rem; }
  .head { margin-bottom: 1rem; }
  .msg { padding: .6rem 1rem; margin-bottom: .75rem; display: grid; gap: .4rem; }
  .msg.busy { border-color: color-mix(in srgb, var(--accent) 50%, transparent); }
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
</style>
