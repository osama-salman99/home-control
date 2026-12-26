#!/usr/bin/env python3
"""Gives a phone on the backup Wi-Fi an address, and leads every name to the lights page.

The two smallest servers that do the job, instead of a full one: nothing here can look up a real name, pass a question on,
or change the machine. It is handed its two sockets, holds no right of any kind, and only ever answers what a phone on that
Wi-Fi asked: one address of a fixed range for ten minutes, and the page's address for any name.
"""
import os
import select
import socket
import struct
import sys
import time

LEASE = 600             # seconds an address is given for; a phone that stays asks again halfway
HOLD = 30               # seconds an offered address is kept for the phone it was offered to
MAGIC = b"\x63\x82\x53\x63"
DISCOVER, OFFER, REQUEST, DECLINE, ACK, NAK, RELEASE = 1, 2, 3, 4, 5, 6, 7


def number(address):
    return struct.unpack("!I", socket.inet_aton(address))[0]


def dotted(n):
    return socket.inet_ntoa(struct.pack("!I", n))


class Addresses:
    """Which phone has which address. Knows nothing of the network."""

    def __init__(self, first, last, now=time.monotonic):
        self.first, self.last, self.now = number(first), number(last), now
        self.given = {}          # address -> (phone, until)
        self.of = {}             # phone -> address

    def _free(self, a):
        return self.first <= a <= self.last and (a not in self.given or self.given[a][1] <= self.now())

    def _keep(self, phone, a, seconds):
        old = self.given.pop(a, None)
        if old and self.of.get(old[0]) == a:
            del self.of[old[0]]
        self.forget(phone)
        self.given[a], self.of[phone] = (phone, self.now() + seconds), a
        return a

    def forget(self, phone):
        a = self.of.pop(phone, None)
        if a is not None:
            self.given.pop(a, None)

    def offer(self, phone, wish=0):
        """An address for a phone: the one it has, else the one it asks for, else a free one, else the one longest unused."""
        a = self.of.get(phone)
        if a is not None:
            return self._keep(phone, a, max(HOLD, self.given[a][1] - self.now()))
        if not self._free(wish):
            wish = next((n for n in range(self.first, self.last + 1) if self._free(n)), None)
            if wish is None:
                wish = min(self.given, key=lambda n: self.given[n][1])
        return self._keep(phone, wish, HOLD)

    def take(self, phone, a):
        """Whether the phone may have this address; from then on it is its own."""
        if self.of.get(phone) != a and not self._free(a):
            return False
        self._keep(phone, a, LEASE)
        return True


def options(data):
    """The options of an address request, by number. A broken list ends where it breaks."""
    found, i = {}, 0
    while i < len(data) and data[i] != 255:
        if data[i] == 0:
            i += 1
            continue
        if i + 1 >= len(data) or i + 2 + data[i + 1] > len(data):
            break
        found.setdefault(data[i], data[i + 2:i + 2 + data[i + 1]])
        i += 2 + data[i + 1]
    return found


def address_answer(asked, sender, addresses, page, mask, joined=lambda: None):
    """What to answer a request for an address, and where to: (bytes, address), or None for nothing."""
    # 240: the fixed part. 1, 1, 6: a question, from an ordinary network card. No relays here: that field must be empty.
    if len(asked) < 240 or asked[:3] != b"\x01\x01\x06" or asked[236:240] != MAGIC or asked[24:28] != bytes(4):
        return None
    said = options(asked[240:])
    kind = said.get(53, b"")
    phone, has = asked[28:34], asked[12:16]
    if len(kind) != 1 or phone == bytes(6):
        return None
    kind = kind[0]
    wish = said.get(50, b"")
    wish = struct.unpack("!I", wish)[0] if len(wish) == 4 else 0
    me = socket.inet_aton(page)
    if kind == DISCOVER:
        reply, yours = OFFER, addresses.offer(phone, wish)
    elif kind == REQUEST:
        if said.get(54, me) != me:
            addresses.forget(phone)          # it took another server's offer
            return None
        yours = wish or struct.unpack("!I", has)[0]
        reply = ACK if addresses.take(phone, yours) else NAK
        if reply == ACK:
            joined()
    elif kind in (RELEASE, DECLINE):
        addresses.forget(phone)
        return None
    else:
        return None
    if reply == NAK:
        yours, has = 0, bytes(4)
    out = b"\x02\x01\x06\x00" + asked[4:8] + bytes(2) + asked[10:12] + (has if reply == ACK else bytes(4))
    out += struct.pack("!I", yours) + bytes(4) + bytes(4) + asked[28:44] + bytes(192) + MAGIC
    out += bytes((53, 1, reply, 54, 4)) + me
    if reply != NAK:
        out += b"\x33\x04" + struct.pack("!I", LEASE) + b"\x01\x04" + socket.inet_aton(mask)
        out += b"\x03\x04" + me + b"\x06\x04" + me
    out = (out + b"\xff").ljust(300, b"\x00")
    # A phone that has its address already, and asks from it, is answered there; every other one hears it with the rest.
    renewing = reply == ACK and has != bytes(4) and sender == socket.inet_ntoa(has) and yours == number(sender)
    return out, sender if renewing else "255.255.255.255"


def name_answer(asked, page):
    """The answer to a question for a name: this page's address, whatever the name; nothing for other kinds of question."""
    if len(asked) < 17 or len(asked) > 512:
        return None
    ident, flags, questions = struct.unpack("!HHH", asked[:6])
    if flags & 0xF800 or questions != 1:          # an answer, or not a plain question
        return None
    i = 12
    while i < len(asked) and asked[i]:
        if asked[i] > 63:
            return None
        i += 1 + asked[i]
    if i + 5 > len(asked) or i - 12 > 254:
        return None
    question = asked[12:i + 5]
    kind, group = struct.unpack("!HH", question[-4:])
    found = kind == 1 and group == 1
    out = struct.pack("!HHHHHH", ident, 0x8480 | flags & 0x0100, 1, int(found), 0, 0) + question
    return out + b"\xc0\x0c" + struct.pack("!HHIH", 1, 1, 1, 4) + socket.inet_aton(page) if found else out


def main():
    page, mask = os.environ["PAGE_ADDRESS"], os.environ["DHCP_MASK"]
    addresses = Addresses(os.environ["DHCP_FROM"], os.environ["DHCP_TO"])
    mark = os.path.join(os.environ["RUNTIME_DIRECTORY"], "joined")

    def joined():
        try:
            with open(mark, "w", encoding="utf-8") as f:
                f.write(str(int(time.time())))
        except OSError:
            pass

    # backup-wifi-dns.socket opened them on the backup Wi-Fi's interface alone: addresses first, names second.
    giving, naming = socket.socket(fileno=3), socket.socket(fileno=4)
    print("giving addresses and leading names to the page", flush=True)
    while True:
        for s in select.select([giving, naming], [], [])[0]:
            try:
                asked, sender = s.recvfrom(1500)
                if s is giving:
                    answer = address_answer(asked, sender[0], addresses, page, mask, joined)
                    if answer and sender[1] == 68:
                        s.sendto(answer[0], (answer[1], 68))
                else:
                    answer = name_answer(asked, page)
                    if answer:
                        s.sendto(answer, sender)
            except OSError:
                pass          # the phone is gone, or the Wi-Fi is just going off


if __name__ == "__main__":
    sys.exit(main())
