"""The device tests of the app that need neither head unit nor car (gui#94, #95, #96), in the Android emulator with a
simulated Forge: emu_test.py volume|rom|misc|absolute SIM AVD APK FAKEROM. Prints PASS/FAIL lines, exit code 1 on FAIL."""
import json, math, os, re, struct, subprocess, sys, threading, time
import emu, rig
from rig import PKG, adb, sh
from forge_usb import ForgeUsb

EV = 65                                   # event of the master (volume block)
results = []


def check(name, ok, detail=""):
    results.append(bool(ok)); print("PASS" if ok else "FAIL", name, "|", detail, flush=True); return ok


def info(*a): print("    ", *a, flush=True)


def until(fn, timeout=20, step=0.3):
    t = time.time()
    while time.time() - t < timeout:
        try:
            v = fn()
            if v: return v
        except Exception as e:
            v = e
        time.sleep(step)
    return None


def guest(c): return adb("shell", c, check=False)


def dump(n=50):
    """what matters of the log: the app, USB, crashes (also of the system)"""
    sysd()
    print(guest("logcat -d -b crash,main,system | grep -E ' [VDIWEF] (Forge|FakeRom|UsbUser|UsbSer|UsbHostManager: USB|ActivityManager: (Process|Killing))|FATAL EXC' | grep -v Timing | tail -%d | cut -c1-260" % n))


def sysd():
    """a crash of the system itself (tombstone)"""
    x = guest("logcat -d -b crash,main,system | grep -E ' F (DEBUG|libc) |WATCHDOG|JNI DETECTED|JNI ERROR|overflow' | grep -E 'Abort message|Cmdline|signal|#[0-9]+ pc|WATCHDOG|JNI|overflow' | head -9 | cut -c1-300")
    if x.strip(): print("system:", x)


# --- set-up ------------------------------------------------------------------------------------------------
def setup(avd, extra=(), qemu=()):
    """USB host is missing among the features of the image"""
    emu.start(avd, "/tmp/emu.log", qemu); emu.root()
    open("/tmp/usb.xml", "w").write('<permissions><feature name="android.hardware.usb.host"/></permissions>')
    emu.overlay([("/tmp/usb.xml", "/vendor/etc/permissions/android.hardware.usb.host.xml"), *extra])
    prepare()


def idle(limit=60):
    """the first start of the system is over (load of the last seconds)"""
    t = time.time()
    while time.time() - t < limit:
        a = [int(x) for x in guest("head -1 /proc/stat").split()[1:]]; time.sleep(3); b = [int(x) for x in guest("head -1 /proc/stat").split()[1:]]
        d = [y - x for x, y in zip(a, b)]
        if sum(d) and d[3] / sum(d) > 0.6: break
    info("ruhig nach s:", round(time.time() - t))


def prepare():
    info("usb feature:", guest("pm list features | grep usb").split())
    guest("settings put global hide_error_dialogs 1; settings put global window_animation_scale 0; settings put global transition_animation_scale 0; settings put secure immersive_mode_confirmations confirmed; svc power stayon true; settings put system screen_off_timeout 2147483647; logcat -G 8M"); idle()


def gps_apk(rom): return rom.replace("/rom/", "/gps/").replace("-rom-", "-gps-")


def forge_config(f):
    f.cmd(f"set.1 modc.5=[1,16,FF000000,{EV},0,0,0,FF000000]")
    f.cmd(f"set.1 event.{EV}.init=171"); f.cmd(f"set.1 event.{EV}.value=171")


def settings(c): return rig.app_settings(c)


def online(timeout=40):
    c = rig.open_gui()
    ok = until(lambda: settings(c).get("status") == "ONLINE", timeout, 0.5)
    return c if ok else None


def first_start(apk):
    print(adb("install", "-g", apk, timeout=200, check=False).strip()[-200:])
    sh(f"am start -n {PKG}/.ui.MainActivity"); time.sleep(3)
    check("USB-Dialog erscheint und wird bestätigt", dialog())
    c = online()
    if not check("App verbunden (ONLINE)", c):
        dump(); print(guest("dumpsys activity activities | grep -i resumed"))
    return c


def dialog(wait=25):
    t = time.time(); ok = False
    while not ok and time.time() - t < wait:
        ok = rig.accept_usb_dialog(wait=5)
        w = None if ok else rig.ui_find("Wait")       # a slow start: "System UI isn't responding"
        if w: rig.tap(w)
    if not ok: info("kein Dialog; Bildschirm:", [n.get("text") or n.get("content-desc") for n in rig.ui_nodes() if n.get("text") or n.get("content-desc")][:25], "|", guest("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'").split("\n")[:2])
    return ok


def crashes():
    out = guest("logcat -d -b crash,main | grep -A12 'FATAL EXCEPTION'")
    return [x for x in out.split("--\n") if PKG in x]


# --- volume (#94) --------------------------------------------------------------------------------------------
def master(f): return int(f.get(f"event.{EV}.value") or -1)
def vals(f, t0): return [(t, int(re.search(r"=(\d+)", l).group(1))) for t, l in f.lines(t0, rf"set\S* event\.{EV}\.value=\d+")]


def idx():
    m = re.search(r"volume is (\d+) in range \[(\d+)\.\.(\d+)\]", guest("cmd media_session volume --stream 3 --get"))
    return int(m.group(1)), int(m.group(3))


def set_idx(i): guest(f"cmd media_session volume --stream 3 --set {i}")
def keys(k, n): guest("input keyevent " + " ".join([str(k)] * n))
def mode(c, m, **kw): return c.js(f"ForgeAndroid.setSettings(JSON.stringify({json.dumps(dict(volumeMode=m, **kw))}))")
def gui_master(c, v): c.js(f"__forgeRig.write('event.{EV}.value',{v})")
def db(v): return (v - 255) / 2


def settle(f, wait=1.2):
    """the master once nothing more arrives"""
    last = master(f); t = time.time()
    while time.time() - t < wait:
        time.sleep(0.1); v = master(f)
        if v != last: last, t = v, time.time()
    return last


def music(c, on):
    """A quiet tone. Without music Android takes the first keys (about 0.5 s) only to show its volume panel."""
    c.call("Runtime.evaluate", userGesture=True, awaitPromise=True, expression="""(async()=>{const w=window;
      if(!w.__a){w.__a=new AudioContext();const o=w.__a.createOscillator(),g=w.__a.createGain();g.gain.value=.003;o.connect(g).connect(w.__a.destination);o.start()}
      await w.__a.%s()})()""" % ("resume" if on else "suspend"))
    time.sleep(1.5)
    return re.findall(r"usage=USAGE_MEDIA.*?state:started|state:started.*?usage=USAGE_MEDIA", guest("dumpsys audio | grep 'AudioPlaybackConfiguration'"))


def one_step(f, c, m, step_db, range_db):
    gui_master(c, 215); time.sleep(1.5)
    gui_master(c, 155); until(lambda: master(f) == 155, 3, 0.02)
    time.sleep(0.15); t0 = time.time(); keys(24, 1); v = settle(f)
    d = db(v) - db(155)
    ok = check(f"{m}, Bereich {range_db} dB: Master per GUI −20 → −50 dB, dann „lauter“: nur ein Schritt", 0 < d <= step_db + 0.51,
          f"−50 → {db(v)} dB, Werte {[x for _, x in vals(f, t0)]}")
    if not ok: print(guest("logcat -d -s ForgeVol | tail -12")); deaf(c)
    time.sleep(1); keys(24, 1); v2 = settle(f)
    check(f"{m}, Bereich {range_db} dB: das nächste „lauter“ wieder ein Schritt", 0 < db(v2) - db(v) <= step_db + 0.51, f"{db(v)} → {db(v2)} dB")


def deaf(c):
    """where a volume key ends"""
    c.js("window.__k=[];if(!window.__kl){window.__kl=1;addEventListener('keydown',e=>setTimeout(()=>__k.push([e.key,e.defaultPrevented,document.activeElement.tagName+'.'+document.activeElement.className]),0))}")
    guest("logcat -c"); a = idx(); keys(24, 3); time.sleep(1)
    print("Taste:", a, idx(), c.js("JSON.stringify(window.__k)"), c.js("[document.visibilityState,document.hasFocus(),document.querySelector('dialog[open],.modal,.dialog')?.textContent.slice(0,200)].join('|')"))
    guest("cmd media_session volume --stream 3 --adj raise"); print("ohne Taste:", idx())
    print(guest("logcat -d | grep -viE 'adbd|chromium|ForgeSvc' | tail -40 | cut -c1-220; dumpsys input | grep -iE 'focused|anr|responsive|outboundQueue|waitQueue|InputFilter' | head -20; dumpsys audio | grep -A9 'STREAM_MUSIC:' | head -12"))


def turned(m, n, d, mx, rng, start):
    """the master after n keys from start"""
    if start is None: return None
    if m in ("MIRROR_FIXED", "REMOTE"): return start + 2 * n * d
    i = math.floor(mx * (1 + db(start) / rng) + 0.05) + n * d
    return 255 + round(2 * -rng * (1 - min(i, mx) / mx))


def turns(f, c, m, up, down, start, rng):
    """a fast turn: the last value counts, on the way nothing stalls"""
    for name, k, n in (("zügig auf", 24, up), ("zügig zu", 25, down)):
        i0 = idx()[0]; t0 = time.time(); keys(k, n); end = settle(f); v = vals(f, t0)
        gaps = [round((b[0] - a[0]) * 1000) for a, b in zip(v, v[1:])]
        mono = all((b[1] - a[1]) * (1 if k == 24 else -1) >= 0 for a, b in zip(v, v[1:]))
        want = turned(m, n, 1 if k == 24 else -1, idx()[1], rng, start if k == 24 else None)
        ok = check(f"{m}, Bereich {rng} dB: {n}× {name}: jede Raste kommt an, kein Rücksprung", v and mono and v[-1][1] == end and (want is None or abs(end - want) <= 1), f"{[x for _, x in v]}, soll {want}, Android {i0} → {idx()[0]}, Abstände ms {gaps}")
        if not ok: print(guest("logcat -d -s ForgeVol | tail -25; dumpsys power | grep -E 'mWakefulness='; dumpsys window | grep -E 'mCurrentFocus'; dumpsys media_session | grep -iE 'volume|active=' | head -12"))


def latency(f, tag):
    """index change in the app → line at the Forge, with the clocks of both sides"""
    a = time.time(); g = float(guest("date +%s.%N").strip()); off = g - (a + time.time()) / 2
    log = guest(f"logcat -d -v epoch -s ForgeVol | grep '{tag}' | tail -12")
    ts = [(float(l.split()[0]) - off, int(m.group(1))) for l in log.splitlines() if (m := re.search(r"-> (?:master )?(\d+)$", l))]
    out = []
    for t, v in ts:
        hit = [x for x, w in vals(f, t - 0.2) if w == v and x > t - 0.2]
        if hit: out.append(round((hit[0] - t) * 1000))
    return out


def t_volume(f, c, apk, rom, modes=("MIRROR", "MIRROR_FIXED", "REMOTE")):
    c.js("ForgeAndroid.refreshMaster()"); time.sleep(3)
    check("App kennt den Master", settings(c).get("master") == [EV], str(settings(c).get("master")))
    i, mx = idx(); info("Android-Lautstärke", i, "/", mx)
    for m in modes:
        # REMOTE is for the time no other app plays; its volume does not go through Android's panel
        playing = music(c, m != "REMOTE")
        if m != "REMOTE": check(f"{m}: Musik läuft (Testaufbau)", playing)
        for rng in (60, 25):
            mode(c, "OFF"); time.sleep(1)
            f.cmd(f"set.1 event.{EV}.value=195"); c.js("ForgeAndroid.refreshMaster()"); time.sleep(1.5)
            step = 1.0 if m in ("MIRROR_FIXED", "REMOTE") else rng / mx
            before = master(f); t0 = time.time()
            e = mode(c, m, rangeDb=rng, stepDb=1.0, maxDb=0); v = settle(f)
            check(f"{m}, Bereich {rng} dB: Einschalten wird nicht lauter", e == "" and all(x <= before for _, x in vals(f, t0)) and v <= before, f"{e} {before} → {v}")
            if m == "ABSOLUTE": check("ABSOLUTE ist aktiv", settings(c).get("absoluteActive"), str(settings(c).get("absoluteError")))
            one_step(f, c, m, step, rng)
            gui_master(c, 215); time.sleep(1.5)
            n = 10 if m in ("MIRROR_FIXED", "REMOTE") else 5
            turns(f, c, m, n, n, 215, rng)
            info("Laufzeit Android → Forge, ms:", latency(f, m.lower().replace("_", " ") if m != "MIRROR" and m != "ABSOLUTE" else m))
        # another range while the mode is on
        mode(c, m, rangeDb=60); time.sleep(1); gui_master(c, 195); time.sleep(1.5); before = master(f); t0 = time.time()
        mode(c, m, rangeDb=25); v = settle(f)
        check(f"{m}: Bereich 60 → 25 dB wird nicht lauter", v <= before and all(x <= before for _, x in vals(f, t0)), f"{before} → {v}")
        # MIRROR: the master is below the new range, Android itself is at 0 then
        i = idx()[0]; keys(25, 1); v2 = settle(f)
        check(f"{m}: nach der Umstellung macht „leiser“ leiser", v2 < v or (m == "MIRROR" and i == 0), f"{v} → {v2}, Android {i} → {idx()[0]}")
        # upper limit
        mode(c, m, maxDb=-20); gui_master(c, 195); time.sleep(1.5); t0 = time.time()
        if m in ("MIRROR", "ABSOLUTE"): set_idx(mx)
        else: keys(24, 20)
        v = settle(f, 2)
        check(f"{m}: Obergrenze −20 dB, ganz auf", v == 215 and all(x <= 215 for _, x in vals(f, t0)), f"{db(v)} dB")
        mode(c, m, maxDb=0)
        if m in ("MIRROR", "ABSOLUTE"): set_idx(mx - 1); time.sleep(1); set_idx(mx)
        else: keys(24, 45)
        v = settle(f, 2); check(f"{m}: Grenze weg, ganz auf erreicht 0 dB", v == 255, f"{db(v)} dB")
        if m in ("MIRROR", "ABSOLUTE"):
            set_idx(1); v = settle(f, 2); check(f"{m}: unterste Stufe bei 25 dB", v == 255 - round(2 * 25 * (1 - 1 / mx)), f"{db(v)} dB")
            set_idx(0); check(f"{m}: Index 0 ist stumm", settle(f, 2) == 0)
        # the Forge restarts: comes back, never louder than its start value or the value before
        gui_master(c, 195); time.sleep(1.5); t0 = time.time(); f.power_cycle(); time.sleep(8)
        check(f"{m}: nach dem Neustart des Forge wieder verbunden", until(lambda: settings(c).get("status") == "ONLINE", 60), f"{settings(c).get('status')} nach {time.time() - t0:.0f} s")
        time.sleep(3); check(f"{m}: Neustart des Forge wird nicht lauter", settle(f) <= 195, f"195 → {master(f)}, Werte {[x for _, x in vals(f, t0)]}")
        mode(c, "OFF"); time.sleep(1)
    music(c, False)


def absolute_files(apk):
    """the app as the ROM installs it (android/rom), and an audio policy that knows USB outputs"""
    rom = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../../rom/")
    p = adb("shell", "cat /vendor/etc/primary_audio_policy_configuration.xml")
    ports = "".join(f'<devicePort tagName="{n}" type="{t}" role="sink"/>' for n, t in USB_OUT)
    p = p.replace("</devicePorts>", ports + "</devicePorts>").replace("</routes>", "".join(f'<route type="mix" sink="{n}" sources="primary output"/>' for n, _ in USB_OUT) + "</routes>")
    open("/tmp/policy.xml", "w").write(p)
    return [("/tmp/policy.xml", "/vendor/etc/primary_audio_policy_configuration.xml"), (apk, "/system/priv-app/ForgeDsp/ForgeDsp.apk"),
            (rom + "privapp-permissions-forgedsp.xml", "/system/etc/permissions/privapp-permissions-forgedsp.xml"),
            (rom + "sysconfig-forgedsp.xml", "/system/etc/sysconfig/sysconfig-forgedsp.xml")]


USB_OUT = [("USB Device Out", "AUDIO_DEVICE_OUT_USB_DEVICE"), ("USB Headset Out", "AUDIO_DEVICE_OUT_USB_HEADSET")]


def t_absolute(f, apk):
    info("Karten:", guest("cat /proc/asound/cards").strip()); print(guest("dumpsys audio | grep -iE 'usb' | head -20"))
    print(guest(f"dumpsys package {PKG} | grep -E 'pkgFlags|privateFlags|MODIFY_AUDIO|granted=true' | head -20"))
    for p in ("POST_NOTIFICATIONS", "ACCESS_FINE_LOCATION"): guest(f"pm grant {PKG} android.permission.{p}")
    sh(f"am start -n {PKG}/.ui.MainActivity"); time.sleep(3); dialog(20); c = online()
    if not check("App als Systemapp verbunden (ONLINE)", c): dump(); return
    check("„Absolut“ ist verfügbar", settings(c).get("absoluteAvailable"), "")
    t_volume(f, c, None, None, ("ABSOLUTE",))
    mode(c, "ABSOLUTE", rangeDb=25); time.sleep(2); print(guest("dumpsys audio | grep -iE 'absolute|usb' | head -20")); print(guest("logcat -d -s ForgeVol | tail -25"))


# --- ROM with a Forge service (#95) ------------------------------------------------------------------------------
def stop_app(): guest(f"am force-stop {PKG}")


def t_rom(f, apk, rom):
    print(adb("install", "-g", rom, check=False).strip())
    f.serve()
    print(adb("install", "-g", apk, timeout=200, check=False).strip()[-200:])
    guest(f"pm grant {PKG} com.avin.avant4.car.permission.FORGE_HOST; settings put system avant4_forge_volume_state coupled")
    guest("am start-service -n com.avin.avant4.car/.HostService")
    # 1. with the host service
    t0 = time.time(); c = online()
    s = settings(c) if c else {}
    if not check("Host-Dienst: App verbunden, ohne USB zu öffnen", c and s.get("host") is True and not f.lines(t0, ".", "P") and not f.lines(t0, "."), f"host={s.get('host')} USB={f.lines(t0, '.', 'P')}"):
        dump()
    e = mode(c, "MIRROR"); check("Host-Dienst: Lautstärkemodus wird abgelehnt", e and settings(c)["volumeMode"] == "OFF", e)
    # the ROM turns the volume and the sub while the GUI works
    bad = 0; t0 = time.time(); n = 0
    while time.time() - t0 < 20:
        v = 155 + n % 60; f.cmd(f"set.1 event.{EV}.value={v}"); f.cmd(f"set.1 gain.out.7={180 + n % 20}")
        if n % 5 == 0: c.js(f"__forgeRig.write('gain.out.1',{180 + n // 5 % 20})")
        bad += master(f) != v; n += 1; time.sleep(0.05)
    time.sleep(2)
    check("Host-Dienst: Lautstärke, Sub und App gleichzeitig (20 s)", bad == 0 and settings(c)["status"] == "ONLINE" and f.get("gain.out.1") == str(180 + (n - 1) // 5 % 20),
          f"{n} Änderungen, {bad} falsch, {len(f.lines(t0, '.', 'H'))} Zeilen der App")
    # firmware update: the port is released, then goes back
    t0 = time.time(); c.js("__forgeRig.writeRaw && 1"); c.js("ForgeAndroid.write(btoa('set.1 system.boot=1\\r\\n'))")
    dialog(12)
    opened = until(lambda: f.lines(t0, "open", "P"), 15)
    rel = guest("logcat -d -s FakeRom ForgeSvc | grep -E 'releasePort|direct'")
    check("Host-Dienst: Update gibt den Port frei (releasePort) und öffnet USB", opened and "releasePort 120" in rel, rel.strip().replace("\n", " / ")[-300:])
    time.sleep(3); c.js("ForgeAndroid.portDone()")
    closed = until(lambda: f.lines(t0, "close", "P"), 15); back = until(lambda: settings(c)["status"] == "ONLINE" and settings(c)["host"], 20)
    check("Host-Dienst: danach hat das ROM den Port wieder", closed and back and "releasePort 1\n" in guest("logcat -d -s FakeRom") + "\n", settings(c)["status"])
    # the page connects again as well; it drops what is written before
    t1 = time.time(); ok = until(lambda: c.js("__forgeRig.write('gain.out.1',181)") or time.sleep(1) or f.get("gain.out.1") == "181", 30)
    check("Host-Dienst: App schreibt wieder über das ROM", ok and not f.lines(t1, "."), f"{f.get('gain.out.1')}, nach {time.time() - t1:.1f} s, USB {f.lines(t1, '.')[:3]}")
    # 2. without the permission
    stop_app(); guest(f"pm revoke {PKG} com.avin.avant4.car.permission.FORGE_HOST"); f.cmd(f"set.1 event.{EV}.value=171")
    sh(f"am start -n {PKG}/.ui.MainActivity"); time.sleep(2); dialog(15); c = online()
    check("Ohne Berechtigung: App verbindet sich über USB", c and settings(c)["host"] is False and f.lines(t1, "."), "")
    e1 = mode(c, "MIRROR"); m1 = settings(c)["volumeMode"]; e2 = mode(c, "MIRROR"); m2 = settings(c)["volumeMode"]
    check("Ohne Berechtigung: erst Warnung, bei erneuter Wahl schaltet der Modus", e1 and m1 == "OFF" and e2 == "" and m2 == "MIRROR", f"„{e1}“ {m1} → {m2}")
    mode(c, "OFF")
    t0 = time.time(); guest("input keyevent 4; input keyevent 3"); info("im Vordergrund:", guest("dumpsys activity activities | grep -m1 ResumedActivity").strip())
    until(lambda: f.lines(t0, "close", "P"), 25)
    cl = f.lines(t0, "close", "P"); check("Ohne Berechtigung: App geschlossen, Port nach 10 s beim ROM", cl and 8 < cl[-1][0] - t0 < 16, f"nach {cl[-1][0] - t0:.1f} s" if cl else "nie")
    if not cl: print(guest("logcat -d -s ForgeSvc ForgeAct | tail -30"))
    t0 = time.time()
    for _ in range(3):
        f.unplug(); time.sleep(3); f.plug(); time.sleep(6)
    check("Ohne Berechtigung: nach Standby (3× ab und an) bleibt der Port beim ROM", not f.lines(t0, "open", "P") and not f.lines(t0, "."), f"{f.lines(t0, '.', 'P')}")
    if not cl: stop_app()
    info("Dialog nach dem Einstecken:", [n.get("text") for n in rig.ui_nodes() if n.get("text")][:8])
    guest("input keyevent 4")
    c = online(); check("Ohne Berechtigung: App wieder geöffnet, verbunden", c, "")
    # 3. levels by intent (#50): the ROM's app is privileged, here root sends
    guest("settings put system avant4_forge_volume_state off"); guest(f"appops set {PKG} SYSTEM_ALERT_WINDOW allow")
    for ch in (7, 8): f.cmd(f"set.1 gain.out.{ch}=200")
    stop_app(); c = online(); time.sleep(3)
    adj = f"am broadcast -a {PKG}.action.ADJUST_LEVEL -n {PKG}/.service.LevelReceiver --es target"
    sh(f"{adj} sub --ei step_db 1; {adj} sub --ei step_db 1"); txt = rig.ui_find("Sub", contains=True)
    time.sleep(1); g = [f.get("gain.out.7"), f.get("gain.out.8")]
    check("Sub-Regler per Intent: +2 dB an Ausgang 7 und 8", g == ["204", "204"], str(g))
    info("Einblendung per uiautomator:", txt and txt.get("text")); w = guest("dumpsys window windows | grep -c 'ty=APPLICATION_OVERLAY'").strip()
    sh(f"{adj} sub --ei step_db 1"); w2 = guest("dumpsys window windows | grep -B2 -A8 'ty=APPLICATION_OVERLAY' | grep -c forgedsp").strip()
    check("Sub-Regler: Einblendung ist da", w2 not in ("", "0"), f"{w} {w2}")
    time.sleep(4); f.power_cycle(); until(lambda: settings(c)["status"] != "ONLINE", 5); until(lambda: settings(c)["status"] == "ONLINE", 45); time.sleep(4)
    g = [f.get("gain.out.7"), f.get("gain.out.8")]; check("Sub-Regler: Wert bleibt nach Neustart des Forge", g == ["206", "206"], str(g))
    stop_app(); c = online(); time.sleep(4); st = settings(c)["extLevelState"]
    check("Sub-Regler: App kennt den Versatz nach ihrem Neustart", f.get("gain.out.7") == "206" and "6" in json.dumps(st), json.dumps(st))
    sh(f"{adj} master --ei value 201"); time.sleep(1); check("Master per Intent (für ein ROM mit Kopplung)", master(f) == 201, str(master(f)))


# --- CamillaDSP, GPS, unplugging (#96) ----------------------------------------------------------------------------
CDSP = {"devices": {"samplerate": 48000, "chunksize": 1024, "volume_limit": 0.0, "capture": {"type": "Stdin", "channels": 2, "format": "S16LE"},
                    "playback": {"type": "File", "channels": 2, "filename": "/tmp/cdsp.raw", "format": "S16LE"}}, "pipeline": []}


class Camilla:
    """the real camilladsp on this machine with a 1 kHz tone at −12 dBFS, its output in a file"""
    def __init__(self, exe): self.exe = exe; self.p = None
    def start(self):
        json.dump(CDSP, open("/tmp/cdsp.json", "w")); open("/tmp/cdsp.raw", "w").close()
        self.p = subprocess.Popen([self.exe, "-p", "1234", "-a", "127.0.0.1", "/tmp/cdsp.json"], stdin=subprocess.PIPE, stdout=open("/tmp/cdsp.log", "a"), stderr=subprocess.STDOUT)
        def feed(p):
            buf = b"".join(struct.pack("<hh", *(int(8231 * math.sin(2 * math.pi * i / 48)),) * 2) for i in range(4800)); t = time.time()
            try:
                while True: p.stdin.write(buf); p.stdin.flush(); t += 0.1; time.sleep(max(0, t - time.time()))
            except OSError: pass
        threading.Thread(target=feed, args=(self.p,), daemon=True).start()
    def level(self):
        time.sleep(1.5); d = open("/tmp/cdsp.raw", "rb").read()[-38400:]; d = d[:len(d) // 4 * 4]
        x = struct.unpack(f"<{len(d) // 2}h", d); return round(20 * math.log10(max(1, max(map(abs, x))) / 32768), 1)
    def stop(self): self.p.kill(); self.p.wait()


def kmh(s): return int((re.findall(r"\d+", s) or [-9])[0])


def replug(f):
    """plugged in, and the emulator has taken the device over from the PC (it misses one now and then); the time"""
    for n in range(4):
        t = time.time(); f.plug()
        if until(lambda: "10c4" in guest("cat /sys/bus/usb/devices/*/idVendor"), 6, 0.1): return t
        info("Emulator hat das USB-Gerät nicht übernommen, noch einmal"); f.unplug(); time.sleep(1.5)
    return t


def lost(f, t):
    """why the app did not come back"""
    print("nicht verbunden; Port:", f.lines(t - 5, ".", "P")[-6:], "Zeilen:", f.lines(t - 5, ".")[-6:])
    print(guest("date; dumpsys usb | grep -iE 'device_address|/dev/bus|product_name|vendor_id' | head; dumpsys window | grep mCurrentFocus; "
                "logcat -d -v time | grep -iE 'forge|usb|cp210|ActivityTaskManager: START' | grep -vE 'ForgeVol|adbd|audio' | tail -60 | cut -c1-240"))
    print(subprocess.run("dmesg | grep -iE 'vhci|usb' | tail -12", shell=True, capture_output=True, text=True).stdout)


def t_misc(f, c, apk, rom):
    has = lambda: c.js("[...document.querySelectorAll('nav a,nav button,aside button,button,a')].some(b=>b.textContent.trim()==='CamillaDSP')")
    click = lambda txt: c.js(f"(()=>{{const b=[...document.querySelectorAll('button,a')].find(b=>b.textContent.trim().startsWith({json.dumps(txt)}));if(!b||b.disabled)return false;b.click();return true}})()")
    adb("reverse", "tcp:1234", "tcp:1234"); time.sleep(2)
    check("CamillaDSP: läuft nicht, die Seite fehlt", not has())
    cam = Camilla("/tmp/camilladsp"); cam.start()
    if check("CamillaDSP: gestartet, die Seite erscheint", until(has, 25)):
        click("CamillaDSP"); time.sleep(3)
        info("Status:", c.js("document.querySelector('[data-testid=camilla-status]')?.innerText").replace("\n", " ")[:300])
        l0 = cam.level(); lang = c.js("document.documentElement.lang")
        def load(cfg):
            c.js(f"(()=>{{const i=document.querySelector('[data-testid=camilla-file] input[type=file]');const d=new DataTransfer();d.items.add(new File([{json.dumps(json.dumps(cfg))}],'t.json',{{type:'application/json'}}));i.files=d.files;i.dispatchEvent(new Event('change',{{bubbles:true}}))}})()")
            time.sleep(1); c.js("(()=>{const b=document.querySelector('[data-testid=camilla-file] button');if(!b)return false;b.click();return true})()"); time.sleep(1.5); info("Datei:", c.js("(()=>{const m=[...document.querySelectorAll('.msg,[data-testid=camilla-proc] p,[data-testid=camilla-file]')].map(e=>e.innerText.replace(/\\s+/g,' '));return m})()"))
        def cfg(g): return {"filters": {"g": {"type": "Gain", "parameters": {"gain": g, "scale": "dB"}}}, "pipeline": [{"type": "Filter", "channels": [0, 1], "names": ["g"]}]}
        load(cfg(-6.0)); l1 = cam.level(); check("CamillaDSP: Filter aus Datei geladen (−6 dB)", abs(l1 - l0 + 6) < 0.3, f"{l0} → {l1} dBFS")
        by = lambda: c.js("(()=>{const b=document.querySelector('[data-testid=camilla-proc] input.toggle');if(!b)return false;b.click();return true})()")
        by(); l2 = cam.level(); check("CamillaDSP: Bypass an, wie ohne Filter", abs(l2 - l0) < 0.3, f"{l2} dBFS")
        by(); l3 = cam.level(); check("CamillaDSP: Bypass aus, Filter wirkt", abs(l3 - l1) < 0.3, f"{l3} dBFS")
        load(cfg(6.0)); l4 = cam.level(); msg = c.js("document.querySelector('.msg')?.innerText"); check("CamillaDSP: Filter mit +6 dB wird abgelehnt", l4 <= l0 + 0.1, f"{l4} dBFS, „{msg}“")
        cam.stop(); time.sleep(3); cam.start(); time.sleep(6); l5 = cam.level()
        check("CamillaDSP: nach Neustart wird der Filter wieder geladen", abs(l5 - l1) < 0.3, f"{l5} dBFS")
    cam.stop(); print(open("/tmp/cdsp.log").read()[-800:]) if results[-1] is False else None
    # GPS
    f.cmd("set.1 modc.6=[1,110,FF000000,0,0,0,30,00001E00]"); info("GALA:", f.get("modc.6")); c.js("ForgeAndroid.refreshMaster()"); time.sleep(3)
    guest(f"pm grant {PKG} android.permission.ACCESS_FINE_LOCATION; pm grant {PKG} android.permission.ACCESS_COARSE_LOCATION; cmd location set-location-enabled true")
    t0 = time.time(); c.js("ForgeAndroid.setSettings(JSON.stringify({speedSource:'GPS'}))"); time.sleep(2)
    # the GPS of the emulator gives no fix in this image: a test provider instead
    print(adb("install", "-g", gps_apk(rom), check=False).strip()); guest("appops set fake.gps android:mock_location allow; am broadcast -n fake.gps/.Fix --ez start true"); time.sleep(2)
    got = {}
    for v in (50, 100):
        for i in range(12):
            t = time.time(); guest(f"am broadcast -n fake.gps/.Fix --ef ms {v / 3.6:.2f}"); time.sleep(max(0, 1 - time.time() + t))
        got[v] = (f.get("system.kmh"), settings(c)["gps"]); info(v, got[v])
    ok = all(abs(kmh(v[0]) - k) <= 3 for k, v in got.items())
    check("GPS: Tempo kommt beim Forge an (50, 100 km/h)", ok, str({k: v[0] for k, v in got.items()}))
    check("GPS: GALA hebt die Lautstärke an", all(int(re.findall(r"\d+", v[0])[1]) >= 40 for v in got.values()), "Forge: [km/h, Anhebung in 0,1 dB, …] " + str([v[0] for v in got.values()]))
    check("GPS: App zeigt das Tempo", all(abs((v[1].get("kmh") or 0) - k) <= 3 for k, v in got.items()), str({k: v[1].get("kmh") for k, v in got.items()}))
    if not ok: print(guest("dumpsys location | grep -A12 'gps provider'")); print(guest("logcat -d | grep -iE 'ForgeGps|FakeGps' | tail -20"))
    was = kmh(f.get("system.kmh")); t1 = time.time(); z = until(lambda: kmh(f.get("system.kmh")) == 0, 20)      # no more fixes
    check("GPS: ohne Empfang fällt das Tempo auf 0", z and was > 0, f"nach {time.time() - t1:.1f} s, Forge {f.get('system.kmh')}, App {settings(c)['gps']}")
    c.js("ForgeAndroid.setSettings(JSON.stringify({speedSource:'OFF'}))")
    # unplugging
    pid = guest(f"pidof {PKG}").strip(); alive = lambda: pid == guest(f"pidof {PKG}").strip()
    back = lambda t, n=40: until(lambda: settings(c)["status"] == "ONLINE" and f.lines(t, "."), n)
    times = []
    for i in range(8):
        f.unplug(); time.sleep((0.2, 1, 3)[i % 3]); t = replug(f); ok = back(t); times.append(round(time.time() - t, 1) if ok else None)
        if not ok: lost(f, t)
    check("Abziehen und Anstecken, 8-mal mit offener App", None not in times and alive(), f"wieder verbunden nach s {times}")
    ok = 0
    for i in range(6):
        f.unplug(); time.sleep(1.5); f.fail_control = True; f.plug(); until(lambda: not f.fail_control, 15); time.sleep(1); f.fail_control = False
        t = replug(f); on = bool(back(t)); ok += on
        if not on: lost(f, t)
    check("Abziehen mitten im Verbindungsaufbau, 6-mal", ok == 6 and alive(), f"{ok}/6")
    guest("input keyevent 3"); time.sleep(2); ok = 0
    for i in range(6):
        f.unplug(); time.sleep(1.5); t = replug(f); on = bool(back(t)); ok += on
        if not on: lost(f, t)
    check("Abziehen mit App im Hintergrund, 6-mal", ok == 6 and alive(), f"{ok}/6")
    # the Forge restarts, the USB bridge stays (fed by the USB)
    answers = lambda t: until(lambda: settings(c)["status"] == "ONLINE" and [1 for _, l in f.lines(t, ".", "<") if "<.1" in l], 60)
    time.sleep(5); t = time.time(); f.power_cycle(); time.sleep(2); ok = check("Neustart des Forge ohne Abziehen: Verbindung kommt wieder", answers(t + 2), f"{time.time() - t:.0f} s")
    if not ok: lost(f, t)
    f.unplug(); time.sleep(1.5); t = replug(f); until(lambda: f.lines(t, "."), 20, 0.02); time.sleep(0.8); t = time.time(); f.power_cycle(); time.sleep(3)
    ok = check("Neustart des Forge mitten im Verbindungsaufbau: Verbindung kommt wieder", answers(t + 3), f"{time.time() - t:.0f} s")
    if not ok: lost(f, t)
    print(guest("logcat -d -s ForgeSvc ForgeLink | tail -30"))


def main():
    part, sim, avd, apk, rom = sys.argv[1:6]
    f = ForgeUsb(sim); forge_config(f); f.plug()
    try:
        if part == "absolute":
            q = subprocess.run([emu.SDK + "/emulator/emulator", "-avd", avd, "-no-window", "-qemu", "-device", "help"], capture_output=True, text=True, timeout=60)
            print([l for l in (q.stdout + q.stderr).splitlines() if "usb" in l.lower() or "audio" in l.lower()])
            emu.start(avd, "/tmp/emu.log", ["-device", "usb-audio,bus=xhci.0"]); emu.root()
            open("/tmp/usb.xml", "w").write('<permissions><feature name="android.hardware.usb.host"/></permissions>')
            emu.overlay([("/tmp/usb.xml", "/vendor/etc/permissions/android.hardware.usb.host.xml"), *absolute_files(apk)]); prepare()
            t_absolute(f, apk)
        else: setup(avd)
        if part == "absolute": pass
        elif part == "rom": t_rom(f, apk, rom)
        else:
            c = first_start(apk)
            {"volume": t_volume, "misc": t_misc}[part](f, c, apk, rom)
        x = crashes(); check("Kein Absturz der App", not x, "\n".join(x)[:1500])
        sysd()
    except Exception:
        import traceback; traceback.print_exc(); results.append(False)
        dump(); print("Bildschirm:", [n.get("text") for n in rig.ui_nodes() if n.get("text")][:20]); print(open("/tmp/emu.log").read()[-1500:])
    print(f"== {part}: {sum(results)} von {len(results)} bestanden", flush=True)
    os._exit(0 if all(results) else 1)


main()
