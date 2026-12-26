#!/bin/bash
# Puts the backup lights on the Pi, or updates them. Run there as root, from this folder:
#   sudo CHECK_SITE=https://<home control>/version CHECK_TUNNEL=<the server's address in the tunnel> ./install.sh
# The two are only needed the first time. Run hub_logins.py first: it makes the two logins the message hub knows.
# Nothing here prints the Wi-Fi's password; it is in /etc/backup-lights/wifi-password, for root only.
set -euo pipefail
umask 077
here=$(cd "$(dirname "$0")" && pwd)
etc=/etc/backup-lights
IF=wlan0 IP=10.78.0.1 NET=10.78.0.0/24 NAME="Home Lights"
[ "$(id -u)" = 0 ] || { echo "run it as root"; exit 1; }
[ -s $etc/hub-wifi ] && [ -s $etc/hub-lights ] || { echo "run hub_logins.py first"; exit 1; }

# What is checked stays as it was unless given anew.
kept() { sed -n "s/^$1=//p" $etc/settings 2>/dev/null || true; }
CHECK_SITE=${CHECK_SITE:-$(kept CHECK_SITE)} CHECK_TUNNEL=${CHECK_TUNNEL:-$(kept CHECK_TUNNEL)}
: "${CHECK_SITE:?}" "${CHECK_TUNNEL:?}"
cat > $etc/settings <<END
PAGE_INTERFACE=$IF
PAGE_ADDRESS=$IP
DHCP_FROM=10.78.0.20
DHCP_TO=10.78.0.219
DHCP_MASK=255.255.255.0
CHECK_SITE=$CHECK_SITE
CHECK_TUNNEL=$CHECK_TUNNEL
END

# 20 letters and digits that can't be mistaken for one another: 99 bits, far past guessing from a recorded sign-in.
[ -s $etc/wifi-password ] || python3 - > $etc/wifi-password <<'END'
import secrets
s = "".join(secrets.choice("abcdefghjkmnpqrstuvwxyz23456789") for _ in range(20))
print("-".join(s[i:i + 5] for i in range(0, 20, 5)), end="")
END

fill() { sed -e "s#@IF@#$IF#g" -e "s#@IP@#$IP#g" -e "s#@NET@#$NET#g" "$1"; }
install -d -m 755 /opt/backup-lights
install -m 644 "$here"/backup_lights.py "$here"/backup_names.py "$here"/backup_wifi.py "$here"/page.html "$here"/font.woff2 /opt/backup-lights/
fill "$here/firewall.nft" > $etc/firewall.nft
nft -c -f $etc/firewall.nft
for u in backup-wifi-firewall.service backup-wifi-dns.socket backup-wifi-dns.service backup-lights.socket backup-lights.service backup-wifi.service; do
  fill "$here/$u" > /etc/systemd/system/$u
  chmod 644 /etc/systemd/system/$u
done

# The Wi-Fi itself. 5 GHz, out of the way of the bulbs' own radio and of Bluetooth; phones on it can't see each other.
profile=/etc/NetworkManager/system-connections/backup-lights.nmconnection
cat > $profile <<END
[connection]
id=backup-lights
uuid=5d0c7c0e-6c1b-4c52-9a5e-2f7b0b1a7e01
type=wifi
interface-name=$IF
autoconnect=false

[wifi]
mode=ap
ssid=$NAME
band=a
channel=36
ap-isolation=1
powersave=2

[wifi-security]
key-mgmt=wpa-psk
proto=rsn;
pairwise=ccmp;
group=ccmp;
pmf=2
wps-method=1
psk=$(cat $etc/wifi-password)

[ipv4]
method=manual
address1=$IP/24
never-default=true

[ipv6]
method=disabled
END
chmod 600 $profile

systemctl daemon-reload
systemctl enable -q backup-wifi-firewall.service backup-wifi.service
systemctl restart backup-wifi-firewall.service
nmcli connection load $profile
# No other saved Wi-Fi is joined by itself once the radio is on (backup_wifi.py keeps it so).
nmcli -t -f UUID,TYPE,AUTOCONNECT connection show | while IFS=: read -r uuid kind auto; do
  if [ "$kind" = 802-11-wireless ] && [ "$auto" = yes ]; then nmcli connection modify uuid "$uuid" connection.autoconnect no; fi
done
systemctl restart backup-wifi.service
echo "installed; the Wi-Fi is called $NAME"
