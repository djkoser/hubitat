import spock.lang.Specification
import spock.lang.Unroll
import support.DeviceHarness

class FanSyncControllerSpec extends Specification {
    DeviceHarness ctl = new DeviceHarness("fansync-controller.groovy", [email: "a@b.c", password: "x", pollSecs: 60, logEnable: false])

    def setup() {
        def text = new File("test/fixtures/fanimation-info-model.json").text
        ctl.script.infoModelResponse(DeviceHarness.response(200, null, text), null)
    }

    def "reduces Fanimation's information model to per-model light and speed specs"() {
        expect:
        ctl.state.infoModelFormat == 2
        def fd6 = ctl.state.infoModel["FAN-FD6R1LD5"]
        fd6.fan
        fd6.speeds == [20, 35, 50, 65, 80, 100]
        fd6.lights*.id == ["LIGHT2", "LIGHT"]
        fd6.lights.find { it.id == "LIGHT" }.subMap(["name", "power", "level", "cct"]) == [name: "Down Light", power: "H0B", level: "H0C", cct: "H04"]
        fd6.lights.find { it.id == "LIGHT2" }.subMap(["name", "power", "level"]) == [name: "Up Light", power: "H09", level: "H0A"]
        fd6.lights.find { it.id == "LIGHT" }.cctPresets == [2700, 3000, 3500, 4000, 5000]
    }

    @Unroll
    def "model #model matches spec #spec"() {
        expect: ctl.script.specFor(model)?.specName == spec
        where:
        model                    | spec
        "TorchAire52-FD6R1LD5"   | "FAN-FD6R1LD5"
        "OdynCustom-FDR1L3"      | "FAN-FDR1L3"
        "Something-FDR1L0"       | "FAN-FDR1L0"
        "Porch-L2"               | "LIGHT-L2"
        "Unknown-XYZ"            | null
    }

    def "standalone lights use H00/H02 and are not fans"() {
        when: def s = ctl.script.specFor("Porch-L2")
        then:
        !s.fan
        s.lights.size() == 1
        s.lights[0].subMap(["power", "level"]) == [power: "H00", level: "H02"]
    }

    @Unroll
    def "fallback without the information model: #model with #fields"() {
        when: def s = ctl.script.guessSpec(model, fields)
        then:
        s.fan == fan
        s.lights*.id == lights
        where:
        model                  | fields                              | fan  | lights
        "TorchAire-FD6R1LD5"   | ["H00", "H0B", "H0C", "H04", "H09"] | true | ["LIGHT", "LIGHT2"]
        "Odyn-FDR1L0"          | ["H00", "H02"]                      | true | []
        "Odyn-FDR1L2"          | ["H00", "H0B", "H0C"]               | true | ["LIGHT"]
        "Lamp-L1"              | ["H00"]                             | false| ["LIGHT"]
    }

    def "an expired session token is detected locally"() {
        given:
        def b64 = { String s -> s.bytes.encodeBase64().toString().replace('=', '') }
        def token = { long exp -> "${b64('{"alg":"HS256"}')}.${b64("{\"exp\":${exp}}")}.sig" }
        when: ctl.state.token = token((ctl.clock / 1000 + 3600) as long)
        then: !ctl.script.tokenExpired()
        when: ctl.state.token = token((ctl.clock / 1000 + 30) as long)
        then: ctl.script.tokenExpired()           // within the 60 s margin
        when: ctl.state.token = "not-a-jwt"
        then: !ctl.script.tokenExpired()          // let the server judge it
    }

    // ── Stale cloud status, acknowledgements, redaction ──

    private List<Map> statusCalls = []
    private List<Map> getFrames() { ctl.frames.collect { new groovy.json.JsonSlurper().parseText(it) } }

    private void connect(List dnis = ["fansync-ABC"]) {
        ctl.children = dnis.collect { String dni -> [deviceNetworkId: dni, parseStatus: { Map s -> statusCalls << [dni: dni, status: s] }] }
        ctl.state.putAll([phase: "ready", pending: [:], reqId: 10, deviceNames: [ABC: "West"]])
    }
    private static final Map CHILD = [getDataValue: { String k -> "ABC" }, displayName: "West"]

    def "a repeated cloud value is not news, a changed one is"() {
        given: connect()
        when: ctl.script.routeStatus("ABC", [H00: 1, H02: 20])
        then: statusCalls*.status == [[H00: 1, H02: 20]]
        when: "the cloud repeats itself after an Off"
        ctl.script.routeStatus("ABC", [H00: 1, H02: 20])
        then: statusCalls.size() == 1
        when: "the cloud catches up, then the remote turns the fan on"
        ctl.script.routeStatus("ABC", [H00: 0, H02: 0])
        ctl.script.routeStatus("ABC", [H00: 1, H02: 0])
        then: statusCalls*.status.drop(1) == [[H00: 0, H02: 0], [H00: 1]]
    }

    def "a child created later still gets the full status"() {
        given: connect()
        ctl.script.routeStatus("ABC", [H00: 1, H0B: 1])
        connect(["fansync-ABC", "fansync-ABC-light"])
        statusCalls.clear()
        when: ctl.script.routeStatus("ABC", [H00: 1, H0B: 1])
        then: statusCalls == [[dni: "fansync-ABC-light", status: [H00: 1, H0B: 1]]]
    }

    def "an acknowledged command is not resent"() {
        given: connect()
        when:
        ctl.script.componentSet(CHILD, [H00: 0])
        ctl.script.onReadyMessage([status: "ok", response: "set", id: frames[0].id])
        ctl.clock += 9000
        ctl.script.checkAcks()
        then:
        frames.size() == 1
        !ctl.logsMatching("no acknowledgement")
    }

    def "an unacknowledged command is resent once, then reported"() {
        given: connect()
        when: ctl.script.componentSet(CHILD, [H00: 0]); ctl.clock += 9000; ctl.script.checkAcks()
        then:
        frames*.data == [[H00: 0], [H00: 0]]
        frames[0].id != frames[1].id
        when: ctl.clock += 9000; ctl.script.checkAcks()
        then:
        frames.size() == 2
        ctl.logsMatching("giving up").size() == 1
        ctl.state.unacked.isEmpty()
    }

    def "a resend never undoes a newer command"() {
        given: connect()
        when:
        ctl.script.componentSet(CHILD, [H00: 1, H06: 1])
        ctl.script.componentSet(CHILD, [H00: 0])
        ctl.script.onReadyMessage([status: "ok", response: "set", id: frames[1].id])
        ctl.clock += 9000
        ctl.script.checkAcks()
        then: frames.last().data == [H06: 1]
    }

    def "debug logging hides the session token"() {
        given:
        def c = new DeviceHarness("fansync-controller.groovy", [logEnable: true])
        c.state.token = "secret.jwt.value"
        when: c.script.webSocketStatus("status: open")
        then:
        c.frames[0].contains("secret.jwt.value")
        !c.logsMatching("secret.jwt.value")
        c.logsMatching("(token hidden)")
    }
}
