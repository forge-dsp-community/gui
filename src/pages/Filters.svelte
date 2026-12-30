<script lang="ts">
  import { t, tk, tx } from "../lib/i18n/index.svelte";
  import { pageKeys } from "../lib/keys.svelte";
  import { tick, untrack } from "svelte";
  import { allDevices, app, chainHidden, chNumber, outName, setPoolLengths, spdifFromDsp, write } from "../lib/app.svelte";
  import { channelColor } from "../lib/channelColors";
  import { isPort, limitsOf, loudnessReserved, planCopy, poolOf, proposeGrow, rawToDb, sumsActiveAnywhere, type Biquad, type DeviceState } from "../lib/device";
  import { coeffs, isActive, typeInfo, TYPES, viewRange, type SumPart } from "../lib/dsp/biquad";
  import { parseRew, planRew, type RewFilter } from "../lib/dsp/rew";
  import { blockWrites, dirOf, orderOf, ordersOf, passBlocks, sections, type Char, type PassBlock } from "../lib/dsp/passes";
  import ResponsePlot from "../components/ResponsePlot.svelte";
  import Icon from "../components/Icon.svelte";
  import VFader from "../components/VFader.svelte";
  import Knob from "../components/Knob.svelte";
  import CrossoverWizard from "../components/CrossoverWizard.svelte";

  // The channels of every Forge in the chain (#30): dev and ch are the channel shown; lists that may hold
  // channels of several (overlay, copy) use one number, device * 100 + channel.
  const devs = $derived(allDevices());
  let dev = $state(app.target);
  const shown = $derived(devs.includes(dev) ? dev : devs[0]);
  const d = $derived(app.devices[shown]);
  const gid = (c: number, n = shown) => n * 100 + c;
  const devOf = (id: number) => Math.floor(id / 100), chOf = (id: number) => id % 100;
  const bqOf = (id: number) => app.devices[devOf(id)]?.biquads[chOf(id)];
  const lim = $derived(limitsOf(d));
  const rate = $derived(d.identity.sampleRate || 96000);
  const port = $derived(isPort(d));
  // channels as the firmware numbers them: outputs 1..n, 35/36 = the two signal sums of the mixer
  const BUS: Record<number, string> = { 35: tk("common.sumA"), 36: tk("common.sumB") };
  // outputs first, the sums (35/36) last and only while "All Over" is on in the mixer or S/PDIF comes from
  // the DSP (their filters are the ones that act on S/PDIF, forge-dsp-firmware#82); "digital only": the sums only
  const channelsOf = (x: DeviceState) => Object.keys(x.biquads).map(Number).filter((c) => (c < 30 || sumsActiveAnywhere(x) || spdifFromDsp(x)) && !chainHidden(c, x)).sort((a, b) => a - b);
  const channels = $derived(channelsOf(d));
  const others = $derived(devs.flatMap((n) => channelsOf(app.devices[n]).map((c) => gid(c, n))).filter((id) => id !== gid(ch)));
  const chName = (ch: number, x = d) => (BUS[ch] ? tx(BUS[ch]) : outName(ch, x));
  const idName = (id: number) => chName(chOf(id), app.devices[devOf(id)]);
  /** with its number, and in a chain with its Forge: "2·1 Front L" */
  const idLabel = (id: number) => `${chOf(id) < 30 ? `${chNumber(chOf(id), devOf(id))} ` : devs.length > 1 ? `${devOf(id)}·` : ""}${idName(id)}`;
  let ch = $state(0);
  $effect(() => {
    if (!channels.includes(ch)) ch = channels.find((c) => c < 30) ?? channels[0] ?? 0;
  });
  const slots = $derived(Object.entries(d.biquads[ch] ?? {}).map(([n, bq]) => ({ n: Number(n), bq })).sort((a, b) => a.n - b.n));
  let selected = $state<number | null>(null);
  let showPhase = $state(false);
  let linked = $state(false);
  // other channels laid over the curve, each in its own colour (readable on dark and light)
  const colorOf = (id: number) => (chOf(id) > 30 ? channelColor(chOf(id)) : channelColor((chOf(id) - 1 + (devOf(id) - 1) * 5) % 10 + 1));
  // ?over=3,5 starts with these channels overlaid
  let over = $state<number[]>((new URLSearchParams(location.search).get("over") ?? "").split(",").map(Number).filter((n) => n > 0).map((n) => (n < 100 ? n + app.target * 100 : n)));
  const overlays = $derived(over.filter((c) => c !== gid(ch) && bqOf(c)).map((c) => ({ name: devs.length > 1 ? idLabel(c) : idName(c), color: colorOf(c), filters: Object.values(bqOf(c)) })));
  // crossover view (#5): electrical sum of this channel and the overlaid outputs, with output gain,
  // polarity and delay; muted outputs and the signal sums (35/36) do not take part
  let showSum = $state(true);
  const sumParts = $derived.by((): SumPart[] | null => {
    if (!showSum || ch > 30 || !d.biquads[ch]) return null;  // ch is 0 until the first channel is chosen
    const outs = [gid(ch), ...over.filter((c) => c !== gid(ch) && chOf(c) < 30 && bqOf(c))].map((id) => ({ x: app.devices[devOf(id)], c: chOf(id) }));
    if (outs.length < 2) return null;
    return outs.filter(({ x, c }) => !x.mute[c - 1]).map(({ x, c }) => ({
      list: Object.values(x.biquads[c]).filter(isActive).map((b) => coeffs(b, rate)),
      gain: x.scales.out ? 10 ** (rawToDb(x.scales.out, x.gain.out[c - 1] ?? x.scales.out.zero) / 20) : 1,
      invert: !!x.phase[c - 1],
      delay: ((x.delay.out[c - 1] ?? 0) * rate) / (x.identity.sampleRate || rate),   // in samples of the shown Forge
    }));
  });
  const toggleOver = (c: number) => { over = over.includes(c) ? over.filter((x) => x !== c) : [...over, c]; view = section(); };
  const partner = (c: number) => (c > 30 ? (c === 35 ? 36 : 35) : c % 2 ? c + 1 : c - 1);

  // Two kinds of biquads: EQ bands (peaking, by Q or by bandwidth) below the curve, and filters
  // (crossovers, shelves, notch, all passes …) with knobs above it.
  const EQ_Q = 1, EQ_BW = 18;
  const isBand = (bq: Biquad) => bq.type === EQ_Q || bq.type === EQ_BW;
  // #47: 1st order, Butterworth 12 and Linkwitz 12 are the blocks "Butterworth" / "Linkwitz-Riley" with their order
  const BLOCK_TYPES = [2, 3, 5, 8, 9, 11];
  const FILTER_TYPES = TYPES.filter((t) => t.type !== 0 && t.type !== EQ_Q && t.type !== EQ_BW && !BLOCK_TYPES.includes(t.type));
  const CHARS: { c: Char; name: string }[] = [{ c: "bw", name: "Butterworth" }, { c: "lr", name: "Linkwitz-Riley" }];
  const GROUP_LABEL: Record<string, string> = { EQ: tk("filters.shelfNotchBandPass"), Tiefpass: tk("filters.lowPass"), Hochpass: tk("filters.highPass"),
    Phase: tk("filters.phase"), Sonstige: tk("filters.other") };
  const filterGroups = [...new Set(FILTER_TYPES.map((t) => t.group))];
  // types the device reports (system.limits.types); without that: the port's own types need the port
  const can = (t: { type: number; port?: boolean }) => (lim.types ? lim.types.includes(t.type) : !t.port || port);

  // Both lists line up by frequency. The order is only taken over when an interaction ends
  // (pointer released, field left, added, removed), so nothing moves away under the hand.
  let order = $state<number[]>([]);
  const byFreq = () => slots.filter((s) => s.bq.type !== 0).sort((a, b) => a.bq.f - b.bq.f || a.n - b.n).map((s) => s.n);
  // The curve shows the section where this channel's filters are. Like the order it follows only
  // when an interaction ends, so the axis does not move while a point is dragged.
  let zoom = $state(true);
  let view = $state<[number, number] | undefined>(undefined);
  const section = () => viewRange([...slots.map((s) => s.bq), ...over.filter((c) => c !== gid(ch)).flatMap((c) => Object.values(bqOf(c) ?? {}))]
    .filter((b) => isActive(b) && b.type !== 19).map((b) => b.f), lim.freq);  // the overlaid channels count as well
  async function resort() {
    view = section();
    const next = byFreq();
    if (next.length === order.length && next.every((n, i) => n === order[i])) return;
    const el = document.activeElement as HTMLElement | null;
    order = next;
    await tick();
    if (el && el.isConnected && document.activeElement !== el) el.focus();  // moving a node may drop the focus
  }
  $effect(() => {
    ch; shown;
    order = untrack(byFreq);  // only the channel and its Forge are dependencies
    view = untrack(section);
  });
  const used = $derived([
    ...order.map((n) => slots.find((s) => s.n === n)).filter((s): s is { n: number; bq: Biquad } => !!s && s.bq.type !== 0),
    ...slots.filter((s) => s.bq.type !== 0 && !order.includes(s.n)),  // just added, not sorted in yet
  ]);
  const bands = $derived(used.filter((s) => isBand(s.bq)));
  // #47: high/low passes with the same direction, frequency and on/off are one block (one card)
  const blocks = $derived(passBlocks(used).filter((b) => b.slots.length > 1 || BLOCK_TYPES.includes(d.biquads[ch][b.slots[0]].type)));
  const blockOf = (n: number) => blocks.find((b) => b.slots.includes(n));
  const filters = $derived(used.filter((s) => !isBand(s.bq) && (blockOf(s.n)?.slots[0] ?? s.n) === s.n));
  /** label in lists and on the curve: bands 1, 2, 3 …, filters A, B, C … (a block: one letter) */
  const tag = (n: number) => {
    const b = bands.findIndex((s) => s.n === n);
    const lead = blockOf(n)?.slots[0] ?? n;
    return b >= 0 ? String(b + 1) : String.fromCharCode(65 + Math.max(0, filters.findIndex((s) => s.n === lead)));
  };
  // #77: the last two slots of a channel with a switched-on loudness block stay free for its shelves
  const reserved = $derived(loudnessReserved(d));
  const isReserved = (n: number) => reserved.has(`${ch}.${n}`);
  const nReserved = $derived(slots.filter((s) => isReserved(s.n)).length);
  const free = $derived(slots.filter((s) => s.bq.type === 0 && !isReserved(s.n)).length);
  const conflicts = $derived(slots.filter((s) => isReserved(s.n) && isActive(s.bq)).length);

  // copy this channel onto others (#5)
  let copyOpen = $state(false);
  let copyTo = $state<number[]>([]);
  let copyNote = $state("");
  function copyNow() {
    const plans = copyTo.map((c) => ({ c, ...planCopy(d.biquads[ch], bqOf(c)) }));
    const lost = plans.filter((p) => p.lost.length);
    const text = t("filters.copyFiltersEQFrom", { from: chName(ch), to: copyTo.map(devs.length > 1 ? idLabel : idName).join(", ") }) + "\n" +
      t("filters.allSlotsThereOverwritten") +
      (lost.length ? "\n\n" + t("filters.doesNotFitToo") + "\n" + lost.map((p) => `${idName(p.c)}: ${t("common.bandN", { n: p.lost.join(", ") })}`).join("\n") : "");
    if (!confirm(text)) return;
    let n = 0;
    for (const p of plans)
      for (const [slot, bq] of p.writes) {
        bqOf(p.c)[slot] = bq;
        send(chOf(p.c), slot, bq, devOf(p.c));
        n++;
      }
    copyNote = n ? t("filters.nSlotsWritten", { n }) : t("filters.alreadySameNothingWrite");
    copyOpen = false;
    copyTo = [];
  }

  // filters from REW (#23): into this channel only, the partner is not changed
  let xoverOpen = $state(false);   // crossover wizard (#25)
  let rewOpen = $state(false);
  let rewText = $state("");
  let rewReplace = $state(true);
  const rew = $derived<RewFilter[]>(rewText.trim() ? parseRew(rewText, lim, (ty) => can({ type: ty, port: typeInfo(ty)?.port })) : []);
  const rewOk = $derived(rew.flatMap((r) => (r.bq ? [r.bq] : [])));
  const rewPlan = $derived(planRew(d.biquads[ch] ?? {}, rewOk, rewReplace));
  async function rewFile(e: Event) {
    const f = (e.currentTarget as HTMLInputElement).files?.[0];
    (e.currentTarget as HTMLInputElement).value = "";
    if (f) rewText = await f.text();
  }
  function rewDescribe(r: RewFilter): string {
    if (!r.bq) return "";
    const ti = typeInfo(r.bq.type), p = [ti ? tx(ti.name) : String(r.bq.type), `${r.bq.f} Hz`];
    if (ti?.gain) p.push(`${r.bq.gain > 0 ? "+" : ""}${(r.bq.gain / 10).toFixed(1)} dB`);
    if (ti?.q) p.push(`Q ${+(r.bq.q / 1000).toFixed(2)}`);
    if (ti?.b && r.bq.type === 16) p.push(`${r.bq.b} Hz`);
    return p.join(", ");
  }
  function rewApply() {
    if (rewReplace && used.length && !confirm(t("rew.confirmReplace", { name: chName(ch) }))) return;
    for (const [n, bq] of rewPlan.writes) {
      d.biquads[ch][n] = bq;
      send(ch, n, bq);
    }
    copyNote = t("rew.done", { n: rewOk.length - rewPlan.lost });
    rewOpen = false;
    rewText = "";
    selected = null;
    resort();
  }

  function send(c: number, n: number, bq: Biquad, to = shown) {
    write(`biquad.${c}.${n}.calc`, [bq.type, bq.f, bq.gain, bq.q, bq.b, bq.flags], to);
  }
  /** change a biquad of this channel (and of its partner when linked) */
  function update(n: number, patch: Partial<Biquad>) {
    for (const c of linked && d.biquads[partner(ch)]?.[n] ? [ch, partner(ch)] : [ch]) {
      const bq = { ...d.biquads[c][n], ...patch };
      d.biquads[c][n] = bq;
      send(c, n, bq);
    }
  }
  const clamp = (v: number, [a, b]: [number, number]) => Math.max(a, Math.min(b, v));
  function setType(n: number, type: number) {
    const bq = d.biquads[ch][n], ti = typeInfo(type);
    const patch: Partial<Biquad> = { type, flags: bq.flags | 0x80 };
    if (!bq.f) patch.f = 1000;
    if (ti?.q && !bq.q) patch.q = 707;
    if (ti?.b === "Winkel (°)" && !(bq.b >= 1 && bq.b < 360)) patch.b = 90;
    if (ti?.b === "Bandbreite (Hz)" && !bq.b) patch.b = Math.round((patch.f ?? bq.f) / 3) || 100;
    if (!ti?.gain) patch.gain = 0;
    update(n, patch);
  }
  // biquad pools (port firmware, forge-dsp-firmware#47): a full channel can get more places
  let poolBusy = $state("");
  const GROW = 8;
  const canGrow = $derived(!!poolOf(d, ch));
  async function grow(): Promise<boolean> {
    const g = proposeGrow(d, ch, GROW);
    const k = poolOf(d, ch)!;
    if (!g?.got) {
      alert(t("filters.poolCoreKHas", { k: k.core }) + "\n\n" +
        t("filters.slotsCanMovedBy"));
      return false;
    }
    const from = k.channels.map((c, i) => ({ c, diff: c.len - g.lengths[i] })).filter((x) => x.diff > 0 && x.c.ch !== ch)
      .map((x) => t("filters.nFromName", { n: x.diff, name: chName(x.c.ch) }));
    if (!confirm(t("filters.allNSlotsName", { n: slots.length, name: chName(ch), more: g.got }) +
      (from.length ? ` ${t("filters.fromUnusedThere", { from: from.join(", ") })}` : ` ${t("filters.fromFreePool")}`) +
      "?\n\n" + t("filters.forgeRestartsAbout40"))) return false;
    poolBusy = "…";
    const err = await setPoolLengths(g.core, g.lengths, (t) => (poolBusy = t), shown);
    poolBusy = "";
    if (err) { alert(err); return false; }
    return true;
  }
  async function add(kind: "band" | "filter") {
    if (!slots.some((s) => s.bq.type === 0 && !isReserved(s.n)) && !(canGrow && (await grow()))) return;
    const slot = slots.find((s) => s.bq.type === 0 && !isReserved(s.n));
    if (!slot) return;
    update(slot.n, kind === "band" ? { type: EQ_Q, f: 1000, gain: 0, q: 1414, b: 707, flags: 128 }
      : { type: 9, f: 80, gain: 0, q: 707, b: 0, flags: 128 });  // Butterworth high pass
    selected = slot.n;
    resort();
  }
  function remove(n: number) {
    for (const m of blockOf(n)?.slots ?? [n]) {
      update(m, { type: 0, f: 0, gain: 0, q: 0, b: 0, flags: 0 });
      if (selected === m) selected = null;
    }
    resort();
  }
  /** a change of every biquad of a block (frequency, on/off) */
  function updateAll(n: number, patch: Partial<Biquad>) {
    for (const m of blockOf(n)?.slots ?? [n]) update(m, patch);
  }
  // #47: characteristic and order of a block; a single filter becomes a block when it gets one
  const blockValue = (n: number, bq: Biquad) => {
    const b = blockOf(n);
    return b ? `${b.kind?.char ?? "x"}:${b.dir}` : `t:${bq.type}`;
  };
  function toBlock(n: number, char: Char, dir: "lp" | "hp", order?: number) {
    const b: PassBlock = blockOf(n) ?? { dir, f: d.biquads[ch][n].f, slots: [n], kind: null };
    const was = order ?? b.kind?.order ?? (dirOf(d.biquads[ch][n].type) ? orderOf(b.slots.map((m) => d.biquads[ch][m])) : 2);
    const orders = ordersOf(char);
    const ord = orders.find((o) => o >= was) ?? orders[orders.length - 1];
    const f = d.biquads[ch][n].f || (dir === "hp" ? 80 : 3000);
    const freeNs = slots.filter((s) => s.bq.type === 0 && !isReserved(s.n)).map((s) => s.n);
    const { writes, lost } = blockWrites(b, sections(char, ord, dir, f), freeNs);
    if (lost) {
      alert(t("filters.passNoRoom", { n: lost }));
      return;
    }
    for (const [m, bq] of writes) update(m, bq);
    selected = writes[0][0];
    resort();
  }
  function chooseType(n: number, v: string) {
    const [k, x] = v.split(":");
    if (k === "bw" || k === "lr") return toBlock(n, k, x as "lp" | "hp");
    const b = blockOf(n);
    if (b) for (const m of b.slots.slice(1)) update(m, { type: 0, f: 0, gain: 0, q: 0, b: 0, flags: 0 });
    setType(n, Number(x));
    resort();
  }
  /** an EQ band by Q or by bandwidth: the same filter, the other parameter (Q = f / bandwidth) */
  function bandMode(n: number, bq: Biquad, byBandwidth: boolean) {
    if (byBandwidth === (bq.type === EQ_BW)) return;
    if (byBandwidth) update(n, { type: EQ_BW, b: clamp(Math.round(bq.f / Math.max(bq.q / 1000, 0.001)), [1, lim.bqB[1]]) });
    else update(n, { type: EQ_Q, q: clamp(Math.round((bq.f / Math.max(bq.b, 1)) * 1000), lim.bqQ) });
  }
  function num(e: Event, n: number, key: "f" | "gain" | "q" | "b", scale: number, range: [number, number]) {
    const el = e.currentTarget as HTMLInputElement;
    const v = Number(el.value.replace(",", "."));
    if (!Number.isNaN(v)) update(n, { [key]: clamp(Math.round(v * scale), range) });
    el.value = String(d.biquads[ch][n][key] / scale);
    resort();
  }
  // Tab in a value field of a band goes to the same field of the next band (Shift+Tab: previous)
  function tabAcross(e: KeyboardEvent) {
    if (e.key !== "Tab") return;
    const el = e.currentTarget as HTMLInputElement;
    const row = [...(el.closest(".strips")?.querySelectorAll<HTMLInputElement>(`input[data-k="${el.dataset.k}"]:not(:disabled)`) ?? [])];
    const next = row[row.indexOf(el) + (e.shiftKey ? -1 : 1)];
    if (!next) return;
    e.preventDefault();
    next.focus();
    next.select();
  }

  // knobs on a logarithmic scale: position 0..STEPS, the value field shows the real unit
  const STEPS = 600;
  const toPos = (v: number, [lo, hi]: [number, number]) => Math.round((Math.log(clamp(v || lo, [lo, hi]) / lo) / Math.log(hi / lo)) * STEPS);
  const fromPos = (p: number, [lo, hi]: [number, number]) => lo * Math.pow(hi / lo, p / STEPS);
  const qRange = $derived<[number, number]>([Math.max(100, lim.bqQ[0]), lim.bqQ[1]]);   // 0.1 … 10
  const bwRange = $derived<[number, number]>([Math.max(1, lim.bqB[0]), lim.bqB[1]]);
  const parseNum = (t: string) => { const v = Number(t.replace(",", ".").replace("−", "-")); return Number.isNaN(v) ? null : v; };
  const fmtHz = (f: number) => String(Math.round(f));

  // keyboard (#24): F1–F8 output, F9/F10 sum A/B, ←/→ band, ↑/↓ gain (Shift ×10), F/Q its fields
  $effect(() => {
    pageKeys.fn = (e) => {
      const fn = /^F(\d{1,2})$/.exec(e.key);
      if (fn) {
        const n = Number(fn[1]), c = n <= 8 ? n : n === 9 ? 35 : n === 10 ? 36 : 0;
        // chain (#30): with Shift the channels of the second Forge
        const v = devs.length > 1 ? devs[e.shiftKey ? 1 : 0] : shown;
        if (!channelsOf(app.devices[v]).includes(c)) return false;
        dev = v; ch = c; selected = null;
        return true;
      }
      if (e.key === "ArrowLeft" || e.key === "ArrowRight") {
        if (!bands.length) return false;
        const i = bands.findIndex((b) => b.n === selected), d = e.key === "ArrowRight" ? 1 : -1;
        selected = bands[i < 0 ? (d > 0 ? 0 : bands.length - 1) : (i + d + bands.length) % bands.length].n;
        return true;
      }
      const cur = selected !== null ? used.find((s) => s.n === selected) : undefined;
      if ((e.key === "ArrowUp" || e.key === "ArrowDown") && cur && typeInfo(cur.bq.type)?.gain) {
        update(cur.n, { gain: clamp(cur.bq.gain + (e.key === "ArrowUp" ? 1 : -1) * (e.shiftKey ? 10 : 1), lim.bqGain) });
        return true;
      }
      const field = e.key.toLowerCase() === "f" ? "f" : e.key.toLowerCase() === "q" ? "w" : "";
      if (field && cur) {
        const el = document.querySelector<HTMLInputElement>(`.strip.sel input[data-k="${field}"]`);
        if (!el) return false;
        el.focus();
        el.select();
        return true;
      }
      return false;
    };
    return () => { pageKeys.fn = null; };
  });
  const gainFrac = (g: number) => (g - lim.bqGain[0]) / (lim.bqGain[1] - lim.bqGain[0]);
  const fmtG = (g: number) => `${g > 0 ? "+" : g < 0 ? "−" : ""}${Math.abs(g / 10).toFixed(1)} dB`;
</script>

<svelte:window onpointerup={resort} />

<header class="head">
  <div>
    <h2>{t("common.filtersEQ")}</h2>
    <p class="muted">{t("filters.aboveFiltersChannelCrossovers")}</p>
  </div>
</header>

<div class="chans" role="tablist" aria-label={t("common.channel")}>
  {#each devs as v (v)}
    {#if devs.length > 1}<span class="devrow muted">{t("app.chainEntry", { n: v, model: app.devices[v].identity.model || "?" })}</span>{/if}
    {#each channelsOf(app.devices[v]) as c}
      {@const n = Object.values(app.devices[v].biquads[c]).filter(isActive).length}
      {@const on = v === shown && ch === c}
      <button role="tab" aria-selected={on} class:on class:bus={c > 30} onclick={() => { dev = v; ch = c; selected = null; }}>
        {#if c < 30}<span class="num n">{chNumber(c, v)}</span>{/if}<span>{chName(c, app.devices[v])}</span>{#if n}<span class="tag num">{n}</span>{/if}
      </button>
    {/each}
  {/each}
</div>
{#if spdifFromDsp(d)}<p class="panel muted small spdifhint" data-testid="filters-spdif-hint">{ch > 30 ? t("spdif.sumActs") : t("spdif.outFiltersAnalogOnly")}</p>{/if}

<!-- filters: crossovers, shelves, notch, all passes -->
<section class="panel block">
  <div class="blockhead"><h3>{t("filters.filters")} <span class="muted num">{filters.length}</span></h3></div>
  <div class="cards">
    {#each filters as { n, bq } (n)}
      {@const ti = typeInfo(bq.type)}
      {@const blk = blockOf(n)}
      {@const ord = blk ? (blk.kind?.order ?? orderOf(blk.slots.map((m) => d.biquads[ch][m]))) : 0}
      {@const orders = ordersOf(blk?.kind?.char ?? "bw")}
      <!-- svelte-ignore a11y_no_static_element_interactions -->
      <div class="card" class:sel={selected === n} class:off={!isActive(bq)} onpointerdown={() => (selected = n)} onfocusin={() => (selected = n)}>
        <div class="cardhead">
          <span class="nr">{tag(n)}</span>
          <select value={blockValue(n, bq)} aria-label={t("filters.typeFilterN", { n: tag(n) })} title={blk ? "" : ti ? tx(ti.name) : ""} onchange={(e) => chooseType(n, e.currentTarget.value)}>
            {#if !ti}<option value="t:{bq.type}">{t("common.typeN", { n: bq.type })}</option>{/if}
            {#if blk && !blk.kind}<option value="x:{blk.dir}">{t("filters.passOwn", { dir: t(blk.dir === "hp" ? "filters.highPass" : "filters.lowPass") })}</option>{/if}
            {#each filterGroups as g}
              <optgroup label={tx(GROUP_LABEL[g] ?? g)}>
                {#if g === "Tiefpass" || g === "Hochpass"}
                  {#each CHARS as c}<option value="{c.c}:{g === 'Hochpass' ? 'hp' : 'lp'}">{c.name}</option>{/each}
                {/if}
                {#each FILTER_TYPES.filter((x) => x.group === g) as x}
                  <option value="t:{x.type}" disabled={!can(x)}>{tx(x.name)}{can(x) ? "" : ` ${t("filters.notFirmware")}`}</option>
                {/each}
              </optgroup>
            {/each}
          </select>
          <button class="sw" class:on={isActive(bq)} aria-pressed={isActive(bq)} title={t("filters.filterOff")}
            onclick={() => updateAll(n, { flags: bq.flags ^ 0x80 })}>{isActive(bq) ? t("filters.on") : t("common.off2")}</button>
          <button class="ghost del" title={t("filters.removeFilter")} aria-label={t("filters.removeFilterN", { n: tag(n) })} onclick={() => remove(n)}><Icon name="close" size={14} /></button>
        </div>
        <div class="knobs">
          {#if bq.type !== 19}
            <Knob size={46} caption={t("filters.frequency")} unit="Hz" label={t("filters.frequencyFilterN", { n: tag(n) })} min={0} max={STEPS} value={toPos(bq.f, lim.freq)}
              display={() => fmtHz(bq.f)} parse={(tx) => { const v = parseNum(tx); return v === null ? null : toPos(v, lim.freq); }}
              onchange={(p) => updateAll(n, { f: Math.round(fromPos(p, lim.freq)) })} />
          {/if}
          {#if blk}
            <Knob size={46} caption={t("filters.slope")} unit="dB/Okt." label={t("filters.slopeFilterN", { n: tag(n) })} min={0} max={orders.length - 1}
              value={Math.max(0, orders.indexOf(ord))} options={orders.map((o, i) => ({ value: i, label: String(o * 6) }))}
              onchange={(i) => toBlock(n, blk.kind?.char ?? "bw", blk.dir, orders[i])} />
          {/if}
          {#if !blk && ti?.gain}
            <Knob size={46} caption={t("common.level")} unit="dB" label={t("filters.levelFilterN", { n: tag(n) })} min={lim.bqGain[0]} max={lim.bqGain[1]} value={bq.gain}
              display={(v) => (v / 10).toFixed(1)} parse={(tx) => { const v = parseNum(tx); return v === null ? null : Math.round(v * 10); }}
              onchange={(v) => update(n, { gain: v })} />
          {/if}
          {#if !blk && ti?.q}
            <Knob size={46} caption={t("filters.q")} unit="Q" label={t("filters.qFilterN", { n: tag(n) })} min={0} max={STEPS} value={toPos(bq.q, qRange)}
              display={() => String(bq.q / 1000)} parse={(tx) => { const v = parseNum(tx); return v === null ? null : toPos(v * 1000, qRange); }}
              onchange={(p) => update(n, { q: Math.round(fromPos(p, qRange)) })} />
          {/if}
          {#if !blk && ti?.b === "Winkel (°)"}
            <Knob size={46} caption={t("filters.angle")} unit="°" label={t("filters.angleFilterN", { n: tag(n) })} min={1} max={359} value={clamp(bq.b, [1, 359])}
              onchange={(v) => update(n, { b: v })} />
          {:else if !blk && ti?.b}
            <Knob size={46} caption={t("filters.bandwidth")} unit="Hz" label={t("filters.bandwidthFilterN", { n: tag(n) })} min={0} max={STEPS} value={toPos(bq.b, bwRange)}
              display={() => fmtHz(bq.b)} parse={(tx) => { const v = parseNum(tx); return v === null ? null : toPos(v, bwRange); }}
              onchange={(p) => update(n, { b: Math.round(fromPos(p, bwRange)) })} />
          {/if}
        </div>
        {#if blk}<span class="bqn" data-testid="block-biquads">{blk.slots.length === 1 ? t("filters.oneBiquad") : t("filters.nBiquads", { n: blk.slots.length })}</span>{/if}
      </div>
    {/each}
    <button class="add" onclick={() => add("filter")} disabled={(!free && !canGrow) || !!poolBusy} title={free ? t("filters.addFilter") : t("filters.addFilterGetsMore")}><span class="plus">+</span><span>{t("filters.filters")}</span></button>
  </div>
</section>

<section class="panel plot">
  <div class="plothead">
    <h3>{devs.length > 1 ? idLabel(gid(ch)) : chName(ch)}</h3>
    <label class="check" title={t("filters.showOnlyFrequencyRange")}><input type="checkbox" bind:checked={zoom} /> {t("filters.zoom")}</label>
    <label class="check"><input type="checkbox" bind:checked={showPhase} /> {t("filters.phase")}</label>
    {#if d.biquads[partner(ch)]}
      <label class="check" title={t("filters.applyEveryChangeName", { name: chName(partner(ch)) })}>
        <input type="checkbox" bind:checked={linked} /> {t("filters.linkName", { name: chName(partner(ch)) })}</label>
    {/if}
    {#if others.length}
      <button class="ghost copybtn" aria-expanded={copyOpen} onclick={() => { copyOpen = !copyOpen; copyNote = ""; }}
        title={t("filters.copyAllFiltersEQ")}>{t("filters.copy")}</button>
    {/if}
    <button class="ghost copybtn" aria-expanded={rewOpen} onclick={() => { rewOpen = !rewOpen; copyNote = ""; }}
      title={t("rew.title")}>{t("rew.button")}</button>
    {#if d.gain.out.length >= 4}
      <button class="ghost copybtn" onclick={() => { xoverOpen = true; copyNote = ""; }}>{t("xover.button")}</button>
    {/if}
  </div>
  {#if rewOpen}
    <div class="rew" role="group" aria-label={t("rew.title")}>
      <p class="muted small">{t("rew.howTo")}</p>
      <div class="rewrow">
        <label class="filebtn">{t("rew.file")}<input type="file" accept=".txt,.cfg,text/plain" onchange={rewFile} /></label>
      </div>
      <textarea bind:value={rewText} rows="5" aria-label={t("rew.paste")} placeholder="Filter  1: ON  PK  Fc 63.0 Hz  Gain -5.0 dB  Q 4.00"></textarea>
      {#if rewText.trim()}
        {#if rew.length}
          <p class="small">{t("rew.nFound", { n: rew.length, ok: rewOk.length })}</p>
          <ul class="rewlist">
            {#each rew as r}
              <li class:off={!r.bq}><span class="num">{r.nr}</span> <span class="kind">{r.kind}</span>
                {rewDescribe(r)}{#if r.note}<em class:warn={!r.bq || r.note === "rew.limited"}>{"\u00a0– "}{t(r.note)}</em>{/if}</li>
            {/each}
          </ul>
          <div class="rewrow">
            <label class="check"><input type="radio" name="rewmode" checked={rewReplace} onchange={() => (rewReplace = true)} /> {t("rew.replace")}</label>
            <label class="check"><input type="radio" name="rewmode" checked={!rewReplace} onchange={() => (rewReplace = false)} /> {t("rew.add")}</label>
          </div>
          {#if rewPlan.lost}<p class="warn small">{t("rew.lost", { n: rewPlan.lost })}</p>{/if}
          <div class="rewrow">
            <button class="primary" disabled={!rewOk.length || rewPlan.lost >= rewOk.length} onclick={rewApply}>
              {t("rew.apply", { n: rewOk.length - rewPlan.lost, name: chName(ch) })}</button>
            <button class="ghost" onclick={() => { rewOpen = false; rewText = ""; }}>{t("common.cancel")}</button>
          </div>
        {:else}
          <p class="warn small">{t("rew.noneFound")}</p>
        {/if}
      {/if}
    </div>
  {/if}
  {#if copyOpen}
    <div class="copy" role="group" aria-label={t("filters.copyTarget")}>
      <span class="muted">{t("filters.copyName", { name: chName(ch) })}</span>
      {#each others as c}
        <label class="chip" class:on={copyTo.includes(c)} style="--c:{colorOf(c)}">
          <input type="checkbox" checked={copyTo.includes(c)}
            onchange={(e) => (copyTo = (e.target as HTMLInputElement).checked ? [...copyTo, c] : copyTo.filter((x) => x !== c))} />
          {idLabel(c)}</label>
      {/each}
      <button class="primary" disabled={!copyTo.length} onclick={copyNow}>{t("filters.copy2")}</button>
      <button class="ghost" onclick={() => { copyOpen = false; copyTo = []; }}>{t("common.cancel")}</button>
    </div>
  {/if}
  {#if copyNote}<p class="muted small copynote">{copyNote}</p>{/if}
  {#if others.length}
    <div class="overlay" role="group" aria-label={t("filters.layMoreChannelsOver")}>
      <span class="muted">{t("filters.overlay")}</span>
      {#each others as c}
        <button class="chip" class:on={over.includes(c)} aria-pressed={over.includes(c)} style="--c:{colorOf(c)}" onclick={() => toggleOver(c)}>
          <span class="swatch"></span>{idLabel(c)}</button>
      {/each}
      {#if over.length}<button class="ghost clear" onclick={() => { over = []; view = section(); }}>{t("common.none")}</button>{/if}
      {#if ch < 30 && over.some((c) => chOf(c) < 30 && c !== gid(ch))}
        <label class="check sumtoggle" title={t("filters.electricalSumChannelOverlaid")}>
          <input type="checkbox" bind:checked={showSum} /> {t("filters.sum")}</label>
      {/if}
    </div>
  {/if}
  <ResponsePlot filters={used.map((s) => ({ ...s, label: tag(s.n), point: (blockOf(s.n)?.slots[0] ?? s.n) === s.n }))} {rate} freq={lim.freq} view={zoom ? view : undefined} {overlays} sum={sumParts} gainRange={lim.bqGain} {selected} {showPhase}
    onselect={(n) => (selected = n)}
    onmove={(n, f, g) => (g === null ? updateAll(n, { f }) : update(n, { f, gain: g }))}
    onq={(n, k) => { if (!blockOf(n)) update(n, { q: clamp(Math.round(d.biquads[ch][n].q * k), lim.bqQ) }); }} />
</section>

<!-- EQ bands -->
<section class="panel block">
  <div class="blockhead"><h3>{t("filters.eqBands")} <span class="muted num">{bands.length}</span></h3>
    <span class="muted small">{t("filters.nMSlotsChannel", { n: free, m: slots.length })}{#if nReserved}
      · <span data-testid="loudness-reserved">{t("filters.ldReserved", { n: nReserved })}</span>{/if}{#if conflicts}
      · <span class="warnt">{t("filters.ldConflict", { n: conflicts })}</span>{/if}{#if canGrow}
      · <button class="link" onclick={() => (app.page = "biquads")}>{t("filters.allocateSlots")}</button>{/if}</span></div>
  <div class="strips">
    {#each bands as { n, bq } (n)}
      {@const bw = bq.type === EQ_BW}
      <!-- svelte-ignore a11y_no_static_element_interactions -->
      <div class="strip" class:sel={selected === n} class:off={!isActive(bq)} onpointerdown={() => (selected = n)} onfocusin={() => (selected = n)}>
        <div class="striphead">
          <span class="nr">{tag(n)}</span>
          <button class="ghost del" title={t("filters.removeBand")} aria-label={t("filters.removeBandN", { n: tag(n) })} onclick={() => remove(n)}><Icon name="close" size={14} /></button>
        </div>
        <button class="sw" class:on={isActive(bq)} aria-pressed={isActive(bq)} title={t("filters.bandOff")}
          onclick={() => update(n, { flags: bq.flags ^ 0x80 })}>{isActive(bq) ? t("filters.on") : t("common.off2")}</button>
        <div class="fader">
          <VFader frac={gainFrac(bq.gain)} zero={gainFrac(0)} label={t("filters.levelBandN", { n: tag(n) })} valuetext={fmtG(bq.gain)}
            onfrac={(f) => update(n, { gain: Math.round(lim.bqGain[0] + f * (lim.bqGain[1] - lim.bqGain[0])) })}
            onstep={(dir) => update(n, { gain: clamp(bq.gain + dir * 5, lim.bqGain) })} />
        </div>
        <label class="f"><span>{t("filters.levelDB")}</span><input class="num" data-k="gain" onkeydown={tabAcross} value={bq.gain / 10} inputmode="decimal"
          onchange={(e) => num(e, n, "gain", 10, lim.bqGain)} /></label>
        <label class="f"><span>{t("filters.frequencyHz")}</span><input class="num" data-k="f" onkeydown={tabAcross} value={bq.f} inputmode="numeric"
          onchange={(e) => num(e, n, "f", 1, lim.freq)} /></label>
        <div class="f">
          <span class="mode" role="group" aria-label={t("filters.giveWidthBandAs")}>
            <button class:on={!bw} aria-pressed={!bw} title={t("filters.widthAsQ")} onclick={() => bandMode(n, bq, false)}>Q</button>
            <button class:on={bw} aria-pressed={bw} title={t("filters.widthAsBandwidthHz")} onclick={() => bandMode(n, bq, true)}>Hz</button>
          </span>
          {#if bw}
            <input class="num" data-k="w" onkeydown={tabAcross} value={bq.b} inputmode="numeric" aria-label={t("filters.bandwidthBandNHz", { n: tag(n) })}
              title={t("filters.bandwidthHz")} onchange={(e) => num(e, n, "b", 1, [1, lim.bqB[1]])} />
          {:else}
            <input class="num" data-k="w" onkeydown={tabAcross} value={bq.q / 1000} inputmode="decimal" aria-label={t("filters.qBandN", { n: tag(n) })}
              title={t("filters.q2")} onchange={(e) => num(e, n, "q", 1000, lim.bqQ)} />
          {/if}
        </div>
      </div>
    {/each}
    <button class="add" onclick={() => add("band")} disabled={(!free && !canGrow) || !!poolBusy} title={free ? t("filters.addEQBand") : t("filters.addEQBandGets")}><span class="plus">+</span><span>{t("filters.band")}</span></button>
  </div>
</section>

{#if poolBusy}<p class="poolbusy">{poolBusy}</p>{/if}

{#if xoverOpen}
  <CrossoverWizard dev={shown} onclose={() => (xoverOpen = false)} ondone={(n) => { xoverOpen = false; copyNote = n; resort(); }} />
{/if}

<style>
  .spdifhint { padding: .5rem .8rem; margin: 0 0 .6rem; }
  .warnt { color: var(--warn); }
  .poolbusy { color: var(--accent); font-size: .85rem; margin: .5rem 0; }
  .link { border: 0; background: none; padding: 0; color: var(--accent); font-size: inherit; cursor: pointer; }
  .head { margin-bottom: 1rem; }
  .chans { display: flex; flex-wrap: wrap; gap: .35rem; margin-bottom: .75rem; }
  .chans button { display: inline-flex; align-items: center; gap: .45rem; padding: .35rem .7rem; color: var(--muted); }
  .chans button.on { background: color-mix(in srgb, var(--accent) 20%, transparent); border-color: color-mix(in srgb, var(--accent) 55%, transparent); color: var(--fg); }
  .chans .devrow { flex-basis: 100%; font-size: .8rem; margin-top: .2rem; }
  .chans .n { color: var(--faint); }
  .chans .bus { border-style: dashed; }
  .block { padding: .8rem 1rem; display: grid; gap: .5rem; min-width: 0; flex: none; }
  .blockhead { display: flex; justify-content: space-between; align-items: baseline; gap: 1rem; }
  .small { font-size: .78rem; }
  .plot { padding: .8rem 1rem .4rem; margin: .75rem 0; flex: none; }
  .plothead { display: flex; align-items: center; gap: 1.25rem; flex-wrap: wrap; margin-bottom: .3rem; }
  .plothead h3 { margin-right: auto; }
  .check { display: inline-flex; align-items: center; gap: .4rem; color: var(--muted); font-size: .85rem; }
  .check input { accent-color: var(--accent); }
  .overlay { display: flex; flex-wrap: wrap; align-items: center; gap: .3rem; margin-bottom: .4rem; font-size: .8rem; }
  .rew { display: grid; gap: .45rem; padding: .5rem 0; border-top: 1px solid var(--line); }
  .rew textarea { width: 100%; font-family: var(--mono, monospace); font-size: .8rem; resize: vertical; min-height: 5rem;
    background: var(--raised); color: var(--fg); border: 1px solid var(--line-strong); border-radius: 8px; padding: .4rem .5rem; }
  .rewrow { display: flex; flex-wrap: wrap; gap: .5rem 1rem; align-items: center; }
  .rewlist { margin: 0; padding: 0; list-style: none; display: grid; gap: .1rem; font-size: .82rem; max-height: 14rem; overflow-y: auto; }
  .rewlist .num { color: var(--faint); display: inline-block; min-width: 1.6rem; text-align: right; }
  .rewlist .kind { color: var(--muted); display: inline-block; min-width: 3.2rem; }
  .rewlist li.off { color: var(--muted); }
  .rewlist em { font-style: normal; }
  .warn { color: var(--warn); }
  .filebtn { padding: .35rem .8rem; border-radius: 8px; border: 1px solid var(--line-strong); background: var(--raised); cursor: pointer; font-size: .85rem; position: relative; }
  .filebtn input { position: absolute; width: 1px; height: 1px; opacity: 0; }
  .filebtn:focus-within { outline: 2px solid var(--accent); outline-offset: 2px; }
  .copy { display: flex; flex-wrap: wrap; gap: .4rem; align-items: center; padding: .5rem 0; border-top: 1px solid var(--line); }
  .copy .chip { border: 1px solid var(--line-strong); cursor: pointer; position: relative; background: var(--raised); }
  .copy .chip input { position: absolute; opacity: 0; width: 1px; height: 1px; }
  .copy .chip:focus-within { outline: 2px solid var(--accent); outline-offset: 2px; }
  .copynote { margin: 0; }
  .chip { display: inline-flex; align-items: center; gap: .35rem; padding: .15rem .55rem; font-size: .78rem; color: var(--muted); border-radius: 99px; }
  .chip .swatch { width: .6rem; height: .6rem; border-radius: 50%; border: 1.5px solid var(--c); }
  .chip.on { color: var(--fg); border-color: var(--c); }
  .chip.on .swatch { background: var(--c); }
  .clear { font-size: .78rem; color: var(--muted); padding: .15rem .4rem; }

  /* filter cards wrap onto further rows; the band strips stay in one row and scroll sideways */
  .cards { display: flex; flex-wrap: wrap; gap: .5rem; align-items: stretch; }
  .strips { display: flex; gap: .4rem; overflow-x: auto; padding-bottom: .4rem; align-items: stretch; }
  .card, .strip { flex: none; display: flex; flex-direction: column; gap: .45rem; padding: .5rem; border: 1px solid var(--line); border-radius: 10px; background: var(--raised); }
  .card.sel, .strip.sel { border-color: color-mix(in srgb, var(--accent) 60%, transparent); background: color-mix(in srgb, var(--accent) 9%, var(--raised)); }
  .card.off .knobs, .strip.off > :not(.striphead) { opacity: .5; }
  .cardhead, .striphead { display: flex; align-items: center; gap: .35rem; }
  .nr { min-width: 1.4rem; height: 1.4rem; display: grid; place-items: center; border-radius: 50%; border: 1.5px solid var(--accent); font-size: .75rem; font-weight: 650; }
  .sw { padding: .15rem .5rem; font-size: .75rem; color: var(--muted); }
  .sw.on { background: color-mix(in srgb, var(--accent) 22%, transparent); border-color: var(--accent); color: var(--accent); }
  .del { margin-left: auto; color: var(--muted); padding: .2rem; display: grid; }
  select { padding: .3rem .35rem; border-radius: 7px; border: 1px solid var(--line-strong); background: var(--panel); font-size: .82rem; text-overflow: ellipsis; width: 12.5rem; }
  select option, select optgroup { background: var(--bg); }
  .knobs { display: flex; gap: .2rem; justify-content: flex-start; min-height: 5.9rem; }
  .knobs :global(.knob) { width: 5rem !important; }
  .knobs :global(.knob .val input) { max-width: 3.6rem; }
  .card .del { margin-left: 0; }
  .bqn { align-self: flex-end; margin-top: -.35rem; font-size: .68rem; color: var(--faint); }

  .strip { width: 4.5rem; padding: .4rem .3rem; gap: .35rem; }
  .strip .sw { width: 100%; padding: .12rem 0; }
  .strip .f input { width: 100%; min-width: 0; text-align: center; font-size: .85rem; padding: .22rem .15rem; }
  .strip .f > span:first-child { text-align: center; }
  .fader { display: grid; justify-items: center; }
  .f { display: grid; gap: .1rem; font-size: .68rem; color: var(--muted); }
  .mode { display: flex; border: 1px solid var(--line-strong); border-radius: 7px; overflow: hidden; margin-bottom: .15rem; }
  .mode button { flex: 1; border: 0; border-radius: 0; background: none; padding: .12rem 0; font-size: .7rem; color: var(--muted); }
  .mode button.on { background: color-mix(in srgb, var(--accent) 22%, transparent); color: var(--fg); }
  .add { flex: none; width: 3.6rem; min-height: 5rem; display: grid; place-content: center; justify-items: center; gap: .2rem; border-style: dashed; color: var(--muted); }
  .plus { font-size: 1.4rem; line-height: 1; }
</style>
