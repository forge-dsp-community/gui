"""A Forge without hardware: the firmware as a process (forge_sim.c) behind a CP2102 that exists only as a USB/IP
device on this machine's virtual host controller (vhci-hcd). QEMU passes it on to the Android emulator, so the app
sees a real USB device: attach, permission, driver, unplugging. Needs root (sysfs)."""
import os, re, signal, socket, struct, subprocess, threading, time

VHCI = "/sys/devices/platform/vhci_hcd.0"
DEVID = 0x10002
DEV_DESC = struct.pack("<BBHBBBBHHHBBBB", 18, 1, 0x0200, 0, 0, 0, 64, 0x10C4, 0xEA60, 0x0100, 1, 2, 3, 1)
CFG_DESC = (struct.pack("<BBHBBBBB", 9, 2, 32, 1, 1, 0, 0x80, 50) + struct.pack("<BBBBBBBBB", 9, 4, 0, 0, 2, 0xFF, 0, 0, 2)
            + struct.pack("<BBBBHB", 7, 5, 0x81, 2, 64, 0) + struct.pack("<BBBBHB", 7, 5, 0x01, 2, 64, 0))
STR = {1: "Silicon Labs", 2: "CP2102 USB to UART Bridge Controller", 3: "0001"}
LINE = re.compile(r"^\s*[<>*!#]\.")


class ForgeUsb:
    def __init__(self, sim):
        self.t0 = time.time()
        self.log = []                # (time, ">" from Android | "<" from the Forge, line)
        self.lock = threading.RLock()
        self.sock = None
        self.port = 0
        self.rx, self.reads = bytearray(), []     # bytes for Android, waiting bulk-in requests
        self.host_baud = self.forge_baud = 38400
        self.next_baud = 0
        self.inbuf = b""
        self.queue = []              # who sent the requests the Forge has not finished: a list (ours) or None (Android)
        self.fail_control = False    # the device dies at the next change of the rate (gui#62)
        self.wild, self.events = None, []
        self.delay = 0.0             # answers this much later
        self.p = subprocess.Popen([sim], stdin=subprocess.PIPE, stdout=subprocess.PIPE, bufsize=0)
        threading.Thread(target=self._from_forge, daemon=True).start()

    # --- the Forge -------------------------------------------------------------------------------------
    def _from_forge(self):
        for raw in self.p.stdout:
            l = raw.decode("latin-1").strip()
            if l.startswith("@usb_baud:"):
                with self.lock:
                    # the answer to a change still goes out at the old rate
                    self.next_baud = int(l[10:])
                    if not self.queue: self.forge_baud, self.next_baud = self.next_baud, 0
                continue
            if l == "@done":
                with self.lock:
                    q = self.queue.pop(0) if self.queue else None
                    if q is not None: q.append("@done")
                    if self.next_baud: self.forge_baud, self.next_baud = self.next_baud, 0
                continue
            if not LINE.match(l):
                continue
            with self.lock:
                a = self.queue[0] if self.queue else None
                if a is not None and l[0] != "#":
                    a.append(l); continue
                if self.wild is not None and l[0] != "#":
                    self.wild.append(l); continue
                if l[0] == "#":
                    for f in list(self.events):
                        try: f.write(l + "\n"); f.flush()
                        except (OSError, ValueError): self.events.remove(f)
                self.log.append((time.time(), "<", l))
            if self.delay:
                threading.Timer(self.delay, self._to_android, [l]).start()
            else:
                self._to_android(l)

    def _to_android(self, l):
        with self.lock:
            if self.host_baud == self.forge_baud:
                self.rx += (l + "\r\n").encode("latin-1")
            else:
                self.rx += b"\xff\x00\xfe"     # another rate: garbage
            self._serve()

    def cmd(self, line, timeout=3):
        """asks the Forge past Android; the answer line"""
        got = []
        self._send(line, got)
        t = time.time()
        while "@done" not in got and time.time() - t < timeout:
            time.sleep(0.005)
        return got[0] if got and got[0] != "@done" else ""

    def _send(self, line, owner=None):
        """a request to the Forge; the sim ends its answers with @done"""
        with self.lock:
            self.queue.append(owner)
            self.p.stdin.write((line + "\n").encode("latin-1"))

    def get(self, reg):
        return self.cmd(f"get.1 {reg}").partition("=")[2].strip()

    def power_cycle(self):
        """off and on: the rate and the event values start again, the EEPROM stays"""
        with self.lock:
            self.forge_baud = 38400; self.rx.clear(); self.queue.clear()
        self.p.send_signal(signal.SIGUSR1)

    # --- the ROM's host service (fakerom) ----------------------------------------------------------------
    def serve(self, port=5599):
        self.events = []
        srv = socket.socket(); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(("127.0.0.1", port)); srv.listen()

        def client(c):
            f = c.makefile("rw", encoding="latin-1", newline="\n")
            try:
                for l in f:
                    l = l.strip()
                    if l == "EVENTS":
                        self.events.append(f); continue
                    for a in self.collect(l):
                        f.write(a + "\n")
                    f.write(".\n"); f.flush()
            except OSError:
                pass

        def accept():
            while True:
                c, _ = srv.accept(); threading.Thread(target=client, args=(c,), daemon=True).start()
        threading.Thread(target=accept, daemon=True).start()

    def collect(self, line):
        """a line of the host service: all its answers"""
        with self.lock:
            self.log.append((time.time(), "H", line))
        if ".*" not in line:
            a = self.cmd(line); return [a] if a else []
        got = self.wild = []
        self._send(line)
        t = time.time(); n = 0
        while time.time() - t < 0.25:
            if len(got) != n:
                n, t = len(got), time.time()
            time.sleep(0.01)
        self.wild = None
        return list(got)

    def lines(self, since, pattern, d=">"):
        with self.lock:
            return [(t, l) for t, k, l in self.log if t >= since and k == d and re.search(pattern, l)]

    # --- USB -------------------------------------------------------------------------------------------
    def plug(self):
        with self.lock:
            if self.sock:
                return
            ours, kernel = socket.socketpair(socket.AF_UNIX, socket.SOCK_STREAM)
            self.sock = ours; self.rx.clear(); self.reads.clear(); self.host_baud = 38400
        with open(VHCI + "/attach", "w") as f:
            f.write(f"{self.port} {kernel.fileno()} {DEVID} 2")
        kernel.close()
        threading.Thread(target=self._usb, args=(ours,), daemon=True).start()

    def unplug(self):
        with self.lock:
            s, self.sock = self.sock, None
        if s:
            try:
                with open(VHCI + "/detach", "w") as f:
                    f.write(str(self.port))
            except OSError:
                pass
            s.close()

    def _reply(self, seq, status, data=b"", length=None):
        n = len(data) if length is None else length
        try:
            self.sock.sendall(struct.pack(">5I i4I 8x", 3, seq, 0, 0, 0, status, n, 0, 0, 0) + data)
        except (OSError, AttributeError):
            pass

    def _serve(self):
        while self.rx and self.reads:
            seq, n = self.reads.pop(0)
            d = bytes(self.rx[:n]); del self.rx[:n]
            self._reply(seq, 0, d)

    def _usb(self, s):
        def rd(n):
            b = b""
            while len(b) < n:
                c = s.recv(n - len(b))
                if not c:
                    raise OSError("closed")
                b += c
            return b
        try:
            while True:
                h = rd(48)
                cmd, seq, _, direction, ep = struct.unpack(">5I", h[:20])
                if cmd == 2:
                    victim, = struct.unpack(">I", h[20:24])
                    with self.lock:
                        hit = [r for r in self.reads if r[0] == victim]
                        self.reads = [r for r in self.reads if r[0] != victim]
                        s.sendall(struct.pack(">5I i 24x", 4, seq, 0, 0, 0, -104 if hit else 0))
                    continue
                n, = struct.unpack(">I", h[24:28])
                data = rd(n) if direction == 0 and n else b""
                if ep == 0:
                    self._control(seq, h[40:48], data, n)
                elif direction:
                    with self.lock:
                        self.reads.append((seq, n)); self._serve()
                else:
                    self._reply(seq, 0, length=n); self._from_android(data)
        except OSError:
            pass

    def _from_android(self, d):
        if self.host_baud != self.forge_baud:
            self.inbuf = b""; return
        self.inbuf += d
        while b"\n" in self.inbuf or b"\r" in self.inbuf:
            l, self.inbuf = re.split(rb"[\r\n]", self.inbuf, maxsplit=1)
            if l.strip():
                with self.lock:
                    self.log.append((time.time(), ">", l.decode("latin-1").strip()))
                    self._send(l.decode("latin-1"))

    def _control(self, seq, setup, data, n):
        rt, req, val, idx, ln = struct.unpack("<BBHHH", setup)
        out = None
        if rt == 0x80 and req == 6:
            k, i = val >> 8, val & 0xFF
            if k == 1: out = DEV_DESC
            elif k == 2: out = CFG_DESC
            elif k == 3:
                t = struct.pack("<H", 0x0409) if i == 0 else STR.get(i, "").encode("utf-16-le")
                out = bytes([len(t) + 2, 3]) + t
        elif rt & 0x80 and req == 0: out = b"\0\0"
        elif rt == 0x80 and req == 8: out = b"\1"
        elif rt == 0xC0 or rt == 0xC1:                       # CP210x reads: part number, status, configuration
            out = {0xFF: b"\2", 0x10: bytes(19), 0x08: b"\0"}.get(req, bytes(ln))
        elif rt & 0x80 == 0:
            if req == 0 and rt == 0x41:                      # IFC_ENABLE: the driver opens / closes the port
                with self.lock:
                    self.log.append((time.time(), "P", "open" if val else "close"))
            if req == 0x1E and rt == 0x41:                   # SET_BAUDRATE
                if self.fail_control:
                    self.fail_control = False
                    threading.Thread(target=self.unplug, daemon=True).start(); return
                self.host_baud, = struct.unpack("<I", data)
            return self._reply(seq, 0, length=n)
        if out is None:
            return self._reply(seq, -32)
        self._reply(seq, 0, out[:ln])
