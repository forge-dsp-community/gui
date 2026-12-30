<script lang="ts">
  import { allDevices, app, chainHidden, chNumber, digitalView, inName, inNameRaw, inPos, outName, spdifFromDsp, write } from "../lib/app.svelte";
  import { t } from "../lib/i18n/index.svelte";
  import { alignFromDistances, cmToSamples, delayGroups, delayMax, inputDelayGroup, inputsLeftFirst, msToSamples, samplesToCm,
    samplesToMs, type DelayGroup, type DeviceState } from "../lib/device";
  import DeviceTitle from "../components/DeviceTitle.svelte";
  import VFader from "../components/VFader.svelte";

  // Laid out like the mixer, top to bottom as the signal flows: the inputs, below them the
  // outputs; one strip per channel with an upright fader, grouped by the delay memory the
  // channels share (the inputs, and each block of four outputs).
  type Unit = "ms" | "cm" | "samples";
  let unit = $state<Unit>("ms");
  // every Forge of the chain below the other (#30); the distances align the outputs of all together
  const devs = $derived(allDevices());
  const rateOf = (n: number) => app.devices[n]?.identity.sampleRate || 96000;
  const rate = $derived(rateOf(devs[0]));   // for the ranges of the faders

  const U = $derived(unit === "samples" ? "S" : unit);
  const show = (n: number, rate: number) => (unit === "ms" ? samplesToMs(n, rate).toFixed(2) : unit === "cm" ? samplesToCm(n, rate).toFixed(1) : String(n));
  const other = (n: number, rate: number) => (unit === "cm" ? `${samplesToMs(n, rate).toFixed(2)} ms` : `${samplesToCm(n, rate).toFixed(1)} cm`);
  const parse = (t: string, rate: number) => {
    const v = Number(t.replace(",", "."));
    if (Number.isNaN(v) || v < 0) return null;
    return unit === "ms" ? msToSamples(v, rate) : unit === "cm" ? cmToSamples(v, rate) : Math.round(v);
  };
  // Three ranges for the faders, as the original GUI: 480, 960 and 1920 samples (5, 10 and 20 ms
  // at 96 kHz). The smallest that holds the largest value in use is picked at the start; values
  // beyond the range can still be typed (the memory allows about 60 ms).
  const RANGES = [480, 960, 1920];
  const all = $derived(devs.flatMap((n) => [...app.devices[n].delay.out, ...app.devices[n].delay.in.slice(0, inputDelayGroup(app.devices[n])?.channels.length ?? 0)]));
  let range = $state<number | null>(null);
  const span = $derived(range ?? RANGES.find((r) => r >= Math.max(0, ...all)) ?? RANGES[RANGES.length - 1]);
  const rangeLabel = (r: number) => (unit === "ms" ? `${+samplesToMs(r, rate).toFixed(1)} ms` : unit === "cm" ? `${Math.round(samplesToCm(r, rate))} cm` : `${r} S`);

  type Side = "in" | "out";
  const list = (dev: number, side: Side) => (side === "in" ? app.devices[dev].delay.in : app.devices[dev].delay.out);
  function set(dev: number, side: Side, ch: number, samples: number, g: DelayGroup) {
    const v = Math.max(0, Math.min(delayMax(app.devices[dev], g, ch, list(dev, side)), Math.round(samples)));
    list(dev, side)[ch - 1] = v;
    write(side === "in" ? `delay.in.${ch}` : `delay.${ch}`, v, dev);
  }
  function typed(e: Event, dev: number, side: Side, ch: number, g: DelayGroup) {
    const el = e.currentTarget as HTMLInputElement;
    const v = parse(el.value, rateOf(dev));
    if (v !== null) set(dev, side, ch, v, g);
    el.value = show(list(dev, side)[ch - 1] ?? 0, rateOf(dev));
  }
  const used = (dev: number, side: Side, g: DelayGroup) => g.channels.reduce((a, c) => a + (list(dev, side)[c - 1] ?? 0), 0);

  // time alignment of the outputs from the distances to the listening position
  let dist = $state<Record<string, string>>({});   // "device·output"
  const number = (t = "") => Number(t.replace(",", "."));
  const outs = $derived(devs.flatMap((dev) => app.devices[dev].delay.out.map((_, i) => ({ dev, ch: i + 1 }))));
  const anyDist = $derived(outs.some((o) => number(dist[`${o.dev}·${o.ch}`]) > 0));
  /** wanted delay per output: every Forge in its own samples, the farthest speaker of all is the reference */
  const wanted = $derived.by(() => {
    const cm = outs.map((o) => { const v = number(dist[`${o.dev}·${o.ch}`]); return v > 0 ? v : null; });
    const by = new Map(devs.map((n) => [n, alignFromDistances(cm, rateOf(n))]));
    return Object.fromEntries(outs.map((o, i) => [`${o.dev}·${o.ch}`, by.get(o.dev)![i]])) as Record<string, number>;
  });
  const fits = $derived(devs.every((n) => delayGroups(app.devices[n]).every((g) => g.channels.reduce((a, c) => a + (wanted[`${n}·${c}`] ?? 0), 0) <= g.budget)));
  function applyDistances() {
    // first down, then up: the memory of a DSP is never exceeded on the way
    const diff = (o: { dev: number; ch: number }) => wanted[`${o.dev}·${o.ch}`] - app.devices[o.dev].delay.out[o.ch - 1];
    for (const o of [...outs].sort((a, b) => diff(a) - diff(b)))
      set(o.dev, "out", o.ch, wanted[`${o.dev}·${o.ch}`], delayGroups(app.devices[o.dev]).find((g) => g.channels.includes(o.ch))!);
  }
  const hidden = (g: DelayGroup, d: DeviceState) => g.channels.every((c) => chainHidden(c, d));
</script>

{#snippet strip(dev: number, side: Side, ch: number, g: DelayGroup, nr: string, name: string, shown: string = name)}
  {@const v = list(dev, side)[ch - 1] ?? 0}
  {@const rate = rateOf(dev)}
  <div class="strip" class:zero={!v} class:beyond={v > span} title={v > span ? t("delay.valueBeyondFaderRange") : undefined}>
    <span class="chn num">{nr}</span>
    <span class="sname" title={name}>{shown || "\u00a0"}</span>
    <VFader frac={Math.min(1, v / span)} label={t("delay.delayName", { name })} valuetext="{show(v, rate)} {U}"
      onfrac={(f) => set(dev, side, ch, f * span, g)} onstep={(dir) => set(dev, side, ch, v + dir * (unit === "samples" ? 1 : Math.max(1, Math.round(rate / 10000))), g)} />
    <label class="val num"><input value={show(v, rate)} onchange={(e) => typed(e, dev, side, ch, g)} aria-label="Laufzeit {name} in {U}" /><span>{U}</span></label>
    <span class="alt num">{unit === "samples" ? `${samplesToMs(v, rate).toFixed(2)} ms` : other(v, rate)}</span>
    {#if side === "out"}
      <label class="dist" title={t("delay.distanceFromListeningPosition")}>
        <input class="num" inputmode="decimal" placeholder="–" bind:value={dist[`${dev}·${ch}`]} aria-label={t("delay.distanceNameCm", { name })} /><span>cm</span></label>
      <span class="want num">{anyDist ? `→ ${show(wanted[`${dev}·${ch}`] ?? 0, rate)}` : ""}</span>
    {/if}
  </div>
{/snippet}

{#snippet meter(dev: number, side: Side, g: DelayGroup)}
  {@const u = used(dev, side, g)}
  <div class="meter" title={t("delay.channelsGroupShareOne")}>
    <div class="bar"><span style="width:{Math.min(100, (u / g.budget) * 100)}%"></span></div>
    <span class="num">{show(u, rateOf(dev))} / {show(g.budget, rateOf(dev))} {U}</span>
  </div>
{/snippet}

<header class="head">
  <div>
    <h2>{t("common.delay")}</h2>
    <p class="muted">{t("delay.delayPerInputPer")}</p>
  </div>
  <div class="units" role="group" aria-label={t("delay.faderRange")}>
    {#each RANGES as r}
      <button class:on={span === r} aria-pressed={span === r} title={t("delay.faderRange")} onclick={() => (range = r)}>{rangeLabel(r)}</button>
    {/each}
  </div>
  <div class="units" role="group" aria-label={t("delay.unit")}>
    {#each [["ms", "ms"], ["cm", "cm"], ["samples", t("delay.samples")]] as [u, label]}
      <button class:on={unit === u} aria-pressed={unit === u} onclick={() => (unit = u as Unit)}>{label}</button>
    {/each}
  </div>
</header>

{#each devs as n (n)}
  {@const d = app.devices[n]}
  {@const inGroup = inputDelayGroup(d)}
  {@const outGroups = delayGroups(d).filter((g) => !hidden(g, d))}
  <section class="dev" id="forge-{n}" data-testid="delay-{n}" aria-label={devs.length > 1 ? t("app.chainName", { n }) : undefined}>
    <DeviceTitle dev={n} />
    {#if inGroup}
      <div class="panel desk">
        <div class="group">
          <div class="ghead"><h3>{t("delay.inputsAnalog")}</h3>{@render meter(n, "in", inGroup)}</div>
          <div class="strips">
            {#each inputsLeftFirst(inGroup.channels.length) as c}{@render strip(n, "in", c, inGroup, inPos(c, d), inName(c, d), inNameRaw(c, d))}{/each}
          </div>
        </div>
      </div>
    {/if}

    <!-- view "digital only": S/PDIF leaves before the output delays (forge-dsp-firmware#82) -->
    {#if digitalView(d) && !outGroups.length}
      <p class="panel muted spdifnote" data-testid="delay-spdif-note">{t("spdif.delayNote")}</p>
    {:else}
      {#if spdifFromDsp(d)}<p class="panel muted spdifnote" data-testid="delay-spdif-hint">{t("spdif.outDelayAnalogOnly")}</p>{/if}
      <div class="panel desk">
        {#each outGroups as g}
          <div class="group">
            <div class="ghead"><h3>{t("delay.outputsB", { a: chNumber(g.channels[0], n), b: chNumber(g.channels[g.channels.length - 1], n) })}</h3>{@render meter(n, "out", g)}</div>
            <div class="strips">
              {#each g.channels.filter((c) => !chainHidden(c, d)) as ch}{@render strip(n, "out", ch, g, chNumber(ch, n), outName(ch, d))}{/each}
            </div>
          </div>
        {/each}
      </div>
    {/if}
  </section>
{/each}

<div class="foot">
  <p class="muted small">{t("delay.dragFaderOrType")}</p>
  <div class="apply">
    {#if anyDist && !fits}<span class="warn">{t("delay.distancesNeedMoreDelay")}</span>{/if}
    <button class="primary" disabled={!anyDist || !fits} onclick={applyDistances}>{t("delay.applyDistances")}</button>
  </div>
</div>

<style>
  .dev { flex: none; min-width: 0; }
  .dev + .dev { margin-top: 1.4rem; }
  .spdifnote { padding: .8rem 1rem; margin: 0; }
  .head { margin-bottom: 1rem; display: flex; align-items: flex-start; gap: .75rem; flex-wrap: wrap; }
  .head > div:first-child { margin-right: auto; }
  .units { display: flex; border: 1px solid var(--line-strong); border-radius: 8px; overflow: hidden; }
  .units button { border: 0; border-radius: 0; background: none; padding: .35rem .8rem; color: var(--muted); }
  .units button.on { background: color-mix(in srgb, var(--accent) 20%, transparent); color: var(--fg); }

  .desk { padding: .9rem 1rem; display: flex; gap: 1rem; overflow-x: auto; flex: none; align-items: flex-start; }
  .desk + .desk { margin-top: .75rem; }
  .group { display: grid; gap: .55rem; flex: none; }
  .ghead { display: grid; gap: .3rem; padding: .3rem .5rem .4rem; border-radius: 8px 8px 0 0; background: var(--raised); border-bottom: 2px solid var(--line-strong); }
  .ghead h3 { text-align: center; }
  .meter { display: grid; gap: .15rem; justify-items: center; font-size: .68rem; color: var(--muted); }
  .bar { width: 100%; height: 4px; border-radius: 2px; background: var(--line-strong); overflow: hidden; }
  .bar span { display: block; height: 100%; background: var(--accent); border-radius: 2px; }
  .strips { display: flex; gap: .3rem; }
  .strip { width: 4.35rem; display: grid; justify-items: center; gap: .25rem; padding: .5rem .2rem .45rem; border: 1px solid var(--line); border-radius: 10px; background: var(--raised); }
  .chn { min-width: 1.5rem; height: 1.5rem; padding: 0 .3rem; display: grid; place-items: center; border-radius: 6px; background: var(--panel); color: var(--muted); font-size: .78rem; }
  .sname { max-width: 100%; font-size: .78rem; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  .val { display: flex; align-items: baseline; gap: .1rem; font-size: .68rem; color: var(--muted); }
  .val input { width: 2.9rem; text-align: center; border: 1px solid transparent; background: none; padding: .1rem; border-radius: 6px; font: inherit; font-size: .88rem; color: var(--fg); }
  .val input:hover { border-color: var(--line-strong); }
  .val input:focus { border-color: var(--accent); outline: none; background: var(--panel); }
  .zero .val input:not(:focus) { color: var(--faint); }
  .alt { font-size: .66rem; color: var(--faint); }
  .beyond .val input { color: var(--warn); }
  .dist { display: flex; align-items: baseline; gap: .15rem; font-size: .66rem; color: var(--muted); margin-top: .35rem; padding-top: .4rem; border-top: 1px dashed var(--line-strong); }
  .dist input { width: 2.7rem; text-align: center; padding: .15rem .1rem; font-size: .82rem; }
  .want { font-size: .66rem; color: var(--accent); min-height: 1em; }
  .foot { margin-top: .7rem; display: flex; gap: 1.5rem; align-items: flex-start; justify-content: space-between; flex-wrap: wrap; }
  .foot p { flex: 1 1 28rem; margin: 0; }
  .apply { display: flex; align-items: center; gap: .9rem; }
  .small { font-size: .8rem; }
  .warn { color: var(--warn); }
</style>
