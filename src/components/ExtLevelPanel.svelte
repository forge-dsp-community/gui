<script lang="ts">
  // External level controls of the Android app (#50): the target "Subwoofer" that another app (the car
  // app of the head unit, e.g. a rotary knob) moves by intent. Config, offset and reset. Only in the app.
  import { onDestroy } from "svelte";
  import { t } from "../lib/i18n/index.svelte";
  import { androidResetLevel, androidSettings, setAndroidSettings, type AndroidSettings } from "../lib/android";
  import { clampExtConfig, DEFAULT_EXT_LEVEL, describe, type ExtLevelConfig } from "../lib/device/extlevel";
  import { app, outName } from "../lib/app.svelte";

  let s = $state<AndroidSettings | null>(androidSettings());
  let err = $state("");
  const timer = setInterval(() => { s = androidSettings(); }, 1000);
  onDestroy(() => clearInterval(timer));

  const cfg = $derived(s?.extLevel ?? DEFAULT_EXT_LEVEL);
  const outs = $derived(Math.max(8, app.device.gain.out.length));
  const info = $derived(s?.extLevelState ? describe(s.extLevelState, cfg) : null);
  const fmt = (db: number, sign = true) => (sign && db > 0 ? "+" : db < 0 ? "−" : "") + Math.abs(db).toFixed(Number.isInteger(db) ? 0 : 1).replace(".", ",");

  function put(p: Partial<ExtLevelConfig>) {
    err = setAndroidSettings({ extLevel: clampExtConfig({ ...cfg, ...p }) });
    s = androidSettings();
  }
  function toggle(o: number, on: boolean) {
    const next = on ? [...cfg.outputs, o] : cfg.outputs.filter((x) => x !== o);
    if (next.length) put({ outputs: next });
  }
  const num = (e: Event) => Number((e.currentTarget as HTMLInputElement).value.replace(",", ".").replace("−", "-"));
</script>

{#if s?.extLevel && !s.host}
  <section class="panel box" data-testid="ext-level">
    <h3>{t("extlevel.title")}</h3>
    <p class="muted small">{t("extlevel.intro")}</p>

    <div class="fld"><span>{t("extlevel.sub")}: {t("extlevel.outputs")}</span>
      <div class="outs">
        {#each { length: outs } as _, i}
          {@const o = i + 1}
          <label class="chip" class:on={cfg.outputs.includes(o)} title={outName(o)}>
            <input type="checkbox" checked={cfg.outputs.includes(o)} onchange={(e) => toggle(o, e.currentTarget.checked)} />{o}
          </label>
        {/each}
      </div>
      <em>{t("extlevel.outputsHint")}</em>
    </div>
    <div class="fields">
      <label class="fld"><span>{t("extlevel.step")}</span>
        <span class="unit"><input class="num short" value={String(cfg.stepDb).replace(".", ",")} inputmode="decimal" onchange={(e) => put({ stepDb: num(e) })} /><i>dB</i></span></label>
      <label class="fld"><span>{t("extlevel.min")}</span>
        <span class="unit"><input class="num short" value={cfg.minDb} inputmode="numeric" onchange={(e) => put({ minDb: num(e) })} /><i>dB</i></span></label>
      <label class="fld"><span>{t("extlevel.max")}</span>
        <span class="unit"><input class="num short" value={cfg.maxDb} inputmode="numeric" onchange={(e) => put({ maxDb: num(e) })} /><i>dB</i></span></label>
    </div>
    <p class="muted small">{t("extlevel.rangeHint")}</p>

    {#if info}
      <p class="small">{t("extlevel.offset")}: <strong>{fmt(info.offsetDb)} dB</strong>
        · {t("extlevel.usable", { min: fmt(info.minDb), max: fmt(info.maxDb) })}
        {#if info.cappedByOutput}· <span class="warn">{t("extlevel.capped")}</span>{/if}</p>
      <p class="small muted">{#each info.outputs as o, i}{i ? " · " : ""}{t("extlevel.outLevel", { n: o.out, db: fmt(o.levelDb), base: fmt(o.baseDb) })}{/each}
        {#if !s.extLevelState?.synced}· {t("extlevel.notSynced")}{/if}</p>
      {#if s.extLevelState?.error}<p class="small warn">{s.extLevelState.error}</p>{/if}
      <div class="btns"><button disabled={!info.offsetDb || s.status !== "ONLINE"} onclick={() => { androidResetLevel(); }}>{t("extlevel.reset")}</button></div>
    {:else}
      <p class="small muted">{t("extlevel.none")}</p>
    {/if}
    {#if s.overlayAllowed === false}<p class="muted small">{t("extlevel.toast")}</p>{/if}
    <p class="muted small">{t("extlevel.api")}</p>
    {#if err}<p class="warn small">{err}</p>{/if}
  </section>
{/if}

<style>
  .box { padding: .9rem 1rem; display: grid; gap: .8rem; margin-bottom: .75rem; max-width: 46rem; }
  h3 { margin: 0; }
  .small { font-size: .85rem; margin: 0; }
  .warn { color: var(--warn); }
  .fields { display: grid; gap: .6rem 1.25rem; grid-template-columns: repeat(auto-fill, minmax(min(100%, 10rem), 1fr)); }
  .fld { display: grid; gap: .25rem; font-size: .8rem; color: var(--muted); }
  .fld em { font-style: normal; color: var(--faint); font-size: .75rem; }
  .unit { display: flex; align-items: baseline; gap: .4rem; }
  .unit i { font-style: normal; color: var(--muted); }
  .short { width: 5.5rem; }
  .outs { display: flex; flex-wrap: wrap; gap: .4rem; }
  .chip { display: inline-flex; align-items: center; gap: .3rem; padding: .35rem .6rem; border: 1px solid var(--line); border-radius: 8px; background: var(--raised); cursor: pointer; color: var(--fg); font-size: .9rem; }
  .chip.on { border-color: color-mix(in srgb, var(--accent) 60%, transparent); background: color-mix(in srgb, var(--accent) 10%, var(--panel)); }
  .chip input { accent-color: var(--accent); margin: 0; }
  .btns { display: flex; gap: .5rem; flex-wrap: wrap; }
</style>
