#!/usr/bin/env python3
"""python3 test_backup.py - the backup lights without a Pi, a hub or a bulb."""
import http.client
import json
import os
import re
import socket
import threading
import unittest

import backup_lights as bl
import backup_wifi as bw
import hub_logins as hl

HERE = os.path.dirname(os.path.abspath(__file__))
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

    def test_same_themes_as_home_control(self):
        with open(os.path.join(HERE, "../../src/main/java/work/osmosis/homecontrol/lights/Scenes.java"), encoding="utf-8") as f:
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
        idle = [socket.create_connection(("127.0.0.1", self.port)) for _ in range(bl.MAX_CONNECTIONS - 2)]
        self.assertEqual(self.ask("GET", "/state")[0].status, 200)
        for s in idle:
            s.close()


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
