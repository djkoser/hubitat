# Hubitat Apps & Drivers

Private Hubitat Elevation apps and drivers, installed through Hubitat Package Manager (HPM)
from `packageManifest.json` (repository listing: `repository.json`).

## Apps

- **Safety Monitor** - HSM replacement. Arms when every lock is locked and every door and garage door is closed for a set time (an open door or garage door blocks arming; a garage door opening while armed neither alerts nor disarms), disarms on any unlock; a door opening while armed texts, announces (repeating until cancelled) and turns on the camera sirens and spotlights chosen for intrusions (cancel turns them back off). Smoke, CO and leak alerts at all times, with main water valve shutoff on a leak. Offline-device alerts and a nightly "not armed" reminder. While armed, person/vehicle detections from Hubitat's built-in Reolink Integration are texted directly (per-camera cooldown); cameras also provide the spotlights and sirens. Manual all-sirens / all-lights switches are left to Rule Machine. Keeps a view-only Safety Status device up to date for Google Home.
- **ERV Auto Controller** - Runs an ERV and air handler as On / Recirculate / Off from any number of indoor and outdoor air monitors (CO2, VOC, NOx, PM2.5): the worst room decides, offline monitors are skipped, CO2 is judged relative to outdoor CO2, PM2.5 can be filtered below outdoor levels, outdoor air blocks ventilation only on evidence of a plume (PM2.5, NOx or a strong VOC spike), flags use hysteresis, each piece of equipment has a minimum run and minimum off time to avoid short-cycling, and a fail-safe applies when a whole side goes offline. Keeps a view-only **ERV Status** device (On / Recirculate / Off, from the relays in every mode) for dashboards and Google Home; its `tile` attribute combines status, cause and the worst indoor readings for one dashboard tile.
- **Bathroom Humidity Fans** - One app for every bathroom, sharing one reference sensor and one set of thresholds. Runs each bathroom's exhaust fan from humidity relative to a reference sensor (corrected for the temperature difference between the rooms), or early when bathroom humidity rises quickly (a shower starting); refuses an off while it's still humid, a double press forces it off, and a time limit applies, also to a fan turned on by hand. Optionally, a virtual control switch stands in for each fan and the wall switch runs in Zooz smart bulb mode, so paddle presses reach the app as button events and a refused off never cuts power to the fan (no ramp-up restart); setup steps are on the app page.
- **Chromecast Reconnect** - A workaround for Hubitat's built-in Chromecast Integration, which marks a speaker offline when the speaker drops its connection (every few hours) and never reconnects it, so announcements to it silently fail. When a selected speaker goes offline, the app presses Initialize on it after a short delay, and retries while it stays offline. Remove it if Hubitat fixes the integration. When it reconnects a speaker, it also resets the volume (default 25%, skipped while playing), with an optional daily reset and a set-now button.
- **Sensor Window Trigger** - Runs actions only when all (or a chosen number) of a set of sensors trigger within a time window. Mix motion, contact, vibration, water, presence, switch, lock and button devices, each with its own triggered state; options for still-triggered-only, a sensor that must trigger first, cooldown, time-of-day (clock time or sunrise/sunset with offset, across midnight), mode and enable-switch restrictions; actions turn switches on (with auto-off that leaves lights already on, or turned on by hand, alone) or off and send notifications.
- **Scenes** - Every scene in one app, built from one pool of lights. A scene runs when its switch turns on (e.g. a virtual switch Google Home sees) or from its Run button. It can turn off the whole pool except chosen rooms (Hubitat room assignments) and lights, so new lights are included automatically, or turn off a chosen list; turn lights on or on at a level, optionally back off after some minutes (only lights the scene itself turned on; one turned on by hand meanwhile stays on); lock locks; close garage doors; and turn camera spotlights off. The page previews what each scene turns off and leaves alone.
- **Garage Doors** - Garage door devices without MyQ: a tilt sensor gives open/closed, a button robot on the wall button opens and closes. Each door becomes a standard Garage Door device (open/closed/opening/closing, open/close commands) that stays right when the door is moved by MyQ, a remote or the wall button, and texts if a move doesn't finish. Without a reading from the tilt sensor it won't press the button (a press toggles the door) and texts instead. Uses the Garage Door driver.
- **Door Activity** - Tracks open/close events on chosen doors (any contact sensor, garage doors included): a log on the hub (shown on the app page, capped at a set size), a view-only **Door Activity Status** device (last event, doors open now, and a `tile` attribute with recent events that stays under the classic dashboard's 1024-character limit), and optionally Google Calendar, where each open-to-close cycle becomes one event. Calendar access uses a Google Cloud service account key pasted on the app page (the calendar is shared with its email); writes are queued and retried, so an outage delays events instead of losing them.
- **Lock Codes** - Lock codes per person, each on their own locks and slot: always on, or on only during events in a Google "Lock Schedules" calendar whose titles list people, comma-separated (read through the calendar's private iCal address; recurring and all-day events supported). Texts when calendar codes go on and off, when an event names someone not set up, when a lock fails to save a code, and when the calendar can't be read. Replaces Lock Code Manager for calendar-scheduled people, which another app can't switch on or off.

Each app keeps its own settings on its own page. Hub variables are used only for values shared
across apps or dashboards (the published outputs above).

## Drivers

- **Door Activity Status** - View-only status device created by Door Activity: lastEvent, openDoors, openCount and a dashboard `tile`.
- **Garage Door** - Child device created by Garage Doors: GarageDoorControl and ContactSensor, commands handled by the app.
- **Safety Status** - View-only status device created by Safety Monitor: intrusion monitoring Armed / Disarmed / Alert and the most serious active hazard (water leak, smoke, carbon monoxide). No commands, so it can't arm or disarm; meant for Google Home (query-only Modes trait) and dashboards.
- **FanSync Controller / FanSync Fan / FanSync Light** - Fanimation FanSync cloud integration. The controller reads Fanimation's information model (`/api:1/info-model`) and sets each device up from its model: fixed speed presets, breeze mode (speed "auto"), direction, Home Shield, fault codes, and a separate light device per light (e.g. TorchAire down and up lights) with dimming and color-temperature presets.
- **AirGradient Local** - Polls AirGradient ONE / Open Air monitors over the local API and reports corrected PM2.5, temperature and humidity, plus CO2, VOC/NOx indices and US AQI; sets AirGradient's recommended corrections on the monitor. A `tile` attribute shows AQI, category, temperature, humidity, PM2.5, CO2, VOC and NOx in one dashboard tile.
- **Stove Catalyst Probe** - Wood stove catalyst thermometer: a K-type probe read by an MCP9600 on an ESP32-C6, reporting over Zigbee (Analog Input cluster, since standard temperature reports stop at 327 °C). Catalyst temperature, catalyst status (inactive / active / too hot, with hysteresis, thresholds in preferences), the electronics box temperature, a calibration offset, an offline check, and automatic repair when reports stop (e.g. after a hub restart). Firmware: `firmware/stove-catalyst-probe`.
- **IKEA Tradfri Remote Control (E1810) - Power Hold** - E1810 five-button remote driver that reports holding the Power button as "held 1" (stock drivers misreport it as a Prev press).

## Firmware

- **firmware/stove-catalyst-probe** - Arduino sketch for the Stove Catalyst Probe (SparkFun Thing Plus ESP32-C6 + Qwiic MCP9600), a Zigbee router. Needs arduino-esp32 core 3.3.x and the SparkFun MCP9600 library:

```
arduino-cli compile -u -p <port> -b esp32:esp32:sparkfun_esp32c6_thing_plus:ZigbeeMode=zczr,PartitionScheme=zigbee_zczr firmware/stove-catalyst-probe
```

  Pairing with Hubitat needs the board close to the hub (or a router). Hold BOOT for 3 s to leave the network. After a full flash erase the board can rejoin on its own but loses its bindings: press Configure on the device.

## Releasing

Commit code changes, then run `scripts/release.sh MAJOR.MINOR.PATCH`. It runs the tests, sets the version in `packageManifest.json`, points every app and driver `location` at the new tag (`refs/tags/vX.Y.Z/...`), commits, tags `vX.Y.Z` and pushes both. Then use HPM → Update (and Modify for new optional components).

Tag URLs keep HPM from installing stale code: raw.githubusercontent.com caches each URL for up to 5 minutes and can't be purged, so a branch URL can serve the old file right after a push; a new tag's URLs have nothing cached.

## Build checks and tests

```
./gradlew test
```

- **Compile checks** (`test/CompileSpec.groovy`) - every `.groovy` file at the repo root is compiled inside [hubitat_ci](https://github.com/biocomp/hubitat_ci)'s emulated Hubitat sandbox (no threads, exec, reflection, custom classes, `println`), apps' definitions and pages are validated, and every import is checked against the hub's class allowlist (`test/support/ImportPolicy.groovy`). New files are picked up automatically.
- **Unit tests** (`test/*Spec.groovy`, Spock) - the apps' decision logic and the drivers' protocol handling, run against fake devices and a fake hub (`test/support`). Fixtures in `test/fixtures` are captured from real devices and Fanimation's cloud.
- **CI** - `.github/workflows/build.yml` runs the same on every push and pull request.

Requirements: a JDK 17+ to run Gradle, and JDK 11 for the tests (hubitat_ci 0.17 needs Groovy 2.5,
which doesn't run on JDK 16+). Point Gradle at the JDK 11 install, e.g. in `~/.gradle/gradle.properties`:

```
org.gradle.java.installations.paths=/opt/homebrew/opt/openjdk@11
```

hubitat_ci (2021) predates some current Hubitat features, so a few of its checks are relaxed or
shimmed; each is documented at the top of `test/CompileSpec.groovy`.
