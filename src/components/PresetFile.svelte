<script lang="ts">
  // The loaded preset of one Forge as a file (.cfg of the original GUI) and back
  import { t } from "../lib/i18n/index.svelte";
  import { app, inName, outName, restoreTuning, saveTuningFile } from "../lib/app.svelte";
  import { compareRows, entriesToWrite, parseCfg, restorable, stateToEntries, type Entry } from "../lib/device";
  import CompareTable from "./CompareTable.svelte";
  import DeviceTitle from "./DeviceTitle.svelte";

  /** run: the page shows what is going on and lets only one thing run at a time */
  let { dev, busy, run }: { dev: number; busy: string; run: (what: string, fn: () => Promise<string | void>) => Promise<void> } = $props();
  const d = $derived(app.devices[dev]);
  const names = { out: (c: number) => outName(c, d), in: (c: number) => inName(c, d) };
  let showFileDiff = $state(false);
  // only what the file sets: a restore leaves the other registers as they are
  const fileRows = $derived.by(() => {
    if (!file || !showFileDiff) return [];
    const regs = new Set(file.entries.map(([r]) => r));
    return compareRows(stateToEntries(d), file.entries, d, names, (r) => regs.has(r));
  });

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
  }
  const modelFits = $derived(!file || !file.model || file.model === d.identity.model);
  const restore = () => run(t("presets.writingTuning"), async () => {
    if (!file) return;
    const todo = file.todo, n = todo.length;
    progress = { done: 0, total: n };
    let errors: number, muted: boolean;
    try {
      ({ bad: errors, muted } = await restoreTuning(todo, (done) => { if (progress) progress.done = done; }, dev));
    } finally {
      progress = null;
    }
    file = null;
    if (muted) return t("presets.restoreMuted", { ok: n - errors, n, bad: errors });
    return errors ? t("presets.okNValuesWritten", { ok: n - errors, n, bad: errors }) : t("presets.nValuesWritten", { n });
  });
</script>

<div class="file" data-testid="preset-file-{dev}">
<DeviceTitle {dev} />
  <div class="btns">
    <button onclick={() => saveTuningFile(dev)} disabled={!!busy}>{t("presets.saveAsFile")}</button>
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
        <p class="muted">{t("presets.itWrittenIntoLoaded", { n: d.preset.loaded !== null ? d.preset.loaded + 1 : "" })}</p>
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
  {#if progress}<progress value={progress.done} max={progress.total}></progress>{/if}
</div>

<style>
  progress { width: 100%; accent-color: var(--accent); }
  .btns { display: flex; gap: .5rem; flex-wrap: wrap; align-items: center; }
  .filebtn { padding: .42rem .85rem; border-radius: 8px; border: 1px solid var(--line-strong); background: var(--raised); cursor: pointer; }
  .filebtn.disabled { opacity: .45; cursor: default; }
  .filebtn input { position: absolute; width: 1px; height: 1px; opacity: 0; }
  .filebtn:focus-within { outline: 2px solid var(--accent); outline-offset: 2px; }
  .restore { border-top: 1px solid var(--line); padding-top: .7rem; display: grid; gap: .5rem; }
  .warn { color: var(--warn); }
</style>
