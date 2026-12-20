import java.security.KeyPairGenerator
import java.security.Signature
import spock.lang.Specification
import support.AppHarness
import support.FakeDevice

class DoorActivitySpec extends Specification {
    FakeDevice william = new FakeDevice(id: 464, displayName: "William's Door", states: [contact: "closed"])
    FakeDevice pantry = new FakeDevice(id: 216, displayName: "Pantry Door", states: [contact: "closed"])
    AppHarness hub

    static def keyPair = KeyPairGenerator.getInstance("RSA").with { initialize(2048); generateKeyPair() }
    static String keyJson() {
        String pem = "-----BEGIN PRIVATE KEY-----\n" + keyPair.private.encoded.encodeBase64().toString().replaceAll(/(.{64})/, '$1\n') + "\n-----END PRIVATE KEY-----\n"
        groovy.json.JsonOutput.toJson([type: "service_account", client_email: "hubitat@example.iam.gserviceaccount.com", private_key: pem])
    }

    def setup() { start([:]) }

    private void start(Map extra) {
        hub = new AppHarness("door-activity.groovy", [doors: [william, pantry], logSize: 200, tileRows: 8, calEnable: false,
                                                      calId: null, calKey: null, calPlaceholderMinutes: 5, calRetrySeconds: 60,
                                                      logEnable: false] + extra)
        hub.script.installed()
    }

    private FakeDevice status() { hub.children.values().first() }
    private void door(FakeDevice d, String v) { hub.script.contactHandler(hub.event(d, "contact", v)) }
    private Map resp(int status, Map json = null) {
        [getStatus: { -> status }, getData: { -> json ? groovy.json.JsonOutput.toJson(json) : "" },
         getErrorMessage: { -> "error ${status}" }]
    }
    private Expando r(int status, Map json = null) { new Expando(resp(status, json)) }
    private void reply(Map call, int status, Map json = null) { hub.script."${call.callback}"(r(status, json), call.data) }
    private void grantToken() {
        Map t = hub.http.find { it.callback == "tokenResponse" }
        reply(t, 200, [access_token: "tok", expires_in: 3600])
    }
    private List<Map> calCalls() { hub.http.findAll { it.callback == "calResponse" } }

    def "install creates the status device with nothing open"() {
        expect:
        status().displayName == "Door Activity"
        status().states.openDoors == "None"
        status().states.openCount == 0
        status().states.tile.contains("<b>Open:</b> none")
    }

    def "open and close are logged newest first, with how long the door was open"() {
        when:
        door(william, "open")
        hub.advance(185)
        door(william, "closed")

        then:
        hub.state.log*.v == ["closed", "open"]
        hub.state.log[0].dur == 185000L
        status().states.lastEvent == "William's Door closed 12:03 PM after 3 min 5 s"
        status().states.openDoors == "None"
        status().states.tile.contains("William's Door closed · 3 min 5 s")
    }

    def "open doors are listed and counted"() {
        when:
        door(william, "open")
        door(pantry, "open")
        then:
        status().states.openDoors == "Pantry Door, William's Door"
        status().states.openCount == 2
        status().states.tile.contains("<b>Open:</b> Pantry Door, William's Door")
    }

    def "a repeated report of the same state is ignored"() {
        when:
        door(william, "open")
        door(william, "open")
        then:
        hub.state.log.size() == 1
    }

    def "the hub log is capped, oldest dropped"() {
        given: hub.settings.logSize = 10
        when: 12.times { door(pantry, it % 2 == 0 ? "open" : "closed"); hub.advance(1) }
        then:
        hub.state.log.size() == 10
        hub.state.log[0].v == "closed"
    }

    def "the tile stays under the classic dashboard's 1024-character limit"() {
        given: hub.settings.tileRows = 30
        when: 40.times { door(pantry, it % 2 == 0 ? "open" : "closed"); hub.advance(30) }
        then:
        status().states.tile.length() <= 1024
        status().states.tile.count("Pantry Door") > 3
    }

    def "a door already open at install has no start, so its close has no duration"() {
        given:
        william.states.contact = "open"
        hub.script.updated()
        when: door(william, "closed")
        then:
        hub.state.log[0].dur == null
    }

    def "clearing the log empties it and the tile"() {
        given: door(william, "open")
        when: hub.script.appButtonHandler("clearLog")
        then:
        hub.state.log == []
        status().states.tile.contains("<b>Open:</b> William's Door")
    }

    // ── Google Calendar ──

    def "the JWT is signed RS256 with the service account key and verifies"() {
        given: start([calEnable: true, calId: "door@group.calendar.google.com", calKey: keyJson()])
        when: door(william, "open")
        then:
        Map t = hub.http.find { it.callback == "tokenResponse" }
        t.params.uri == "https://oauth2.googleapis.com/token"
        String jwt = (t.params.body =~ /assertion=(.+)$/)[0][1]
        List parts = jwt.tokenize(".")
        def claims = new groovy.json.JsonSlurper().parseText(new String(b64urlDecode(parts[1]), "UTF-8"))
        claims.iss == "hubitat@example.iam.gserviceaccount.com"
        claims.scope == "https://www.googleapis.com/auth/calendar.events"
        claims.exp - claims.iat == 3600
        claims.iat == hub.clock.intdiv(1000L) - 30
        Signature.getInstance("SHA256withRSA").with {
            initVerify(keyPair.public); update("${parts[0]}.${parts[1]}".getBytes("UTF-8")); verify(b64urlDecode(parts[2]))
        }
    }

    private static byte[] b64urlDecode(String s) {
        String p = s.replace('-', '+').replace('_', '/')
        while (p.length() % 4) p += "="
        p.decodeBase64()
    }

    def "an open creates an event with a placeholder end, and the close moves the end"() {
        given: start([calEnable: true, calId: "door@group.calendar.google.com", calKey: keyJson()])

        when:
        door(william, "open")
        grantToken()
        then:
        calCalls().size() == 1
        Map c = calCalls()[0]
        c.method == "POST"
        c.params.path == "/calendar/v3/calendars/door@group.calendar.google.com/events"   // raw: the hub encodes it
        c.params.headers.Authorization == "Bearer tok"
        c.params.body.summary == "William's Door open"
        c.params.body.start.dateTime == "2026-11-24T12:00:00-06:00"
        c.params.body.end.dateTime == "2026-11-24T12:05:00-06:00"

        when:
        reply(c, 200, [id: "ev1"])
        hub.advance(90)
        door(william, "closed")
        then:
        Map p = calCalls()[1]
        p.method == "PATCH"
        p.params.path.endsWith("/events/ev1")
        p.params.body.end.dateTime == "2026-11-24T12:01:30-06:00"
        p.params.body.description == "Opened 12:00:00 PM, closed 12:01:30 PM (1 min 30 s)"

        when: reply(p, 200, [id: "ev1"])
        then:
        hub.state.calQueue == []
        hub.state.calEvents == [:]
    }

    def "a close that arrives before its open was sent is folded into one create"() {
        given: start([calEnable: true, calId: "cal", calKey: keyJson()])
        when: "Google is unreachable while the door opens and closes"
        door(william, "open")
        Map tok = hub.http.find { it.callback == "tokenResponse" }
        reply(tok, 503)
        hub.advance(40)
        door(william, "closed")
        then:
        hub.state.calQueue.size() == 1
        hub.state.calQueue[0].end != null

        when: "the retry runs"
        hub.http.clear()
        hub.script.processQueue()
        grantToken()
        then:
        calCalls().size() == 1
        calCalls()[0].params.body.end.dateTime == "2026-11-24T12:00:40-06:00"

        when: reply(calCalls()[0], 200, [id: "ev9"])
        then:
        hub.state.calQueue == []
        hub.state.calEvents == [:]   // closed already: nothing left to update
    }

    def "a close during an in-flight create is sent as its own update"() {
        given: start([calEnable: true, calId: "cal", calKey: keyJson()])
        door(william, "open")
        grantToken()
        Map create = calCalls()[0]
        when: "the door closes before Google answers"
        door(william, "closed")
        reply(create, 200, [id: "ev2"])
        hub.script.processQueue()   // finishOp schedules this
        then:
        calCalls().size() == 2
        calCalls()[1].method == "PATCH"
        calCalls()[1].params.path.endsWith("/ev2")
    }

    def "a server error keeps the request and retries later"() {
        given: start([calEnable: true, calId: "cal", calKey: keyJson()])
        door(william, "open")
        grantToken()
        when: reply(calCalls()[0], 500)
        then:
        hub.state.calQueue.size() == 1
        hub.scheduled.any { it.method == "processQueue" && it.delay == 60 }
        hub.state.calStatus.contains("Retrying in 60 s")
    }

    def "a 401 drops the token and retries with a new one"() {
        given: start([calEnable: true, calId: "cal", calKey: keyJson()])
        door(william, "open")
        grantToken()
        when: reply(calCalls()[0], 401)
        then:
        hub.state.token == null
        hub.state.calQueue.size() == 1
    }

    def "a 404 (calendar not shared) drops the request instead of retrying forever"() {
        given: start([calEnable: true, calId: "cal", calKey: keyJson()])
        door(william, "open")
        grantToken()
        when: reply(calCalls()[0], 404)
        then:
        hub.state.calQueue == []
        hub.state.calStatus.startsWith("Dropped a create (404)")
    }

    def "a failed test keeps Google's error body"() {
        given: start([calEnable: true, calId: "cal", calKey: keyJson()])
        when:
        hub.script.appButtonHandler("calTest")
        grantToken()
        Map t = hub.http.find { it.callback == "calTestResponse" }
        hub.script.calTestResponse(new Expando(getStatus: { -> 404 }, getErrorMessage: { -> "Not Found" },
            getErrorData: { -> '{"error":{"code":404,"message":"Not Found"}}' }), t.data)
        then:
        hub.state.calStatus.contains('Google said: Not Found | {"error":{"code":404,"message":"Not Found"}}')
    }

    def "the calendar is left alone when it's turned off"() {
        when: door(william, "open")
        then: hub.http.isEmpty()
    }

    def "a bad key is reported, not sent"() {
        given: start([calEnable: true, calId: "cal", calKey: "not json"])
        when: door(william, "open")
        then:
        hub.http.isEmpty()
        hub.state.calStatus == "No usable service account key."
    }
}
