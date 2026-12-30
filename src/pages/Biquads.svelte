<script lang="ts">
  import { allDevices, app } from "../lib/app.svelte";
  import { isPort } from "../lib/device";
  import { channelColor } from "../lib/channelColors";
  import DeviceTitle from "../components/DeviceTitle.svelte";
  import PoolPanel from "../components/PoolPanel.svelte";
  import { t } from "../lib/i18n/index.svelte";

  let { dev = 1 }: { dev?: number } = $props();
  const d = $derived(app.devices[dev]);
  let busy = $state("");
</script>

{#if allDevices()[0] === dev}
<header class="head">
  <div>
    <h2>{t("common.biquadAllocation")}</h2>
    <p class="muted">{t("biquads.eachDSPCoreHas")}</p>
  </div>
</header>
{/if}
<DeviceTitle {dev} />

{#if d.pools?.length}
  <PoolPanel {dev} colorOf={channelColor} current={0} bind:busy />
{:else if app.status === "online"}
  <section class="panel note">
    <p>{isPort(d) ? t("biquads.firmwareVersionDoesNot")
      : t("biquads.biquadAllocationNeedsPort")}</p>
  </section>
{/if}

<style>
  .note { padding: .8rem 1rem; }
  .note p { margin: 0; }
</style>
