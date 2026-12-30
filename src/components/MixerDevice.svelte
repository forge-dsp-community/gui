<script lang="ts">
  import { t } from "../lib/i18n/index.svelte";
  import * as A from "../lib/app.svelte";
  import { inputsLeftFirst, limitsOf, MIXER_BUS_COLUMNS, MIXER_BUS_ROWS, MIXER_INPUTS, mixerRowOfOutput, sourceNames, sumsActive,
    sumsMapping, sumsShares, vuToDb } from "../lib/device";
  import Knob from "./Knob.svelte";
  import DbFader from "./DbFader.svelte";
  import NameField from "./NameField.svelte";
  import Icon from "./Icon.svelte";

  // The mixer of one Forge: the chain carries no audio, so an input reaches the outputs of its own Forge only (#30).
  let { dev, allOver = $bindable() }: { dev: number; allOver?: boolean } = $props();
  // Laid out as a mixing console, top to bottom as the signal flows: every input is a channel
  // strip (a column) with its level fader at the head and below it its sends to each output; the
  // outputs are the fader bank at the bottom.
  const d = $derived(A.app.devices[dev]);
  const write = (reg: string, v: number) => A.write(reg, v, dev);
  const outName = (ch: number) => A.outName(ch, d), outNameRaw = (ch: number) => A.outNameRaw(ch, d);
  const inDefault = (n: number) => A.inDefault(n, d), inNameRaw = (n: number) => A.inNameRaw(n, d);
  const setInName = (n: number, v: string) => A.setInName(n, v, dev), setOutName = (n: number, v: string) => A.setOutName(n, v, dev);
  const lim = $derived(limitsOf(d));
  const profiles = $derived(Object.keys(d.mixer.values).map(Number).sort((a, b) => a - b));
  let profile = $state(0);
  $effect(() => {
    if (!profiles.includes(profile)) profile = d.mixer.position || profiles[0] || 1;
  });
  const grid = $derived(d.mixer.values[profile] ?? {});
  const sources = $derived(sourceNames(d));
  const analogCount = $derived(Math.min(MIXER_INPUTS, d.gain.in.length || 6));
  const analog = $derived(inputsLeftFirst(analogCount));                                  // left before right
  const digital = $derived(inputsLeftFirst(MIXER_INPUTS).filter((g) => g > analogCount));
  const outs = $derived(d.gain.out.map((_, i) => i + 1).filter((c) => !A.outHidden(c, d)));   // #42
  const SUM = ["A", "B"];

  const val = (c: number, g: number) => grid[c]?.[g];
  const has = (c: number, g: number) => grid[c]?.[g] !== undefined && !(c === 1 && g === 10);  // mixer.P.1.10 = source select
  function set(c: number, g: number, v: number) {
    (grid[c] ??= {})[g] = v;
    write(`mixer.${profile}.${c}.${g}`, v);
  }
  function activate() {
    d.mixer.position = profile;
    write("mixer.position", profile);
  }
  function source(v: number) {
    (grid[1] ??= {})[10] = v;
    if (profile === d.mixer.position) d.mixer.input = v;
    write(`mixer.${profile}.1.10`, v);
  }

  // "All Over": the two signal sums as a common path in front of all outputs. Off: its controls
  // stay in place but are locked. Switching glides the shares to 0, or back to what they were.
  let gliding = $state(false);
  const remembered: Record<number, Record<string, number> | undefined> = {};
  let wantOn = $state<boolean | null>(null);
  const allOverNow = $derived(wantOn ?? sumsActive(d, profile));
  $effect(() => { allOver = allOverNow; });   // for the hint of the page
  $effect(() => { profile; wantOn = null; });
  function toggleAllOver() {
    if (gliding) return;
    const on = !allOverNow, p = profile;
    // off: remember the shares set on the device; on: bring exactly those back
    const key = `forge-allover:${d.identity.keyInfo.split("-")[3] || "unknown"}:${p}`;
    if (!on) {
      remembered[p] = sumsShares(d, p);
      try { localStorage.setItem(key, JSON.stringify(remembered[p])); } catch { /* kept for this session */ }
    } else if (!remembered[p]) {
      try { remembered[p] = JSON.parse(localStorage.getItem(key) ?? "null") ?? undefined; } catch { /* none */ }
    }
    const moves = sumsMapping(d, p, on, remembered[p]).map(([c, g, to]) => ({ c, g, from: d.mixer.values[p][c][g], to }));
    wantOn = on;
    if (!moves.length) return;
    gliding = true;
    const t0 = performance.now(), ms = 600;
    const step = (t: number) => {
      const k = Math.min(1, (t - t0) / ms), e = k * k * (3 - 2 * k);  // ease in and out
      for (const m of moves) {
        const v = Math.round(m.from + (m.to - m.from) * e);
        if (d.mixer.values[p][m.c][m.g] !== v) {
          d.mixer.values[p][m.c][m.g] = v;
          write(`mixer.${p}.${m.c}.${m.g}`, v);  // the level glides on the device as well
        }
      }
      if (k < 1) requestAnimationFrame(step);
      else gliding = false;
    };
    requestAnimationFrame(step);
  }
  const sumLocked = $derived(!allOverNow || gliding);

  // input level and output controls
  function inGain(g: number, raw: number) {
    if (g <= analogCount) { d.gain.in[g - 1] = raw; write(`gain.in.${g}`, raw); }
    else { d.gain.spdif[g - analogCount - 1] = raw; write(`gain.spdif.${g - analogCount}`, raw); }
  }
  const inScale = (g: number) => (g <= analogCount ? d.scales.in : d.scales.spdif);
  const inValue = (g: number) => (g <= analogCount ? d.gain.in[g - 1] : d.gain.spdif[g - analogCount - 1]);
  let linked = $state<Record<number, boolean>>({});
  function outGain(ch: number, raw: number) {
    const sc = d.scales.out!, pair = Math.floor((ch - 1) / 2), delta = raw - d.gain.out[ch - 1];
    for (const c of linked[pair] ? [2 * pair + 1, 2 * pair + 2] : [ch]) {
      if (c > d.gain.out.length) continue;
      const v = c === ch ? raw : Math.min(sc.max, Math.max(sc.min, d.gain.out[c - 1] + delta));
      d.gain.out[c - 1] = v;
      write(`gain.out.${c}`, v);
    }
  }
  // output limiter (forge-dsp-firmware#58): threshold per output, attack/release for all
  // the knob turns the depth: 0 = off, clockwise down to -24 dB (tenths, steps of 0.5 dB)
  const limShow = (depth: number) => (depth === 0 ? t("mixer.limiterOff") : `−${(depth / 10).toFixed(1)}`);
  const limParse = (text: string) => {
    const v = Number(text.replace(",", ".").replace("−", "-").trim());
    return /^(aus|off|-|–)$/i.test(text.trim()) ? 0 : Number.isNaN(v) ? null : Math.round(Math.abs(v) * 2) * 5;
  };
  function setLimit(o: number, tenths: number) {
    const L = d.limiter;
    if (!L) return;
    L.t[o - 1] = tenths;
    write(`system.dsp.limiter.${o}`, tenths);
  }
  function setLimTime(which: "attack" | "release", e: Event) {
    const L = d.limiter, el = e.currentTarget as HTMLInputElement;
    const x = Number(el.value.replace(",", "."));
    if (!L || Number.isNaN(x)) return;
    const v = which === "attack" ? Math.round(Math.min(100, Math.max(0.1, x)) * 10) : Math.round(Math.min(5000, Math.max(1, x)));
    L[which] = v;
    el.value = which === "attack" ? String(v / 10) : String(v);
    write(`system.dsp.limiter.${which}`, v);
  }
  $effect(() => { if (d.limiter) return A.watchLevels("out", dev); });  // limiter marks follow the output levels
  /** the output level reaches the threshold: the limiter works */
  const limiting = (o: number) => {
    const T = d.limiter?.t[o - 1] ?? 0, v = d.vuOut?.[o - 1];
    return T < 0 && v !== undefined && vuToDb(v) >= T / 10 - 0.5;
  };
  function toggle(kind: "mute" | "phase", ch: number) {
    const v = d[kind][ch - 1] ? 0 : 1;
    d[kind][ch - 1] = v;
    write(`${kind}.out.${ch}`, v);
  }
  const short = (g: number) => A.inPos(g, d);
</script>

<div class="bar">
  <div class="tabs" role="tablist" aria-label={t("mixer.mixerProfile")}>
    {#each profiles as p}
      <button role="tab" aria-selected={profile === p} class:on={profile === p} onclick={() => (profile = p)}>
        {t("common.profileN", { n: p })}{#if d.mixer.position === p}<span class="dot ok" title={t("common.active")}></span>{/if}</button>
    {/each}
  </div>
  {#if profile === d.mixer.position}
    <span class="muted">{t("mixer.activeProfileChangesHeard")}</span>
  {:else}
    <button class="primary" onclick={activate}>{t("mixer.activate")}</button>
    <span class="muted">{t("mixer.notActiveHeardOnly")}</span>
  {/if}
  <button class="allover" class:on={allOverNow} role="switch" aria-checked={allOverNow} disabled={gliding} onclick={toggleAllOver}
    title={t("mixer.commonSignalPathIts")}>
    <span class="sw"></span>All Over</button>
  <label class="src">
    <span class="muted">{t("mixer.digitalSource")}</span>
    <select value={val(1, 10) ?? 0} onchange={(e) => source(Number(e.currentTarget.value))}>
      {#if !sources.some((s) => s.value === (val(1, 10) ?? 0))}<option value={val(1, 10) ?? 0}>–</option>{/if}
      {#each sources as s}<option value={s.value} disabled={s.disabled}>{s.label}</option>{/each}
    </select>
  </label>
</div>

<section class="panel console">
  <div class="desk" style="--na:{analog.length}; --nd:{digital.length}">
    <!-- group titles -->
    <span></span>
    <span class="gtitle" style="grid-column: span {analog.length}">Analog</span><span></span>
    <span class="gtitle" style="grid-column: span {digital.length}">Digital</span><span></span>
    <span class="gtitle" class:locked={!allOverNow} style="grid-column: span 2">All Over</span>

    <!-- channel names -->
    <span class="rlabel muted">{t("common.channel")}</span>
    {#each analog as g}<span class="cname"><NameField value={inNameRaw(g)} placeholder={short(g)} label={t("mixer.nameName", { name: inDefault(g) })} onchange={(v) => setInName(g, v)} /></span>{/each}
    <span></span>
    {#each digital as g}<span class="cname"><NameField value={inNameRaw(g)} placeholder={short(g)} label={t("mixer.nameName", { name: inDefault(g) })} onchange={(v) => setInName(g, v)} /></span>{/each}
    <span></span>
    {#each SUM as n}<span class="cname fixed" class:locked={!allOverNow} title={t("mixer.sumN", { n })}>{n}</span>{/each}

    <!-- input level faders at the head of each strip -->
    <span class="rlabel faderrow muted">{t("common.inputLevel")}</span>
    {#each analog as g}<span class="cell faderrow">{#if inScale(g)}<DbFader value={inValue(g)} scale={inScale(g)!} label={t("mixer.levelName", { name: inDefault(g) })} onchange={(r) => inGain(g, r)} />{/if}</span>{/each}
    <span class="faderrow"></span>
    {#each digital as g}<span class="cell faderrow">{#if inScale(g)}<DbFader value={inValue(g)} scale={inScale(g)!} label={t("mixer.levelName", { name: inDefault(g) })} onchange={(r) => inGain(g, r)} />{/if}</span>{/each}
    <span class="faderrow"></span><span class="faderrow"></span><span class="faderrow"></span>

    <!-- sends: one row per output -->
    {#each outs as o}
      {@const c = mixerRowOfOutput(o)}
      <span class="rlabel" class:pairstart={o % 2 === 1}><span class="arrow">→</span><span class="num n">{A.chNumber(o, dev)}</span><span class="rn">{outName(o)}</span></span>
      {#each analog as g}<span class="cell" class:pairstart={o % 2 === 1}>{#if has(c, g)}<Knob size={40} value={val(c, g)!} min={lim.mixer[0]} max={lim.mixer[1]}
        label={t("mixer.b", { a: inDefault(g), b: outName(o) })} onchange={(v) => set(c, g, v)} />{/if}</span>{/each}
      <span></span>
      {#each digital as g}<span class="cell" class:pairstart={o % 2 === 1}>{#if has(c, g)}<Knob size={40} value={val(c, g)!} min={lim.mixer[0]} max={lim.mixer[1]}
        label={t("mixer.b", { a: inDefault(g), b: outName(o) })} onchange={(v) => set(c, g, v)} />{/if}</span>{/each}
      <span></span>
      {#each MIXER_BUS_COLUMNS as g, i}<span class="cell" class:pairstart={o % 2 === 1}>{#if has(c, g)}<Knob size={40} value={val(c, g)!} min={lim.mixer[0]} max={lim.mixer[1]}
        disabled={sumLocked} label={t("mixer.b", { a: t("mixer.sumN", { n: SUM[i] }), b: outName(o) })} onchange={(v) => set(c, g, v)} />{/if}</span>{/each}
    {/each}

    <!-- sends into the sums -->
    {#each MIXER_BUS_ROWS as c, i}
      <span class="rlabel sumrow" class:first={i === 0} class:locked={!allOverNow}><span class="arrow">→</span><span class="rn">{t("mixer.sumN", { n: SUM[i] })}</span></span>
      {#each analog as g}<span class="cell sumrow" class:first={i === 0}>{#if has(c, g)}<Knob size={40} value={val(c, g)!} min={lim.mixer[0]} max={lim.mixer[1]}
        disabled={sumLocked} label={t("mixer.b", { a: inDefault(g), b: t("mixer.sumN", { n: SUM[i] }) })} onchange={(v) => set(c, g, v)} />{/if}</span>{/each}
      <span class="sumrow" class:first={i === 0}></span>
      {#each digital as g}<span class="cell sumrow" class:first={i === 0}>{#if has(c, g)}<Knob size={40} value={val(c, g)!} min={lim.mixer[0]} max={lim.mixer[1]}
        disabled={sumLocked} label={t("mixer.b", { a: inDefault(g), b: t("mixer.sumN", { n: SUM[i] }) })} onchange={(v) => set(c, g, v)} />{/if}</span>{/each}
      <span class="sumrow" class:first={i === 0}></span><span class="sumrow" class:first={i === 0}></span><span class="sumrow" class:first={i === 0}></span>
    {/each}

  </div>
</section>

{#if d.scales.out}
  <section class="panel console outs">
    <h3>{t("common.outputs")}</h3>
    {#if A.spdifFromDsp(d)}<p class="muted small spdifhint" data-testid="mixer-spdif-hint">{t("spdif.outsAnalogOnly")}</p>{/if}
    <div class="bank">
      {#each outs as o}
        {@const pair = Math.floor((o - 1) / 2)}
        <div class="ostrip" class:gap={o % 2 === 1 && o > 1}>
          <span class="chn num">{A.chNumber(o, dev)}</span>
          <span class="oname"><NameField value={outNameRaw(o)} placeholder={outName(o)} label={t("mixer.nameName", { name: t("common.outputN", { n: o }) })} onchange={(v) => setOutName(o, v)} /></span>
          <DbFader value={d.gain.out[o - 1]} scale={d.scales.out} dim={!!d.mute[o - 1]} label={t("mixer.levelName", { name: outName(o) })} onchange={(r) => outGain(o, r)} />
          {#if d.limiter}
            <div class="lim" class:on={(d.limiter.t[o - 1] ?? 0) < 0} class:act={limiting(o)} title={t("mixer.limiterTitle")}>
              <Knob size={40} caption={t("mixer.limiter")} min={0} max={240} step={5} value={-(d.limiter.t[o - 1] ?? 0)}
                display={limShow} parse={limParse} label={t("mixer.limiterOf", { name: outName(o) })}
                onchange={(v) => setLimit(o, v ? -v : 0)} />
            </div>
          {/if}
          <div class="obtn">
            <button class="sq mute" class:on={!!d.mute[o - 1]} aria-pressed={!!d.mute[o - 1]} title={t("mixer.mute")} onclick={() => toggle("mute", o)}>M</button>
            <button class="sq" class:on={!!d.phase[o - 1]} aria-pressed={!!d.phase[o - 1]} title={t("mixer.invertPolarity180")} onclick={() => toggle("phase", o)}>Ø</button>
          </div>
          {#if o % 2 === 1}
            <button class="ghost link" class:on={linked[pair]} aria-pressed={!!linked[pair]} title={t("mixer.adjustPairBTogether", { a: o, b: o + 1 })}
              onclick={() => (linked[pair] = !linked[pair])}><Icon name="link" size={14} /></button>
          {/if}
        </div>
      {/each}
    </div>
    {#if d.limiter}
      <div class="limtimes">
        <span class="muted">{t("mixer.limiterAll")}</span>
        <label>{t("mixer.attack")} <input class="num" inputmode="decimal" value={d.limiter.attack !== null ? d.limiter.attack / 10 : ""}
          onchange={(e) => setLimTime("attack", e)} /> ms</label>
        <label>{t("mixer.release")} <input class="num" inputmode="numeric" value={d.limiter.release ?? ""}
          onchange={(e) => setLimTime("release", e)} /> ms</label>
        <span class="muted small">{t("mixer.limiterHint")}</span>
      </div>
    {/if}
  </section>
{/if}

<style>
  .spdifhint { margin: 0 0 .4rem; }
  .bar { display: flex; align-items: center; gap: .9rem; flex-wrap: wrap; margin-bottom: .75rem; }
  .tabs { display: flex; border: 1px solid var(--line-strong); border-radius: 8px; overflow: hidden; }
  .tabs button { border: 0; border-radius: 0; background: none; padding: .4rem .85rem; color: var(--muted); display: inline-flex; align-items: center; gap: .45rem; }
  .tabs button.on { background: color-mix(in srgb, var(--accent) 20%, transparent); color: var(--fg); }
  .src { display: flex; align-items: center; gap: .6rem; }
  select { padding: .4rem .6rem; border-radius: 8px; border: 1px solid var(--line-strong); background: var(--raised); }
  select option { background: var(--bg); }
  .allover { margin-left: auto; display: inline-flex; align-items: center; gap: .55rem; padding: .35rem .8rem .35rem .45rem; color: var(--muted); }
  .allover .sw { width: 2rem; height: 1.15rem; border-radius: 99px; background: var(--line-strong); position: relative; transition: background .2s; }
  .allover .sw::after { content: ""; position: absolute; top: 2px; left: 2px; width: calc(1.15rem - 4px); height: calc(1.15rem - 4px); border-radius: 50%; background: var(--fg); transition: transform .2s; }
  .allover.on { color: var(--fg); border-color: color-mix(in srgb, var(--accent) 55%, transparent); }
  .allover.on .sw { background: var(--accent); }
  .allover.on .sw::after { transform: translateX(.85rem); }
  .allover:disabled { opacity: 1; }

  /* the desk: one grid, so every control of a channel sits in its column */
  .console { padding: .9rem 1rem; overflow-x: auto; flex: none; }
  .desk { display: grid; align-items: center; justify-items: center; row-gap: .15rem; width: max-content;
    grid-template-columns: 10.5rem repeat(var(--na), 3.9rem) 1.1rem repeat(var(--nd), 3.9rem) 1.1rem repeat(2, 3.9rem); }
  .gtitle { justify-self: stretch; text-align: center; font-size: .68rem; font-weight: 650; letter-spacing: .1em; text-transform: uppercase; color: var(--muted);
    padding: .25rem 0; border-radius: 7px 7px 0 0; background: var(--raised); border-bottom: 2px solid var(--line-strong); }
  .desk > span:empty { justify-self: stretch; }
  .cname { width: 100%; padding: 0 .1rem; font-size: .8rem; text-align: center; }
  .cname :global(input) { text-align: center; margin: 0; padding: .15rem .1rem; }
  .cname.fixed { color: var(--fg); padding: .2rem 0; }
  .locked { opacity: .45; }
  .rlabel { justify-self: stretch; display: flex; align-items: baseline; gap: .4rem; padding-right: .6rem; white-space: nowrap; overflow: hidden; position: sticky; left: 0; background: var(--panel); z-index: 1; align-self: stretch; align-items: center; }
  .arrow { color: var(--faint); }
  .rlabel .n { color: var(--faint); min-width: .8rem; }
  .rn { overflow: hidden; text-overflow: ellipsis; }
  .cell { display: grid; place-items: center; }
  .pairstart { margin-top: .5rem; }
  .sumrow.first { margin-top: .6rem; padding-top: .6rem; border-top: 1px dashed var(--line-strong); justify-self: stretch; }
  .sumrow { justify-self: stretch; }
  .faderrow { margin-bottom: .5rem; padding: .5rem 0 .6rem; border-bottom: 1px solid var(--line-strong); justify-self: stretch; align-self: stretch; }
  .rlabel.faderrow { align-items: flex-start; font-size: .72rem; letter-spacing: .08em; text-transform: uppercase; }

  .outs { margin-top: .75rem; display: grid; gap: .6rem; }
  .bank { display: flex; gap: .35rem; padding-left: 10.5rem; width: max-content; }
  .ostrip { width: 4.6rem; display: grid; justify-items: center; gap: .3rem; padding: .5rem .2rem; border: 1px solid var(--line); border-radius: 10px; background: var(--raised); position: relative; }
  .ostrip.gap { margin-left: .9rem; }
  .chn { min-width: 1.5rem; padding: 0 .25rem; height: 1.5rem; display: grid; place-items: center; border-radius: 6px; background: var(--panel); color: var(--muted); font-size: .8rem; }
  .oname { width: 100%; font-size: .78rem; }
  .oname :global(input) { text-align: center; margin: 0; padding: .15rem .1rem; }
  .obtn { display: flex; gap: .25rem; }
  .lim { display: grid; justify-items: center; border-radius: 8px; padding: .1rem 0; transition: box-shadow .15s; }
  .lim:not(.on) { opacity: .6; }
  .lim.act { box-shadow: 0 0 0 2px var(--warn); }
  .limtimes { display: flex; gap: 1rem; align-items: center; flex-wrap: wrap; margin-top: .7rem; font-size: .85rem; }
  .limtimes input { width: 4rem; font: inherit; padding: .15rem .3rem; border-radius: 6px; border: 1px solid var(--line-strong); background: var(--panel); color: var(--fg); }
  .sq { width: 1.8rem; height: 1.8rem; padding: 0; font-weight: 650; color: var(--muted); font-size: .85rem; }
  .sq.on { background: color-mix(in srgb, var(--accent) 22%, transparent); border-color: var(--accent); color: var(--accent); }
  .sq.mute.on { background: color-mix(in srgb, var(--err) 22%, transparent); border-color: var(--err); color: var(--err); }
  .link { position: absolute; right: -1.05rem; top: 45%; z-index: 1; padding: .15rem; color: var(--faint); background: var(--panel); border: 1px solid var(--line); border-radius: 50%; display: grid; }
  .link.on { color: var(--accent); border-color: var(--accent); }
  .small { font-size: .8rem; }
  @media (max-width: 52rem) { .desk { grid-template-columns: 7rem repeat(var(--na), 3.9rem) 1.1rem repeat(var(--nd), 3.9rem) 1.1rem repeat(2, 3.9rem); } .bank { padding-left: 0; } }
</style>
