#!/usr/bin/env python3
"""Switches the Pi's own Wi-Fi on while Home Control can't be reached from home, and off again afterwards.

Home Control can be used from home when its public address answers and the tunnel to its server works. With either
gone for two minutes in a row, the Wi-Fi comes on with the backup lights page behind it; once both have been back for
five minutes, and nobody used the page in the last two, it goes off; after half an hour also with someone on it. Home Control can also ask for a ten-minute try, so
a phone can join once and remember the password.

It listens to nothing but its own hub topic. The Wi-Fi never comes on without its firewall loaded, and is the only
thing the Pi's radio is ever switched on for.
"""
import json
import os
import subprocess
import sys
import threading
import time
import urllib.request

WIFI = "backup-lights"                      # the access point's NetworkManager profile
RULES = "/etc/backup-lights/firewall.nft"
SERVICES = ("backup-wifi-dns.socket", "backup-wifi-dns.service", "backup-lights.socket", "backup-lights.service")
STATE, SET = "backup-wifi/state", "backup-wifi/set"
EVERY = 15              # seconds between checks
DOWN_FOR = 120          # seconds it has to be gone before the Wi-Fi comes on
BACK_FOR = 300          # seconds it has to be back before the Wi-Fi goes off
UNUSED_FOR = 120        # and seconds since the page was last tapped
BACK_AT_MOST = 1800     # seconds after which it goes off all the same: nobody can keep it on
TRY_FOR = 600           # seconds a try lasts


class Decision:
    """Whether the Wi-Fi should be on, from what each check found. Knows nothing of the network."""

    def __init__(self):
        self.gone_since = None
        self.back_since = None
        self.outage = False
        self.try_until = 0       # on the clock that never jumps
        self.try_ends = None     # the same moment as people read it

    def checked(self, usable, now, tapped=0):
        if usable:
            self.gone_since = None
            if self.back_since is None:
                self.back_since = now
            back = now - self.back_since
            if self.outage and back >= BACK_FOR and (now - tapped >= UNUSED_FOR or back >= BACK_AT_MOST):
                self.outage = False
        else:
            self.back_since = None
            if self.gone_since is None:
                self.gone_since = now
            if now - self.gone_since >= DOWN_FOR:
                self.outage = True

    def ask_try(self, on, now, clock):
        self.try_until = now + TRY_FOR if on else 0
        self.try_ends = int(clock) + TRY_FOR if on else None

    def why(self, now):
        return "outage" if self.outage else "try" if now < self.try_until else None


def run(*cmd, timeout=40):
    try:
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
        return r.returncode == 0, r.stdout
    except (subprocess.TimeoutExpired, OSError):
        return False, ""


def log(*said):
    print(*said, flush=True)


# Whether Home Control can be used from home

def answers(url):
    try:
        ask = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0 (home check)"})
        with urllib.request.urlopen(ask, timeout=8) as r:
            return r.status == 200 and r.read(200).lstrip().startswith(b'{"version"')
    except (OSError, ValueError):
        return False


def tunnel(address):
    return run("ping", "-c", "2", "-i", "0.5", "-W", "3", address, timeout=10)[0]


# The Wi-Fi

class Wifi:
    def __init__(self, interface):
        self.interface = interface

    def is_on(self):
        ok, out = run("nmcli", "-g", "GENERAL.STATE", "connection", "show", WIFI)
        return ok and out.strip() == "activated"

    def guarded(self):
        """The firewall is loaded: from this Wi-Fi only the page can be reached, and nothing goes through."""
        for _ in range(2):
            ok, out = run("nft", "list", "table", "inet", "backup_wifi")
            if ok and out.count("hook ") == 4 and f'"{self.interface}"' in out:
                return True
            # Put back here, not by restarting its unit: that would restart this watcher too, and it would forget the outage.
            run("nft", "-f", RULES)
        return False

    def on(self):
        """Brings up whatever isn't: also run while the Wi-Fi is on, so a part that fell over comes back."""
        if not self.guarded():
            log("not switching the Wi-Fi on: its firewall is not loaded")
            self.off()
            return False
        if not self.is_on():
            self.only_ours()
            run("nmcli", "radio", "wifi", "on")
            for _ in range(10):
                ok, out = run("nmcli", "-g", "GENERAL.STATE", "device", "show", self.interface)
                if ok and not out.startswith(("10 ", "20 ")):      # not yet managed, or not yet available
                    break
                time.sleep(1)
            ok, _ = run("nmcli", "--wait", "30", "connection", "up", WIFI)
            if not ok:
                log("the Wi-Fi did not come on")
                return False
        for s in SERVICES:
            if not run("systemctl", "is-active", "--quiet", s)[0]:
                run("systemctl", "restart", s)
        return True

    def only_ours(self):
        """No other saved Wi-Fi may be joined by itself: the Pi is on the router by cable, in a group kept apart."""
        ok, out = run("nmcli", "-t", "-f", "UUID,TYPE,AUTOCONNECT", "connection", "show")
        for line in out.splitlines() if ok else []:
            uuid, kind, auto = line.split(":")[:3]
            if kind == "802-11-wireless" and auto == "yes":
                run("nmcli", "connection", "modify", "uuid", uuid, "connection.autoconnect", "no")

    def off(self):
        run("systemctl", "stop", *reversed(SERVICES))
        run("nmcli", "connection", "down", WIFI)
        run("nmcli", "radio", "wifi", "off")


def read_number(path):
    try:
        with open(path, encoding="utf-8") as f:
            return int(f.read().strip() or 0)
    except (OSError, ValueError):
        return 0


def keep_number(path, n):
    try:
        with open(path, "w", encoding="utf-8") as f:
            f.write(str(n))
    except OSError:
        pass          # a full or worn-out card must not take the Wi-Fi down


def connect(asked):
    import paho.mqtt.client as mqtt
    with open(os.path.join(os.environ["CREDENTIALS_DIRECTORY"], "hub"), encoding="utf-8") as f:
        user, password = f.read().strip().split(":", 1)
    hub = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id="backup-wifi")
    hub.username_pw_set(user, password)

    def on_connect(client, userdata, flags, reason, properties):
        if reason.is_failure:
            log("the hub refused this login:", reason)
            return
        client.subscribe(SET, 0)
        asked(None)

    def on_message(client, userdata, m):
        # Only ever these two words, and never one the hub kept from before.
        if not m.retain and m.payload in (b"try", b"stop"):
            asked(m.payload == b"try")

    hub.on_connect = on_connect
    hub.on_message = on_message
    hub.reconnect_delay_set(1, 30)
    hub.connect_async(os.environ.get("HUB_HOST", "127.0.0.1"), int(os.environ.get("HUB_PORT", "1883")), keepalive=30)
    hub.loop_start()
    return hub


def main():
    wifi = Wifi(os.environ.get("PAGE_INTERFACE", "wlan0"))
    if sys.argv[1:] == ["--off"]:
        wifi.off()
        return
    site, far_end = os.environ["CHECK_SITE"], os.environ["CHECK_TUNNEL"]
    tapped_file, joined_file = "/run/backup-lights/tapped", "/run/backup-wifi-dns/joined"
    kept_file = os.path.join(os.environ.get("STATE_DIRECTORY", "/var/lib/backup-wifi"), "joined")
    decision, wake, lock = Decision(), threading.Event(), threading.Lock()
    last_joined = read_number(kept_file)
    told = None

    def asked(on):
        nonlocal told
        with lock:
            if on is None:
                told = None         # a new connection to the hub: say again how it is
            else:
                decision.ask_try(on, time.monotonic(), time.time())
        wake.set()

    hub = connect(asked)
    wifi.off()
    is_on, next_check = False, 0.0

    def guard():
        """Looks every second whether the firewall is still there, and cuts the Wi-Fi off if it can't be put back."""
        while True:
            time.sleep(1)
            if is_on and not wifi.guarded():
                run("nmcli", "radio", "wifi", "off")
                wake.set()

    threading.Thread(target=guard, daemon=True).start()
    while True:
        now = time.monotonic()
        if now >= next_check:
            usable = tunnel(far_end) and answers(site)
            now = time.monotonic()
            next_check = now + EVERY
            tapped = now - (time.time() - read_number(tapped_file))
            with lock:
                decision.checked(usable, now, tapped)
        with lock:
            why = decision.why(now)
            until = decision.try_ends if why == "try" else None
        if why:
            if not is_on:
                log("switching the Wi-Fi on:", why)
            is_on = wifi.on()
        elif is_on or wifi.is_on():
            log("switching the Wi-Fi off")
            wifi.off()
            is_on = False
        seen = read_number(joined_file) if is_on else 0
        if seen > last_joined:
            last_joined = seen
            keep_number(kept_file, seen)
        say = {"on": is_on, "why": why, "until": until, "joined": last_joined or None}
        with lock:
            news, told = say != told, say
        if news:
            hub.publish(STATE, json.dumps(say), qos=1, retain=True)
        wake.wait(max(0.5, min(5, next_check - time.monotonic())))
        wake.clear()


if __name__ == "__main__":
    main()
