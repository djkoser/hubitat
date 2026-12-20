/**
 * Door Activity — Hubitat App
 *
 * Tracks open/close events on the doors you pick (any contact sensor, garage doors included):
 *   - a log on the hub (shown on this app's page), newest first, capped at a set size
 *   - a child "Door Activity Status" device: lastEvent, openDoors, openCount, and an HTML tile
 *     for a classic dashboard Attribute tile (doors open now + recent events)
 *   - optionally, Google Calendar: each open-to-close cycle becomes one event that starts when
 *     the door opens and ends when it closes ("William's Door open"). A door that is still open
 *     has a short placeholder end until it closes.
 *
 * Google Calendar uses a Google Cloud service account (JSON key pasted on this page). Share the
 * calendar with the service account's email ("Make changes to events") and enter the calendar's
 * ID (Google Calendar → calendar settings → Integrate calendar). Calendar writes go through a
 * queue: one request at a time, retried after a delay when Google can't be reached, so an outage
 * delays events instead of losing them. A close that arrives before its open was sent is folded
 * into the open's request.
 */

definition(
	name: "Door Activity",
	namespace: "djkoser",
	author: "David Koser",
	description: "Tracks door open/close events: a log on the hub, a dashboard tile, and Google Calendar events",
	category: "Convenience",
	iconUrl: "", iconX2Url: "",
	importUrl: "https://raw.githubusercontent.com/djkoser/hubitat/refs/heads/main/door-activity.groovy",
	singleThreaded: true
)

preferences { page(name: "mainPage") }

@groovy.transform.Field static final int DEFAULT_LOG_SIZE = 200
@groovy.transform.Field static final int DEFAULT_TILE_ROWS = 8
@groovy.transform.Field static final int DEFAULT_PLACEHOLDER_MINUTES = 5
@groovy.transform.Field static final int DEFAULT_RETRY_SECONDS = 60
@groovy.transform.Field static final int MAX_QUEUE = 500             // calendar requests kept while Google is unreachable
@groovy.transform.Field static final int TILE_LIMIT = 1024           // classic dashboards cut attribute text past this
@groovy.transform.Field static final int TOKEN_MARGIN_SECONDS = 300  // renew the access token this long before it expires
@groovy.transform.Field static final int BUSY_TIMEOUT_SECONDS = 90
@groovy.transform.Field static final int CLOCK_SKEW_SECONDS = 30
@groovy.transform.Field static final int ERROR_DETAIL_CHARS = 1000  // Google error text kept in the status     // token issue time is backdated this much   // a request with no callback after this is treated as lost
@groovy.transform.Field static final String TOKEN_URI = "https://oauth2.googleapis.com/token"
@groovy.transform.Field static final String CAL_API = "https://www.googleapis.com"
@groovy.transform.Field static final String CAL_SCOPE = "https://www.googleapis.com/auth/calendar.events"

private String small(String t) { "<br><small style='color:#666'>${t}</small>" }

def mainPage() {
	dynamicPage(name: "mainPage", title: "", install: true, uninstall: true) {
		section("Doors") {
			input "doors", "capability.contactSensor", title: "Doors to track" + small("Any open/close sensor, garage doors included."), multiple: true, required: true, submitOnChange: true
		}
		section("Hub log and dashboard tile") {
			input "logSize", "number", title: "Events kept on the hub" + small("Default ${DEFAULT_LOG_SIZE}. Oldest are dropped first."), range: "10..1000", defaultValue: DEFAULT_LOG_SIZE, required: true
			input "tileRows", "number", title: "Events on the dashboard tile" + small("Default ${DEFAULT_TILE_ROWS}. Fewer are shown if the tile would pass ${TILE_LIMIT} characters, the classic dashboard limit."), range: "1..30", defaultValue: DEFAULT_TILE_ROWS, required: true
			if (app.id && statusDevice()) paragraph "Status device: <b>${statusDevice().getLabel()}</b> (attribute <code>tile</code> for an Attribute tile)."
		}
		section("Google Calendar") {
			input "calEnable", "bool", title: "Add each open-to-close cycle to Google Calendar", defaultValue: false, submitOnChange: true
			if (calEnable) {
				input "calId", "text", title: "Calendar ID" + small("Google Calendar → the calendar's settings → Integrate calendar → Calendar ID."), required: true
				input "calKey", "password", title: "Service account key (JSON)" + small("Paste the whole JSON key file. Share the calendar with its client_email, permission \"Make changes to events\"."), required: true, submitOnChange: true
				input "calPlaceholderMinutes", "number", title: "Placeholder length (minutes)" + small("Default ${DEFAULT_PLACEHOLDER_MINUTES}. A door that is still open shows this long until it closes."), range: "1..60", defaultValue: DEFAULT_PLACEHOLDER_MINUTES, required: true
				input "calRetrySeconds", "number", title: "Retry after (seconds)" + small("Default ${DEFAULT_RETRY_SECONDS}. Wait before retrying when Google can't be reached."), range: "10..3600", defaultValue: DEFAULT_RETRY_SECONDS, required: true
				String who = keyInfo()?.client_email
				paragraph who ? "Key for <b>${who}</b>." : (calKey ? "<b>That key doesn't look like a service account JSON key.</b>" : "")
				input "calTest", "button", title: "Test calendar access"
				if (state.calStatus) paragraph "<b>Calendar:</b> ${state.calStatus}"
				if (state.calQueue) paragraph "<b>Waiting to send:</b> ${state.calQueue.size()} request(s)"
			}
		}
		section("Recent events") {
			paragraph logTable()
			input "clearLog", "button", title: "Clear the hub log"
		}
		section("Logging") {
			input "logEnable", "bool", title: "Debug logging" + small("Turns itself off after 30 minutes."), defaultValue: false
		}
	}
}

// ── Lifecycle ────────────────────────────────────────────────────────────────

def installed() { initialize() }
def updated()   { unsubscribe(); unschedule(); initialize() }
def uninstalled() { getChildDevices()?.each { deleteChildDevice(it.deviceNetworkId) } }

def initialize() {
	if (logEnable) runIn(1800, "logsOff")
	if (state.log == null) state.log = []
	if (state.calQueue == null) state.calQueue = []
	if (state.calEvents == null) state.calEvents = [:]
	state.remove("calBusy")
	Map known = (state.doors ?: [:]) as Map
	Map now = [:]
	(doors ?: []).each { d ->
		String id = d.id.toString()
		String v = d.currentValue("contact")
		Map prev = known[id] as Map
		// Keep a known open time; a door found open now with no record has an unknown start
		now[id] = [v: v, openedAt: (v == "open" && prev?.v == "open") ? prev.openedAt : null]
	}
	state.doors = now
	subscribe(doors, "contact", contactHandler)
	ensureStatusDevice()
	trimLog()
	publish(null)
	if (calEnable && state.calQueue) runIn(5, "processQueue")
}

def logsOff() { app.updateSetting("logEnable", [value: "false", type: "bool"]) }

def appButtonHandler(String btn) {
	if (btn == "clearLog") {
		state.log = []
		publish(null)
	} else if (btn == "calTest") {
		state.calStatus = "Testing…"
		state.calTesting = true
		withToken { calTestRequest() }
	}
}

// ── Events ───────────────────────────────────────────────────────────────────

def contactHandler(evt) {
	String id = evt.deviceId.toString()
	String v = evt.value
	if (!(v in ["open", "closed"])) return
	Map d = (state.doors[id] ?: [:]) as Map
	if (d.v == v) { if (logEnable) log.debug "${evt.displayName}: repeated ${v}, ignored"; return }
	long t = now()
	String name = evt.device?.displayName ?: evt.displayName
	Map entry = [t: t, id: id, door: name, v: v]
	if (v == "open") {
		d.openedAt = t
	} else {
		if (d.openedAt) entry.dur = t - (d.openedAt as long)
		if (calEnable && d.openedAt) calClose(id, d.openedAt as long, t)
		d.openedAt = null
	}
	d.v = v
	Map all = state.doors
	all[id] = d
	state.doors = all
	List l = state.log ?: []
	l.add(0, entry)
	state.log = l
	trimLog()
	if (v == "open" && calEnable) calOpen(id, name, t)
	publish(entry)
	if (logEnable) log.debug "Logged ${describe(entry)}"
}

private void trimLog() {
	int max = (logSize ?: DEFAULT_LOG_SIZE) as int
	List l = state.log ?: []
	if (l.size() > max) state.log = l.take(max)
}

// ── Status device ────────────────────────────────────────────────────────────

private String statusDni() { "door-activity-${app.id}" }
private def statusDevice() { getChildDevice(statusDni()) }

private void ensureStatusDevice() {
	if (statusDevice()) return
	try {
		addChildDevice("djkoser", "Door Activity Status", statusDni(), [label: "Door Activity", isComponent: false])
	} catch (e) {
		log.error "Can't create the status device (is the Door Activity Status driver installed?): ${e.message}"
	}
}

private void publish(Map latest) {
	def dev = statusDevice()
	if (!dev) return
	List open = openDoorNames()
	if (latest) dev.sendEvent(name: "lastEvent", value: describe(latest))
	dev.sendEvent(name: "openDoors", value: open ? open.join(", ") : "None")
	dev.sendEvent(name: "openCount", value: open.size())
	dev.sendEvent(name: "tile", value: tileHtml(open))
}

private List openDoorNames() {
	(doors ?: []).findAll { state.doors[it.id.toString()]?.v == "open" }.collect { it.displayName }.sort()
}

private String tileHtml(List open) {
	String head = "<div style='font-size:0.75em;line-height:1.25;text-align:left'>"
	String tail = "</div>"
	String first = "<b>Open:</b> " + (open ? open.join(", ") : "none")
	List rows = []
	int max = (tileRows ?: DEFAULT_TILE_ROWS) as int
	String html = head + first + tail
	for (Map e in (state.log ?: []).take(max)) {
		String next = head + ([first] + rows + [tileRow(e)]).join("<br>") + tail
		if (next.length() > TILE_LIMIT) break
		rows << tileRow(e)
		html = next
	}
	return html
}

private String tileRow(Map e) {
	String s = "${when(e.t as long)} ${e.door} ${e.v == 'open' ? 'opened' : 'closed'}"
	if (e.dur != null) s += " · ${duration(e.dur as long)}"
	return s
}

private String describe(Map e) {
	String s = "${e.door} ${e.v == 'open' ? 'opened' : 'closed'} ${when(e.t as long)}"
	if (e.dur != null) s += " after ${duration(e.dur as long)}"
	return s
}

// "11:42 PM" today, "Sat 11:42 PM" within a week, otherwise "12/13 11:42 PM"
private String when(long t) {
	TimeZone tz = location.timeZone
	Date d = new Date(t)
	String day = d.format("yyyyMMdd", tz)
	if (day == new Date(now()).format("yyyyMMdd", tz)) return d.format("h:mm a", tz)
	if (now() - t < 6L * 24 * 3600 * 1000) return d.format("EEE h:mm a", tz)
	return d.format("M/d h:mm a", tz)
}

private String duration(long ms) {
	long s = Math.round(ms / 1000.0)
	if (s < 60) return "${s} s"
	if (s < 600) return s % 60 ? "${s.intdiv(60)} min ${s % 60} s" : "${s.intdiv(60)} min"
	long m = Math.round(s / 60.0)
	if (m < 60) return "${m} min"
	long h = m.intdiv(60)
	long rm = m % 60
	return rm ? "${h} h ${rm} min" : "${h} h"
}

private String logTable() {
	List l = state.log ?: []
	if (!l) return "No events yet."
	String rows = l.collect { Map e ->
		"<tr><td>${new Date(e.t as long).format('EEE M/d h:mm:ss a', location.timeZone)}</td><td>${e.door}</td><td>${e.v}</td><td>${e.dur != null ? duration(e.dur as long) : ''}</td></tr>"
	}.join("")
	return "<table style='width:100%;font-size:0.9em'><tr><th align='left'>When</th><th align='left'>Door</th><th align='left'>Event</th><th align='left'>Open for</th></tr>${rows}</table>"
}

// ── Google Calendar: queue ───────────────────────────────────────────────────

private String cycleKey(String id, long openedAt) { "${id}-${openedAt}" }

private void calOpen(String id, String door, long t) {
	enqueue([op: "create", key: cycleKey(id, t), door: door, start: t, end: null])
}

private void calClose(String id, long openedAt, long t) {
	String key = cycleKey(id, openedAt)
	List q = state.calQueue ?: []
	Map pending = q.find { it.op == "create" && it.key == key && !it.sent } as Map
	if (pending) {   // not sent yet: send it already closed
		pending.end = t
		state.calQueue = q
		return
	}
	enqueue([op: "close", key: key, end: t])
}

private void enqueue(Map op) {
	List q = state.calQueue ?: []
	q << op
	if (q.size() > MAX_QUEUE) {
		log.warn "Calendar queue full; dropped the oldest request (${q[0].op} ${q[0].key})"
		q = q.drop(1)
	}
	state.calQueue = q
	processQueue()
}

def processQueue() {
	if (!calEnable) return
	List q = state.calQueue ?: []
	if (!q) return
	if (state.calBusy && now() - (state.calBusy as long) < BUSY_TIMEOUT_SECONDS * 1000L) return
	state.calBusy = now()
	withToken { sendOp(q[0] as Map) }
}

// Marks the head of the queue as sent, so a close can no longer be folded into it
private void markSent() {
	List q = state.calQueue ?: []
	if (q) { q[0].sent = true; state.calQueue = q }
}

private void sendOp(Map op) {
	String path = eventsPath()
	Map headers = [Authorization: "Bearer ${state.token}"]
	if (op.op == "create") {
		long end = op.end ? op.end as long : (op.start as long) + placeholderMs()
		Map body = [summary: "${op.door} open", start: [dateTime: rfc3339(op.start as long)], end: [dateTime: rfc3339(end)],
					description: op.end ? closedText(op.start as long, op.end as long) : "Open since ${clock(op.start as long)}"]
		markSent()
		asynchttpPost("calResponse", [uri: CAL_API, path: path, headers: headers, body: body,
			requestContentType: "application/json", contentType: "application/json", timeout: 20], [key: op.key, op: "create", closed: op.end != null])
	} else {
		String eventId = state.calEvents[op.key]
		if (!eventId) {   // its open was never created (dropped); nothing to update
			finishOp(); return
		}
		long start = (op.key as String).tokenize("-").last() as long
		Map body = [end: [dateTime: rfc3339(op.end as long)], description: closedText(start, op.end as long)]
		markSent()
		asynchttpPatch("calResponse", [uri: CAL_API, path: "${path}/${eventId}", headers: headers, body: body,
			requestContentType: "application/json", contentType: "application/json", timeout: 20], [key: op.key, op: "close"])
	}
}

def calResponse(resp, data) {
	int status = resp.getStatus()
	if (status in 200..299) {
		if (data.op == "create") {
			def json = null
			try { json = parseJson(resp.getData()) } catch (e) { }
			if (!data.closed && json?.id) {   // still open: remember the event for its close
				Map ev = state.calEvents
				ev[data.key] = json.id
				state.calEvents = ev
			}
		} else {
			forgetEvent(data.key)
		}
		state.calStatus = "OK, last write ${clock(now())}"
		finishOp()
	} else if (status == 401) {
		state.remove("token")
		retryLater("Google rejected the access token (401); getting a new one")
	} else if (status in [400, 403, 404, 410]) {
		// Won't succeed by retrying: bad request, no access to the calendar, or the event was deleted
		String why = errorText(resp)
		state.calStatus = "Dropped a ${data.op} (${status}): ${why}"
		log.warn "Calendar ${data.op} for ${data.key} failed (${status}): ${why}"
		if (data.op == "close") forgetEvent(data.key)
		finishOp()
	} else {
		retryLater("Calendar ${data.op} failed (${status}): ${errorText(resp)}")
	}
}

private void forgetEvent(String key) {
	Map ev = state.calEvents
	ev.remove(key)
	state.calEvents = ev
}

private void finishOp() {
	List q = state.calQueue ?: []
	if (q) state.calQueue = q.drop(1)
	state.remove("calBusy")
	if (state.calQueue) runInMillis(200, "processQueue")
}

private void retryLater(String why) {
	state.remove("calBusy")
	state.calStatus = "${why}. Retrying in ${retrySeconds()} s."
	log.warn why
	runIn(retrySeconds(), "processQueue", [overwrite: true])
}

// Google's error body (JSON with error.message and reason) when there is one, else the HTTP message
private String errorText(resp) {
	String msg = null, body = null
	try { msg = resp.getErrorMessage()?.toString() } catch (e) { }
	try { body = resp.getErrorData()?.toString() } catch (e) { }
	String detail = [msg, body].findAll().join(" | ")
	return detail ? detail.take(ERROR_DETAIL_CHARS) : "no detail"
}

// Raw IDs: Hubitat's HTTP client percent-encodes the path itself, so encoding here too sent
// "%2540" for the "@" and Google answered 404 notFound
private String eventsPath() { "/calendar/v3/calendars/${calId}/events" }

private int retrySeconds() { (calRetrySeconds ?: DEFAULT_RETRY_SECONDS) as int }
private long placeholderMs() { ((calPlaceholderMinutes ?: DEFAULT_PLACEHOLDER_MINUTES) as long) * 60000L }
private String rfc3339(long t) { new Date(t).format("yyyy-MM-dd'T'HH:mm:ssXXX", location.timeZone) }
private String clock(long t) { new Date(t).format("h:mm:ss a", location.timeZone) }
private String closedText(long start, long end) { "Opened ${clock(start)}, closed ${clock(end)} (${duration(end - start)})" }

// ── Google Calendar: test button ─────────────────────────────────────────────

private void calTestRequest() {
	String path = eventsPath()
	asynchttpGet("calTestResponse", [uri: CAL_API, path: path, query: [maxResults: 1], headers: [Authorization: "Bearer ${state.token}"],
		contentType: "application/json", timeout: 20])
}

def calTestResponse(resp, data) {
	state.remove("calTesting")
	int status = resp.getStatus()
	state.calStatus = status == 200 ? "Test OK: the key can read and write this calendar." :
		status == 404 ? "Test failed (404): calendar not found, or not shared with ${keyInfo()?.client_email}. Google said: ${errorText(resp)}" :
		"Test failed (${status}): ${errorText(resp)}"
	if (status != 200) log.warn state.calStatus
}

// ── Google auth: service account → access token ──────────────────────────────

private Map keyInfo() {
	if (!calKey) return null
	try {
		Map k = parseJson(calKey as String) as Map
		return (k?.client_email && k?.private_key) ? k : null
	} catch (e) { return null }
}

// Runs the action now if the access token is good, else after fetching a new one
private void withToken(Closure action) {
	if (state.token && now() < (state.tokenExpires ?: 0L) - TOKEN_MARGIN_SECONDS * 1000L) { action(); return }
	Map k = keyInfo()
	if (!k) {
		state.calStatus = "No usable service account key."
		state.remove("calBusy"); state.remove("calTesting")
		return
	}
	String jwt
	try { jwt = signedJwt(k) } catch (e) {
		state.calStatus = "Can't sign with that key: ${e.message}"
		state.remove("calBusy"); state.remove("calTesting")
		return
	}
	asynchttpPost("tokenResponse", [uri: TOKEN_URI,
		body: "grant_type=${URLEncoder.encode('urn:ietf:params:oauth:grant-type:jwt-bearer', 'UTF-8')}&assertion=${jwt}",
		requestContentType: "application/x-www-form-urlencoded", contentType: "application/json", timeout: 20])
}

def tokenResponse(resp, data) {
	if (resp.getStatus() == 200) {
		def json = parseJson(resp.getData())
		state.token = json.access_token
		state.tokenExpires = now() + ((json.expires_in ?: 3600) as long) * 1000L
		if (state.calTesting) calTestRequest()
		else if (state.calBusy && state.calQueue) sendOp(state.calQueue[0] as Map)
	} else {
		String why = "Google sign-in failed (${resp.getStatus()}): ${errorText(resp)}"
		state.remove("calTesting")
		if (state.calQueue) retryLater(why) else { state.calStatus = why; log.warn why }
	}
}

private String signedJwt(Map k) {
	long iat = now().intdiv(1000L) - CLOCK_SKEW_SECONDS   // Google rejects an iat in the future
	String header = b64url('{"alg":"RS256","typ":"JWT"}'.getBytes("UTF-8"))
	String claims = b64url(groovy.json.JsonOutput.toJson([iss: k.client_email, scope: CAL_SCOPE, aud: TOKEN_URI, iat: iat, exp: iat + 3600]).getBytes("UTF-8"))
	String input = "${header}.${claims}"
	String pem = (k.private_key as String).replaceAll(/-----[A-Z ]+-----/, "").replaceAll(/\s/, "")
	byte[] der = pem.decodeBase64()
	// Loaded by name, as the Google Home Community app does: the hub allows these classes
	// (2.3.4.115+), but the hubitat_ci test sandbox's older allowlist rejects direct references
	def keyFactory = "java.security.KeyFactory" as Class
	def keySpec = "java.security.spec.PKCS8EncodedKeySpec" as Class
	def signature = "java.security.Signature" as Class
	def key = keyFactory.getInstance("RSA").generatePrivate(keySpec.newInstance(der))
	def sig = signature.getInstance("SHA256withRSA")
	sig.initSign(key)
	sig.update(input.getBytes("UTF-8"))
	return "${input}.${b64url(sig.sign())}"
}

// commons-codec Base64 is on the hub's allowlist; loaded by name for the same test-sandbox reason
private String b64url(byte[] b) {
	def codec = "org.apache.commons.codec.binary.Base64" as Class
	return new String(codec.encodeBase64(b) as byte[], "US-ASCII").replace('+', '-').replace('/', '_').replaceAll(/=+$/, "")
}
