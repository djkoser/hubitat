/**
 * Scenes — Hubitat App (install once)
 *
 * Every scene in one place, built from one pool of lights:
 *   - Pool: pick every light (and plug) a scene may switch, once. Leave out anything a scene
 *     must never touch (fan relays, a grow light on its own schedule).
 *   - Each scene runs when its switch turns on (e.g. a virtual switch with 1 s auto-off that
 *     Google Home sees), or from its Run button here.
 *   - "All lights off except": turn off the whole pool except lights in chosen rooms (from
 *     Hubitat's room assignments) and chosen lights. A light added to the pool later is
 *     included automatically; a light moved into a kept room is kept automatically.
 *   - Or turn off a chosen list instead.
 *   - Turn lights on, or on at a level; those are never turned off by the same scene.
 *     Optionally turn them back off after some minutes (e.g. a "Leaving" scene that lights
 *     the driveway for 5 minutes). Only lights the scene itself turned on go back off: one
 *     already on, or turned on by hand meanwhile, stays on.
 *   - Lock locks, close garage doors, and turn camera spotlights off.
 *   - The page previews what each scene will turn off, so it's easy to check.
 */

definition(
	name: "Scenes",
	namespace: "djkoser",
	author: "David Koser",
	description: "Scenes from one pool of lights: all off except rooms/lights, on, dim, locks, garage doors, camera spotlights",
	category: "Convenience",
	iconUrl: "", iconX2Url: "",
	importUrl: "https://raw.githubusercontent.com/djkoser/hubitat/refs/heads/main/scenes.groovy",
	singleThreaded: true
)

preferences { page(name: "mainPage") }

@groovy.transform.Field static final int MAX_SCENES = 12

private String small(String t) { "<br><small style='color:#666'>${t}</small>" }

def mainPage() {
	dynamicPage(name: "mainPage", title: "", install: true, uninstall: true) {
		section("Lights") {
			input "pool", "capability.switch", title: "Lights scenes may control" +
				small("Pick every light and plug a scene may switch. Leave out anything no scene should ever turn off, like fan relays or a grow light on its own schedule."),
				multiple: true, required: true, submitOnChange: true
			input "sceneCount", "number", title: "Scenes" + small("How many scenes (1–${MAX_SCENES})."), range: "1..${MAX_SCENES}", defaultValue: 1, required: true, submitOnChange: true
		}
		Map opts = poolOptions()
		List rooms = roomNames()
		scenes().each { int i ->
			section(settings["name_${i}"] ?: "Scene ${i}", hideable: true) {
				input "name_${i}", "text", title: "Name", required: true, submitOnChange: true
				input "trigger_${i}", "capability.switch", title: "Runs when this switch turns on" + small("Optional; the Run button below works without one."), required: false
				if (!opts) {
					paragraph "<small>Pick the lights above first.</small>"
				} else {
					input "offAll_${i}", "bool", title: "Turn off every light in the pool, except…", defaultValue: false, submitOnChange: true
					if (settings["offAll_${i}"]) {
						if (rooms) input "keepRooms_${i}", "enum", title: "  …lights in these rooms" + small("Hubitat's room assignments (Devices → Room)."), options: rooms, multiple: true, required: false, submitOnChange: true
						input "keepDevs_${i}", "enum", title: "  …and these lights", options: opts, multiple: true, required: false, submitOnChange: true
					} else {
						input "offDevs_${i}", "enum", title: "Turn these off", options: opts, multiple: true, required: false, submitOnChange: true
					}
					input "onDevs_${i}", "enum", title: "Turn these on", options: opts, multiple: true, required: false, submitOnChange: true
					Map dims = dimOptions()
					if (dims) input "dimDevs_${i}", "enum", title: "Turn these on at a level", options: dims, multiple: true, required: false, submitOnChange: true
					(settings["dimDevs_${i}"] ?: []).each { String id ->
						input "level_${i}_${id}", "number", title: "  ${opts[id] ?: id}: level (%)", range: "1..100", defaultValue: 100, required: true
					}
					if (settings["onDevs_${i}"] || settings["dimDevs_${i}"])
						input "offAfter_${i}", "number", title: "Turn those back off after (minutes)" + small("Blank or 0 = leave them on. Lights already on, or turned on by hand meanwhile, stay on."), range: "0..1440", required: false
				}
				input "locks_${i}", "capability.lock", title: "Lock these", multiple: true, required: false
				input "garageClose_${i}", "capability.garageDoorControl", title: "Close these garage doors", multiple: true, required: false
				input "spotlights_${i}", "capability.motionSensor", title: "Turn these camera spotlights off" + small("Cameras with a spotlight (setSpotlight command)."), multiple: true, required: false
				if (opts) paragraph preview(i)
				if (app.id) input "run_${i}", "button", title: "Run ${settings["name_${i}"] ?: "Scene ${i}"} now"
			}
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
	scenes().each { int i ->
		if (settings["trigger_${i}"]) subscribe(settings["trigger_${i}"], "switch.on", "triggerHandler")
	}
	// Watch lights a scene may turn back off, so a hand-on keeps them on
	Set<String> timed = scenes().findAll { offAfterSecs(it) > 0 }.collectMany { ids("onDevs_${it}") + ids("dimDevs_${it}") } as Set
	List watch = poolDevs().findAll { timed.contains(it.id.toString()) }
	if (watch) subscribe(watch, "switch", "lightHandler", [filterEvents: false])
}

private int offAfterSecs(int i) { (((settings["offAfter_${i}"] ?: 0) as Integer) * 60) }

def logsOff() { app.updateSetting("logEnable", [value: "false", type: "bool"]) }

def appButtonHandler(String btn) {
	if (btn.startsWith("run_")) runScene(btn.substring(4) as Integer)
}

def triggerHandler(evt) {
	if (evt.value != "on") return
	scenes().findAll { int i -> settings["trigger_${i}"]?.id?.toString() == evt.deviceId?.toString() }.each { runScene(it) }
}

// ── Scenes ───────────────────────────────────────────────────────────────────

private int count() { Math.max(1, Math.min(MAX_SCENES, ((settings.sceneCount ?: 1) as Integer))) }
private List<Integer> scenes() { (1..count()) as List }
private String sceneName(int i) { settings["name_${i}"] ?: "Scene ${i}" }

private List poolDevs() { (settings.pool ?: []) as List }
private Map poolOptions() { poolDevs().sort { it.displayName }.collectEntries { [(it.id.toString()): it.displayName] } }
private Map dimOptions() { poolDevs().findAll { it.hasCommand("setLevel") }.sort { it.displayName }.collectEntries { [(it.id.toString()): it.displayName] } }

private List<Map> rooms() { try { (getRooms() ?: []) as List } catch (e) { [] } }
private List<String> roomNames() { rooms().collect { it.name as String }.sort() }

// Device ids in the chosen rooms
private Set<String> roomDeviceIds(List names) {
	if (!names) return [] as Set
	rooms().findAll { names.contains(it.name) }.collectMany { (it.deviceIds ?: []) as List }.collect { it.toString() } as Set
}

private Set<String> ids(String key) { ((settings[key] ?: []) as List).collect { it.toString() } as Set }

// What scene i does, as pool devices: [off: [...], on: [...], dim: [[dev, level], ...]]
private Map plan(int i) {
	Map byId = poolDevs().collectEntries { [(it.id.toString()): it] }
	Set<String> on = ids("onDevs_${i}")
	Set<String> dim = ids("dimDevs_${i}")
	Set<String> off
	if (settings["offAll_${i}"]) {
		Set<String> keep = roomDeviceIds((settings["keepRooms_${i}"] ?: []) as List) + ids("keepDevs_${i}")
		off = (byId.keySet() as Set) - keep
	} else {
		off = ids("offDevs_${i}")
	}
	off = off - on - dim   // a light the scene turns on is never also turned off
	Closure devs = { Set<String> s -> s.collect { byId[it] }.findAll { it != null }.sort { it.displayName } }
	return [off: devs(off), on: devs(on),
			dim: devs(dim).collect { d -> [d, ((settings["level_${i}_${d.id}"] ?: 100) as Integer)] }]
}

def runScene(int i) {
	Map p = plan(i)
	log.info "${sceneName(i)}: off ${p.off.size()}, on ${p.on.size() + p.dim.size()}" +
		(settings["locks_${i}"] ? ", lock ${settings["locks_${i}"].size()}" : "") +
		(settings["garageClose_${i}"] ? ", close ${settings["garageClose_${i}"].size()} garage doors" : "") +
		(settings["spotlights_${i}"] ? ", spotlights off ${settings["spotlights_${i}"].size()}" : "")
	if (logEnable) log.debug "${sceneName(i)} off: ${p.off*.displayName}"
	List lit = (p.on + p.dim.collect { it[0] }).findAll { it.currentValue("switch") != "on" }
	p.off.each { it.off() }
	p.on.each { it.on() }
	p.dim.each { it[0].setLevel(it[1]) }
	int secs = offAfterSecs(i)
	if (secs > 0) {
		Map pend = (state.pendingOff ?: [:]) as Map
		List keep = ((pend["${i}"]?.ids ?: []) as List)   // a rerun extends what's already pending
		pend["${i}"] = [ids: (keep + lit.collect { it.id.toString() }).unique(), due: now() + secs * 1000L, ran: now()]
		state.pendingOff = pend
		if (logEnable) log.debug "${sceneName(i)}: back off in ${secs / 60} min: ${lit*.displayName}"
		runIn(secs, "sceneOffDue", [overwrite: false])
	}
	(settings["locks_${i}"] ?: []).each { it.lock() }
	(settings["garageClose_${i}"] ?: []).each { if (it.currentValue("door") != "closed") it.close() }
	(settings["spotlights_${i}"] ?: []).each { if (it.hasCommand("setSpotlight")) it.setSpotlight("off") }
}

// Turn off each scene's lights whose time is up (several runs can overlap, so check due times)
def sceneOffDue() {
	Map pend = (state.pendingOff ?: [:]) as Map
	long t = now()
	Map byId = poolDevs().collectEntries { [(it.id.toString()): it] }
	pend.findAll { k, v -> t >= (v.due as Long) - 1000L }.each { k, v ->
		List devs = ((v.ids ?: []) as List).collect { byId[it] }.findAll { it != null && it.currentValue("switch") == "on" }
		if (devs) log.info "${sceneName(k as Integer)}: turning back off ${devs*.displayName.join(', ')}"
		devs*.off()
		pend.remove(k)
	}
	state.pendingOff = pend
}

// A light turned on or off by anything but the scene's own run is no longer the scene's to turn off
def lightHandler(evt) {
	Map pend = (state.pendingOff ?: [:]) as Map
	String id = evt.deviceId.toString()
	boolean changed = false
	pend.each { k, v ->
		List ids = (v.ids ?: []) as List
		if (!ids.contains(id)) return
		if (evt.value == "on" && now() - (v.ran as Long) < 5000L) return   // the scene's own on
		ids.remove(id); v.ids = ids; changed = true
		if (logEnable) log.debug "${evt.displayName} turned ${evt.value} by hand; ${sceneName(k as Integer)} won't turn it off"
	}
	if (changed) state.pendingOff = pend
}

// ── Preview ──────────────────────────────────────────────────────────────────

private String preview(int i) {
	Map p = plan(i)
	Set<String> touched = (p.off + p.on + p.dim.collect { it[0] })*.id.collect { it.toString() } as Set
	List left = poolDevs().findAll { !touched.contains(it.id.toString()) }.sort { it.displayName }
	List rows = []
	if (p.off) rows << "<b>Turns off (${p.off.size()}):</b> ${p.off*.displayName.join(', ')}"
	if (p.on)  rows << "<b>Turns on:</b> ${p.on*.displayName.join(', ')}"
	if (p.dim) rows << "<b>Sets level:</b> ${p.dim.collect { "${it[0].displayName} ${it[1]}%" }.join(', ')}"
	if (offAfterSecs(i) > 0 && (p.on || p.dim)) rows << "<b>Back off after:</b> ${settings["offAfter_${i}"]} min (if the scene turned them on)"
	if (settings["locks_${i}"]) rows << "<b>Locks:</b> ${settings["locks_${i}"]*.displayName.join(', ')}"
	if (settings["garageClose_${i}"]) rows << "<b>Closes garage doors:</b> ${settings["garageClose_${i}"]*.displayName.join(', ')}"
	if (settings["spotlights_${i}"]) rows << "<b>Spotlights off:</b> ${settings["spotlights_${i}"]*.displayName.join(', ')}"
	if (left) rows << "<b>Leaves alone (${left.size()}):</b> ${left*.displayName.join(', ')}"
	return "<small>" + (rows ? rows.join("<br>") : "Does nothing yet.") + "</small>"
}
