#!/usr/bin/env python3
"""Rehearses the backup Wi-Fi on the Pi without the radio and without touching a real light. Run there as root:

    sudo python3 rehearsal.py <the hub's image> [<the server's address in the tunnel>]

A cable between two network spaces stands in for the Wi-Fi: the Pi's end carries the real firewall, name service and
page (the same unit files, under other names and addresses), the other end is a phone. The page talks to a hub of its
own with made-up lights. Everything made here is taken away again at the end, also after a failure.
"""
import json
import os
import re
import shutil
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import hub_logins  # noqa: E402

IF, IP, NET, SPACE = "blt0", "10.79.0.1", "10.79.0.0/24", "bltphone"
HUB, PORT, TMP = "blt-hub", "18830", "/run/bltest-rehearsal"
UNITS = ("backup-wifi-firewall.service", "backup-wifi-dns.socket", "backup-wifi-dns.service", "backup-lights.socket", "backup-lights.service")
failed = []


def run(*cmd, ok=True, **kw):
    return subprocess.run(cmd, capture_output=True, text=True, check=ok, timeout=kw.pop("timeout", 60), **kw)


def phone(*cmd, **kw):
    return run("ip", "netns", "exec", SPACE, *cmd, ok=False, **kw)


def check(what, good, more=""):
    print(("ok    " if good else "FAIL  ") + what + ("" if good else f"   {more}"), flush=True)
    if not good:
        failed.append(what)


def test_name(unit):
    return unit.replace("backup-", "bltest-")


def fill(text):
    for a, b in (("@IF@", IF), ("@IP@", IP), ("@NET@", NET), ("backup_wifi", "backup_rehearsal"), ("/etc/backup-lights", TMP),
                 ("backup-wifi-", "bltest-wifi-"), ("backup-lights.s", "bltest-lights.s"),
                 ("/run/backup", "/run/bltest"), ("RuntimeDirectory=backup", "RuntimeDirectory=bltest"),
                 ("/opt/backup-lights", "/opt/bltest-lights")):
        text = text.replace(a, b)
    return text


def clean():
    for u in reversed(UNITS):
        run("systemctl", "stop", test_name(u), ok=False)
    for u in UNITS:
        if os.path.exists("/run/systemd/system/" + test_name(u)):
            os.unlink("/run/systemd/system/" + test_name(u))
    run("systemctl", "daemon-reload", ok=False)
    run("nft", "delete", "table", "inet", "backup_rehearsal", ok=False)
    for i in range(4):
        run("nft", "delete", "table", "inet", f"forged{i}", ok=False)
    # The one opening made in the installed firewall (below).
    for line in run("nft", "-a", "list", "table", "inet", "backup_wifi", ok=False).stdout.splitlines():
        if IF in line and "# handle " in line:
            run("nft", "delete", "rule", "inet", "backup_wifi", "early", "handle", line.rsplit(" ", 1)[1], ok=False)
    run("ip", "link", "del", IF, ok=False)
    run("ip", "netns", "del", SPACE, ok=False)
    run("docker", "rm", "-f", HUB, ok=False)
    shutil.rmtree("/run/bltest-rehearsal", ignore_errors=True)
    shutil.rmtree("/opt/bltest-lights", ignore_errors=True)


def hub(tool, *args, login="home", **kw):
    """The rehearsal hub, seen from inside its container. Its passwords live for a minute and guard nothing."""
    return run("docker", "exec", HUB, "mosquitto_" + tool, "-u", login, "-P", login + "-pw", *args, ok=False, **kw)


def main():
    image = sys.argv[1]
    clean()
    os.makedirs(TMP + "/hub")
    os.chmod(TMP, 0o755)
    shutil.copytree(HERE, "/opt/bltest-lights", ignore=shutil.ignore_patterns("test_*", "__pycache__", "*.sh"))
    for root, dirs, files in os.walk("/opt/bltest-lights"):
        os.chmod(root, 0o755)
        for f in files:
            os.chmod(os.path.join(root, f), 0o644)

    # The hub, with the same rules as the real one and lights that exist nowhere.
    groups = [{"friendly_name": "Test room", "members": [{"ieee_address": "0x1"}, {"ieee_address": "0x2"}]}]
    devices = [{"ieee_address": "0x1", "type": "Router", "friendly_name": "Test room 1"},
               {"ieee_address": "0x2", "type": "Router", "friendly_name": "Test room 2"}]
    write = lambda name, text: open(os.path.join(TMP, name), "w", encoding="utf-8").write(text)   # noqa: E731
    write("hub/mosquitto.conf", "listener 1883\nallow_anonymous false\npassword_file /tmp/passwd\nacl_file /tmp/acl\n")
    write("hub/acl", hub_logins.placed("user home\ntopic readwrite #\n", hub_logins.rules(hub_logins.names_of(groups, devices), "server")))
    write("hub/passwd", "".join(f"{u}:{u}-pw\n" for u in ("home", "server", "backup-lights", "backup-wifi")))
    run("docker", "run", "-d", "--name", HUB, "-p", f"127.0.0.1:{PORT}:1883", "-v", f"{TMP}/hub:/given:ro", "--entrypoint", "sh", image,
        "-c", "cp /given/acl /given/passwd /tmp/ && mosquitto_passwd -U /tmp/passwd && chown mosquitto /tmp/acl /tmp/passwd && chmod 600 /tmp/acl /tmp/passwd && exec mosquitto -c /given/mosquitto.conf")
    time.sleep(2)
    for topic, said in (("bridge/state", {"state": "online"}), ("bridge/groups", groups), ("bridge/devices", devices)):
        hub("pub", "-r", "-t", "zigbee2mqtt/" + topic, "-m", json.dumps(said))

    # The cable, the phone at its far end.
    run("ip", "netns", "add", SPACE)
    run("ip", "link", "add", IF, "type", "veth", "peer", "name", "wifi0", "netns", SPACE)
    run("ip", "addr", "add", IP + "/24", "dev", IF)
    run("ip", "link", "set", IF, "up")
    phone("ip", "link", "set", "lo", "up")
    phone("ip", "link", "set", "wifi0", "up")

    # Where the real thing is installed, its firewall lets addresses be handed out on the real Wi-Fi only.
    run("nft", "insert", "rule", "inet", "backup_wifi", "early", "iifname", IF, "udp", "dport", "67", "accept", ok=False)

    write("settings", f"PAGE_INTERFACE={IF}\nPAGE_ADDRESS={IP}\nDHCP_FROM=10.79.0.20\nDHCP_TO=10.79.0.219\nDHCP_MASK=255.255.255.0\nHUB_PORT={PORT}\n")
    write("hub-lights", "backup-lights:backup-lights-pw\n")
    os.chmod(TMP + "/hub-lights", 0o600)
    with open(HERE + "/firewall.nft", encoding="utf-8") as f:
        write("firewall.nft", fill(f.read()))
    for u in UNITS:
        with open(os.path.join(HERE, u), encoding="utf-8") as f, open("/run/systemd/system/" + test_name(u), "w", encoding="utf-8") as out:
            out.write(fill(f.read()))
    run("systemctl", "daemon-reload")
    for u in UNITS:
        r = run("systemctl", "start", test_name(u), ok=False)
        check(f"{u} starts", r.returncode == 0, r.stderr.strip()[-300:])
    time.sleep(3)
    for u in UNITS[1:]:
        s = run("systemctl", "is-active", test_name(u), ok=False).stdout.strip()
        check(f"{u} is running", s in ("active",), s + " " + run("journalctl", "-u", test_name(u), "-n", "6", "--no-pager", "-o", "cat", ok=False).stdout[-500:])

    # A phone joins.
    with open("/opt/bltest-lights/lease.sh", "w", encoding="utf-8") as f:
        f.write('#!/bin/sh\n[ "$1" = bound ] && ip addr add "$ip/24" dev "$interface" && ip route add default via "$router" && echo "$ip $router $dns"\nexit 0\n')
    os.chmod("/opt/bltest-lights/lease.sh", 0o755)
    r = phone("busybox", "udhcpc", "-i", "wifi0", "-n", "-q", "-t", "4", "-T", "2", "-s", "/opt/bltest-lights/lease.sh")
    check("the phone gets an address", re.search(rf"10\.79\.0\.(2|3)\d {IP} {IP}", r.stdout) is not None, r.stdout + r.stderr)
    r = phone("busybox", "nslookup", "captive.apple.com", IP)
    check("every name leads to the page", f"Address: {IP}" in r.stdout and r.stdout.count("Address") <= 3, r.stdout + r.stderr)

    def web(*args):
        return phone("curl", "-s", "-m", "6", "-g", *args).stdout

    r = web("-o", "/dev/null", "-w", "%{http_code} %{redirect_url}", "--resolve", f"captive.apple.com:80:{IP}", "http://captive.apple.com/hotspot-detect.html")
    check("the phone's internet check opens the page", r == f"302 http://{IP}/", r)
    check("the page", "<title>Home Lights</title>" in web(f"http://{IP}/"))
    state = json.loads(web(f"http://{IP}/state") or "{}")
    check("the page knows the rooms", state.get("ready") and [r["name"] for r in state["rooms"]] == ["Whole home", "Test room"], state)

    # A tap reaches the hub, and only the lights.
    listen = subprocess.Popen(["docker", "exec", HUB, "mosquitto_sub", "-u", "home", "-P", "home-pw", "-v", "-t", "zigbee2mqtt/+/set", "-W", "4"],
                              stdout=subprocess.PIPE, text=True)
    time.sleep(1)
    web("-X", "POST", "-H", "X-Backup-Lights: 1", "-d", '{"room":"Test room","action":"relax"}', f"http://{IP}/do")
    got = listen.communicate(timeout=20)[0]
    check("a tap reaches the lights", got.startswith('zigbee2mqtt/Test room/set {"state": "ON", "brightness": 144, "color_temp": 447'), got)
    r = web("-o", "/dev/null", "-w", "%{http_code}", "-X", "POST", "-d", '{"room":"Test room","action":"off"}', f"http://{IP}/do")
    check("a tap from another web page is refused", r == "403", r)
    listen = subprocess.Popen(["docker", "exec", HUB, "mosquitto_sub", "-u", "home", "-P", "home-pw", "-v", "-t", "#", "-R", "-W", "5"],
                              stdout=subprocess.PIPE, text=True)
    time.sleep(1)
    for login, topic in (("backup-lights", "zigbee2mqtt/bridge/request/permit_join"), ("backup-lights", "zigbee2mqtt/Other/set"),
                         ("backup-lights", "backup-wifi/set"), ("backup-wifi", "zigbee2mqtt/Test room/set"),
                         ("backup-wifi", "backup-wifi/set"), ("server", "backup-wifi/state")):
        hub("pub", "-t", topic, "-m", "no", login=login)
    hub("pub", "-t", "backup-wifi/set", "-m", "yes", login="server")
    hub("pub", "-t", "backup-wifi/state", "-m", "yes", login="backup-wifi")
    got = listen.communicate(timeout=20)[0].split("\n")
    check("the hub's logins may do their own part only", sorted(g for g in got if g.endswith((" yes", " no"))) == ["backup-wifi/set yes", "backup-wifi/state yes"], got)

    # Nothing else can be reached from there.
    eth = json.loads(run("ip", "-j", "-4", "route", "get", "1.1.1.1").stdout)[0]
    others = [a["local"] for i in json.loads(run("ip", "-j", "-4", "addr").stdout) for a in i["addr_info"] if a["local"] not in (IP, "127.0.0.1")]
    probe = ("import socket,sys\nfor a in sys.argv[1:]:\n h,p=a.rsplit(':',1)\n s=socket.socket(socket.AF_INET6 if ':' in h else socket.AF_INET)\n s.settimeout(1.2)\n"
             " try:\n  s.connect((h,int(p)))\n  print(a,'OPEN')\n except Exception as e: print(a,type(e).__name__)\n")
    ports = ("22", "53", "80", "443", "1883", "8080", PORT)
    own = phone("python3", "-c", probe, *(f"{IP}:{p}" for p in ports)).stdout
    check("on the page's address only the page answers", sorted(re.findall(r":(\d+) OPEN", own)) == ["80"], own)
    check("its secure address says no at once", f"{IP}:443 ConnectionRefusedError" in own, own)
    far = phone("python3", "-c", probe, *(f"{a}:{p}" for a in [*others, eth["gateway"], "1.1.1.1", *sys.argv[2:3]] for p in ports), timeout=300).stdout
    check(f"nothing at the Pi's {len(others)} other addresses, the router, the tunnel or the internet", far and "OPEN" not in far, far)
    link = [a["local"] for i in json.loads(run("ip", "-j", "-6", "addr", "show", "dev", IF).stdout) if i for a in i.get("addr_info", [])]
    six = phone("python3", "-c", probe, *(f"{a}%wifi0:{p}" for a in link for p in ports), timeout=60).stdout
    check("nothing over IPv6", "OPEN" not in six and (not link or six), six)
    # A made-up sender: the Pi must not answer it into the network that address belongs to.
    seen = {}
    for who in (eth["gateway"], others[0], IP, "10.79.0.77"):
        name = f"forged{len(seen)}"
        phone("ip", "addr", "add", who + "/32", "dev", "wifi0")
        run("nft", "add", "table", "inet", name)
        run("nft", "add", "chain", "inet", name, "out", "{ type filter hook postrouting priority 300; }")
        run("nft", "add", "rule", "inet", name, "out", "ip", "saddr", IP, "ip", "daddr", who, "counter")
        phone("ping", "-c", "2", "-i", "0.3", "-W", "1", "-I", who, IP)
        phone("busybox", "timeout", "2", "python3", "-c", "import socket,sys\ns=socket.socket(socket.AF_INET,socket.SOCK_DGRAM)\ns.bind((sys.argv[1],0))\n"
              "s.sendto(b'\\0\\1\\1\\0\\0\\1\\0\\0\\0\\0\\0\\0\\1a\\0\\0\\1\\0\\1',(sys.argv[2],53))", who, IP)
        time.sleep(0.5)
        seen[who] = int(re.search(r"packets (\d+)", run("nft", "list", "table", "inet", name).stdout).group(1))
        run("nft", "delete", "table", "inet", name)
        phone("ip", "addr", "del", who + "/32", "dev", "wifi0")
    check("a made-up sender is never answered, a real one is", list(seen.values())[:3] == [0, 0, 0] and seen["10.79.0.77"] > 0, seen)
    check("the router can't be pinged from there", phone("ping", "-c", "1", "-W", "1", eth["gateway"]).returncode != 0)
    r = run("nft", "list", "table", "inet", "backup_rehearsal").stdout
    check("the watcher would see the firewall", r.count("hook ") == 4 and f'"{IF}"' in r)

    # The same knocking without the firewall finds open doors: so the silence above was the firewall's doing.
    run("nft", "delete", "table", "inet", "backup_rehearsal")
    bare = phone("python3", "-c", probe, *(f"{a}:{p}" for a in (IP, others[0]) for p in ports), timeout=60).stdout
    check("without the firewall the knocking does find the hub and ssh", all(f":{p} OPEN" in bare for p in ("22", "1883", "8080")), bare)
    run("systemctl", "restart", test_name(UNITS[0]))
    for u in UNITS[1:]:
        run("systemctl", "start", test_name(u))
    time.sleep(1)

    # And the page can't be reached from the Pi's other networks.
    r = run("docker", "exec", HUB, "wget", "-q", "-T", "2", "-O", "-", f"http://{IP}/", ok=False)
    check("the page doesn't answer another network", r.returncode != 0, r.stdout[:80])

    check("nothing broke on the way", not re.search(r"Traceback|Error", run("journalctl", "-u", "bltest-*", "--since", "-3min", "--no-pager", "-o", "cat", ok=False).stdout))
    for u in ("backup-lights.service", "backup-wifi-dns.service"):
        r = run("systemd-analyze", "security", "--no-pager", test_name(u), ok=False).stdout.strip().splitlines()
        print("      " + (r[-1].strip() if r else "").replace("→", "").strip())


if __name__ == "__main__":
    try:
        main()
    finally:
        clean()
    print(f"{len(failed)} failed" if failed else "all good")
    sys.exit(bool(failed))
