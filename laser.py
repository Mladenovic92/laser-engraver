#!/usr/bin/env python3
"""Control the Two Trees TTS-20 Pro laser (GRBL 1.1h on an MKS DLC32 board) over WiFi or USB.

WiFi: join the laser's own network first (Laser_30763, password 12345678), then:
    python3 laser.py status
    python3 laser.py frame "test"          # trace the outline, laser OFF
    python3 laser.py text "test"           # engrave
    python3 laser.py jog --y 10            # move the head 10 mm back, laser off
    python3 laser.py stop                  # pause + reset: stops motion and laser
USB:  add --usb /dev/ttyUSB0  (macOS: --usb /dev/cu.usbserial-XXXX)

Jobs start at the current head position: that spot is the bottom-left corner of the design,
which extends to the right (+X) and toward the back (+Y).
Needs Pillow for text (pip install pillow). Ctrl-C during a job stops the laser.
"""
import argparse
import os
import socket
import sys
import time

WIFI_HOST, WIFI_PORT = "192.168.4.1", 8080  # telnet server of the MKS DLC32 firmware
S_MAX = 1000          # $30: laser power range S0..S1000
RX_WINDOW = 120       # bytes of unacknowledged G-code kept in flight (GRBL buffer is 128)
FONTS = [
    "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",       # Linux
    "/System/Library/Fonts/Supplemental/Arial Bold.ttf",          # macOS
    "/Library/Fonts/Arial Unicode.ttf",
    "C:/Windows/Fonts/arialbd.ttf",                               # Windows
]


# ---------------------------------------------------------------- transports
class TcpLink:
    def __init__(self, host, port):
        self.sock = socket.create_connection((host, port), timeout=5)
        self.sock.settimeout(0.05)
        self.name = f"wifi {host}:{port}"

    def read(self):
        try:
            data = self.sock.recv(4096)
        except socket.timeout:
            return b""
        if not data:
            raise ConnectionError("laser closed the WiFi connection")
        return data

    def write(self, data):
        self.sock.sendall(data)

    def close(self):
        self.sock.close()


class SerialLink:
    def __init__(self, device, baud=115200):
        import termios
        self.fd = os.open(device, os.O_RDWR | os.O_NOCTTY)
        a = termios.tcgetattr(self.fd)
        a[0] = a[1] = a[3] = 0
        a[2] = termios.CS8 | termios.CREAD | termios.CLOCAL
        a[4] = a[5] = getattr(termios, f"B{baud}")
        a[6][termios.VMIN], a[6][termios.VTIME] = 0, 0
        termios.tcsetattr(self.fd, termios.TCSANOW, a)
        self.name = f"usb {device}"

    def read(self):
        data = os.read(self.fd, 4096)
        if not data:
            time.sleep(0.02)
        return data

    def write(self, data):
        os.write(self.fd, data)

    def close(self):
        os.close(self.fd)


# ---------------------------------------------------------------- GRBL protocol
class Grbl:
    def __init__(self, link):
        self.link, self.buf = link, b""
        time.sleep(0.5)
        self.drain(0.5)
        self.link.write(b"\n")   # finish any half-typed line on the controller
        self.drain(0.3)

    def drain(self, seconds):
        end = time.time() + seconds
        while time.time() < end:
            self.link.read()
        self.buf = b""

    def readline(self, timeout=10.0):
        end = time.time() + timeout
        while b"\n" not in self.buf:
            if time.time() > end:
                return None
            self.buf += self.link.read()
        line, self.buf = self.buf.split(b"\n", 1)
        return line.decode(errors="replace").strip()

    def command(self, line, timeout=5.0):
        """Send one line, return the response lines up to 'ok'. Raises on error/alarm."""
        self.link.write(line.encode() + b"\n")
        out = []
        while True:
            r = self.readline(timeout)
            if r is None:
                raise TimeoutError(f"no answer to {line!r}")
            if r == "ok":
                return out
            if r.startswith(("error", "ALARM")):
                raise RuntimeError(f"{line!r} -> {r}")
            if r:
                out.append(r)

    def status(self):
        self.link.write(b"?")
        end = time.time() + 3
        while time.time() < end:
            r = self.readline(3)
            if r and r.startswith("<"):
                return parse_status(r)
        raise TimeoutError("no status report")

    def stop(self):
        self.link.write(b"!")       # feed hold: stops motion, laser off
        time.sleep(0.2)
        self.link.write(b"\x18")    # soft reset: flushes the job
        time.sleep(1)

    def stream(self, lines):
        """Character-counting streaming: keeps the controller's buffer full for smooth motion."""
        lines = [l.split(";")[0].strip() for l in lines]
        lines = [l for l in lines if l]
        inflight, sent, acked, t0 = [], 0, 0, time.time()
        while acked < len(lines):
            while sent < len(lines) and sum(inflight) + len(lines[sent]) + 1 <= RX_WINDOW:
                self.link.write(lines[sent].encode() + b"\n")
                inflight.append(len(lines[sent]) + 1)
                sent += 1
            r = self.readline(30)
            if r is None:
                raise TimeoutError(f"no answer from the laser (line {acked + 1})")
            if r == "ok":
                inflight.pop(0)
                acked += 1
                pct = 100 * acked // len(lines)
                print(f"\r  {pct:3d}%  {acked}/{len(lines)} lines  {time.time() - t0:4.0f}s", end="", flush=True)
            elif r.startswith(("error", "ALARM")):
                raise RuntimeError(f"line {acked + 1} {lines[acked]!r} -> {r}")
        print()
        while True:  # wait until the last moves are done
            st = self.status()
            if st["state"] == "Idle":
                return st
            if st["state"].startswith("Alarm"):
                raise RuntimeError(f"alarm: {st['raw']}")
            time.sleep(0.3)


def parse_status(raw):
    parts = raw.strip("<>").split("|")
    st = {"raw": raw, "state": parts[0], "pins": ""}
    for p in parts[1:]:
        k, _, v = p.partition(":")
        if k in ("MPos", "WPos"):
            st["pos"] = tuple(float(x) for x in v.split(","))
        elif k == "Pn":
            st["pins"] = v
    return st


# ---------------------------------------------------------------- job generation
def render_text(text, height_mm, line_mm, xres=0.1):
    from PIL import Image, ImageDraw, ImageFont
    font_path = next((f for f in FONTS if os.path.exists(f)), None)
    if not font_path:
        sys.exit("no suitable font found; edit FONTS in laser.py")
    font = ImageFont.truetype(font_path, 400)
    l, t, r, b = font.getbbox(text)
    img = Image.new("L", (r - l + 40, b - t + 40), 255)
    ImageDraw.Draw(img).text((20 - l, 20 - t), text, font=font, fill=0)
    img = img.crop(Image.eval(img, lambda v: 255 - v).getbbox())
    width_mm = img.width * height_mm / img.height
    img = img.resize((max(1, round(width_mm / xres)), max(1, round(height_mm / line_mm))), Image.LANCZOS)
    return img.point(lambda v: 0 if v < 128 else 255, "1"), width_mm


def raster_gcode(bw, line_mm, power_s, feed, xres=0.1):
    """Bidirectional raster fill. Coordinates relative to the start position (G92), restored at the end."""
    W, H = bw.size
    px = bw.load()
    g = ["G21", "G90", "G92 X0 Y0", "M5 S0", "M4 S0", f"F{feed}"]
    forward, length = True, 0.0
    for row in range(H):
        y = (H - 1 - row) * line_mm
        runs, x = [], 0
        while x < W:
            if px[x, row] == 0:
                s = x
                while x < W and px[x, row] == 0:
                    x += 1
                runs.append((s, x))
            else:
                x += 1
        if not runs:
            continue
        if not forward:
            runs = [(e, s) for s, e in reversed(runs)]
        g.append(f"G0 X{runs[0][0] * xres:.2f} Y{y:.2f} S0")
        for i, (s, e) in enumerate(runs):
            if i:
                g.append(f"G1 X{s * xres:.2f} S0")
            g.append(f"G1 X{e * xres:.2f} S{power_s}")
            length += abs(e - s) * xres
        forward = not forward
    g += ["M5 S0", "G0 X0 Y0", "G92.1"]
    return g, length


def frame_gcode(w, h):
    return ["G21", "G90", "M5 S0", "G92 X0 Y0", "G0 X0 Y0 F3000", f"G0 X{w:.2f} Y0",
            f"G0 X{w:.2f} Y{h:.2f}", f"G0 X0 Y{h:.2f}", "G0 X0 Y0", "G92.1"]


# ---------------------------------------------------------------- commands
def preflight(grbl):
    st = grbl.status()
    print(f"laser: {st['state']}  pos {st.get('pos')}  pins {st['pins'] or '-'}")
    if st["state"] != "Idle":
        sys.exit(f"laser is not idle ({st['state']}). Home it, unlock it, or wait for the current job.")
    if any(p in st["pins"] for p in "XY"):
        sys.exit("the head is resting on a limit switch; move it away from the frame edge first.")
    return st


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--usb", metavar="DEVICE", help="use USB serial instead of WiFi")
    ap.add_argument("--host", default=WIFI_HOST)
    ap.add_argument("--port", type=int, default=WIFI_PORT)
    sub = ap.add_subparsers(dest="cmd", required=True)
    sub.add_parser("status", help="show firmware, state and position")
    sub.add_parser("stop", help="stop motion and laser immediately")
    sub.add_parser("home", help="run the homing cycle ($H)")
    sub.add_parser("unlock", help="clear an alarm ($X)")
    j = sub.add_parser("jog", help="move the head, laser off (+x = right, +y = toward the back)")
    j.add_argument("--x", type=float, default=0.0, help="mm, + right / - left")
    j.add_argument("--y", type=float, default=0.0, help="mm, + back / - front")
    j.add_argument("--speed", type=int, default=1500, help="mm/min (default 1500)")
    for name in ("text", "frame"):
        p = sub.add_parser(name, help="engrave text" if name == "text" else "trace the text outline, laser off")
        p.add_argument("words")
        p.add_argument("--height", type=float, default=10.0, help="letter height in mm (default 10)")
        p.add_argument("--power", type=float, default=50.0, help="laser power in %% (default 50)")
        p.add_argument("--speed", type=int, default=2000, help="mm/min (default 2000)")
        p.add_argument("--line", type=float, default=0.1, help="raster line spacing in mm (default 0.1)")
        p.add_argument("--save", metavar="FILE", help="only write the G-code to FILE, don't connect")
    a = ap.parse_args()

    job = None
    if a.cmd in ("text", "frame"):
        if not 0 < a.power <= 100:
            sys.exit("--power must be 1..100")
        bw, width = render_text(a.words, a.height, a.line)
        if a.cmd == "text":
            job, burn = raster_gcode(bw, a.line, round(a.power * S_MAX / 100), a.speed)
            print(f"'{a.words}': {width:.1f} x {a.height:.1f} mm, {a.power:g}% at {a.speed} mm/min, "
                  f"{len(job)} lines, about {burn / a.speed * 1.5 + 0.2:.1f} min")
        else:
            job = frame_gcode(width, a.height)
            print(f"frame: {width:.1f} x {a.height:.1f} mm, laser off")
        if a.save:
            open(a.save, "w").write("\n".join(job) + "\n")
            bw.save(a.save.rsplit(".", 1)[0] + "_preview.png")
            print(f"saved {a.save}")
            return

    link = SerialLink(a.usb) if a.usb else TcpLink(a.host, a.port)
    print(f"connected: {link.name}")
    grbl = Grbl(link)
    try:
        if a.cmd == "status":
            for line in grbl.command("$I"):
                print(" ", line)
            print(" ", grbl.status()["raw"])
        elif a.cmd == "stop":
            grbl.stop()
            print("stopped:", grbl.status()["raw"])
        elif a.cmd == "home":
            grbl.command("$H", timeout=60)
            print("homed:", grbl.status()["raw"])
        elif a.cmd == "unlock":
            grbl.command("$X")
            print("unlocked:", grbl.status()["raw"])
        elif a.cmd == "jog":
            if abs(a.x) > 100 or abs(a.y) > 100:
                sys.exit("jog at most 100 mm per command")
            grbl.command(f"$J=G21 G91 X{a.x:.2f} Y{a.y:.2f} F{a.speed}")  # $J = jog: laser always off
            while (st := grbl.status())["state"] == "Jog":
                time.sleep(0.2)
            print("now:", st["raw"])
        else:
            preflight(grbl)
            final = grbl.stream(job)
            print("done:", final["raw"])
    except KeyboardInterrupt:
        print("\nCtrl-C: stopping the laser")
        grbl.stop()
        sys.exit(130)
    except Exception as e:
        if job is None:  # status/home/unlock: report, don't reset the machine
            sys.exit(f"ERROR: {e}")
        print(f"\nERROR: {e} -- stopping the laser")
        grbl.stop()
        sys.exit(1)
    finally:
        link.close()


if __name__ == "__main__":
    main()
