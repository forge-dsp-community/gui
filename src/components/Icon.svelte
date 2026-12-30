<script lang="ts">
  // Small stroke icons (24 px grid), inline so the app stays one file.
  const PATHS: Record<string, string> = {
    overview: "M4 5h7v6H4zM13 5h7v4h-7zM13 11h7v8h-7zM4 13h7v6H4z",
    inputs: "M3 12h10M9 8l4 4-4 4M15 5h4a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2h-4",
    mixer: "M6 4v16M12 4v16M18 4v16M4 9h4M10 15h4M16 7h4",
    filters: "M3 15c3 0 4-8 7-8s3 9 6 9 2-4 5-4",
    camilla: "M3 12h3l2-5 3 10 2-7 2 4h6M4 19h16M4 5h16",  // CamillaDSP on the head unit (#48)
    delay: "M12 7v5l3 2M12 3a9 9 0 1 0 9 9",
    outputs: "M11 5 6 9H3v6h3l5 4zM15.5 8.5a5 5 0 0 1 0 7M18.5 5.5a9 9 0 0 1 0 13",
    modc: "M4 6h6v5H4zM14 13h6v5h-6zM10 8.5h4v7M14 15.5h0",
    device: "M4 6h9M17 6h3M15 4v4M4 12h3M11 12h9M9 10v4M4 18h11M19 18h1M17 16v4",  // sliders: device settings (#26)
    car: "M5 16l1.5-5.5A2 2 0 0 1 8.4 9h7.2a2 2 0 0 1 1.9 1.5L19 16M4 16h16v3H4zM7 19v1.5M17 19v1.5M7.5 13.5h.01M16.5 13.5h.01",  // the car page (#29)
    presets: "M5 4h14v16l-7-4-7 4z",
    biquads: "M3 7h18v4H3zM3 15h18v4H3zM10 7v4M15 15v4",
    settings: "M12 15a3 3 0 1 0 0-6 3 3 0 0 0 0 6zM19.4 15a1.7 1.7 0 0 0 .3 1.8l.1.1a2 2 0 1 1-2.8 2.8l-.1-.1a1.7 1.7 0 0 0-1.8-.3 1.7 1.7 0 0 0-1 1.5V21a2 2 0 1 1-4 0v-.1a1.7 1.7 0 0 0-1.1-1.5 1.7 1.7 0 0 0-1.8.3l-.1.1a2 2 0 1 1-2.8-2.8l.1-.1a1.7 1.7 0 0 0 .3-1.8 1.7 1.7 0 0 0-1.5-1H3a2 2 0 1 1 0-4h.1a1.7 1.7 0 0 0 1.5-1.1 1.7 1.7 0 0 0-.3-1.8l-.1-.1a2 2 0 1 1 2.8-2.8l.1.1a1.7 1.7 0 0 0 1.8.3H9a1.7 1.7 0 0 0 1-1.5V3a2 2 0 1 1 4 0v.1a1.7 1.7 0 0 0 1 1.5 1.7 1.7 0 0 0 1.8-.3l.1-.1a2 2 0 1 1 2.8 2.8l-.1.1a1.7 1.7 0 0 0-.3 1.8V9a1.7 1.7 0 0 0 1.5 1H21a2 2 0 1 1 0 4h-.1a1.7 1.7 0 0 0-1.5 1z",
    sdcard: "M8 3h9a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V7zM9 7v3M12 7v3M15 7v3",
    diagnose: "M3 12h4l2-6 4 12 2-6h6",
    firmware: "M7 7h10v10H7zM10 3v4M14 3v4M10 17v4M14 17v4M3 10h4M3 14h4M17 10h4M17 14h4",
    console: "M4 5h16v14H4zM7 9l3 3-3 3M12 15h5",
    usb: "M12 3v14M12 3l-2 3h4zM8 10v3l4 2M16 8v4l-4 2M12 17a2 2 0 1 0 0 4 2 2 0 0 0 0-4",
    sun: "M12 8a4 4 0 1 0 0 8 4 4 0 0 0 0-8M12 2v2M12 20v2M2 12h2M20 12h2M5 5l1.5 1.5M17.5 17.5 19 19M5 19l1.5-1.5M17.5 6.5 19 5",
    menu: "M4 7h16M4 12h16M4 17h16",
    link: "M10 14a4 4 0 0 0 5.7 0l3-3a4 4 0 0 0-5.7-5.7l-1 1M14 10a4 4 0 0 0-5.7 0l-3 3a4 4 0 0 0 5.7 5.7l1-1",
    close: "M6 6l12 12M18 6 6 18",
    refresh: "M20 11a8 8 0 0 0-14-4L4 9M4 4v5h5M4 13a8 8 0 0 0 14 4l2-2M20 20v-5h-5",
  };
  let { name, size = 18 }: { name: string; size?: number } = $props();
</script>

<svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7"
  stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d={PATHS[name] ?? ""} /></svg>
