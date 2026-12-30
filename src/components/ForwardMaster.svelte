<script lang="ts">
  // Chain (#30): a rotary encoder or remote at one Forge moves the master of the next only through control
  // blocks. Offered where they are missing.
  import { app, forwardMaster, notForwarded } from "../lib/app.svelte";
  import { t } from "../lib/i18n/index.svelte";
  const missing = $derived(notForwarded());
  let busy = $state(false);
  let err = $state("");
  async function setUp() {
    if (!confirm(t("modc.fwConfirm"))) return;
    busy = true;
    try { err = await forwardMaster(); } finally { busy = false; }
  }
</script>

{#if missing.length || err}
  <section class="panel fw" data-testid="forward-master">
    <p>{t("modc.fwIntro", { list: missing.map(([a, b]) => t("modc.fwPair", { a, b })).join(", ") })}</p>
    <button disabled={busy || app.status !== "online" || !missing.length} onclick={setUp}>{t("modc.fwSetUp")}</button>
    {#if err}<p class="err" role="alert">{err}</p>{/if}
  </section>
{/if}

<style>
  .fw { padding: .8rem 1rem; margin-bottom: 1rem; display: flex; align-items: center; gap: .6rem 1rem; flex-wrap: wrap; }
  .fw p { margin: 0; flex: 1 1 24rem; }
  .err { color: var(--err); }
</style>
