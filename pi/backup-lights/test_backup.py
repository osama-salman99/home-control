#!/usr/bin/env python3
"""python3 test_backup.py - the backup lights without a Pi, a hub or a bulb."""
import http.client
import json
import os
import re
import socket
import struct
import threading
import time
import unittest

import backup_lights as bl
import backup_names as bn
import backup_wifi as bw
import hub_logins as hl

HERE = os.path.dirname(os.path.abspath(__file__))
SCENES = os.path.join(HERE, "../../src/main/java/work/osmosis/homecontrol/lights/Scenes.java")
GROUPS = [{"friendly_name": "Kitchen", "members": [{"ieee_address": "0x2"}, {"ieee_address": "0x1"}]},
          {"friendly_name": "Living room", "members": [{"ieee_address": "0x3"}]},
          {"friendly_name": "Empty", "members": []}]
DEVICES = [{"ieee_address": "0x0", "type": "Coordinator", "friendly_name": "Coordinator"},
           {"ieee_address": "0x1", "type": "Router", "friendly_name": "Kitchen 1"},
           {"ieee_address": "0x2", "type": "Router", "friendly_name": "Kitchen 2"},
           {"ieee_address": "0x3", "type": "Router", "friendly_name": "Living room 1"}]


class House:
    """Lights with a pretend hub and a clock moved by hand."""

    def __init__(self):
        self.sent, self.due, self.t = [], [], 0.0
        self.lights = bl.Lights(lambda t, m: self.sent.append((t[len(bl.BASE):], json.loads(m))), self.later)
        self.lights.connected(True)
        self.say("bridge/state", {"state": "online"})
        self.say("bridge/devices", DEVICES)
        self.say("bridge/groups", GROUPS)

    def later(self, seconds, f):
        self.due.append((self.t + seconds, f))

    def say(self, name, said):
        self.lights.heard(bl.BASE + name, json.dumps(said).encode())

    def off(self, *bulbs):
        for b in bulbs:
            self.say(b, {"state": "OFF", "brightness": 144, "color_temp": 447, "color_mode": "color_temp"})

    def lit(self, bulb, theme):
        b, c = bl.THEMES[theme]
        self.say(bulb, {"state": "ON", "brightness": b, "color_temp": c, "color_mode": "color_temp"})

    def pass_time(self, seconds):
        end = self.t + seconds
        while True:
            now = sorted((d for d in self.due if d[0] <= end), key=lambda d: d[0])
            if not now:
                break
            self.due.remove(now[0])
            self.t = now[0][0]
            now[0][1]()
        self.t = end

    def sets(self):
        out = [(n[:-4], m) for n, m in self.sent if n.endswith("/set")]
        self.sent.clear()
        return out

    def room(self, name):
        return next(r for r in self.lights.state()["rooms"] if r["id"] == name)


class LightsTest(unittest.TestCase):
    def setUp(self):
        self.h = House()
        self.h.off("Kitchen 1", "Kitchen 2", "Living room 1")
        self.h.sent.clear()

    def test_rooms_come_from_the_hub(self):
        s = self.h.lights.state()
        self.assertTrue(s["ready"])
        self.assertEqual([r["name"] for r in s["rooms"]], ["Whole home", "Kitchen", "Living room"])
        self.assertEqual(self.h.lights.rooms["Kitchen"], ["Kitchen 1", "Kitchen 2"])

    def test_each_bulb_is_asked_how_it_is_at_first(self):
        h = House()
        self.assertEqual(sorted(n for n, _ in h.sent), ["Kitchen 1/get", "Kitchen 2/get", "Living room 1/get"])

    def test_a_theme_is_one_message_to_the_room(self):
        self.assertTrue(self.h.lights.do("Kitchen", "energize"))
        self.assertEqual(self.h.sets(), [("Kitchen", {"state": "ON", "brightness": 254, "color_temp": 156, "transition": 1})])

    def test_a_bulb_that_missed_it_is_told_again_by_itself(self):
        self.h.lights.do("Kitchen", "energize")
        self.h.lit("Kitchen 1", "energize")
        self.h.sets()
        self.h.pass_time(4.1)
        self.assertEqual([n for n, _ in self.h.sets()], ["Kitchen 2"])
        self.h.lit("Kitchen 2", "energize")
        self.h.pass_time(20)
        self.assertEqual(self.h.sets(), [])

    def test_it_gives_up_after_two_rounds(self):
        self.h.lights.do("Living room", "relax")
        self.h.pass_time(60)
        self.assertEqual([n for n, _ in self.h.sets()], ["Living room", "Living room 1", "Living room 1"])

    def test_a_newer_tap_replaces_the_older_ones_checks(self):
        self.h.lights.do("Kitchen", "energize")
        self.h.pass_time(1)
        self.h.lights.do("Kitchen", "off")
        self.h.sets()
        self.h.pass_time(60)      # both bulbs say they are off, as asked last
        self.assertEqual(self.h.sets(), [])

    def test_whole_home_goes_room_by_room(self):
        self.h.lights.do("all", "relax")
        self.assertEqual([n for n, _ in self.h.sets()], ["Kitchen"])
        self.h.pass_time(0.3)
        self.assertEqual([n for n, _ in self.h.sets()], ["Living room"])

    def test_off_straight_after_whole_home_on_wins(self):
        self.h.lights.do("all", "energize")
        self.h.lights.do("Living room", "off")
        self.h.pass_time(1)
        self.assertEqual([(n, m["state"]) for n, m in self.h.sets()], [("Kitchen", "ON"), ("Living room", "OFF")])

    def test_on_brings_back_the_rooms_last_theme(self):
        self.h.lights.do("Kitchen", "on")
        self.assertEqual(self.h.sets()[0][1]["color_temp"], 447)
        self.h.lights.do("Kitchen", "energize")
        self.h.lights.do("Kitchen", "off")
        self.h.sets()
        self.h.lights.do("Kitchen", "on")
        self.assertEqual(self.h.sets()[0][1]["color_temp"], 156)

    def test_what_the_page_shows(self):
        self.h.lit("Kitchen 1", "relax")
        self.assertEqual((self.h.room("Kitchen")["on"], self.h.room("Kitchen")["theme"]), (True, None))
        self.h.lit("Kitchen 2", "relax")
        self.assertEqual(self.h.room("Kitchen")["theme"], "relax")
        self.assertEqual((self.h.room("all")["on"], self.h.room("all")["theme"]), (True, None))
        self.h.lit("Living room 1", "relax")
        self.assertEqual(self.h.room("all")["theme"], "relax")

    def test_a_colour_is_no_theme(self):
        self.h.say("Living room 1", {"state": "ON", "brightness": 144, "color_temp": 447, "color_mode": "xy"})
        self.assertIsNone(self.h.room("Living room")["theme"])

    def test_a_room_cut_at_the_wall(self):
        self.h.say("Living room 1/availability", {"state": "offline"})
        self.assertFalse(self.h.room("Living room")["here"])
        self.assertTrue(self.h.room("all")["here"])
        self.h.lights.do("Living room", "relax")
        self.h.sets()
        self.h.pass_time(60)
        self.assertEqual(self.h.sets(), [])

    def test_only_known_rooms_and_actions(self):
        for room, action in (("Bathroom", "on"), ("Empty", "on"), ("bridge/request/permit_join", "on"),
                             ("Kitchen", "blue"), ("Kitchen", ""), ("Kitchen 1", "on"), ("Living Room", "on")):
            self.assertFalse(self.h.lights.do(room, action), (room, action))
        self.assertEqual(self.h.sent, [])

    def test_hub_or_zigbee_gone(self):
        self.h.say("bridge/state", {"state": "offline"})
        self.assertFalse(self.h.lights.state()["ready"])
        self.h.say("bridge/state", {"state": "online"})
        self.h.lights.connected(False)
        self.assertFalse(self.h.lights.state()["ready"])

    def test_nonsense_from_the_hub_is_ignored(self):
        for name, said in (("bridge/groups", b"{"), ("Kitchen 1", b"[1]"), ("bridge/groups", b'"x"'), ("bridge/devices", b"3")):
            self.h.lights.heard(bl.BASE + name, said)
        self.assertEqual(len(self.h.lights.state()["rooms"]), 3)

    @unittest.skipUnless(os.path.exists(SCENES), "only in the repo")
    def test_same_themes_as_home_control(self):
        with open(SCENES, encoding="utf-8") as f:
            scenes = f.read()
        for name, (brightness, warmth) in bl.THEMES.items():
            self.assertRegex(scenes, rf'white\("{name}", "\w+", {brightness}, {warmth}\)')


class PageTest(unittest.TestCase):
    ME = "10.78.0.1"

    @classmethod
    def setUpClass(cls):
        with open(os.path.join(HERE, "page.html"), encoding="utf-8") as f:
            cls.html = f.read()

    def setUp(self):
        self.h = House()
        self.taps = []
        listening = socket.socket()
        listening.bind(("127.0.0.1", 0))
        listening.listen(8)
        self.server = bl.Server(listening, bl.handler(self.h.lights, self.ME, self.html, b"font", lambda: self.taps.append(1)))
        self.port = listening.getsockname()[1]
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.h.sent.clear()

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()

    def ask(self, method, path, body=None, host=ME, **headers):
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        c.request(method, path, body, {"Host": host, **{k.replace("_", "-"): v for k, v in headers.items()}})
        r = c.getresponse()
        said = r.read()
        c.close()
        return r, said

    def tap(self, body, **headers):
        return self.ask("POST", "/do", body if isinstance(body, (str, bytes)) else json.dumps(body),
                        **{"X_Backup_Lights": "1", **headers})[0].status

    def test_the_phones_internet_check_leads_to_the_page(self):
        for host, path in (("captive.apple.com", "/hotspot-detect.html"), ("connectivitycheck.gstatic.com", "/generate_204"),
                           ("www.apple.com", "/library/test/success.html"), ("10.78.0.1.evil.example", "/state")):
            r, said = self.ask("GET", path, host=host)
            self.assertEqual((r.status, r.headers["Location"], said), (302, "http://10.78.0.1/", b""))

    def test_the_page(self):
        r, said = self.ask("GET", "/")
        self.assertEqual((r.status, said.decode()), (200, self.html))
        policy = r.headers["Content-Security-Policy"]
        self.assertIn("default-src 'none'", policy)
        self.assertNotIn("unsafe", policy)
        self.assertEqual(r.headers["Cache-Control"], "no-store")
        self.assertNotRegex(self.html, r'(?:src|href)="(?!#)|https?://|\sstyle="|\son\w+="')

    def test_a_tap(self):
        self.assertEqual(self.tap({"room": "Kitchen", "action": "relax"}), 200)
        self.assertEqual(self.h.sets()[0][0], "Kitchen")
        self.assertEqual(self.taps, [1])

    def test_taps_from_elsewhere_are_refused(self):
        good = {"room": "Kitchen", "action": "relax"}
        self.assertEqual(self.tap(good, X_Backup_Lights="0"), 403)
        self.assertEqual(self.tap(good, host="home.example"), 403)
        self.assertEqual(self.tap(good, Origin="http://evil.example"), 403)
        self.assertEqual(self.ask("POST", "/do", json.dumps(good))[0].status, 403)
        self.assertEqual(self.ask("POST", "/", json.dumps(good), X_Backup_Lights="1")[0].status, 403)
        self.assertEqual(self.h.sent, [])
        self.assertEqual(self.tap(good, Origin="http://10.78.0.1"), 200)

    def test_malformed_taps(self):
        for body in ("{", "[]", "3", '"x"', "{}", '{"room":1,"action":"on"}', '{"room":"Kitchen","action":["on"]}',
                     '{"room":"../bridge","action":"on"}', "x" * 201, ""):
            self.assertEqual(self.tap(body), 400, body)
        self.assertEqual(self.tap({"room": "Kitchen", "action": "on"}, Content_Length="-5"), 400)
        self.assertEqual(self.h.sent, [])

    def test_other_methods_and_paths(self):
        for method in ("PUT", "DELETE", "OPTIONS", "PATCH"):
            self.assertEqual(self.ask(method, "/do")[0].status, 501)
        self.assertEqual(self.ask("GET", "/../../etc/passwd")[0].status, 302)
        self.assertEqual(self.ask("GET", "/font.woff2")[1], b"font")

    def test_two_hosts_are_not_ours(self):
        s = socket.create_connection(("127.0.0.1", self.port), timeout=5)
        s.sendall(b"GET /state HTTP/1.1\r\nHost: 10.78.0.1\r\nHost: evil.example\r\n\r\n")
        self.assertIn(b" 302 ", s.recv(200))
        s.close()

    def test_silent_connections_do_not_block_the_page(self):
        idle = [socket.create_connection(("127.0.0.1", self.port)) for _ in range(bl.MAX_CONNECTIONS + 10)]
        for _ in range(3):
            self.assertEqual(self.ask("GET", "/state")[0].status, 200)
        time.sleep(0.2)
        self.assertLessEqual(len(self.server.open), bl.MAX_OF_ONE)
        for s in idle:
            s.close()

    def test_a_connection_that_says_a_byte_now_and_then_is_ended(self):
        s = socket.create_connection(("127.0.0.1", self.port), timeout=5)
        s.sendall(b"GET / HTTP/1.1\r\nHost: 10.")
        time.sleep(0.2)
        with self.server.lock:       # as if it had begun 11 s ago
            for c, (whose, since) in self.server.open.items():
                self.server.open[c] = (whose, since - bl.MAX_SECONDS - 1)
        time.sleep(0.5)
        try:
            s.sendall(b"7")
        except OSError:
            pass
        self.assertEqual(s.recv(100), b"")
        s.close()

    def test_a_request_without_end_is_cut_off(self):
        s = socket.create_connection(("127.0.0.1", self.port), timeout=5)
        try:
            s.sendall(b"GET / HTTP/1.1\r\n")
            for i in range(200):
                s.sendall(b"X-%d: " % i + b"a" * 1000 + b"\r\n")
            s.sendall(b"Host: 10.78.0.1\r\n\r\n")
            said = s.recv(100)
        except OSError:
            said = b""
        self.assertEqual(said, b"")
        s.close()

    def test_a_flood_of_taps_is_held_back(self):
        got = [self.tap({"room": "Kitchen", "action": "relax"}) for _ in range(40)]
        self.assertEqual(got[:bl.TAPS[0]], [200] * bl.TAPS[0])
        self.assertIn(429, got)
        self.assertLess(got.count(200), 20)
        self.assertLessEqual(len(self.h.sets()), got.count(200))


class AllowanceTest(unittest.TestCase):
    def test_each_has_its_own_and_all_share_one(self):
        t = [0.0]
        a = bl.Allowance((2, 1.0), (3, 2.0), lambda: t[0])
        self.assertEqual([a.take("x"), a.take("x"), a.take("x"), a.take("y"), a.take("z")], [True, True, False, True, False])
        t[0] = 1.0
        self.assertEqual([a.take("x"), a.take("x"), a.take("z")], [True, False, True])

    def test_it_does_not_grow_without_end(self):
        t = [0.0]
        a = bl.Allowance(now=lambda: t[0])
        for i in range(2000):
            t[0] += 1
            a.take(i)
        self.assertLess(len(a.left), 400)


class LaterTest(unittest.TestCase):
    def test_in_order_on_one_thread_also_after_a_failure(self):
        before, seen, done = threading.active_count(), [], threading.Event()
        later = bl.Later()
        for i in range(300):
            later(0.1, lambda: None)
        for i in range(10):
            later(0.1 + (10 - i) * 0.03, lambda i=i: seen.append(i))
        later(0.01, lambda: 1 / 0)
        later(0.6, done.set)
        self.assertEqual(threading.active_count(), before + 1)
        self.assertTrue(done.wait(3))
        self.assertEqual(seen, list(range(9, -1, -1)))


ME, MASK = "10.78.0.1", "255.255.255.0"


class NamesTest(unittest.TestCase):
    """The address and name service, as a phone talks to it."""

    def setUp(self):
        self.t = 0.0
        self.a = bn.Addresses("10.78.0.20", "10.78.0.22", lambda: self.t)
        self.joins = []

    def ask(self, kind, phone=1, wish=None, has="0.0.0.0", server=None, sender="0.0.0.0", more=b""):
        said = bytes((53, 1, kind)) + bytes((55, 9, 1, 121, 3, 6, 15, 108, 114, 119, 252)) + b"\x39\x02\x05\xdc" + more
        if wish:
            said += b"\x32\x04" + socket.inet_aton(wish)
        if server:
            said += b"\x36\x04" + socket.inet_aton(server)
        mac = bytes((2, 0, 0, 0, 0, phone))
        q = b"\x01\x01\x06\x00" + b"abcd" + bytes(4) + socket.inet_aton(has) + bytes(12) + mac + bytes(10) + bytes(192) + bn.MAGIC + said + b"\xff"
        got = bn.address_answer(q, sender, self.a, ME, MASK, lambda: self.joins.append(phone))
        if got is None:
            return None
        out, to = got
        self.assertEqual((out[0], out[4:8], out[28:34], out[236:240]), (2, b"abcd", mac, bn.MAGIC))
        self.assertGreaterEqual(len(out), 300)
        o = bn.options(out[240:])
        self.assertEqual(o[54], socket.inet_aton(ME))
        if o[53][0] != bn.NAK:
            self.assertEqual((o[1], o[3], o[6], o[51]), (socket.inet_aton(MASK), socket.inet_aton(ME), socket.inet_aton(ME), struct.pack("!I", 600)))
        return o[53][0], socket.inet_ntoa(out[16:20]), to

    def join(self, phone):
        a = self.ask(bn.DISCOVER, phone)[1]
        self.assertEqual(self.ask(bn.REQUEST, phone, wish=a, server=ME), (bn.ACK, a, "255.255.255.255"))
        return a

    def test_a_phone_joins_and_renews(self):
        a = self.join(1)
        self.assertEqual((a, self.joins), ("10.78.0.20", [1]))
        self.t = 300
        self.assertEqual(self.ask(bn.REQUEST, 1, has=a, sender=a), (bn.ACK, a, a))
        self.assertNotEqual(self.join(2), a)

    def test_coming_back_it_gets_its_old_address(self):
        a = self.join(1)
        self.t = 5000
        self.assertEqual(self.ask(bn.REQUEST, 1, wish=a), (bn.ACK, a, "255.255.255.255"))
        self.a = bn.Addresses("10.78.0.20", "10.78.0.22", lambda: self.t)      # the Pi restarted, and remembers nothing
        self.assertEqual(self.ask(bn.REQUEST, 1, wish="10.78.0.22"), (bn.ACK, "10.78.0.22", "255.255.255.255"))

    def test_an_address_of_another_network_or_phone_is_refused(self):
        a = self.join(1)
        for wish in ("192.168.0.20", ME, "10.78.0.23", a):
            self.assertEqual(self.ask(bn.REQUEST, 2, wish=wish), (bn.NAK, "0.0.0.0", "255.255.255.255"), wish)
        self.assertEqual(self.ask(bn.REQUEST, 1, has=a, sender=a)[0], bn.ACK)

    def test_another_servers_offer_was_taken(self):
        self.ask(bn.DISCOVER, 1)
        self.assertIsNone(self.ask(bn.REQUEST, 1, wish="10.78.0.20", server="10.78.0.9"))
        self.assertEqual(self.ask(bn.DISCOVER, 2)[1], "10.78.0.20")

    def test_made_up_phones_cannot_use_up_the_addresses(self):
        for phone in range(10, 13):
            self.t += 1
            self.join(phone)
        self.t += 1
        self.assertEqual(self.join(1), "10.78.0.20")        # the one longest unused

    def test_an_answer_never_goes_to_a_third_party(self):
        a = self.join(1)
        self.assertEqual(self.ask(bn.REQUEST, 1, wish=a, has="192.168.0.1", sender="192.168.0.1")[2], "255.255.255.255")

    def test_nonsense_is_not_answered(self):
        good = b"\x01\x01\x06\x00" + b"abcd" + bytes(20) + b"\x02\x00\x00\x00\x00\x01" + bytes(202) + bn.MAGIC
        answer = lambda q: bn.address_answer(q, "0.0.0.0", self.a, ME, MASK)     # noqa: E731
        self.assertIsNotNone(answer(good + b"\x35\x01\x01\xff"))
        for q in (b"", good, good + b"\x35", good + b"\x35\x05\x01", good + b"\x35\x00\xff", good + b"\x35\x01\x09\xff", good[:100],
                  b"\x02" + good[1:] + b"\x35\x01\x01\xff", good[:24] + b"\x0a\x4e\x00\x09" + good[28:] + b"\x35\x01\x01\xff"):
            self.assertIsNone(answer(q), q)
        for i in range(3000):
            q = os.urandom(i % 300)
            answer(good + q)
            answer(q)
            bn.name_answer(q, ME)
            bn.name_answer(b"\x00\x01\x01\x00\x00\x01" + q, ME)

    def test_every_name_is_the_page(self):
        name = b"\x07captive\x05apple\x03com\x00"
        q = lambda kind: b"\x12\x34\x01\x00\x00\x01\x00\x00\x00\x00\x00\x01" + name + struct.pack("!HH", kind, 1) + bytes(11)   # noqa: E731
        got = bn.name_answer(q(1), ME)
        self.assertEqual(got[:12], b"\x12\x34\x85\x80\x00\x01\x00\x01\x00\x00\x00\x00")
        self.assertEqual((got[12:12 + len(name)], got[-4:]), (name, socket.inet_aton(ME)))
        for kind in (28, 65, 255):                    # an IPv6 address, a secure address's hints: there are none
            got = bn.name_answer(q(kind), ME)
            self.assertEqual((got[6:8], got[3] & 15, len(got)), (b"\x00\x00", 0, 12 + len(name) + 4))
        self.assertIsNone(bn.name_answer(got, ME))    # an answer is no question


class DecisionTest(unittest.TestCase):
    def run_checks(self, d, usable, start, seconds, tapped=-1e9):
        for t in range(start, start + seconds + 1, bw.EVERY):
            d.checked(usable, t, tapped)
        return start + seconds

    def test_a_short_loss_changes_nothing(self):
        d = bw.Decision()
        self.run_checks(d, False, 0, 105)
        self.assertIsNone(d.why(105))
        d.checked(True, 110)
        self.run_checks(d, False, 120, 105)
        self.assertIsNone(d.why(225))

    def test_on_after_two_minutes_off_after_five_good_ones(self):
        d = bw.Decision()
        self.run_checks(d, False, 0, 120)
        self.assertEqual(d.why(120), "outage")
        self.run_checks(d, True, 135, 285)
        self.assertEqual(d.why(420), "outage")
        self.run_checks(d, True, 435, 0)
        self.assertIsNone(d.why(435))

    def test_never_off_under_a_finger(self):
        d = bw.Decision()
        self.run_checks(d, False, 0, 120)
        self.run_checks(d, True, 135, 600, tapped=700)
        self.assertEqual(d.why(735), "outage")
        self.run_checks(d, True, 750, 90, tapped=700)
        self.assertIsNone(d.why(840))

    def test_nobody_can_keep_it_on(self):
        d = bw.Decision()
        for t in range(0, 200, 10):
            d.checked(False, t)
        for t in range(200, 200 + bw.BACK_AT_MOST, 10):
            d.checked(True, t, tapped=t)
            self.assertEqual(d.why(t), "outage")
        d.checked(True, 200 + bw.BACK_AT_MOST, tapped=200 + bw.BACK_AT_MOST)
        self.assertIsNone(d.why(3000))

    def test_a_full_card_does_not_stop_the_watcher(self):
        bw.keep_number("/nowhere/at/all", 5)

    def test_a_try_ends_by_itself_or_when_stopped(self):
        d = bw.Decision()
        d.ask_try(True, 100, 5000)
        self.assertEqual((d.why(101), d.try_ends), ("try", 5600))
        self.assertIsNone(d.why(701))
        d.ask_try(True, 800, 6000)
        d.ask_try(False, 810, 6010)
        self.assertIsNone(d.why(811))

    def test_stopping_a_try_does_not_end_an_outage(self):
        d = bw.Decision()
        self.run_checks(d, False, 0, 120)
        d.ask_try(False, 121, 1)
        self.assertEqual(d.why(122), "outage")


class HubLoginsTest(unittest.TestCase):
    def test_only_the_rooms_and_bulbs_by_name(self):
        names = hl.names_of(GROUPS, DEVICES)
        self.assertEqual(names, ["Kitchen", "Kitchen 1", "Kitchen 2", "Living room", "Living room 1"])
        rules = hl.rules(names, "server")
        self.assertIsNone(re.search(r"^topic.*[+#]", rules, re.M))
        self.assertIn("topic write zigbee2mqtt/Living room/set\n", rules)

    def test_a_strange_name_is_refused(self):
        for bad in ("#", "+", "a/b", "x\nuser home", "bridge", ""):
            groups = [{"friendly_name": bad, "members": [{"ieee_address": "0x1"}]}]
            with self.assertRaises(SystemExit):
                hl.names_of(groups, DEVICES)

    def test_run_again_it_replaces_its_own_part(self):
        acl = "user home\ntopic readwrite #\n"
        once = hl.placed(acl, hl.rules(["A", "B"], "server"))
        twice = hl.placed(once + "user later\ntopic read x\n", hl.rules(["A"], "server"))
        self.assertTrue(twice.startswith(acl) and twice.endswith("user later\ntopic read x\n"))
        self.assertEqual(twice.count(hl.BEGIN), 1)
        self.assertNotIn("zigbee2mqtt/B/", twice)


if __name__ == "__main__":
    unittest.main()
