<script lang="ts">
  import { onMount } from "svelte";
  import { holdPreset } from "./lib/device/hold";
  import { allDevices, app, connect, disconnect, endSilence, forgetSilence, history, muteAll, redoChange, saveTuningFile, selectDevice, toggleOut, undoChange, findSim, portChoice, sim, refreshPorts, reloadAll, silentDevice, usbAvailable, type PageId } from "./lib/app.svelte";
  import PortPicker from "./components/PortPicker.svelte";
  import Shortcuts from "./components/Shortcuts.svelte";
  import { inField, pageKeys, shortcuts } from "./lib/keys.svelte";
  import { servedByBridge } from "./lib/transport/websocket";
  import Icon from "./components/Icon.svelte";
  import VuMeter from "./components/VuMeter.svelte";
  import MasterFader from "./components/MasterFader.svelte";
  import Overview from "./pages/Overview.svelte";
  import Car from "./pages/Car.svelte";
  import { androidPresent, isAndroid, onAndroidAttached } from "./lib/android";
  import Console from "./pages/Console.svelte";
  import Delay from "./pages/Delay.svelte";
  import Mixer from "./pages/Mixer.svelte";
  import Filters from "./pages/Filters.svelte";
  import Diagnose from "./pages/Diagnose.svelte";
  import Presets from "./pages/Presets.svelte";
  import ModcPage from "./pages/Modc.svelte";
  import DevicePage from "./pages/Device.svelte";
  import Firmware from "./pages/Firmware.svelte";
  import Biquads from "./pages/Biquads.svelte";
  import SdCard from "./pages/SdCard.svelte";
  import Settings from "./pages/Settings.svelte";
  import Camilla from "./pages/Camilla.svelte";
  import { camilla, startCamillaWatch } from "./lib/camilla/state.svelte";
  import { i18n, setLang, t, tk, tx } from "./lib/i18n/index.svelte";

  const version = __APP_VERSION__;
  const commit = __APP_COMMIT__;
  let onBridge = $state(false);
  let theme = $state<"dark" | "light" | "">("");

  // navigation in the order of the signal path, then control, then tools
  // CamillaDSP (#48): only in the Android app, once its websocket on localhost answered
  const NAV: { group: string; items: { id: PageId; label: string }[] }[] = $derived([
    // the Android app (#29) starts at "car", which takes the place of the overview there; elsewhere
    // only the overview (the car page stays reachable with ?page=car for a look in the browser)
    { group: tk("common.device"), items: isAndroid() ? [{ id: "car" as const, label: tk("car.title") }] : [{ id: "overview" as const, label: tk("common.overview") }] },
    { group: tk("app.signalPath"), items: [
      ...(camilla.seen ? [{ id: "camilla" as const, label: "CamillaDSP" }] : []),
      { id: "mixer", label: tk("common.mixer") }, { id: "filters", label: tk("common.filtersEQ") }, { id: "delay", label: tk("common.delay") }] },
    { group: tk("app.control"), items: [{ id: "modc", label: tk("common.controlBlocks") }, { id: "presets", label: tk("common.presets") },
      { id: "biquads", label: tk("common.biquadAllocation") }] },
    { group: tk("app.tools"), items: [
      { id: "diagnose", label: tk("common.diagnostics") }, { id: "sdcard", label: tk("common.memoryCard") }, { id: "firmware", label: tk("common.firmware") },
      { id: "device", label: tk("device.title") }, { id: "settings", label: tk("common.settings") },
      { id: "console", label: tk("common.console") }] },
  ]);

  onMount(async () => {
    theme = (localStorage.getItem("theme") as "dark" | "light" | null) ?? "";
    // ?demo (and &page=outputs): the interface without a device, for a first look and screenshots
    const q = new URLSearchParams(location.search);
    if (q.get("theme") === "dark" || q.get("theme") === "light") theme = q.get("theme") as "dark" | "light";
    if (q.get("skin") === "touch") document.documentElement.dataset.skin = "touch";   // the skin of the Android app (#29)
    if (q.has("demo")) {
      await connect("demo");
      if (q.get("page")) app.page = (["inputs", "outputs"].includes(q.get("page")!) ? "mixer" : q.get("page")) as PageId;
      return;
    }
    void findSim();
    if (q.has("sim")) {   // ?sim[=flavour]: straight into the simulator
      await findSim();
      if (q.get("sim")) sim.flavour = q.get("sim")!;
      if (sim.flavour) { await connect("sim"); return; }
    }
    if (isAndroid()) {   // the Android app (#29): touch skin, the car page first, the Forge when plugged in
      document.documentElement.dataset.skin = "touch";
      app.page = (q.get("page") as PageId) || "car";
      onAndroidAttached(() => { if (app.status === "offline") void connect("usb"); });
      // the back key of the head unit: menu closed, then the car page, then the app leaves
      (window as unknown as { __forgeAndroidBack: () => boolean }).__forgeAndroidBack = () => {
        if (app.navOpen) { app.navOpen = false; return true; }
        if (app.page !== "car") { app.page = "car"; return true; }
        return false;
      };
      startCamillaWatch();   // #48: the menu item shows once camilladsp answers on localhost
      if (androidPresent()) await connect("usb");
      return;
    }
    onBridge = await servedByBridge();
    if (onBridge) connect("esp");
  });
  $effect(() => {
    if (theme) document.documentElement.dataset.theme = theme;
  });
  function toggleTheme() {
    const dark = theme ? theme === "dark" : !matchMedia("(prefers-color-scheme: light)").matches;
    theme = dark ? "light" : "dark";
    try { localStorage.setItem("theme", theme); } catch { /* private mode */ }
  }
  // keyboard shortcuts (lib/keys.svelte.ts, overview: components/Shortcuts.svelte); none while typing in a field
  // Ctrl+number: "car" (#29) is left out, the numbers stay those of before
  const PAGES = $derived(NAV.flatMap((g) => g.items.map((it) => it.id)).filter((id) => id !== "car"));
  function keys(e: KeyboardEvent) {
    if (shortcuts.open && e.key === "Escape") { shortcuts.open = false; return; }
    if (inField(e)) return;
    const k = e.key.toLowerCase();
    const ready = app.status === "online" && !app.bootloader;
    if (e.ctrlKey || e.metaKey) {
      if (e.altKey) return;
      if (k === "z" && !e.shiftKey && ready) { e.preventDefault(); undoChange(); }
      else if ((k === "y" || (k === "z" && e.shiftKey)) && ready) { e.preventDefault(); redoChange(); }
      else if (e.shiftKey && k === "l" && ready && !app.demo) { e.preventDefault(); reloadAll(); }
      else if (e.shiftKey && k === "s" && ready) { e.preventDefault(); saveTuningFile(); }
      else if (e.shiftKey && k === "d" && app.status === "offline" && usbAvailable()) { e.preventDefault(); connect("usb"); }
      else if (!e.shiftKey && /^[1-9]$/.test(e.key) && PAGES[Number(e.key) - 1] && (ready || PAGES[Number(e.key) - 1] === "console")) {
        e.preventDefault(); open(PAGES[Number(e.key) - 1]);
      }
      return;
    }
    if (e.altKey) return;
    if (e.key === "?") { shortcuts.open = !shortcuts.open; return; }
    if (shortcuts.open || !ready) return;
    if (pageKeys.fn?.(e)) { e.preventDefault(); return; }
    if (k === "p") { shortcuts.phaseKey = true; return; }
    if (/^[1-8]$/.test(e.key) || (e.code && /^Digit[1-8]$/.test(e.code))) {
      const n = Number(e.code?.startsWith("Digit") ? e.code.slice(5) : e.key);
      // chain (#30): with Shift the outputs of the second Forge
      const devs = allDevices(), dev = e.shiftKey && devs.length > 1 ? devs[1] : devs[0];
      toggleOut(shortcuts.phaseKey ? "phase" : "mute", n, dev);
      e.preventDefault();
    } else if (k === "m") { muteAll(); e.preventDefault(); }
  }
  function keyUp(e: KeyboardEvent) { if (e.key.toLowerCase() === "p") shortcuts.phaseKey = false; }
  function open(id: PageId) {
    app.page = id;
    app.navOpen = false;
  }
  const online = $derived(app.status === "online");
  // These pages show one Forge at a time and need the choice in the header; all others show the whole chain (#30).
  const ONE_DEVICE: PageId[] = ["modc", "biquads", "presets", "device", "diagnose", "sdcard", "firmware", "console"];
  const oneDevice = $derived(ONE_DEVICE.includes(app.page) || isAndroid());
  const shownDevices = $derived(oneDevice ? [app.target] : allDevices());
  const models = $derived(shownDevices.map((n) => app.devices[n]?.identity.model).filter(Boolean).join(" + "));
  const title = $derived(app.bootloader ? (app.device.identity.model ? t("app.forgeBootloaderModel", { model: app.device.identity.model }) : t("app.forgeBootloader"))
    : app.bootWait ? t("app.waitingBootloader") : models ? `Forge DSP ${models}` : t("app.noDevice"));
</script>

<svelte:window onkeydown={keys} onkeyup={keyUp} onblur={() => (shortcuts.phaseKey = false)} />
<div class="shell" class:nav-open={app.navOpen}>
  <aside class="glass side">
    <div class="brand"><span class="logo">F</span><span>Forge DSP</span></div>
    <nav>
      {#each NAV as g}
        <h3>{tx(g.group)}</h3>
        {#each g.items as it}
          <button class="navitem" class:active={app.page === it.id} aria-current={app.page === it.id ? "page" : undefined}
            disabled={(!!app.bootloader || app.bootWait) && it.id !== "firmware"}
            title={app.bootloader && it.id !== "firmware" ? t("app.bootloaderOnlyFirmwareUpdate") : undefined}
            onclick={() => open(it.id)}>
            <Icon name={it.id} /><span>{tx(it.label)}</span>
          </button>
        {/each}
      {/each}
    </nav>
  </aside>
  <button class="scrim" aria-label={t("app.closeMenu")} onclick={() => (app.navOpen = false)}></button>

  <header class="glass top">
    <button class="ghost menu" aria-label={t("app.menu")} onclick={() => (app.navOpen = !app.navOpen)}><Icon name="menu" size={20} /></button>
    <div class="device">
      <span class="dot" class:ok={online} class:busy={app.status === "connecting" || app.status === "reading"}></span>
      <div><strong>{title}</strong>
        <span class="muted sub">{online ? `${app.transportName}${app.demo ? ` ${t("app.noDevice2")}` : ""}${app.bootloader ? `, Bootloader ${app.bootloader.version}` : ""}`
          : app.status === "offline" ? t("common.notConnected") : t("app.connecting")}</span></div>
    </div>
    {#if app.chain.length > 1 && oneDevice && !isAndroid()}
      <select class="chainsel" aria-label={t("app.chainDevice")} value={app.target} disabled={app.status !== "online" || app.exclusive}
        onchange={(e) => selectDevice(Number(e.currentTarget.value))}>
        {#each app.chain as c}<option value={c.n}>{t("app.chainEntry", { n: c.n, model: c.model || "?" })}</option>{/each}
      </select>
    {/if}
    {#if online && !app.bootloader && app.page !== "car"}<div class="live"><VuMeter /><MasterFader /></div>{/if}
    <div class="actions">
      {#if online}
        {#if !app.bootloader}
          <button class="ghost hist" title={t("app.undo")} aria-label={t("app.undo")} disabled={!history.canUndo || history.busy} onclick={undoChange}>↶</button>
          <button class="ghost hist" title={t("app.redo")} aria-label={t("app.redo")} disabled={!history.canRedo || history.busy} onclick={redoChange}>↷</button>
        {/if}
        {#if !app.demo && !app.bootloader}<button class="ghost" title={t("app.readEverythingAgain")} onclick={reloadAll}><Icon name="refresh" /></button>{/if}
        {#if !isAndroid()}<button onclick={disconnect}>{t("app.disconnect")}</button>{/if}<!-- the app: the service holds the connection (#29) -->
      {:else if app.status === "offline"}
        <!-- the welcome panel has the connect buttons; here only where it is not shown -->
        {#if app.page === "console"}
          {#if usbAvailable()}<button class="primary" onclick={() => connect("usb")}><Icon name="usb" size={16} /> {t("app.connectUSB")}</button>{/if}
          {#if onBridge}<button onclick={() => connect("esp")}>{t("app.connectESP32")}</button>{/if}
        {/if}
      {/if}
      <button class="ghost lang" title={t("common.language")} aria-label={t("common.language")} onclick={() => setLang(i18n.lang === "de" ? "en" : "de")}>{i18n.lang === "de" ? "EN" : "DE"}</button>
      <button class="ghost" title={t("app.lightDark")} aria-label={t("app.lightDark")} onclick={toggleTheme}><Icon name="sun" /></button>
    </div>
  </header>

  <main>
    {#if app.error}
      <div class="panel alert" role="alert"><span>{app.error}</span><button class="ghost" onclick={() => (app.error = "")}>{t("app.close")}</button></div>
    {/if}
    {#if app.silent}
      {@const back = holdPreset(app.silent, app.devices[silentDevice()]?.preset.loaded ?? null)}
      <div class="panel alert" role="alert" data-testid="silent">
        <span>{app.silent.what === "compare" ? t("app.silentCompare") : t("app.silentRestore")}
          {online ? (back !== null ? t("app.silentPreset", { b: (app.silent.other ?? 0) + 1 }) : "") : t("app.silentOffline")}</span>
        {#if online}
          <button class="primary" disabled={app.exclusive} onclick={endSilence}>{back !== null ? t("app.silentBack", { a: back + 1 }) : t("app.silentOn")}</button>
          <button class="ghost" disabled={app.exclusive} onclick={forgetSilence}>{t("app.close")}</button>
        {/if}
      </div>
    {/if}
    {#if app.status === "reading" && app.progress}
      <div class="center">
        <section class="panel welcome">
          <h2>{app.readingChain ? t("app.readingChain", { n: app.readingChain }) : t("app.readingDevice")}</h2>
          <p class="muted">{t("app.mixerFiltersTakeFew")}</p>
          <progress value={app.progress.done} max={app.progress.total}></progress>
          <p class="muted num">{app.progress.current}</p>
        </section>
      </div>
    {:else if app.page === "camilla"}<Camilla /><!-- independent of the Forge (#48) -->
    {:else if !online && app.page !== "console" && !app.bootWait}
      <div class="center">
        <section class="panel welcome">
          <span class="logo big">F</span>
          <h2>{t("app.setUpForgeDSP")}</h2>
          {#if usbAvailable()}
            <p class="muted">{t("app.connectForgeByUSB")}</p>
            <div class="btns">
              <button class="primary" disabled={app.status !== "offline"} onclick={() => connect("usb")}><Icon name="usb" size={16} /> {t("app.connectUSB")}</button>
              <button disabled={app.status !== "offline"} onclick={() => connect("demo")}>{t("app.tryWithoutDevice")}</button>
              {#if sim.flavours.length}
                <span class="simpick"><button disabled={app.status !== "offline"} title={t("app.realFirmwareBrowserNo")}
                  onclick={() => connect("sim")}>Simulator</button>
                  {#if sim.flavours.length > 1}<select bind:value={sim.flavour} aria-label={t("app.modelSimulator")}>
                    {#each sim.flavours as f}<option value={f}>{f}</option>{/each}</select>{/if}</span>
              {/if}
            </div>
          {:else}
            <p class="muted">{t("app.browserHasNoSerial")}</p>
            <div class="btns">
              {#if onBridge}<button class="primary" onclick={() => connect("esp")}>{t("app.connectESP32")}</button>{/if}
              <button onclick={() => connect("demo")}>{t("app.tryWithoutDevice")}</button>
              {#if sim.flavours.length}
                <span class="simpick"><button disabled={app.status !== "offline"} title={t("app.realFirmwareBrowserNo")}
                  onclick={() => connect("sim")}>Simulator</button>
                  {#if sim.flavours.length > 1}<select bind:value={sim.flavour} aria-label={t("app.modelSimulator")}>
                    {#each sim.flavours as f}<option value={f}>{f}</option>{/each}</select>{/if}</span>
              {/if}
            </div>
          {/if}
        </section>
      </div>
    {:else if app.page === "overview"}<Overview />
    {:else if app.page === "car"}<Car />
    {:else if app.page === "delay"}<Delay />
    {:else if app.page === "mixer"}<Mixer />
    {:else if app.page === "filters"}<Filters />
    {:else if app.page === "diagnose"}<Diagnose />
    {:else if app.page === "presets"}<Presets />
    {:else if app.page === "modc"}<ModcPage />
    {:else if app.page === "device"}<DevicePage />
    {:else if app.page === "biquads"}<Biquads />
    {:else if app.page === "sdcard"}<SdCard />
    {:else if app.page === "settings"}<Settings />
    {:else if app.page === "firmware"}<Firmware />
    {:else if app.page === "console"}<Console />
    {/if}
  </main>

  <footer class="glass status num">
    <span>{online ? (app.writing ? t("app.writing") : t("app.ready")) : "offline"}</span>
    {#if online}
      {#each shownDevices as n (n)}
        {@const d = app.devices[n]}
        {#if d}
          <span>{shownDevices.length > 1 ? `${t("app.chainName", { n })}: ` : ""}{d.identity.port ? `Port ${d.identity.port}` : `Firmware ${d.identity.firmware}`}</span>
          {#if d.preset.loaded !== null}<span>Preset {d.preset.loaded + 1}</span>{/if}
          {#if d.temperature !== null}<span>{d.temperature.toFixed(1)} °C</span>{/if}
        {/if}
      {/each}
    {/if}
    <button class="link right" onclick={() => (shortcuts.open = true)}>{t("keys.title")}</button>
    <span>GUI {version} ({commit})</span>
  </footer>
</div>

{#if shortcuts.open}<Shortcuts />{/if}

{#if portChoice.ports && portChoice.resolve}
  <PortPicker ports={portChoice.ports} onpick={(p) => portChoice.resolve?.(p)} onrefresh={refreshPorts} />
{/if}

<style>
  .simpick { display: inline-flex; gap: .4rem; align-items: center; }
  .chainsel { font: inherit; font-size: .85rem; padding: .25rem .4rem; border-radius: 6px; border: 1px solid var(--line-strong); background: var(--panel); color: var(--fg); }
  .hist { font-size: 1.15rem; line-height: 1; padding: .3rem .45rem; }
  .lang { font-size: .75rem; font-weight: 650; letter-spacing: .04em; min-width: 2.2rem; }
  .shell { height: 100%; display: grid; grid-template: "side top" auto "side main" 1fr "side status" auto / 14.5rem minmax(0, 1fr); }
  .side { grid-area: side; border-right: 1px solid var(--line); display: flex; flex-direction: column; min-height: 0; z-index: 3; }
  .brand { display: flex; align-items: center; gap: .6rem; padding: .95rem 1rem .6rem; font-weight: 650; letter-spacing: -.01em; }
  .logo { width: 1.6rem; height: 1.6rem; border-radius: 7px; display: grid; place-items: center; font-weight: 800;
    background: linear-gradient(140deg, var(--accent), color-mix(in srgb, var(--accent) 55%, #3b2bd6)); color: var(--accent-ink); }
  .logo.big { width: 3rem; height: 3rem; font-size: 1.5rem; border-radius: 12px; }
  nav { overflow-y: auto; padding: 0 .5rem 1rem; display: flex; flex-direction: column; gap: 1px; }
  nav h3 { padding: .9rem .55rem .3rem; }
  .navitem { display: flex; align-items: center; gap: .65rem; width: 100%; text-align: left; border: 0; background: none; padding: .45rem .55rem;
    border-radius: 8px; color: var(--muted); }
  .navitem span:nth-child(2) { flex: 1; }
  .navitem:hover:not(:disabled) { color: var(--fg); }
  .navitem:disabled { opacity: .4; cursor: not-allowed; }
  .navitem.active { background: color-mix(in srgb, var(--accent) 16%, transparent); color: var(--fg); }
  .navitem.active :global(svg) { color: var(--accent); }

  .top { grid-area: top; display: flex; align-items: center; gap: .75rem; padding: .55rem 1rem; border-bottom: 1px solid var(--line); z-index: 2; }
  .menu { display: none; padding: .3rem; }
  .device { display: flex; align-items: center; gap: .65rem; margin-right: auto; min-width: 0; }
  .device strong { display: block; line-height: 1.2; }
  .sub { font-size: .8rem; }
  .actions { display: flex; align-items: center; gap: .4rem; }
  .live { display: flex; align-items: center; gap: .75rem; min-width: 0; }
  .actions button { display: inline-flex; align-items: center; gap: .4rem; }

  main { grid-area: main; overflow: auto; padding: 1.25rem; display: flex; flex-direction: column; min-height: 0; }
  .center { flex: 1; display: grid; place-items: center; }
  .welcome { padding: 2rem; max-width: 30rem; display: grid; gap: .8rem; justify-items: start; }
  .btns { display: flex; gap: .5rem; flex-wrap: wrap; margin-top: .4rem; }
  .btns button { display: inline-flex; align-items: center; gap: .4rem; }
  progress { width: 100%; accent-color: var(--accent); }
  .alert { display: flex; justify-content: space-between; align-items: center; gap: 1rem; padding: .5rem .5rem .5rem 1rem; margin-bottom: 1rem;
    border-color: var(--err); color: var(--err); }

  .status { grid-area: status; display: flex; gap: 1.25rem; padding: .3rem 1rem; font-size: .75rem; color: var(--muted); border-top: 1px solid var(--line); }
  .right { margin-left: auto; }
  .status .link { border: 0; background: none; padding: 0; font: inherit; color: var(--muted); text-decoration: underline dotted; cursor: pointer; }
  .status .link:hover { color: var(--fg); }
  .scrim { display: none; }

  @media (max-width: 52rem) {
    .shell { grid-template: "top" auto "main" 1fr "status" auto / minmax(0, 1fr); }
    .side { position: fixed; inset: 0 auto 0 0; width: 15rem; transform: translateX(-100%); transition: transform .18s; }
    .nav-open .side { transform: none; }
    .nav-open .scrim { display: block; position: fixed; inset: 0; z-index: 2; background: rgba(0, 0, 0, .45); border: 0; border-radius: 0; padding: 0; }
    .menu { display: inline-flex; }
    main { padding: .9rem; }
    .status span:not(:first-child):not(.right) { display: none; }
  }
  /* touch skin of the Android app (#29): the menu as on narrow screens, the width for the page */
  :global(:root[data-skin="touch"]) .shell { grid-template: "top" auto "main" 1fr "status" auto / minmax(0, 1fr); }
  :global(:root[data-skin="touch"]) .side { position: fixed; inset: 0 auto 0 0; width: 16rem; transform: translateX(-100%); transition: transform .18s; }
  :global(:root[data-skin="touch"]) .nav-open .side { transform: none; }
  :global(:root[data-skin="touch"]) .nav-open .scrim { display: block; position: fixed; inset: 0; z-index: 2; background: rgba(0, 0, 0, .45); border: 0; border-radius: 0; padding: 0; }
  :global(:root[data-skin="touch"]) .menu { display: inline-flex; padding: .5rem; }
  :global(:root[data-skin="touch"]) main { padding: .7rem; }
  :global(:root[data-skin="touch"]) .top { padding-top: .35rem; padding-bottom: .35rem; }
  /* one line of a header: name without the connection line, no level meter and language (settings) */
  :global(:root[data-skin="touch"]) .device strong { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  :global(:root[data-skin="touch"]) .device > div { min-width: 0; }
  :global(:root[data-skin="touch"]) .sub, :global(:root[data-skin="touch"]) .lang { display: none; }
  :global(:root[data-skin="touch"]) .live > :global(.vu) { display: none; }
  :global(:root[data-skin="touch"]) .live { flex: 0 1 auto; min-width: 0; }
  /* the footer (status line, shortcuts) is not needed on the head unit: more height for the page */
  :global(:root[data-skin="touch"]) .shell { grid-template: "top" auto "main" 1fr / minmax(0, 1fr); }
  :global(:root[data-skin="touch"]) .status { display: none; }
  /* phone: level and master in a row of their own below the device */
  @media (max-width: 40rem) {
    .top { flex-wrap: wrap; row-gap: .4rem; padding: .5rem .75rem; }
    .live { order: 3; flex-basis: 100%; justify-content: space-between; }
  }
</style>
