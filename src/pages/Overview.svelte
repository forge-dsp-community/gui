<script lang="ts">
  import { allDevices, app, meter } from "../lib/app.svelte";
  import OverviewDevice from "../components/OverviewDevice.svelte";
  import { t } from "../lib/i18n/index.svelte";

  const devs = $derived(allDevices());
  const model = (n: number) => app.devices[n].identity.model;
</script>

<header class="head">
  <div>
    <h2>{devs.length > 1 ? devs.map((n) => `Forge DSP ${model(n) || n}`).join(" + ") : model(devs[0]) ? `Forge DSP ${model(devs[0])}` : t("common.overview")}</h2>
    <p class="muted">{t("overview.signalPathFromLeft")}</p>
  </div>
  {#if devs.some((n) => app.devices[n].vu)}
    <button class="ghost floor" onclick={() => (app.page = "settings")} title={t("overview.whereLevelBarsStart")}>
      {t("overview.levelMeterFromN", { n: meter.floor })}</button>
  {/if}
</header>

{#each devs as n (n)}
  <section data-testid="overview-{n}">
    {#if devs.length > 1}<h3 class="which">{t("app.chainEntry", { n, model: model(n) || "?" })}</h3>{/if}
    <OverviewDevice dev={n} />
  </section>
{/each}

<style>
  .head { margin-bottom: 1rem; display: flex; justify-content: space-between; align-items: flex-end; gap: 1rem; flex-wrap: wrap; }
  .floor { display: inline-flex; align-items: center; gap: .5rem; font-size: .82rem; }
  section + section { margin-top: 1.75rem; }
  .which { margin: 0 0 .5rem; }
</style>
