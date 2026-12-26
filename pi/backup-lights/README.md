# Lights without internet

A small lights page on the Raspberry Pi at home, behind a Wi-Fi of the Pi's own. The Wi-Fi is off. It comes on by itself
after two minutes in which Home Control could not be reached from home, and goes off again once it has been back for
five. Join it and the page opens: every room and the whole home, on or off, Energize or Relax. Nothing else is behind it:
no internet, no home network, no other part of the Pi.

| File | What it does |
|---|---|
| `backup_wifi.py` | Watches whether Home Control can be reached and switches the Wi-Fi and the page on and off. |
| `backup_lights.py`, `page.html` | The page and its small server. It talks to the message hub only, with a login that may set the lights and nothing else. |
| `backup_names.py` | Gives a phone its address and leads every name to the page: two tiny servers in place of a full one, without any right on the machine. |
| `firewall.nft` | What the Wi-Fi may reach: an address, the name service and the page. Everything else is refused, both ways. |
| `*.service`, `*.socket` | The system units; the page runs without rights, files or a network of its own. |
| `hub_logins.py` | Makes the two logins on the message hub, limited to the topics they need. |
| `install.sh` | Puts it all in place, or updates it. |
| `test_backup.py`, `rehearsal.py` | The tests: the first anywhere, the second on the Pi with a pretend phone and a hub of its own. |

## Setting it up

On the Pi, with NetworkManager, nftables and python3-paho-mqtt there, from this folder:

```bash
sudo python3 hub_logins.py <the hub's config folder> <the hub's container>
sudo CHECK_SITE=https://<home control>/version CHECK_TUNNEL=<the server's address in the tunnel> ./install.sh
```

Then give Home Control the name and the password (`/etc/backup-lights/wifi-password`) as `HOME_BACKUP_WIFI_NAME` and
`HOME_BACKUP_WIFI_PASSWORD`. In the app, the whole home's sheet has "Try it": the Wi-Fi comes on for ten minutes, so a
phone can join once and remember it.

Run `hub_logins.py` again after a bulb or a room is added, removed or renamed: the page's login names each of them.
