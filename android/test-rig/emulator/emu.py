"""Starts the emulator with the simulated Forge on its USB bus; helpers on top of ../rig.py."""
import os, struct, subprocess, sys, time
SDK = os.environ["ANDROID_HOME"]
os.environ.setdefault("ADB", SDK + "/platform-tools/adb")
os.environ.setdefault("ADB_SERIAL", "emulator-5554")
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import rig
from rig import adb, sh


def start(avd, logfile, extra=()):
    ini = os.path.join(os.environ["ANDROID_AVD_HOME"], avd + ".avd", "config.ini")     # as a head unit; less to draw
    c = [l for l in open(ini) if not l.startswith(("hw.lcd.", "skin.", "hw.initialOrientation"))]
    open(ini, "w").writelines(c + ["hw.lcd.width=1280\n", "hw.lcd.height=800\n", "hw.lcd.density=160\n", "hw.initialOrientation=landscape\n"])
    q = ["-device", "qemu-xhci,id=xhci", *extra, "-device", "usb-host,bus=xhci.0,vendorid=0x10c4,productid=0xea60"]
    subprocess.Popen([SDK + "/emulator/emulator", "-avd", avd, "-no-window", "-no-snapshot", "-no-boot-anim", "-no-audio",
                      "-gpu", "swangle", "-no-metrics", "-cores", "4",
                      "-memory", "6144", "-qemu", *q],
                     stdout=open(logfile, "w"), stderr=subprocess.STDOUT, start_new_session=True)
    wait_boot()


def wait_boot(timeout=300):
    t = time.time()
    adb("wait-for-device", timeout=timeout)
    while time.time() - t < timeout:
        if adb("shell", "getprop sys.boot_completed", check=False).strip() == "1" and "package:" in adb("shell", "pm path android", check=False):
            return
        time.sleep(2)
    raise RuntimeError("no boot")


def root():
    adb("root", check=False); time.sleep(2); adb("wait-for-device")


def reboot():
    adb("reboot"); time.sleep(5); wait_boot(); root()


MAPPER = "/vendor/lib64/hw/mapper.ranchu.so"


def mapper():
    """The Android 17 image (rev. 6) aborts in its graphics mapper when Android stores the picture of a task, and
    system_server dies with it (Assertion failed: !rcEnc->featureInfo()->hasReadColorBufferDma). GoldfishMapper::
    readFromHost returns at once here: the picture stays empty, nothing in the tests looks at it."""
    f = "/tmp/mapper.ranchu.so"; adb("pull", MAPPER, f); d = bytearray(open(f, "rb").read())
    if bytes.fromhex("7b353e53a651ae1223cbe45b0946e22b") not in d:
        print("mapper: another image, unchanged"); return []
    va = 0x5adf - 543
    phoff, = struct.unpack_from("<Q", d, 32); n, = struct.unpack_from("<H", d, 56)
    for i in range(n):
        t, _, off, v, _, size = struct.unpack_from("<IIQQQQ", d, phoff + 56 * i)
        if t == 1 and v <= va < v + size:
            at = off + va - v; print("mapper: readFromHost", d[at:at + 16].hex()); d[at:at + 3] = b"\x31\xc0\xc3"
    open(f, "wb").write(d)
    return [(f, MAPPER)]


def overlay(files):
    """files on the read-only system partitions: [(local file, path in Android)], then the framework starts again.
    A tmpfs over each directory (root, permissive): no verity, no second boot"""
    sh("setenforce 0; mkdir -p /mnt/ovl; mount -t tmpfs tmpfs /mnt/ovl")
    tops = {}
    for src, dst in [*mapper(), *files]:
        tops.setdefault("/".join(dst.split("/")[:3]), []).append((src, dst))
    for n, (top, fs) in enumerate(tops.items()):
        out = adb("shell", f"mkdir -p {top} /mnt/ovl/{n}/u /mnt/ovl/{n}/w; mount -t overlay overlay -o lowerdir={top},upperdir=/mnt/ovl/{n}/u,workdir=/mnt/ovl/{n}/w {top} 2>&1", check=False)
        if out.strip(): print("overlay", top, out)
        for src, dst in fs:
            sh(f"mkdir -p {os.path.dirname(dst)}"); adb("push", src, dst); sh(f"chmod 644 {dst}")
        sh(f"chcon -R $(ls -Zd {top}/.. | cut -d' ' -f1) /mnt/ovl/{n}/u 2>/dev/null; true")
    sh("setprop sys.boot_completed 0; stop; setprop ctl.restart audioserver; pkill -f '[g]nss'; sleep 1; start", timeout=90)
    time.sleep(3); wait_boot(); sh("setenforce 0")
