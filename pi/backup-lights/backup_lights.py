#!/usr/bin/env python3
"""The backup lights page: switches the lights at home while Home Control can't be reached.

It runs on the Pi, only while the Pi's own Wi-Fi is on (backup_wifi.py starts and stops it), and answers on that Wi-Fi
alone. Each room, and the whole home, has two themes and a power button; that is all it can do. Whoever is on that Wi-Fi
may use it, so the Wi-Fi's password is its login.

A room is a Zigbee2MQTT group, as in Home Control. A tap sends the room one message; a moment later every bulb in it is
asked how it is, and one that missed the message is sent it again by itself.

Any address but its own is answered with the way to the page. A phone that joins a Wi-Fi asks a known web address
whether there is internet; here every name leads to the Pi, so that question opens the page by itself.
"""
import base64
import hashlib
import json
import os
import re
import socket
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

BASE = "zigbee2mqtt/"
# The two themes, with the brightness (0-254) and warmth (mired) Home Control gives them (Scenes.java).
THEMES = {"energize": (254, 156), "relax": (144, 447)}
ACTIONS = ("on", "off", *THEMES)
ALL = "all"
FADE = 1                 # seconds a change takes to fade
BETWEEN_ROOMS = 0.25     # seconds between two rooms of a whole-home tap, so the bulbs' network keeps up
ASK_AFTER = 2.0          # seconds after a change until its bulbs are asked how they are
JUDGE_AFTER = 1.0        # seconds they get to answer
ROUNDS = 2               # how often a bulb that didn't follow is told again
NEAR = {"brightness": 12, "color_temp": 25}   # how far off a bulb may be and still count as following
MAX_BODY = 200
MAX_CONNECTIONS = 24


class Lights:
    """What the hub said about the lights, and what is sent to them. Knows nothing of the network."""

    def __init__(self, publish, later, now=time.monotonic):
        self.publish = publish      # (topic, message)
        self.later = later          # (seconds, function)
        self.now = now
        self.lock = threading.RLock()
        self.rooms = {}             # room name -> its bulbs' names, in the order they hang
        self.names = {}             # a bulb's Zigbee address -> its name
        self.members = {}           # room name -> its bulbs' Zigbee addresses
        self.bulbs = {}             # bulb name -> what it last said
        self.away = set()           # bulbs that don't answer: cut at the wall switch
        self.wanted = {}            # bulb name -> (order number, action) it was last told
        self.order = 0
        self.last_theme = {}        # room name -> the theme "on" brings back
        self.hub = False
        self.zigbee = True

    # What the hub says

    def connected(self, up):
        with self.lock:
            self.hub = up

    def heard(self, topic, payload):
        if not topic.startswith(BASE):
            return
        name = topic[len(BASE):]
        try:
            said = json.loads(payload)
        except ValueError:
            return
        with self.lock:
            if name == "bridge/state":
                self.zigbee = said.get("state") == "online" if isinstance(said, dict) else said == "online"
            elif name == "bridge/groups" and isinstance(said, list):
                self.members = {str(g["friendly_name"]): [m["ieee_address"] for m in g.get("members", [])]
                                for g in said if g.get("members")}
                self._name_rooms()
            elif name == "bridge/devices" and isinstance(said, list):
                self.names = {d["ieee_address"]: str(d["friendly_name"]) for d in said
                              if d.get("type") != "Coordinator" and "ieee_address" in d and "friendly_name" in d}
                self._name_rooms()
            elif name.endswith("/availability") and isinstance(said, dict):
                bulb = name[:-len("/availability")]
                (self.away.add if said.get("state") == "offline" else self.away.discard)(bulb)
            elif "/" not in name and isinstance(said, dict):
                self.bulbs.setdefault(name, {}).update(
                    {k: said[k] for k in ("state", "brightness", "color_temp", "color_mode") if k in said})

    def _name_rooms(self):
        before = set(self._all_bulbs())
        self.rooms = {room: sorted((self.names[a] for a in found if a in self.names), key=_hanging)
                      for room, found in self.members.items()}
        self.rooms = {room: bulbs for room, bulbs in self.rooms.items() if bulbs}
        # Bulbs don't repeat how they are, so each new one is asked.
        for bulb in self._all_bulbs():
            if bulb not in before:
                self._ask(bulb)

    def _all_bulbs(self):
        return [b for bulbs in self.rooms.values() for b in bulbs]

    def _ask(self, bulb):
        self.publish(BASE + bulb + "/get", '{"state":"","brightness":"","color_temp":""}')

    # What the page shows

    def state(self):
        with self.lock:
            rooms = [self._room(room) for room in sorted(self.rooms)]
            here = [r for r in rooms if r["here"]]
            themes = {r["theme"] for r in here}
            whole = {"id": ALL, "name": "Whole home", "here": bool(here), "on": any(r["on"] for r in here),
                     "theme": themes.pop() if len(themes) == 1 else None}
            return {"ready": self.hub and self.zigbee and bool(rooms), "rooms": [whole] + rooms if rooms else []}

    def _room(self, room):
        here = [b for b in self.rooms[room] if b not in self.away]
        on = [b for b in here if self.bulbs.get(b, {}).get("state") == "ON"]
        theme = next((t for t in THEMES if here and all(self._follows(b, t) for b in here)), None)
        return {"id": room, "name": room, "here": bool(here), "on": bool(on), "theme": theme}

    def _follows(self, bulb, action):
        """Whether a bulb is as this action leaves it."""
        said = self.bulbs.get(bulb, {})
        if action == "off":
            return said.get("state") == "OFF"
        if said.get("state") != "ON":
            return False
        brightness, warmth = THEMES[action]
        if said.get("color_mode", "color_temp") != "color_temp":
            return False
        return (abs((said.get("brightness") or 0) - brightness) <= NEAR["brightness"]
                and abs((said.get("color_temp") or 0) - warmth) <= NEAR["color_temp"])

    # What a tap does

    def do(self, room, action):
        """Gives a room, or the whole home, an action. False for a room or action there isn't."""
        with self.lock:
            if action not in ACTIONS or (room != ALL and room not in self.rooms):
                return False
            for i, name in enumerate(sorted(self.rooms) if room == ALL else [room]):
                self._start(name, action, i * BETWEEN_ROOMS)
            return True

    def _start(self, room, action, wait):
        if action == "on":
            action = self.last_theme.get(room, "relax")
        elif action in THEMES:
            self.last_theme[room] = action
        self.order += 1
        order = self.order
        for bulb in self.rooms[room]:
            self.wanted[bulb] = order

        def send():
            with self.lock:
                if any(self.wanted.get(b) == order for b in self.rooms.get(room, [])):
                    self.publish(BASE + room + "/set", message(action))
                    self.later(FADE + ASK_AFTER, lambda: self._ask_all(room, action, order, ROUNDS))
        if wait:
            self.later(wait, send)
        else:
            send()

    def _due(self, room, order):
        """The room's bulbs this order still counts for: not told something newer since, and answering."""
        return [b for b in self.rooms.get(room, []) if self.wanted.get(b) == order and b not in self.away]

    def _ask_all(self, room, action, order, rounds):
        with self.lock:
            for bulb in self._due(room, order):
                self._ask(bulb)
            self.later(JUDGE_AFTER, lambda: self._judge(room, action, order, rounds))

    def _judge(self, room, action, order, rounds):
        with self.lock:
            missed = [b for b in self._due(room, order) if not self._follows(b, action)]
            for bulb in missed:
                self.publish(BASE + bulb + "/set", message(action))
            if missed and rounds > 1:
                self.later(FADE + ASK_AFTER, lambda: self._ask_all(room, action, order, rounds - 1))


def _hanging(name):
    """Bulbs in the order of the numbers in their names."""
    m = re.fullmatch(r"(.*?)(\d*)", name)
    return m.group(1), int(m.group(2) or 0)


def message(action):
    if action == "off":
        return json.dumps({"state": "OFF", "transition": FADE})
    brightness, warmth = THEMES[action]
    return json.dumps({"state": "ON", "brightness": brightness, "color_temp": warmth, "transition": FADE})


# The page

def _hash(text):
    return "'sha256-" + base64.b64encode(hashlib.sha256(text.encode()).digest()).decode() + "'"


def policy(html):
    """Only the page's own script and style run, and it may talk to nothing but this server."""
    styles = " ".join(_hash(s) for s in re.findall(r"<style>(.*?)</style>", html, re.S))
    scripts = " ".join(_hash(s) for s in re.findall(r"<script>(.*?)</script>", html, re.S))
    return ("default-src 'none'; connect-src 'self'; font-src 'self'; img-src data:; base-uri 'none'; "
            f"form-action 'none'; frame-ancestors 'none'; style-src {styles}; script-src {scripts}")


def handler(lights, address, html, font, tapped=lambda: None):
    csp = policy(html)
    page = html.encode()

    class Page(BaseHTTPRequestHandler):
        server_version = "lights"
        sys_version = ""
        timeout = 10     # a connection that says nothing is closed

        def _own(self):
            """Asked for by this page's own address, not by some other name that leads here."""
            hosts = self.headers.get_all("Host") or []
            return len(hosts) == 1 and hosts[0] in (address, address + ":80")

        def _answer(self, status, body=b"", kind="text/plain; charset=utf-8", **more):
            self.send_response(status)
            headers = {"Content-Type": kind, "Content-Length": str(len(body)), "Cache-Control": "no-store",
                       "X-Content-Type-Options": "nosniff", "Referrer-Policy": "no-referrer", "Connection": "close"}
            headers.update({k.replace("_", "-"): v for k, v in more.items()})
            for k, v in headers.items():
                self.send_header(k, v)
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body)

        def _json(self, status, said):
            self._answer(status, json.dumps(said).encode(), "application/json")

        def do_GET(self):
            if not self._own():
                self._answer(302, Location=f"http://{address}/")
            elif self.path == "/state":
                self._json(200, lights.state())
            elif self.path == "/font.woff2" and font:
                self._answer(200, font, "font/woff2", Cache_Control="max-age=86400")
            elif self.path.split("?")[0] == "/":
                self._answer(200, page, "text/html; charset=utf-8", Content_Security_Policy=csp)
            else:
                self._answer(302, Location=f"http://{address}/")

        do_HEAD = do_GET

        def do_POST(self):
            # Another web page open on the phone can't set this header here, nor call itself by this address.
            if not self._own() or self.path != "/do" or self.headers.get("X-Backup-Lights") != "1":
                self._answer(403)
                return
            if self.headers.get("Origin") not in (None, f"http://{address}"):
                self._answer(403)
                return
            try:
                size = int(self.headers.get("Content-Length", ""))
            except ValueError:
                size = -1
            if not 0 < size <= MAX_BODY:
                self._answer(400)
                return
            try:
                asked = json.loads(self.rfile.read(size))
                room, action = asked["room"], asked["action"]
            except (ValueError, KeyError, TypeError):
                self._answer(400)
                return
            if not isinstance(room, str) or not isinstance(action, str) or not lights.do(room, action):
                self._answer(400)
                return
            tapped()
            self._json(200, lights.state())

        def log_message(self, *args):
            pass

    return Page


class Server(ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 32

    def __init__(self, listening, page):
        self.slots = threading.BoundedSemaphore(MAX_CONNECTIONS)
        super().__init__(listening.getsockname(), page, bind_and_activate=False)
        self.socket.close()
        self.socket = listening

    def process_request(self, request, client_address):
        if not self.slots.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, client_address)
        except Exception:
            self.slots.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self.slots.release()

    def handle_error(self, request, client_address):
        pass     # a phone that hung up


def connect(lights, host, port, user, password):
    import paho.mqtt.client as mqtt
    hub = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id="backup-lights")
    hub.username_pw_set(user, password)
    hub.max_queued_messages_set(1)     # a tap made while the hub is away is not kept for later

    def on_connect(client, userdata, flags, reason, properties):
        if reason.is_failure:
            print("the hub refused this login:", reason, flush=True)
            return
        lights.connected(True)
        client.subscribe([(BASE + t, 0) for t in
                          ("bridge/state", "bridge/devices", "bridge/groups", "+/availability", "+")])

    hub.on_connect = on_connect
    hub.on_disconnect = lambda *a: lights.connected(False)
    hub.on_message = lambda c, u, m: lights.heard(m.topic, m.payload)
    hub.reconnect_delay_set(1, 5)
    hub.connect_async(host, port, keepalive=20)
    hub.loop_start()
    return hub


def later(seconds, function):
    t = threading.Timer(seconds, function)
    t.daemon = True
    t.start()


def main():
    here = os.path.dirname(os.path.abspath(__file__))
    address = os.environ["PAGE_ADDRESS"]
    with open(os.path.join(here, "page.html"), encoding="utf-8") as f:
        html = f.read()
    try:
        with open(os.path.join(here, "font.woff2"), "rb") as f:
            font = f.read()
    except OSError:
        font = b""
    with open(os.path.join(os.environ["CREDENTIALS_DIRECTORY"], "hub"), encoding="utf-8") as f:
        user, password = f.read().strip().split(":", 1)
    hub = None
    lights = Lights(lambda topic, said: hub.publish(topic, said) if hub and hub.is_connected() else None, later)
    hub = connect(lights, os.environ.get("HUB_HOST", "127.0.0.1"), int(os.environ.get("HUB_PORT", "1883")), user, password)

    marks = os.environ.get("RUNTIME_DIRECTORY")

    def tapped():
        # When the page was last used: the Wi-Fi isn't switched off under someone's finger.
        if marks:
            with open(os.path.join(marks, "tapped"), "w") as f:
                f.write(str(int(time.time())))

    # backup-lights.socket opened it, on the backup Wi-Fi's interface alone; this program may open none itself.
    server = Server(socket.socket(fileno=3), handler(lights, address, html, font, tapped))
    print("the backup lights page is up", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    sys.exit(main())
