/**
 * Bathroom Humidity Fans — Hubitat App (one install for every bathroom)
 *
 * Each bathroom's humidity sensor is compared to one reference sensor elsewhere in the house
 * (e.g. the AirGradient indoor monitor). The difference ("delta", in %RH) drives that
 * bathroom's fan. When both sensors report temperature, the reference is first converted to
 * the %RH the same air would read at the bathroom's temperature (Magnus formula): a bathroom
 * 9°F colder than the reference room otherwise reads ~13 points "more humid" with no shower.
 *
 * Per bathroom:
 *   - Auto on:   delta rises to bathFanStartDelta or more and the fan is off -> fan on.
 *   - Fast rise: bathroom humidity climbs bathFanRiseDelta or more within bathFanRiseMinutes
 *                (a shower starting) while delta is above bathFanStopDelta -> fan on, without
 *                waiting for the full start delta. Set the rise to 0 to turn this off.
 *   - Hold on:   while delta is above bathFanStopDelta, an "off" (paddle or remote) is
 *                refused: the fan comes straight back on, and for paddle presses the
 *                switch's LED blinks to show the press was heard.
 *   - Override:  a second off within bathFanOverrideSeconds of a refused one is obeyed,
 *                and the fan is left alone until delta drops back to bathFanStopDelta.
 *   - Auto off:  once delta is back within bathFanStopDelta, a fan the app turned on or
 *                held on is switched off. A fan you turned on yourself and never tried to
 *                turn off is left alone.
 *   - Time limit: the app stops holding/auto-running a fan after bathFanMaxMinutes,
 *                and turns it off if it was holding it. A fan turned on by hand (paddle,
 *                Google, a rule) is also turned off after bathFanMaxMinutes.
 *
 * If a bathroom's sensor or the reference has no reading (or the reference reports offline),
 * the app neither starts nor holds that fan: it fails open, back to a plain switch.
 *
 * Control switch (optional, per bathroom): these fans ramp up slowly after power is cut, so
 * refusing an off by turning the fan back on still stops it for ~30 s. With a control switch,
 * a virtual switch stands in for the fan and the wall switch runs in Zooz smart bulb mode
 * (paddle disconnected from the load, scene events on). Paddle presses arrive as button
 * events and every on/off goes through the app, so a refused off never touches the fan.
 * The app keeps the fan switch (the relay) matching the control switch; the setup steps are
 * on the app page.
 *
 * LED blink: Zooz switches (jtp10181 drivers) have no LED-blink command (flash() cycles
 * the load), so the app alternates the LED mode On/Off and then restores the chosen
 * normal mode. For a ZEN30, pick the ZEN30 itself as the LED device and "Relay".
 *
 * Thresholds and timings are shared by all bathrooms (Settings section). Each bathroom's
 * state lives in state."b<n>"; timers are per-bathroom deadlines checked by one schedule.
 * Replaces the one-instance-per-bathroom "Bathroom Humidity Fan" app (Nov 2026).
 */

definition(
	name: "Bathroom Humidity Fans",
	namespace: "djkoser",
	author: "David Koser",
	description: "Runs bathroom fans from humidity relative to a reference sensor, refuses off while humid, blinks the switch LED",
	category: "Convenience",
	iconUrl: "", iconX2Url: "",
	importUrl: "https://raw.githubusercontent.com/djkoser/hubitat/refs/heads/main/bathroom-humidity-fans.groovy",
	singleThreaded: true   // sensors and switches can report at once
)

preferences { page(name: "mainPage") }

@groovy.transform.Field static final int MAX_BATHROOMS = 6

// Shared settings: name: [default, short title, description]
@groovy.transform.Field static final Map PARAMS = [
	bathFanStartDelta:      [10, "Start delta (%RH)", "Turn the fan on when the bathroom is this much above the reference."],
	bathFanStopDelta:       [3,  "Stop delta (%RH)", "The fan may turn off once the bathroom is back within this much of the reference."],
	bathFanRiseDelta:       [5,  "Fast-rise trigger (%RH)", "Turn the fan on early when the bathroom rises this much within the rise window (0 = off)."],
	bathFanRiseMinutes:     [5,  "Rise window (minutes)", "The period over which the fast rise is measured."],
	bathFanMaxMinutes:      [60, "Time limit (minutes)", "After this long the app turns the fan off: one it started or held on, and one turned on by hand (paddle, Google, a rule)."],
	bathFanOverrideSeconds: [10, "Override window (seconds)", "A second off within this long of a refused one forces the fan off until it's dry."],
	bathFanLedBlinks:       [3,  "LED blinks", "How many times the switch LED blinks when an off is refused."],
]

private String small(String t) { "<br><small style='color:#666'>${t}</small>" }

def mainPage() {
	dynamicPage(name: "mainPage", title: "", install: true, uninstall: true) {
		section("Reference") {
			input "refSensor", "capability.relativeHumidityMeasurement", title: "Reference sensor" + small("Humidity (and temperature) for the rest of the house."), required: true
			input "bathroomCount", "number", title: "Bathrooms" + small("How many bathrooms this app runs (1–${MAX_BATHROOMS})."), range: "1..${MAX_BATHROOMS}", defaultValue: 1, required: true, submitOnChange: true
		}
		(1..count()).each { int i ->
			section(settings["bathName_${i}"] ?: "Bathroom ${i}") {
				input "bathName_${i}", "text", title: "Name", required: true, submitOnChange: true
				input "fan_${i}", "capability.switch", title: "Exhaust fan", required: true
				input "control_${i}", "capability.switch", title: "Control switch (virtual)" + small("Optional, recommended: a virtual switch that stands in for the fan, so a refused off never stops it. See \"Instant on/off\" below; leave blank to run the fan switch directly."), required: false, submitOnChange: true
				if (settings["control_${i}"]) {
					input "paddleType_${i}", "enum", title: "Fan switch buttons", options: [["updown": "Up/down paddle (ZEN71/72/76/77)"], ["toggle": "Single button (ZEN30 relay)"]], defaultValue: "updown", required: true
					String w = proxyWarning(i)
					if (w) paragraph "<span style='color:#b00'>${w}</span>"
				}
				input "bathSensor_${i}", "capability.relativeHumidityMeasurement", title: "Humidity sensor", required: true
				input "ledDevice_${i}", "capability.switch", title: "LED device" + small("The switch whose LED blinks when an off is refused; blank = the fan switch."), required: false
				input "ledChannel_${i}", "enum", title: "LED channel" + small("ZEN30: Relay for the fan. Blank for single switches."), options: ["", "Relay", "Dimmer"], defaultValue: "", required: false
				input "ledNormalMode_${i}", "enum", title: "LED mode after blinking", options: ["Default", "Reverse", "Off", "On"], defaultValue: "Default"
				if (app.id && settings["fan_${i}"] && settings["bathSensor_${i}"]) paragraph statusText(i)
			}
		}
		boolean allProxied = (1..count()).every { settings["control_${it}"] }
		section("Instant on/off: a control switch per bathroom", hideable: true, hidden: allProxied) {
			paragraph setupText()
		}
		section("Settings (all bathrooms)") {
			PARAMS.each { n, d -> input n, "number", title: d[1] + small(d[2]), defaultValue: d[0], required: false }
		}
		section("Logging") {
			input "logEnable", "bool", title: "Debug logging" + small("Turns itself off after 30 minutes."), defaultValue: false
		}
	}
}

// ── Lifecycle ────────────────────────────────────────────────────────────────

def installed() { initialize() }
def updated()   { unsubscribe(); unschedule(); initialize() }
def uninstalled() { }

def initialize() {
	if (logEnable) runIn(1800, "logsOff")
	// Drop state for bathrooms that were removed
	((count() + 1)..MAX_BATHROOMS).each { state.remove("b${it}".toString()) }
	subscribe(refSensor, "humidity", "refHandler")
	bathrooms().each { int i ->
		subscribe(bathSensor(i), "humidity", "humidityHandler")
		subscribe(control(i), "switch", "fanHandler")
		if (proxied(i)) {
			subscribe(fan(i), "switch", "relayHandler")
			subscribe(fan(i), "pushed", "buttonHandler")
			subscribe(fan(i), "doubleTapped", "buttonHandler")
		}
		evaluate(i)
	}
	scheduleDeadlineCheck()
}

def logsOff() { app.updateSetting("logEnable", [value: "false", type: "bool"]) }

// ── Bathrooms ────────────────────────────────────────────────────────────────

private int count() { Math.max(1, Math.min(MAX_BATHROOMS, ((settings.bathroomCount ?: 1) as Integer))) }
private List<Integer> bathrooms() { (1..count()).findAll { fan(it) && bathSensor(it) } }
private fan(int i)        { settings["fan_${i}"] }            // the wall switch that powers the fan
private control(int i)    { settings["control_${i}"] ?: fan(i) } // what people and the app switch
private boolean proxied(int i) { settings["control_${i}"] && settings["control_${i}"].id?.toString() != fan(i)?.id?.toString() }
private bathSensor(int i) { settings["bathSensor_${i}"] }
private String name(int i) { settings["bathName_${i}"] ?: "Bathroom ${i}" }

private Integer bathroomFor(evt, String role) {
	bathrooms().find { int i ->
		def d = role == "fan" ? fan(i) : role == "control" ? control(i) : bathSensor(i)
		d?.id?.toString() == evt.deviceId?.toString()
	}
}

// Per-bathroom state, in state."b<n>":
//   holding    – app owns the fan (auto-started it or refused an off); turns it off when dry
//   holdSince  – when holding began; holdUntil – its time-limit deadline
//   manualUntil – time-limit deadline for a fan turned on by hand (not held by the app)
//   override   – user forced it off; leave the fan alone until dry
//   expired    – time limit reached; leave the fan alone until dry
//   refusedAt  – last refused off (for the double-press override)
//   rh         – recent bathroom readings [[time, %RH], ...] for the rate-of-rise trigger
//   expect     – [value, until]: the switch event our own on()/off() will produce, ignored
//                so the app doesn't react to itself (an opposite event is still handled)
//   relayExpect – the same for the fan switch, when a control switch stands in for it
//   buttonAt   – last paddle press (control switch only)
//   blinkStep / blinkTotal – LED blink progress
private Map st(int i) { (state["b${i}".toString()] ?: [:]) as Map }
private void save(int i, Map s) { state["b${i}".toString()] = s }

// ── Humidity ─────────────────────────────────────────────────────────────────

private BigDecimal delta(int i) {
	def b = num(bathSensor(i)?.currentValue("humidity"))
	def r = refHumidity(i)
	if (b == null || r == null) return null
	if (refSensor.hasAttribute("healthStatus") && refSensor.currentValue("healthStatus") == "offline") return null
	return b - r
}

// Reference %RH converted to the bathroom's temperature (same moisture, different air
// temperature), or the raw reference reading when either temperature is unavailable.
private BigDecimal refHumidity(int i) {
	def r = num(refSensor?.currentValue("humidity"))
	if (r == null) return null
	def tb = celsius(bathSensor(i)?.currentValue("temperature"))
	def tr = celsius(refSensor?.currentValue("temperature"))
	if (tb == null || tr == null) return r
	double adj = r.toDouble() * satPressure(tr) / satPressure(tb)
	return new BigDecimal(Math.min(adj, 100d)).setScale(1, BigDecimal.ROUND_HALF_UP)
}

private Double celsius(v) {
	def t = num(v)
	if (t == null) return null
	return location?.temperatureScale == "C" ? t.toDouble() : (t.toDouble() - 32d) * 5d / 9d
}

private double satPressure(double c) { 6.112d * Math.exp(17.62d * c / (243.12d + c)) }

private boolean humid(int i) { def d = delta(i); d != null && d > param("bathFanStopDelta") }

def humidityHandler(evt) { def i = bathroomFor(evt, "sensor"); if (i) evaluate(i) }
def refHandler(evt) { bathrooms().each { evaluate(it) } }

// Bathroom readings over the rise window, plus the last one before it (the value at the
// window's start, since sensors report on change)
private void recordHumidity(int i, Map s) {
	def v = num(bathSensor(i)?.currentValue("humidity"))
	if (v == null) return
	long t = now()
	long cutoff = t - ((param("bathFanRiseMinutes") * 60000) as Long)
	def rh = (s.rh ?: []) + [[t, v]]
	def before = rh.findAll { (it[0] as Long) <= cutoff }
	s.rh = (before ? [before.last()] : []) + rh.findAll { (it[0] as Long) > cutoff }
}

// How far the bathroom has risen over the window: current reading minus the lowest
// reading in it (including the value at its start)
private BigDecimal rise(Map s) {
	def rh = s.rh
	if (!rh || rh.size() < 2) return null
	return num(rh.last()[1]) - rh.collect { num(it[1]) }.min()
}

def evaluate(int i) {
	Map s = st(i)
	recordHumidity(i, s)
	def d = delta(i)
	def fanDev = control(i)
	if (logEnable) log.debug "${name(i)}: delta=${d} holding=${s.holding} override=${s.override} expired=${s.expired}"
	if (d == null) {
		// No usable reading: stop managing the fan (fail open)
		if (s.holding) log.warn "${name(i)}: humidity reading unavailable; releasing the fan"
		s.holding = false
	} else if (d <= param("bathFanStopDelta")) {
		// Dry again: finish any hold, clear override/expiry
		if (s.holding && fanDev.currentValue("switch") == "on") {
			log.info "${name(i)}: humidity back within ${param('bathFanStopDelta')}% of reference; fan off"
			fanOff(i, s)
		}
		s.holding = false; s.override = false; s.expired = false; s.holdUntil = null
	} else if (!(s.override || s.expired || fanDev.currentValue("switch") == "on")) {
		boolean start = false
		if (d >= param("bathFanStartDelta")) {
			log.info "${name(i)}: humidity ${d.setScale(1, BigDecimal.ROUND_HALF_UP)}% above reference; fan on"
			start = true
		} else {
			def r = rise(s)
			def riseDelta = param("bathFanRiseDelta")
			if (riseDelta > 0 && r != null && r >= riseDelta) {
				log.info "${name(i)}: humidity rose ${r.setScale(1, BigDecimal.ROUND_HALF_UP)}% in ${param('bathFanRiseMinutes')} min " +
						 "(${d.setScale(1, BigDecimal.ROUND_HALF_UP)}% above reference); fan on"
				start = true
			}
		}
		if (start) { startHolding(s); fanOn(i, s) }
	}
	save(i, s)
}

// Switch events from the control switch (the fan switch itself when there's no control switch)
def fanHandler(evt) {
	def i = bathroomFor(evt, "control")
	if (!i) return
	Map s = st(i)
	def ex = s.expect
	if (ex && evt.value == ex.value && now() < (ex.until as Long)) { s.remove("expect"); save(i, s); return }
	if (evt.value == "on") {
		if (proxied(i)) relay(i, s, "on")
		startManual(i, s)
	} else {
		s.manualUntil = null
		offRequest(i, s, evt.type == "physical" && !proxied(i))
	}
	save(i, s)
}

// Someone asked for the fan to be off: allow it, or refuse it while humid
private void offRequest(int i, Map s, boolean physical) {
	if (!humid(i) || s.override || s.expired) {
		s.holding = false
		if (proxied(i)) setFan(i, s, "off")
		return
	}
	def window = (param("bathFanOverrideSeconds") * 1000) as Long
	if (s.refusedAt && now() - (s.refusedAt as Long) <= window) {
		forceOff(i, s, "second off within ${param('bathFanOverrideSeconds')}s")
		return
	}
	log.info "${name(i)}: off ${physical ? 'pressed' : 'requested'} but still ${delta(i).setScale(1, BigDecimal.ROUND_HALF_UP)}% above reference; keeping the fan on"
	s.refusedAt = now()
	if (!s.holding) startHolding(s)
	setFan(i, s, "on")
	if (physical) blinkLed(i)
}

// Off now; if it's humid, leave the fan alone until it's dry
private void forceOff(int i, Map s, String why) {
	if (humid(i)) {
		log.info "${name(i)}: ${why}; fan off until the humidity clears"
		s.override = true
	}
	s.holding = false; s.refusedAt = null; s.holdUntil = null
	if (proxied(i)) setFan(i, s, "off")
}

// Paddle presses on a fan switch in smart bulb mode (control switch only)
def buttonHandler(evt) {
	def i = bathroomFor(evt, "fan")
	if (!i || !proxied(i) || !(evt.name in ["pushed", "doubleTapped"])) return
	Map s = st(i)
	int b = (num(evt.value) ?: 0) as Integer
	boolean dbl = evt.name == "doubleTapped"
	boolean isOn = control(i).currentValue("switch") == "on"
	String act = null
	if (settings["paddleType_${i}"] == "toggle") {
		if (b == 1) act = dbl ? (isOn ? "force" : "on") : (isOn ? "off" : "on")
	} else {
		if (b == 1) act = "on"
		else if (b == 2) act = dbl ? "force" : "off"
	}
	if (logEnable) log.debug "${name(i)}: button ${b} ${evt.name} -> ${act ?: 'ignored'}"
	if (!act) return
	s.buttonAt = now()
	if (act == "on") {
		if (!isOn) log.info "${name(i)}: on pressed"
		setFan(i, s, "on")
		if (!isOn) startManual(i, s)
	} else if (act == "force") {
		forceOff(i, s, "double-tapped off")
	} else {
		offRequest(i, s, true)
	}
	save(i, s)
}

// Fan switch (relay) events when a control switch stands in for it: our own commands are
// ignored; anything else switched the fan directly, so pass it to the control switch
def relayHandler(evt) {
	def i = bathroomFor(evt, "fan")
	if (!i || !proxied(i)) return
	Map s = st(i)
	def ex = s.relayExpect
	if (ex && evt.value == ex.value && now() < (ex.until as Long)) { s.remove("relayExpect"); save(i, s); return }
	// A paddle press can also report on/off if the switch isn't set to stay quiet; the button event handles it
	if (s.buttonAt && now() - (s.buttonAt as Long) < 3000) return
	if (evt.value != control(i).currentValue("switch")) {
		log.info "${name(i)}: ${fan(i).displayName} switched ${evt.value} directly; passing it to ${control(i).displayName}"
		evt.value == "on" ? control(i).on() : control(i).off()
	}
}

// ── Time limit ───────────────────────────────────────────────────────────────

private void startHolding(Map s) {
	s.manualUntil = null
	s.holding = true
	s.holdSince = now()
	s.holdUntil = now() + ((param("bathFanMaxMinutes") * 60000) as Long)
	scheduleDeadlineCheck(s.holdUntil as Long)
}

// One schedule for every bathroom's deadline: runs at the earliest pending one
private void scheduleDeadlineCheck(Long extra = null) {
	def due = bathrooms().collectMany { Map b = st(it); [b.holdUntil, b.manualUntil] }.findAll { it != null }.collect { it as Long }
	if (extra != null) due << extra
	if (!due) return
	long secs = Math.max(1L, (long) Math.ceil((due.min() - now()) / 1000d))
	runIn(secs, "checkTimeLimits", [overwrite: true])
}

def checkTimeLimits() {
	bathrooms().each { int i ->
		Map s = st(i)
		if (s.holding && s.holdUntil != null && now() >= (s.holdUntil as Long)) {
			log.warn "${name(i)}: still humid after ${param('bathFanMaxMinutes')} minutes; turning the fan off and leaving it alone until it's dry"
			s.holding = false; s.expired = true; s.holdUntil = null
			fanOff(i, s)
			save(i, s)
		} else if (s.manualUntil != null && now() >= (s.manualUntil as Long)) {
			s.manualUntil = null
			if (!s.holding && control(i).currentValue("switch") == "on") {
				log.info "${name(i)}: turned on by hand ${param('bathFanMaxMinutes')} minutes ago; fan off"
				if (humid(i)) s.expired = true   // don't restart it until it's dry
				fanOff(i, s)
			}
			save(i, s)
		}
	}
	scheduleDeadlineCheck()
}

// A fan turned on by hand (not by the app holding it) gets the same time limit
private void startManual(int i, Map s) {
	if (s.holding) return
	s.manualUntil = now() + ((param("bathFanMaxMinutes") * 60000) as Long)
	scheduleDeadlineCheck(s.manualUntil as Long)
}

private void fanOn(int i, Map s)  { setFan(i, s, "on") }
private void fanOff(int i, Map s) { setFan(i, s, "off") }

// Switch the control switch and, behind it, the fan switch
private void setFan(int i, Map s, String v) {
	def c = control(i)
	if (v == "off") s.manualUntil = null
	if (c.currentValue("switch") != v || !proxied(i)) {
		s.expect = [value: v, until: now() + 5000]
		v == "on" ? c.on() : c.off()
	}
	if (proxied(i)) relay(i, s, v)
}

private void relay(int i, Map s, String v) {
	s.relayExpect = [value: v, until: now() + 5000]
	v == "on" ? fan(i).on() : fan(i).off()
}

// ── LED blink ────────────────────────────────────────────────────────────────

private ledDev(int i) { settings["ledDevice_${i}"] ?: fan(i) }

private void blinkLed(int i) {
	def dev = ledDev(i)
	if (!dev.hasCommand("setLEDMode")) { if (logEnable) log.debug "${dev.displayName} has no setLEDMode; no blink"; return }
	Map s = st(i)
	s.blinkStep = 0
	s.blinkTotal = ((param("bathFanLedBlinks") as Integer) * 2)
	save(i, s)
	blinkStep([i: i])
}

def blinkStep(Map data) {
	int i = data.i as Integer
	Map s = st(i)
	def dev = ledDev(i)
	int step = (s.blinkStep ?: 0) as Integer
	int total = (s.blinkTotal ?: 6) as Integer
	String channel = settings["ledChannel_${i}"]
	String mode = step >= total ? (settings["ledNormalMode_${i}"] ?: "Default") : (step % 2 == 0 ? "On" : "Off")
	if (channel) dev.setLEDMode(channel, mode) else dev.setLEDMode(mode)
	if (step >= total) return
	s.blinkStep = step + 1
	save(i, s)
	runInMillis(700, "blinkStep", [data: [i: i], overwrite: false])
}

// ── Helpers ──────────────────────────────────────────────────────────────────

private String statusText(int i) {
	Map s = st(i)
	def d = delta(i)
	def r = rise(s)
	def fmt1 = { v -> v != null ? v.setScale(1, BigDecimal.ROUND_HALF_UP) + "%" : "—" }
	"<b>Now:</b> ${num(bathSensor(i)?.currentValue('humidity')) ?: '—'}% vs reference ${refHumidity(i) ?: '—'}% at this room's temperature " +
	"(${num(refSensor?.currentValue('humidity')) ?: '—'}% raw)  <b>Delta:</b> ${fmt1(d)}  " +
	"<b>Rise (${param('bathFanRiseMinutes')} min):</b> ${fmt1(r)}<br><b>State:</b> ${stateText(i, s)}"
}

private String proxyWarning(int i) {
	def c = settings["control_${i}"], f = fan(i)
	if (!f) return null
	if (c.id?.toString() == f.id?.toString()) return "The control switch must be a separate virtual switch, not the fan switch."
	if (!f.hasAttribute("pushed")) return "${f.displayName} doesn't report button presses, so the paddle can't reach the app. Use a driver with scene events (ZEN30: the relay child, Generic Component Central Scene Switch)."
	return null
}

private String setupText() {
	"These fans ramp up slowly once their power is cut, so an off the app refuses still stops the fan for about 30 seconds before it comes back. " +
	"A control switch fixes that: a virtual switch stands in for the fan, the wall switch's paddle is disconnected from the fan (Zooz \"smart bulb mode\"), " +
	"and every press comes to the app as a button press. The app decides, and a refused off never touches the fan.<br><br>" +
	"<b>Setup, per bathroom</b><ol>" +
	"<li>Devices → Add Device → Virtual → <i>Virtual Switch</i>, named e.g. \"Master Shower Fan Control\". Pick it as that bathroom's <b>Control switch</b> above and choose the button type.</li>" +
	"<li>On the fan switch's device page, set these and click <b>Save Preferences</b>:<ul>" +
	"<li><b>ZEN71/72/76/77:</b> Scene Control Events = <i>Enabled</i>; Smart Bulb Mode - Load Control = <i>Disable Paddle Control</i>; Smart Bulb - On/Off when Paddle Disabled = <i>Doesn't Report Status or Change LED</i>.</li>" +
	"<li><b>ZEN30</b> (fan on the relay; set these on the ZEN30 parent device): Relay Scene Control Events = <i>Enabled</i>; Relay Smart Bulb - Load Control = <i>Disable Paddle Control</i>; Relay Smart Bulb - When Paddle Disabled = <i>Doesn't Report Status or Change LED</i>. Pick the relay child as the Exhaust fan.</li>" +
	"</ul>Don't choose <i>Disable Paddle and Z-Wave Control</i>: the app runs the fan over Z-Wave.</li>" +
	"<li>Point Google Home, dashboards and rules (e.g. the Bedtime scene) at the control switch instead of the fan switch. Anything that still switches the fan directly gets the old behavior.</li>" +
	"</ol><b>Buttons</b>: up = on; down = off, refused while humid (the LED blinks); double-tap down, or a second down within the override window, = off until it's dry. " +
	"Single button (ZEN30 relay): press = on/off; double-press = off until it's dry. Presses still work when the humidity readings are unavailable.<br><br>" +
	"<b>Note:</b> with the paddle disabled, the wall switch only works while the hub is running this app. If you remove the app or clear a control switch, set Load Control back to <i>Enable Paddle and Z-Wave</i>."
}

private String stateText(int i, Map s) {
	if (s.override) return "forced off by double press; waiting for humidity to clear"
	if (s.expired)  return "time limit reached; waiting for humidity to clear"
	if (s.holding)  return "holding the fan on since ${new Date(s.holdSince as Long).format('h:mm a', location.timeZone)}"
	if (s.manualUntil) return "turned on by hand; off at ${new Date(s.manualUntil as Long).format('h:mm a', location.timeZone)}"
	return humid(i) ? "humid, fan not held (not turned off yet)" : "idle"
}

private BigDecimal param(String name) {
	def v = settings[name]
	try { if (v != null && v.toString() != "") return new BigDecimal(v.toString()) } catch (e) { }
	return new BigDecimal(PARAMS[name][0].toString())
}

private BigDecimal num(v) {
	if (v == null) return null
	try { return new BigDecimal(v.toString()) } catch (e) { return null }
}
