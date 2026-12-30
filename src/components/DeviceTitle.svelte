<script lang="ts">
  // "Gerät 2: 96ELN" above the part of one Forge; nothing while there is only one (#30)
  import { allDevices, app } from "../lib/app.svelte";
  import { t } from "../lib/i18n/index.svelte";
  let { dev }: { dev: number } = $props();
</script>

{#if allDevices().length > 1}<h3>{t("app.chainEntry", { n: dev, model: app.devices[dev]?.identity.model || "?" })}</h3>{/if}

<style>
  h3 { margin: 0 0 .5rem; }
</style>
