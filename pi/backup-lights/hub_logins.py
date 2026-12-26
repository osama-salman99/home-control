#!/usr/bin/env python3
"""Makes the message hub's two logins for the backup lights, and the list of what each may do. Run on the Pi as root:

    sudo python3 hub_logins.py <the hub's config folder> <the hub's container>

The page's login may read and set the rooms and bulbs there are now, each by its name, and nothing else on the hub.
Run it again after adding, renaming or removing a bulb or a room; the logins stay as they are.
"""
import json
import os
import re
import secrets
import shutil
import subprocess
import sys
import time

ETC = "/etc/backup-lights"
BEGIN, END = "# backup lights: begin (written by hub_logins.py)", "# backup lights: end"
NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9 _-]{0,40}")


def rules(names, server_login):
    lines = [BEGIN,
             "# backup-wifi: the watcher that switches the Pi's own Wi-Fi - say how it is, be asked for a try.",
             "user backup-wifi", "topic write backup-wifi/state", "topic read backup-wifi/set", "",
             "# backup-lights: the lights page on that Wi-Fi - these rooms and bulbs, and no other device or setting.",
             "user backup-lights", "topic read zigbee2mqtt/bridge/state", "topic read zigbee2mqtt/bridge/groups",
             "topic read zigbee2mqtt/bridge/devices"]
    for n in names:
        lines += [f"topic read zigbee2mqtt/{n}", f"topic read zigbee2mqtt/{n}/availability",
                  f"topic write zigbee2mqtt/{n}/set", f"topic write zigbee2mqtt/{n}/get"]
    lines += ["", "# and Home Control: see how the backup Wi-Fi is, ask for a try.",
              f"user {server_login}", "topic read backup-wifi/state", "topic write backup-wifi/set", END]
    return "\n".join(lines) + "\n"


def placed(acl, block):
    """The access list with this block in place of the one from before."""
    if BEGIN in acl:
        head, rest = acl.split(BEGIN, 1)
        return head + block + rest.split(END + "\n", 1)[1]
    return acl.rstrip("\n") + "\n\n" + block


def names_of(groups, devices):
    """The rooms with their bulbs. A name that could be read as something else in the list is refused."""
    by_address = {d["ieee_address"]: d["friendly_name"] for d in devices}
    names = set()
    for g in groups:
        bulbs = [by_address[m["ieee_address"]] for m in g.get("members", []) if m["ieee_address"] in by_address]
        if bulbs:
            names.update([g["friendly_name"], *bulbs])
    bad = [n for n in names if not NAME.fullmatch(n) or n == "bridge"]
    if bad:
        raise SystemExit(f"not a name for the list: {bad}")
    return sorted(names)


def write(path, text):
    """In place, so a file a container holds open stays the same file; with the old one kept beside it."""
    if os.path.exists(path):
        with open(path, "r+", encoding="utf-8") as f:
            f.write(text)
            f.truncate()
        return
    with open(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w", encoding="utf-8") as f:
        f.write(text)


def main():
    config, container = sys.argv[1:3]
    owner = os.environ.get("SUDO_USER", "root")
    os.makedirs(ETC, mode=0o755, exist_ok=True)

    def kept(topic):
        script = os.path.expanduser(f"~{owner}/hub.sh")
        out = subprocess.run(["sudo", "-u", owner, script, "sub", "-t", topic, "-C", "1", "-W", "5"],
                             capture_output=True, text=True, check=True).stdout
        return json.loads(out)

    names = names_of(kept("zigbee2mqtt/bridge/groups"), kept("zigbee2mqtt/bridge/devices"))
    acl_path, passwd_path = os.path.join(config, "acl"), os.path.join(config, "passwd")
    with open(acl_path, encoding="utf-8") as f:
        acl = f.read()
    with open(passwd_path, encoding="utf-8") as f:
        passwd = f.read()
    stamp = time.strftime("%Y%m%d-%H%M%S")
    new_acl = placed(acl, rules(names, "vps"))

    added = ""
    for login, path in (("backup-wifi", "hub-wifi"), ("backup-lights", "hub-lights")):
        path = os.path.join(ETC, path)
        if os.path.exists(path) and re.search(rf"^{login}:", passwd, re.M):
            continue
        secret = f"{login}:{secrets.token_urlsafe(24)}\n"
        if os.path.exists(path):
            os.unlink(path)
        write(path, secret)
        passwd = re.sub(rf"^{login}:.*\n", "", passwd, flags=re.M)
        # Turned into a hash inside the hub's container, given on stdin: never on a command line.
        added += subprocess.run(
            ["docker", "exec", "-i", container, "sh", "-c",
             'd=$(mktemp -d) && trap "rm -rf $d" EXIT && umask 077 && cat > $d/p && mosquitto_passwd -U $d/p >/dev/null && cat $d/p'],
            input=secret, capture_output=True, text=True, check=True).stdout
        if secret.strip() in added or not re.search(rf"^{login}:\$\d\$", added, re.M):
            raise SystemExit("the hub did not hash the new login; nothing was changed")
    if new_acl == acl and not added:
        print("nothing to change")
        return
    for path in (acl_path, passwd_path):
        shutil.copy2(path, f"{path}.bak-{stamp}")
    write(acl_path, new_acl)
    if added:
        write(passwd_path, passwd.rstrip("\n") + "\n" + added)
    # Read again without a restart: everyone connected stays connected.
    subprocess.run(["docker", "kill", "--signal=HUP", container], check=True, capture_output=True)
    print(f"the hub knows the backup lights: {len(names)} rooms and bulbs")


if __name__ == "__main__":
    main()
