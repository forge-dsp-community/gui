<script lang="ts">
  import { allDevices } from "../lib/app.svelte";
  import DeviceTitle from "../components/DeviceTitle.svelte";
  import MixerDevice from "../components/MixerDevice.svelte";
  import { t } from "../lib/i18n/index.svelte";

  const devs = $derived(allDevices());
  let over = $state<Record<number, boolean>>({});
  const allOver = $derived(devs.some((n) => over[n]));
</script>

<header class="head">
  <div>
    <h2>{t("common.mixer")}</h2>
    <p class="muted">{t("mixer.topBottomAsSignal")}{devs.length > 1 ? ` ${t("mixer.chain")}` : ""}</p>
  </div>
</header>

{#each devs as n (n)}
  <section class="dev" id="forge-{n}" data-testid="mixer-{n}" aria-label={devs.length > 1 ? t("app.chainName", { n }) : undefined}>
    <DeviceTitle dev={n} />
    <MixerDevice dev={n} bind:allOver={over[n]} />
  </section>
{/each}

<p class="muted small foot">{t("mixer.dragControlUpDown")}
  {#if !allOver}{t("mixer.allOverOffSums")}{:else}{t("mixer.allOverSumsReach")}{/if}</p>

<style>
  .head { margin-bottom: 1rem; }
  .dev { flex: none; min-width: 0; }
  .dev + .dev { margin-top: 1.6rem; }
  .small { font-size: .8rem; }
  .foot { margin-top: .6rem; }
</style>
