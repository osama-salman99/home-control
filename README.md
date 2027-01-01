# home-control

A web app for running a home's Zigbee lights from the phone, with radar presence sensors that switch rooms on
and off by themselves. It is a Spring Boot app (Java 25) that installs on a phone's home screen.

## What it does

- **Lights.** Every bulb and room your Zigbee2MQTT knows, with power, brightness, warmth, colour and scenes (seven
  whites, a night light and fifteen colour scenes spread over a room's bulbs). A room's sheet shows them by mood
  (Focus, Cozy, Night, Lively, Fresh): a bar for each, the scenes of the open one under it. The mood of the scene that is on stands open; with no scene on, none does. On a phone a sheet's tabs are a floating bar at its lower edge, in reach of the thumb. A tall sheet can be pulled down to stand half open, and opens next time the way it was left. A press-and-hold ring offers the
  house's five most used scenes, the same in every room, kept up to date live. Changes show at once and are confirmed by the bulbs' own reports, streamed to the page.
- **Auto lights.** With ESPHome radar sensors (an LD2450 tracker, optionally an LD2412 range radar)
  and a floor plan, a room on Auto switches on when someone walks in and off a few seconds after the last person leaves.
  It is one line in one direction: the sensors say what they see, `Presence` decides from all of it where people are, and
  `Reflex` switches the lights by that, on the very message that brought the news. The lights never know which sensor saw
  someone, so one can be added, moved or lost without touching them.
  - For each room `Presence` says someone is in it, nobody is, or it cannot tell. The sensor in the room has the clear view and
    counts most; the others see through walls, confirm it, say the person is really next door, and stand in while it does not
    answer. Someone sitting still is felt by the range radar, and an echo that never moves is no arrival,
    nor is someone only one tracker sees while the range radar beside it feels nothing at all.
  - **Nobody leaves without walking.** Someone standing still, as at a kitchen counter, can be lost by the tracker and
    the range radar both, for minutes. Where the home file names the doors that lead out of the sensors' sight
    (`waysOut`), someone who was seen for a few seconds and lost more than a metre from each of them is still there, felt
    or not: the room stays lit until somebody is seen walking anywhere else, for two hours at most. Seen for less than
    three seconds they count as well when a second tracker or the range radar had them too: only one tracker's word
    alone may be a target it made up. When they are seen again where they were lost, that is them and not an arrival
    to wait and see about.
  - **Passing is not coming in.** Where the living room's far end also counts for the kitchen (`sharedFrom`), people
    cross it on the way between the kitchen, the living room and the bedroom's door. Each room lights once they head
    for its own floor, a second before they are on it, and the other stays dark. Whoever stops at that end for a
    second, at the dining table say, gets the kitchen's lights.
  - A room it cannot tell anything of is left as it is.
  - **Light ahead** lights a room just before someone walks in, when two sensors agree on their path. If
    nobody comes in within 3 seconds, or stands at its door still, it goes off again, and that way in is ignored for 30 seconds. Each room has its own switch: on for the kitchen and the bedroom, off for the living room, which many only walk past.
  - **The bedroom** is off Auto until you switch it on, and lights ahead only while it is surely empty, never with someone lying in the dark. Someone coming in through its door lights
    it, whichever sensor follows them in: two of them, or one while the bedroom's own range radar feels somebody. The sensor that follows them to the door may lose them there
    and the bedroom's own first show them well inside: for three seconds after someone was followed in at the door, whoever turns up inside is them. So does someone getting up, day or night: walking out of bed, or on their feet or sitting beside it for a second and a half, after lying in the dark for a minute, even if
    they put the light out themselves. Turning over in bed never does. While it is dark with someone in it nobody else lights it, until the only
    one in it is seen to leave, it has been empty for a minute, or it is lit by hand.
    Lit, it stays on while anyone rests in it: nobody last seen away from its door is taken to have left.
    **Lying down dims it to off over 30 minutes**, day or night, from whatever it shows. The first minute changes nothing. A
    light changed from bed gets 30 minutes again. Getting up before the end brings the light back as it was; someone else
    walking in only stops it where it is. The room's tile says how long is left. Sitting still on the bed counts as lying,
    since the sensors cannot tell the two apart.
  - **Only the sensors switch a room on Auto** (and the page's own power button). A scene, a colour, a warmth or a
    brightness picked for such a room, or for the whole home, changes the bulbs that are lit; a dark bulb keeps it for up
    to four hours and comes on in it the next time anything switches it on. The room says so beside "Off" ("Tokyo next",
    "40% next"), and the scene stays ringed.
- **Time of day.** A room the sensor switches on comes on at the level for the part of the day: full by day, less
  in the evening, just enough to find your way at night. Day follows the sun when the home's location is known,
  otherwise the clock.
- **The sensor view.** The floor plan drawn to scale, in 3D, with everyone at home, each person once however many
  sensors see them (fainter while only held where they went still), the range radar's arc and a day of recordings to
  scroll back through. Looking out of one sensor shows what that sensor itself has; so does each sensor's own tab.
- **The calibration walk.** The page shows one dot after another on the floor plan; you stand on each for six seconds
  and every sensor is read. All sensors are then fitted together: which way each faces, how far it leans, and what its
  tracker reads wrong (distances a little short, people to the side too far to the side), also using every moment two of
  them saw you on the way. What does no better than before is not used, and what a sensor reads from beyond its rated six
  metres is left out. Where a sensor hangs is never worked out or changed: you say it, in the home file's `sensorSpots`.
  One that stays far off however it is aimed is reported as "seems to have moved or turned". When a release brings a
  better way of fitting them, the last walk is worked out again by itself, once, so nobody has to walk for it.
  A month after the last walk the phone is reminded to walk again.
- Between walks the app checks itself each night: it looks through the day's recordings for the moments two sensors
  held the same person and at how far apart they put them. A small drift in how they face, lean and read is corrected, a step
  a night and only when the correction also does better on moments it was not worked out from; at a big one the phone is
  told which sensor seems to have moved or turned, and offered a walk.
- **The test walk** (Sensors, Setup) measures the app against where you really were. It leads you along a fixed
  route, nine minutes long: into each room, to the counter, the couch and the bed, into the bathroom with its door
  closed, and out of the front door and back. You tap once at each step, and the page shows nothing of what the
  sensors or the lights make of it. Each tap is one line in `data/test-walks/walk-<start>.jsonl` with where you were
  from that moment on, so the rooms, the people count and the lights of those minutes can be scored from the
  recordings afterwards. A tap made with no connection is sent later with its own time, and the walk survives the app
  or the server starting again. A test walk changes nothing: no sensor is corrected by it.
- The floor plan shows who is where from every sensor at once: each sensor's sightings are put on the home's floor
  through its own place and followed from reading to reading, so one person held by several sensors counts once and a
  ghost target counts as nobody. Someone more counts after a second and a half, or half a second in another part of the
  home; one who turns up right beside somebody counts once they are 1.2 m from everybody, as a tracker often reads one
  person twice. One tracker's second target beside somebody it has already is nobody until it has earned being someone: another
  sensor has it in the same spot for a second and a half, or it has walked a metre and a half from where it turned up.
  A tracker slowly puts someone who stands still or lies down further off, through walls even, without giving them a speed: they are held
  where they were while the range radar beside it feels them there (`Creep`). Over 3 m from the sensor its gates are too coarse to
  tell where they stood from where the target went, so there they are held only while it feels a body at least two gates
  nearer than the target, and the tracker has no other target it could be feeling; in small steps or in jumps of up to 1.5 m.
  A tracker that moves someone to another of its target numbers has nobody new, and what the old number jumped to is an
  echo. A target from beyond its tracker's reach, where a closer sensor sees nothing, does not move anyone away from
  where the closer one had them. A target that parted from someone and stands dead still while they move on was left behind and counts as
  nobody. One a room's own tracker misses still counts while the range radar beside it feels them. Someone standing at the
  line between two rooms stays in the one they walked into. The trackers lose whoever goes still; they stay where they were for as long as a range radar there feels them
  (`Resting`), and felt or not where nobody gets away unseen: in the bedroom away from its door, elsewhere a metre from every
  way out the home file names. Felt only through a wall, and not by the sensor closest to the spot, is no second person. So someone asleep, on the couch or standing at the counter is still on the plan, after a restart too ("A restart
  loses nothing", below). A sensor that stops answering is named on the plan
  by its room.
- **For a 3D planner.** One other site (`HOME_SHARED_WITH`) may read the home with the visitor's own login
  (`home-control:view`), and change nothing. The bulbs are at `/api/planner/lights` and, as a stream,
  `/api/planner/lights/live`. Every sensor is at:
  - `GET /api/planner/sensors/live`: a stream of `home` events, the current moment on connecting and then each change,
    at most five a second.
  - `GET /api/planner/sensors/frames?at=<ms>&seconds=<0-30>`: the same moments from the recordings, five a second
    (0 seconds gives the one at that time), none past now. Anything else asked for is a 400.
    The half hour before is gone through first (about a tenth of a second), so who is there and how they are is as it
    was shown live, but for someone whom no tracker had seen for longer than that.
  - `GET /api/planner/sensors/history`: when any sensor saw anyone, one letter a minute.

  A moment is `{"at", "people": [{"x", "z", "room", "sensors", "posture"}], "sensors": [{"number", "room", "online", "place":
  {"x", "z", "height", "facing", "lean", "offset", "bearing"}, "range": {"gate", "moveGates", "stillGates"}}]}`, in metres on the home's
  floor and degrees; `offset` (metres to add to a tracker's distance) and `bearing` (what to multiply its direction by)
  put a raw reading right, and `people` has them in already. Someone two sensors see is one person with both numbers; for someone
  resting `sensors` are those whose range radar feels them. `posture` is `LYING` for someone calm on a bed, `SITTING` on a
  sofa or chair, else `STANDING`; it goes by where they are and for how long, as a radar cannot tell sitting from lying, and
  is null when the home file names no furniture. `place` is null for a sensor that has
  none, `range` while a sensor is off.
- **Energy.** Each bulb's draw is estimated from how it is set and its model's figures, added up per day, and
  shown with a cost per kWh. Good to about a quarter either way: nothing measures it.
- **Light history.** One line per change, with what made it: the page, the sensor rule, the daylight rule, or
  something outside the app (a wall switch, a remote).
- **Alerts.** A light or the speaker left on in an empty home, CO2 too high, a wash or dry finished, the washer's
  drum clean due. Sent as Web Push to the home-screen app, or to an [ntfy](https://ntfy.sh) topic when one is set.
- **Speaker and laundry (optional).** A Bluetooth speaker's power and a Samsung washer and dryer (programs, your own
  presets, start, pause, a rinse after each wash), each through a small bridge of your own that speaks MQTT.
- **Lights without internet (optional).** A small lights page on the machine at home (a Raspberry Pi, say), behind a
  Wi-Fi of its own that comes on only while this app can't be reached from there. The app shows its name and password
  and can switch it on for a try; when the app itself can't be opened, the phone shows a page with the way there. See
  [pi/backup-lights](pi/backup-lights/README.md).
- **Guests.** The owner may do everything; a guest with the `home-control:lights` privilege sees the lights and
  scenes only. Every other call needs `home-control:view` (to see) or `home-control:edit` (to change settings).
  A guest's change is kept in the lights history under their account id, never their sign-in name (a name is free
  again once its account is removed); the page asks the login service whose the id is today.

## How it works

A Spring Boot service (Java 25) with a plain web page and a service worker. It talks MQTT to the broker for the
bulbs, the sensor and the optional bridges, streams changes to open pages as server-sent events, and checks every
login with the sign-in service (osmosis-auth). There is no database: the app keeps its state in JSON files in
`data/` next to the jar.

## What it needs

- **An MQTT broker with [Zigbee2MQTT](https://www.zigbee2mqtt.io/).** The app reads `<base>/bridge/devices`,
  `<base>/bridge/groups` and each bulb's state, and writes only `<base>/<bulb or room>/set` and `/get`. Give its
  MQTT login no more than that. Rooms are Zigbee2MQTT groups.
- **The sign-in library** (auth-core, a git submodule) and a login
  service that sets its signed cookie at `https://auth.<your domain>/`. The app refuses to start without the domain.
- **Optional, an ESPHome radar sensor** publishing over MQTT under one prefix (`sensor/` by default): an LD2450
  tracker's targets, and if present an LD2412 range radar's gates, an SCD40's CO2 and an LTR390's light level.
  ESPHome sends each value by itself, so a person's new x arrives before their new y. A sensor can send each radar's
  reading whole instead, and the app then takes it in one step, looks once, and passes over the same values sent one
  by one:
  - `<prefix>sensor/ld2450_frame/state`: `{"ms": 123456, "p": 3, "t": [[x, y, speed, resolution], null, null]}`,
    the three people the tracker holds in mm and mm/s as ESPHome reports them, `null` for a free slot.
  - `<prefix>sensor/ld2412_frame/state`: `{"ms": 123456, "p": 5, "d": [moving, still], "e": [moving, still],
    "m": [14 gates], "s": [14 gates]}`, distances in cm, energies 0-100.

  `p` adds up 1 (someone), 2 (moving), 4 (still). `ms` is the sensor's own clock (`millis()`): from it the app knows
  when the tracker measured each reading, whatever it took to arrive. Where someone is changes at that moment: a
  reading held up on the way is as old as it is, and readings that arrive in a bunch stay as far apart as they were
  measured, so how fast someone walks is not made up by the Wi-Fi. How much longer a reading took than the quickest
  of the last minute is kept with the recordings, so a replay goes through the same moments.
  Send one at least every second; five seconds without one and the values one by one count again.

  A sensor that sends both is heard both ways at once, as two feeds: see "Two feeds side by side" below.
- **Optional, a speaker bridge** that publishes `speaker/state` (`{"available", "name", "on", "battery", "error"}`)
  and takes `{"power": "on"|"off"}` on `speaker/set`.
- **Optional, a laundry bridge** that publishes `laundry/<washer|dryer>/state` and takes commands on
  `laundry/<id>/set`, in the machines' own attribute names (see `laundry/`).

Cards for the sensor, speaker and machines appear only once they have reported.

## Running it

You need Java 25. Clone with `git clone --recurse-submodules`, or in an existing checkout:

```bash
git submodule update --init
./gradlew clean build --parallel
java -jar build/libs/home-control-*.jar
```

Without `HOME_MQTT_URL` the page says the house is not set up and sends nothing. `--home.gateway=demo` runs a made-up
house of three rooms with a pretend sensor, speaker, washer and dryer, for working on the page without any hardware.

The app listens on 127.0.0.1:8300 and its health check on 127.0.0.1:8301 (`SERVER_PORT`, `MANAGEMENT_SERVER_PORT`);
put a reverse proxy with TLS in front of it.

## Settings

Set them as environment variables. Every other key under `home:` in `src/main/resources/application.yml` can be set
the same way (upper case, dots and dashes as underscores).

| Setting | Default | What it is |
|---|---|---|
| `BASE_DOMAIN` | *(required)* | The domain your apps live under; the sign-in cookie is shared across it. |
| `OSMOSIS_AUTH_URL` | `https://auth.<BASE_DOMAIN>/` | Where the sign-in page is, when it lives elsewhere (for a local setup, say). |
| `OSMOSIS_AUTH_LOOKUP_URL` | `http://127.0.0.1:8209/api/me` | Where the login service says who a sign-in cookie belongs to; the app asks it about every cookie and holds no key. |
| `HOME_FILE` | `data/home.json` | The home file (below). Missing: no floor plan, the server's time zone, no location. |
| `HOME_LAUNDRY_PRESETS_FILE` | `data/laundry-presets.json` | Your own laundry shortcuts (below). Missing: the machines' own programs only. |
| `HOME_SITE_URL` | `https://home-control.<BASE_DOMAIN>` | The app's own address, for links in notifications and as the push sender's contact. |
| `HOME_MQTT_URL` | *(empty)* | The broker, e.g. `tcp://10.0.0.2:1883`. Empty: nothing is sent anywhere. |
| `HOME_MQTT_USERNAME` | *(empty)* | The app's MQTT login. |
| `HOME_MQTT_PASSWORD` | *(empty)* | Its password. |
| `HOME_MQTT_BASE_TOPIC` | `zigbee2mqtt` | Zigbee2MQTT's base topic (the `<base>` above). |
| `HOME_SENSOR_TOPIC` | `sensor/` | The radar sensor's ESPHome topic prefix. |
| `HOME_MORE_SENSOR_TOPICS` | *(empty)* | Further radar sensors' prefixes, comma-separated: sensors 2, 3 and so on. Each switches the lights of the room it hangs in, once it has a place on the plan. Each sensor's room is set in `data/sensor-rooms.json`, read once at start-up: `{"1": "LIVING_ROOM", "2": "BEDROOM", "3": "KITCHEN"}`. |
| `HOME_LIVING_ROOM_SENSOR` | `1` | The number of the sensor that hangs in the living room. The air warning goes by it, and its recordings are kept in `data/sensor`, whichever number it has. |
| `HOME_SENSOR_DRIVES` | `readings` | Which feed the app goes by: `readings` (each radar frame whole, timed by the sensor's clock) or `values` (each radar value in a message of its own, timed by when it came). The other one runs beside it and switches nothing, so the app can be set back to it. |
| `HOME_PRICE_PER_KWH` | `0.30` | What a kWh costs, for the energy card. |
| `HOME_SHARED_WITH` | *(empty)* | One other site (its origin) that may read the sensors and the lights with the visitor's login, such as a floor-plan app. Empty: none. |
| `HOME_ALERTS_NTFY_URL` | *(empty)* | An ntfy topic's full address, used when the phone has no push sign-up. Empty: no ntfy. Anyone who knows a topic's name can read it, so pick a long random one. |
| `HOME_BACKUP_WIFI_NAME` | *(empty)* | The backup Wi-Fi's name (`pi/backup-lights`). Empty: there is none, and the page says nothing of it. |
| `HOME_BACKUP_WIFI_PASSWORD` | *(empty)* | Its password, shown to the owner when asked for. |
| `HOME_STANDBY_OTHER` | *(empty)* | For zero-downtime deploys: the other copy's handover address (below). Empty: always the only copy. |

## The home file

Everything about your home lives in one JSON file, read once at start-up; edit it and restart.
`src/test/resources/example/home.json` is a complete made-up example.

| Field | What it is |
|---|---|
| `zone` | The home's time zone, e.g. `Europe/Madrid`. Missing: the server's. |
| `location` | `{"latitude", "longitude"}`, to about a kilometre, for sunrise and sunset. Missing: day is 07:00 to 19:00. |
| `plan` | The floor plan (below). Missing: the page lists the rooms, and the sensor rule follows nobody. |
| `sensor` | `{"x", "z", "height", "facing"}`: where the sensor first stood, in floor metres, its height in metres and its facing in degrees. Missing: a corner of the plan, 2 m up. Once it has been calibrated, `data/sensor-placement.json` wins. |
| `otherSensors` | Where the other sensors hang, by number: `{"2": {"x", "z", "height", "facing"}}`, until they have been calibrated. |
| `sensorSpots` | Where every sensor hangs, by number, measured by hand: `{"1": {"x", "z", "height"}, …}` in metres. The one place that says so: it wins over every other, nothing the app works out changes it, and after moving a sensor you change it here and restart. Missing for a sensor: the spot it already has stands. |
| `stand` | The dots of the calibration walk: `[[x, z], …]` in floor metres, in walking order. Pick eight to twelve on free floor that together every sensor sees, at least three or four each; a doorway is a good one. Missing: the middle of each area. |
| `furniture` | What there is to sit and lie on, to tell how someone is: `[{"kind", "name", "at": [x, z], "size": [along x, along z], "turn": degrees}]`, with `kind` one of `BED`, `SOFA` and `CHAIR`, `at` the middle and `turn` optional. A piece that makes no sense is left out. Missing: nobody's posture is known. |
| `rest` | Where someone sits and lies down, visited at the end of a walk for fifteen seconds each: `[{"pose": "SIT", "at": [x, z], "name": "the couch"}, {"pose": "LIE", …}]`. What the sensors say there is kept with the walk, not used to place them. |

The plan is in metres from the corner at the window wall: `x` across, `z` into the home. The lights rule knows three
areas: the living room and the bedroom side by side along the window wall, and the kitchen (with any hall) behind them.

| Plan field | What it is |
|---|---|
| `width`, `depth` | The outside size, outer walls included. |
| `inner` | `[x1, z1, x2, z2]`: the inside of the outer walls. |
| `bedroomWall` | The `x` of the wall between the living room and the bedroom. |
| `bedroomEnd` | The `z` where the bedroom ends and the kitchen side begins. |
| `bathroomWall` | The `x` beyond which, on the kitchen side, is the bathroom (no area). |
| `door` | `[from, to]` along `z`: the gap in the bedroom wall. |
| `seenThroughWall` | Optional `{"at", "upTo"}`: from the window wall up to `z = upTo`, the bedroom starts at `x = at` instead. A radar reads someone lying in a bed against a wall as a little on the near side of it. |
| `sharedFrom` | Optional `z` from which the living room's far end also lights the kitchen. |
| `waysOut` | Optional: the doors that lead out of every sensor's sight (a bathroom's, the front door), each `[x1, z1, x2, z2]`. Someone lost more than a metre from all of them is taken to be there still. With none named, nobody is kept that way. |
| `walls` | Drawing only: `[x1, z1, x2, z2, thickness]` centre lines, door gaps left out. |
| `glazing` | Drawing only: windows, `[x1, z1, x2, z2]`. |
| `areas` | Drawing only: `{"id": "LIVING_ROOM"|"BEDROOM"|"KITCHEN", "name", "at": [x, z], "icon": [x, z]}`, where each area's name and icon stand. |
| `machines` | Drawing only: `[x, z]` of the washer and dryer. |
| `otherRooms` | Drawing only: `[name, x, z, letter size]` for rooms that are no area, such as a bathroom. |

The rooms the rule switches are the Zigbee2MQTT groups named `Living room` and `Kitchen`.

## Laundry presets

`src/test/resources/example/laundry-presets.json` is a made-up example: one list per machine (`washer`, `dryer`),
each preset with an `id`, a `name` and an `icon`, the machine program's `code`, the settings it puts on (`uses`:
`{"key", "value"}`), the most it takes (`load`), for the washer how much `detergent` and `softener`, a short `note`,
and `more: true` to fold it away under "More".

## Two copies during a deploy

A deploy can run two copies side by side for a few seconds, so the page never goes down. Only one copy has the house
at a time: it alone talks to the broker, runs the timers and writes `data/`. A copy that starts while the other has
the house waits (`HOME_STANDBY_OTHER`); `POST /actuator/handover` on the local health port then moves the house
across. If the other copy stops answering, the waiting one takes the house after about 6 seconds. A change made on the
page in that moment is sent again by itself.

A restart picks up where the app stopped, with or without a second copy. What it was in the middle of is in `data/`:
a calibration walk, a laundry cycle and what was still to be sent to the machine, how long nobody has been home, and
what every light should be. A normal stop saves everything first; after a crash, up to the last second or so is
missing. What the lights should be is the exception: it is written before any order goes out.

What every bulb should be is one file, `data/lights-state.json` (`LightState`). A rule or a tap on the page changes it
there, in one step, and it is on the disk before an order goes out. One part (`LightWatcher`) sends each change and then
keeps at it: a bulb that shows something else seconds later is told again, and a bulb that could not be reached gets
what it should be once it is heard from, by this copy or the next. An order owed since before a restart goes only while
it is fresh, or to a bulb that stayed silent all along, so nothing switches by itself later.

## A restart loses nothing

Nothing that matters lives only in memory. Who is where, who lies in bed and since when, and which room is being waited
for are worked out again from the last twelve hours of recordings, by the same rules that work them out live
(`PastRooms`); then the lights rule goes on from there (`StillThere`). What the recordings cannot tell, such as how a
room was set by hand or since when it has been lit, is in `data/reflex.json` and `data/daylight.json`, written as it
changes. A copy that waits for the house goes through the recordings before it says it is up. After more than five
minutes without the app, anyone may have come or gone, and the first readings are the starting point. `RestartTest`
starts the app anew at many moments of an evening and expects the very same switches: a new rule that remembers
something needs its place there.

## Two feeds side by side

A sensor that sends its radars' readings whole still sends every value by itself, so the app hears each sensor two
ways, from the same radar frames:

| Feed | What is taken | Timed by | A decision after |
|---|---|---|---|
| `values` | each value in a message of its own | when it arrived | every value |
| `readings` | each radar frame in one message | the sensor's own clock | every frame |

The app goes by one of them (`HOME_SENSOR_DRIVES`, `readings` unless set): its people, its rooms, the page and the
lights. The other is worked out beside it by the same rules (`SideBySide`: a second `Presence` with people of its
own) and has no way to the lights. Both are kept, so they can be scored against each other and the app set back
to the other one. The app went by `values` until it was switched to `readings`; a switch changes which folder each
feed is recorded in from then on, and what the other feed recorded there before is cleared after 30 days:

- `data/sensor*`: the recordings of the feed the app goes by, as always.
- `data/side-<feed>/sensor*`: the other feed's recordings, the same layout, kept 30 days.
- `data/side-by-side.jsonl`: a line each time what either feed says changes, such as
  `{"at": 1798723456789, "drives": "values", "values": "nSn", "readings": "nSs", "people": {"values": 1, "readings": 1}}`:
  living room, kitchen and bedroom as each feed has them (`S` someone seen, `s` someone held without being seen,
  `n` nobody, `u` not known). A feed still being worked out after a restart is `null`; `"began": true` marks a
  restart or a handover.

From bulb to bulb there is one path only (the state and its watcher): two would send the same bulbs different
orders. After a restart the other feed goes on from its own recordings, like the first.

## Licence

MIT, see LICENSE.
