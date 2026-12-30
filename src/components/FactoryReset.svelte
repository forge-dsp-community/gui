<script lang="ts">
  // Factory reset (#40, forge-dsp-firmware#81): deletes all settings of the Forge; the firmware keeps the
  // calibrations (main clock fine tune, supply calibration, VCC calibration) and the identity. As a
  // second safety net the calibrations are shown and offered as a file before, and compared after.
  import { t } from "../lib/i18n/index.svelte";
  import { app, awaitRestart, holdPort, query as queryOf, recoverRate, reload as reloadFirst, reloadQuiet, writeOnce as writeTo } from "../lib/app.svelte";
  import { exportState } from "../lib/device";
  import { saveFile } from "../lib/saveFile";
  import { androidKeepScreenOn } from "../lib/android";

  import { factory, type Cal } from "../lib/device/factory.svelte";

  let { dev }: { dev: number } = $props();
  const fr = $derived(factory[dev]);
  const query = (reg: string) => queryOf(reg, dev);
  const writeOnce = (reg: string, v: number | number[], ms?: number) => writeTo(reg, v, ms, dev);
  const reload = () => (dev === 1 ? reloadFirst() : reloadQuiet(dev));

  const MAINCLOCK = 68;   // MODC type "main clock": sets 1/2 = fine tune (int16)
  const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));
  const int16 = (v: number) => (v > 32767 ? v - 65536 : v);
  const day = () => new Date().toISOString().slice(0, 19).replace(/[:T]/g, "-");
  const model = () => app.devices[dev].identity.model || "forge";

  function fineTune(): number | null {
    const b = Object.values(app.devices[dev].modc).find((m) => m.type === MAINCLOCK && m.enable);
    return b ? int16((b.sets[0] ?? 0) | ((b.sets[1] ?? 0) << 8)) : null;
  }
  async function readCal(): Promise<Cal> {
    const one = async (reg: string) => (await query(reg)).find((a) => a.kind === "get" && a.register === reg)?.value ?? null;
    const s = await one("system.supply.cal"), v = await one("system.supply.vcc");
    return {
      fine: fineTune(),
      supply: Array.isArray(s) ? s.map(Number) : null,
      vcc: typeof v === "number" ? v : v === null ? null : Number(v),
    };
  }
  const calText = (c: Cal | null) => !c ? "–" : [
    `mainclock.fine = ${c.fine ?? t("factory.notSet")}`,
    `system.supply.cal = ${c.supply && !c.supply.every((x) => x === -1) ? `[${c.supply.join(",")}]` : t("factory.notSet")}`,
    `system.supply.vcc = ${c.vcc ?? "–"}${c.vcc === 10000 ? ` (${t("factory.uncalibrated")})` : ""}`,
  ].join("\n");
  const same = (a: Cal | null, b: Cal | null) => !!a && !!b && JSON.stringify(a.supply) === JSON.stringify(b.supply) && a.vcc === b.vcc;

  async function open() {
    fr.err = ""; fr.restored = "";
    fr.before = await readCal();
    fr.phase = "confirm";
  }
  function saveBackup() {
    saveFile(exportState(app.devices[dev]), `forge-zustand-${model()}-${day()}.json`, "application/json");
    saveFile(`Forge ${model()} - Kalibrierung vor dem Werks-Reset (${day()})\n${calText(fr.before)}\n`, `forge-kalibrierung-${model()}-${day()}.txt`, "text/plain");
  }
  async function run() {
    if (!confirm(t("factory.confirmFinal"))) return;
    fr.phase = "running"; fr.err = ""; fr.waited = 0;
    const release = holdPort({ restarts: true }), back = awaitRestart(dev);
    androidKeepScreenOn(true);
    try {
      // a slow line answers late (seen in the Android VM after 1.5 s): wait longer; without an answer
      // the reset may run all the same, so only an error answer (older firmware) stops here
      const r = await writeOnce("system.reinit", 1, 8000);
      if (r && !/timeout|answer|antwort/i.test(r)) { fr.err = r; fr.phase = "confirm"; return; }
      // the Forge resets, erases and resets again (about 90 s); it answers again when through, at
      // 38400 Bd after its restart: the port is not exclusive meanwhile and the rate is checked each
      // round (the Android service may have switched to the fast rate between the two restarts)
      release();
      const t0 = Date.now();
      let up = false;
      while (!up && Date.now() - t0 < 300000) {
        await sleep(3000);
        fr.waited = Math.round((Date.now() - t0) / 1000);
        if (Date.now() - t0 < 20000) continue;
        await recoverRate();
        up = (await query("system.ping")).some((a) => a.kind === "get");
        // the factory reset restarts the Forge twice: the first answers can come from the start in
        // between; it counts only when it still answers 20 s later
        if (up) {
          await sleep(20000);
          await recoverRate();
          up = (await query("system.ping")).some((a) => a.kind === "get");
        }
      }
      if (!up) { fr.err = t("factory.noAnswer"); fr.phase = "confirm"; return; }
      await reload();
      if (app.devices[dev].identity.port === null) await reload();   // a restart came in between: once more
      fr.after = await readCal();
      fr.phase = "done";
    } finally {
      release();
      back();
      androidKeepScreenOn(false);
    }
  }
  async function restoreCal() {
    if (!fr.before?.supply || fr.before.supply.every((x) => x === -1)) return;
    const r = await writeOnce("system.supply.cal", fr.before.supply);
    fr.restored = r || t("factory.restored");
    if (!r) fr.after = await readCal();
  }
</script>

<section class="panel box danger">
  <h3>{t("factory.title")}</h3>
  <p class="muted small">{t("factory.intro")}</p>
  {#if fr.phase === "idle"}
    <div><button class="bad" onclick={open} disabled={app.status !== "online"}>{t("factory.start")}</button></div>
  {:else if fr.phase === "confirm"}
    <p class="small">{t("factory.deletes")}</p>
    <p class="small"><strong>{t("factory.keeps")}</strong></p>
    <pre class="cal">{calText(fr.before)}</pre>
    <p class="small">{t("factory.noteDown")}</p>
    {#if fr.err}<p class="small errtxt">{fr.err}</p>{/if}
    <div class="btns">
      <button onclick={saveBackup}>{t("factory.saveBackup")}</button>
      <button class="bad" onclick={run}>{t("factory.run")}</button>
      <button onclick={() => (fr.phase = "idle")}>{t("factory.cancel")}</button>
    </div>
  {:else if fr.phase === "running"}
    <p class="small"><strong>{t("factory.running", { s: fr.waited })}</strong></p>
    <progress max="90" value={Math.min(fr.waited, 90)}></progress>
  {:else}
    <p class="small okt">{t("factory.done")}</p>
    <pre class="cal">{calText(fr.after)}</pre>
    {#if same(fr.before, fr.after)}
      <p class="small okt">{t("factory.calKept")}</p>
    {:else}
      <p class="small errtxt">{t("factory.calChanged")}</p>
      <pre class="cal">{calText(fr.before)}</pre>
      {#if fr.before?.supply && !fr.before.supply.every((x) => x === -1)}
        <div><button onclick={restoreCal}>{t("factory.restoreSupply")}</button></div>
      {/if}
      {#if fr.restored}<p class="small">{fr.restored}</p>{/if}
    {/if}
    <div><button onclick={() => (fr.phase = "idle")}>{t("factory.close")}</button></div>
  {/if}
</section>

<style>
  .box { padding: .9rem 1rem; display: grid; gap: .6rem; margin-bottom: .75rem; }
  .danger { border-color: color-mix(in srgb, var(--err) 45%, var(--line)); }
  .small { font-size: .85rem; margin: 0; }
  .cal { margin: 0; padding: .6rem .8rem; background: var(--raised); border-radius: 6px; font-size: 1rem; white-space: pre-wrap; }
  .btns { display: flex; gap: .5rem; flex-wrap: wrap; }
  .bad { border-color: var(--err); color: var(--err); }
  .errtxt { color: var(--err); }
  .okt { color: var(--ok); }
  progress { width: 100%; }
</style>
