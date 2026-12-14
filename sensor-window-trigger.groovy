/**
 * Sensor Window Trigger — Hubitat App (install once per use)
 *
 * Runs its actions only when every chosen sensor (or at least a set number of them) triggers
 * within a time window: e.g. two motion sensors at opposite ends of a hallway, or a door
 * contact plus a motion sensor, so one false trip from a single sensor does nothing.
 *
 *   - Sensors: any mix of motion, contact, vibration, water, presence, switch, lock and
 *     button devices; for each type you choose which state counts as "triggered".
 *   - Window: all of them (or "how many") must trigger within this many seconds of each
 *     other. A sensor counts once however many times it trips inside the window.
 *   - Still triggered (optional): a sensor only counts while it is still in its triggered
 *     state, e.g. a door that opened and closed again no longer counts.
 *   - Order (optional): the first sensor must trigger first, e.g. the outside door before
 *     the inside motion sensor.
 *   - Actions: turn switches on (optionally back off after a time; a switch that was already
 *     on, or that someone turns on by hand meanwhile, stays on), turn switches off,
 *     send a notification. A virtual switch here lets Rule Machine or Google Home do more.
 *   - Cooldown: after firing, ignores triggers for this long.
 *   - Restrictions: only between two times of day (a clock time, or sunrise/sunset with an
 *     offset; windows past midnight work), only in chosen modes, and/or only while an enable
 *     switch is on.
 *
 * Once the actions run, the window starts over: every sensor must trigger again.
 */

definition(
	name: "Sensor Window Trigger",
	namespace: "djkoser",
	author: "David Koser",
	description: "Runs actions only when all (or N) chosen sensors trigger within a time window",
	category: "Convenience",
	iconUrl: "", iconX2Url: "",
	importUrl: "https://raw.githubusercontent.com/djkoser/hubitat/refs/heads/main/sensor-window-trigger.groovy",
	singleThreaded: true   // several sensors can report at once
)

preferences { page(name: "mainPage") }

// type: [capability, attribute, title, triggered-state options]
@groovy.transform.Field static final Map TYPES = [
	motion:       ["motionSensor",       "motion",       "Motion sensors",        ["active", "inactive"]],
	contact:      ["contactSensor",      "contact",      "Contact sensors",       ["open", "closed"]],
	acceleration: ["accelerationSensor", "acceleration", "Vibration sensors",     ["active", "inactive"]],
	water:        ["waterSensor",        "water",        "Water sensors",         ["wet", "dry"]],
	presence:     ["presenceSensor",     "presence",     "Presence sensors",      ["present", "not present"]],
	switch:       ["switch",             "switch",       "Switches",              ["on", "off"]],
	lock:         ["lock",               "lock",         "Locks",                 ["unlocked", "locked"]],
	button:       ["pushableButton",     "pushed",       "Buttons (any push)",    null],
]

private String small(String t) { "<br><small style='color:#666'>${t}</small>" }

def mainPage() {
	dynamicPage(name: "mainPage", title: "", install: true, uninstall: true) {
		section() {
			label title: "Name this trigger", required: true
		}
		section("Sensors") {
			paragraph "<small>Pick the sensors that must all trigger. Mix types freely.</small>"
			TYPES.each { String k, List t ->
				input "sensors_${k}", "capability.${t[0]}", title: t[2], multiple: true, required: false, submitOnChange: true
				if (settings["sensors_${k}"] && t[3]) {
					input "state_${k}", "enum", title: "  …count as triggered when", options: t[3], defaultValue: t[3][0], required: true
				}
			}
		}
		section("Window") {
			int n = allSensors().size()
			input "windowSeconds", "number", title: "Time window (seconds)" + small("Every sensor must trigger within this long of each other."), range: "1..86400", defaultValue: 30, required: true
			input "requiredCount", "number", title: "How many must trigger" + small("Blank = all ${n ?: ''} of them. A lower number fires when any that many trigger."), range: "1..${Math.max(n, 1)}", required: false
			input "stillTriggered", "bool", title: "Only count sensors still triggered" + small("A sensor that has already gone back (door closed again, motion inactive) no longer counts. Not used for buttons."), defaultValue: false
			if (n > 1) input "firstSensor", "enum", title: "Must trigger first (optional)" + small("Only start the window when this sensor triggers; the others must follow within the window."), options: allSensors().collectEntries { [(it.id.toString()): it.displayName] }, required: false
			input "cooldownSeconds", "number", title: "Cooldown (seconds)" + small("After the actions run, ignore triggers for this long."), range: "0..86400", defaultValue: 60, required: false
		}
		section("Actions") {
			input "switchesOn", "capability.switch", title: "Turn these on", multiple: true, required: false, submitOnChange: true
			if (switchesOn) input "autoOffSeconds", "number", title: "  …and back off after (seconds)" + small("0 or blank = leave them on. Only switches this app turned on go back off: one that was already on, or that someone turns on meanwhile, stays on until turned off."), range: "0..86400", required: false
			input "switchesOff", "capability.switch", title: "Turn these off", multiple: true, required: false
			input "notifiers", "capability.notification", title: "Notify", multiple: true, required: false, submitOnChange: true
			if (notifiers) input "message", "text", title: "  …with this message" + small("%sensors% = the sensors that triggered."), required: false, defaultValue: "%name%: %sensors% triggered"
			paragraph "<small>For anything else, turn on a virtual switch here and use it as a Rule Machine trigger.</small>"
		}
		section("Restrictions") {
			input "timeRestrict", "bool", title: "Only during certain hours", defaultValue: false, submitOnChange: true
			if (settings.timeRestrict) {
				["start": "From", "end": "Until"].each { String k, String label ->
					input "${k}Type", "enum", title: "  ${label}", options: ["time": "A time", "sunrise": "Sunrise", "sunset": "Sunset"], defaultValue: "time", required: true, submitOnChange: true, width: 4
					if ((settings["${k}Type"] ?: "time") == "time") input "${k}Time", "time", title: "  …at", required: true, width: 4
					else input "${k}Offset", "number", title: "  …offset (minutes)" + small("Negative = before."), range: "-720..720", defaultValue: 0, required: false, width: 4
				}
				paragraph "<small>The window can cross midnight (e.g. sunset until 7:00 AM). Triggers outside it are ignored.</small>"
			}
			input "modes", "mode", title: "Only in these modes", multiple: true, required: false
			input "enableSwitch", "capability.switch", title: "Only while this switch is on", required: false
		}
		if (app.id) section("Status") {
			paragraph statusText()
			input "testActions", "button", title: "Run the actions now"
			input "clearWindow", "button", title: "Clear the window"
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
	state.trig = [:]
	TYPES.each { String k, List t ->
		if (settings["sensors_${k}"]) subscribe(settings["sensors_${k}"], t[1], "sensorHandler")
	}
	if (switchesOn) subscribe(switchesOn, "switch", "switchHandler", [filterEvents: false])
}

// A switch turned on by anyone but this app (wall switch, dashboard, Google) stays on:
// drop it from the pending auto-off. Turned off: nothing left to do for it.
def switchHandler(evt) {
	List ids = (state.autoOffIds ?: []) as List
	String id = evt.deviceId.toString()
	if (!ids.contains(id)) return
	boolean ours = evt.value == "on" && state.lastFired && now() - (state.lastFired as Long) < 5000L
	if (ours) return
	ids.remove(id)
	state.autoOffIds = ids
	if (logEnable) log.debug "${evt.displayName} turned ${evt.value} by hand; it won't be turned off automatically"
	if (!ids) unschedule("autoOff")
}

def logsOff() { app.updateSetting("logEnable", [value: "false", type: "bool"]) }

def appButtonHandler(String btn) {
	if (btn == "testActions") { log.info "${app.label}: running the actions (test)"; state.lastFired = now(); runActions(["test"]) }
	if (btn == "clearWindow") state.trig = [:]
}

// ── Sensors ──────────────────────────────────────────────────────────────────

private List allSensors() {
	List all = []
	TYPES.keySet().each { k -> (settings["sensors_${k}"] ?: []).each { d -> if (!all.any { it.id == d.id }) all << d } }
	return all
}

// The sensor's type key (the first type it was picked under that this attribute belongs to)
private String typeFor(evt) {
	TYPES.find { String k, List t -> t[1] == evt.name && (settings["sensors_${k}"] ?: []).any { it.id?.toString() == evt.deviceId?.toString() } }?.key
}

private boolean triggered(String k, value) {
	List opts = TYPES[k][3]
	if (!opts) return true   // buttons: any push
	return value?.toString() == (settings["state_${k}"] ?: opts[0])
}

private int needed() {
	int n = allSensors().size()
	def r = settings.requiredCount
	return (r && (r as Integer) > 0) ? Math.min(r as Integer, n) : n
}

def sensorHandler(evt) {
	String k = typeFor(evt)
	if (!k || !triggered(k, evt.value)) return
	String id = evt.deviceId.toString()
	long t = now()
	long window = ((settings.windowSeconds ?: 30) as Long) * 1000L
	Map trig = (state.trig ?: [:]) as Map
	trig = trig.findAll { t - (it.value as Long) <= window }   // drop triggers outside the window
	if (settings.firstSensor && id != settings.firstSensor.toString() && !trig.containsKey(settings.firstSensor.toString())) {
		if (logEnable) log.debug "${evt.displayName} triggered before the first sensor; ignored"
		state.trig = trig
		return
	}
	trig[id] = t
	state.trig = trig
	if (logEnable) log.debug "${evt.displayName} triggered (${counted(trig).size()}/${needed()} within ${settings.windowSeconds ?: 30}s)"

	List ids = counted(trig)
	if (ids.size() < needed()) return
	if (state.cooldownUntil && t < (state.cooldownUntil as Long)) {
		if (logEnable) log.debug "all triggered, but cooling down"
		return
	}
	String blocked = restriction()
	if (blocked) {
		log.info "${app.label}: all triggered, but ${blocked}"
		state.trig = [:]
		return
	}
	List names = allSensors().findAll { ids.contains(it.id.toString()) }*.displayName
	log.info "${app.label}: ${names.join(', ')} triggered within ${settings.windowSeconds ?: 30}s; running the actions"
	state.trig = [:]
	state.lastFired = t
	state.cooldownUntil = t + (((settings.cooldownSeconds ?: 0) as Long) * 1000L)
	runActions(names)
}

// Sensors that count now: triggered within the window and, if required, still triggered
private List counted(Map trig) {
	if (!settings.stillTriggered) return trig.keySet() as List
	trig.keySet().findAll { String id ->
		def d = allSensors().find { it.id.toString() == id }
		String k = TYPES.find { kk, t -> (settings["sensors_${kk}"] ?: []).any { it.id.toString() == id } }?.key
		!d || !TYPES[k][3] || triggered(k, d.currentValue(TYPES[k][1]))
	} as List
}

private String restriction() {
	if (!inTimeWindow()) return "it's outside ${timeWindowText()}"
	if (settings.modes && !(location.mode in settings.modes)) return "the mode is ${location.mode}"
	if (settings.enableSwitch && settings.enableSwitch.currentValue("switch") != "on") return "${settings.enableSwitch.displayName} is off"
	return null
}

// ── Time of day ──────────────────────────────────────────────────────────────

// Minutes after local midnight for "start" or "end", or null if not set up
private Integer boundMinutes(String k) {
	String type = settings["${k}Type"] ?: "time"
	TimeZone tz = location.timeZone ?: TimeZone.getDefault()
	if (type == "time") {
		String t = settings["${k}Time"]?.toString()
		def m = t =~ /(\d{1,2}):(\d{2})/   // "HH:mm", or an ISO string in hub-local time; the first h:mm is the time
		return m.find() ? (m.group(1) as Integer) * 60 + (m.group(2) as Integer) : null
	}
	Date sun = getSunriseAndSunset()?."${type}"
	if (!sun) return null
	Calendar c = Calendar.getInstance(tz)
	c.setTime(sun)
	int mins = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE) + ((settings["${k}Offset"] ?: 0) as Integer)
	return ((mins % 1440) + 1440) % 1440
}

private boolean inTimeWindow() {
	if (!settings.timeRestrict) return true
	Integer s = boundMinutes("start"), e = boundMinutes("end")
	if (s == null || e == null || s == e) return true   // incomplete or zero-length: don't block
	Calendar c = Calendar.getInstance(location.timeZone ?: TimeZone.getDefault())
	c.setTimeInMillis(now())
	int n = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
	return s < e ? (n >= s && n < e) : (n >= s || n < e)   // s > e: crosses midnight
}

private String clock(Integer mins) {
	if (mins == null) return "?"
	int h = mins.intdiv(60), m = mins % 60
	return "${h % 12 ?: 12}:${String.format('%02d', m)} ${h < 12 ? 'AM' : 'PM'}"
}

private String boundText(String k) {
	String type = settings["${k}Type"] ?: "time"
	if (type == "time") return clock(boundMinutes(k))
	int off = (settings["${k}Offset"] ?: 0) as Integer
	String base = type == "sunrise" ? "sunrise" : "sunset"
	return (off ? "${base} ${off > 0 ? '+' : '−'}${Math.abs(off)} min" : base) + " (${clock(boundMinutes(k))})"
}

private String timeWindowText() { "${boundText('start')} – ${boundText('end')}" }

// ── Actions ──────────────────────────────────────────────────────────────────

private void runActions(List names) {
	if (switchesOn) {
		List wereOff = switchesOn.findAll { it.currentValue("switch") != "on" }
		wereOff*.on()
		def off = settings.autoOffSeconds as Integer
		if (off && off > 0) {
			// Only what this app turned on goes back off; a pending auto-off is extended
			List ids = ((state.autoOffIds ?: []) as List) + wereOff.collect { it.id.toString() }
			state.autoOffIds = ids.unique()
			if (state.autoOffIds) runIn(off, "autoOff")
		}
	}
	if (switchesOff) switchesOff*.off()
	if (notifiers) {
		String msg = (settings.message ?: "%name%: %sensors% triggered")
			.replace("%name%", app.label ?: "Sensor Window Trigger")
			.replace("%sensors%", names.join(", "))
		notifiers*.deviceNotification(msg)
	}
}

def autoOff() {
	List ids = (state.autoOffIds ?: []) as List
	state.autoOffIds = []
	(switchesOn ?: []).findAll { ids.contains(it.id.toString()) && it.currentValue("switch") == "on" }*.off()
}

// ── Status ───────────────────────────────────────────────────────────────────

private String statusText() {
	long t = now()
	long window = ((settings.windowSeconds ?: 30) as Long) * 1000L
	Map trig = (state.trig ?: [:]) as Map
	List rows = allSensors().collect { d ->
		def at = trig[d.id.toString()]
		String s = at && t - (at as Long) <= window ? "<b>triggered ${((t - (at as Long)) / 1000) as Integer}s ago</b>" : "waiting"
		"${d.displayName}: ${s}"
	}
	String last = state.lastFired ? new Date(state.lastFired as Long).format("MMM d h:mm:ss a", location.timeZone) : "never"
	String r = restriction()
	return rows.join("<br>") + "<br><b>Needs:</b> ${needed()} of ${allSensors().size()} within ${settings.windowSeconds ?: 30}s" +
		(settings.timeRestrict ? "<br><b>Active:</b> ${timeWindowText()}" : "") +
		"<br><b>Last fired:</b> ${last}" + (r ? "<br><b>Paused:</b> ${r}" : "")
}
