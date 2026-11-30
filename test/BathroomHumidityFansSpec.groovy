import spock.lang.Specification
import support.AppHarness
import support.FakeDevice

class BathroomHumidityFansSpec extends Specification {
    FakeDevice fan = new FakeDevice(id: 266, displayName: "Master Shower Fan", states: [switch: "off"])
    FakeDevice bath = new FakeDevice(id: 400, displayName: "Master Bath Sensor", states: [humidity: 45])
    FakeDevice ref = new FakeDevice(id: 337, displayName: "AirGradient Indoor", states: [humidity: 40, healthStatus: "online"])
    FakeDevice guestFan = new FakeDevice(id: 258, displayName: "Guest Bathroom Fan", states: [switch: "off"])
    FakeDevice guestBath = new FakeDevice(id: 360, displayName: "Guest Bath Sensor", states: [humidity: 41])
    AppHarness hub

    private Map st() { hub.state.b1 ?: [:] }
    private Map guest() { hub.state.b2 ?: [:] }
    private void expireTimeLimit() { hub.advance(3601); hub.script.checkTimeLimits() }

    def setup() {
        hub = new AppHarness("bathroom-humidity-fans.groovy",
            [refSensor: ref, bathroomCount: 2, logEnable: false,
             bathName_1: "Master Bathroom", fan_1: fan, control_1: null, paddleType_1: null, bathSensor_1: bath, ledDevice_1: null, ledChannel_1: null, ledNormalMode_1: "Default",
             bathName_2: "Guest Bathroom", fan_2: guestFan, control_2: null, paddleType_2: null, bathSensor_2: guestBath, ledDevice_2: null, ledChannel_2: null, ledNormalMode_2: "Default"])
        hub.state.clear()
    }

    private void humidity(Number v) { hub.script.humidityHandler(hub.event(bath, "humidity", v.toString())) }
    private void fanEvent(String v, String type = "physical") { hub.script.fanHandler(hub.event(fan, "switch", v, type)) }
    private void echoOwnCommand() { fanEvent(fan.states.switch as String, "digital") }

    def "starts the fan when the bathroom is 10% above the reference"() {
        when: humidity(51)
        then:
        fan.commandNames() == ["on"]
        st().holding
        hub.isScheduled("checkTimeLimits")
    }

    def "does not start below the start delta"() {
        when: humidity(49)
        then: fan.calls.isEmpty()
    }

    def "refuses an off while humid, turns the fan back on and blinks the LED for a paddle press"() {
        given: humidity(60); echoOwnCommand(); fan.calls.clear()

        when: fanEvent("off")

        then:
        fan.commandNames().first() == "on"
        fan.calls.any { it[0] == "setLEDMode" && it[1] == "On" }
        hub.isScheduled("blinkStep")
        hub.logsMatching("keeping the fan on")
    }

    def "a remote off is refused too, without blinking"() {
        given: humidity(60); echoOwnCommand(); fan.calls.clear()
        when: fanEvent("off", "digital")
        then:
        fan.commandNames() == ["on"]
        !hub.isScheduled("blinkStep")
    }

    def "a second off within the override window forces the fan off and leaves it alone until dry"() {
        given: humidity(60); echoOwnCommand()
        fanEvent("off"); echoOwnCommand()
        hub.advance(4); fan.calls.clear()

        when: fanEvent("off")

        then:
        fan.calls.isEmpty()
        st().override
        !st().holding

        when: "humidity keeps rising"
        humidity(70)
        then: "the override holds"
        fan.calls.isEmpty()
    }

    def "a quick second press is not swallowed by the app ignoring its own echo"() {
        given: humidity(60); echoOwnCommand()
        fanEvent("off")                 // refused: app sends on(), its echo is still pending
        fan.calls.clear()

        when: "the user presses off again before the app's own on-echo arrives"
        hub.advance(1)
        fanEvent("off")

        then: "it counts as the override, not as the app's echo"
        st().override
    }

    def "turns the fan off once humidity is back within the stop delta"() {
        given: humidity(60); echoOwnCommand(); fan.calls.clear()
        when: humidity(43)
        then:
        fan.commandNames() == ["off"]
        !st().holding
    }

    def "leaves a fan the user turned on alone when it gets dry"() {
        given: fan.states.switch = "on"
        humidity(60)
        fan.calls.clear()
        when: humidity(42)
        then: fan.calls.isEmpty()
    }

    def "time limit turns the fan off and stops managing it until dry"() {
        given: humidity(60); echoOwnCommand(); fan.calls.clear()
        when: expireTimeLimit()
        then:
        fan.commandNames() == ["off"]
        st().expired
        when: echoOwnCommand(); humidity(65)
        then: "no restart while expired"
        fan.commandNames() == ["off"]
    }

    def "a fan turned on by hand is turned off after the time limit"() {
        given: bath.states.humidity = 41; fan.states.switch = "on"; fanEvent("on")
        expect: st().manualUntil != null; hub.isScheduled("checkTimeLimits")
        when: hub.advance(3599); hub.script.checkTimeLimits()
        then: fan.calls.isEmpty()
        when: hub.advance(2); hub.script.checkTimeLimits()
        then:
        fan.commandNames() == ["off"]
        st().manualUntil == null
        !st().expired
    }

    def "a manual run that ends while humid is not restarted until dry"() {
        given: fan.states.switch = "on"; fanEvent("on"); humidity(60); fan.calls.clear()
        when: hub.advance(3601); hub.script.checkTimeLimits(); echoOwnCommand(); humidity(65)
        then:
        fan.commandNames() == ["off"]
        st().expired
    }

    def "turning a manual run off cancels its time limit"() {
        given: bath.states.humidity = 41; fan.states.switch = "on"; fanEvent("on")
        when: fan.states.switch = "off"; fanEvent("off")
        then: st().manualUntil == null
        when: fan.calls.clear(); hub.advance(3601); hub.script.checkTimeLimits()
        then: fan.calls.isEmpty()
    }

    def "fails open when the reference is offline"() {
        given: ref.states.healthStatus = "offline"
        when: humidity(80)
        then: fan.calls.isEmpty()
        when: fan.states.switch = "on"; fanEvent("off")
        then: "an off is allowed"
        fan.calls.isEmpty()
    }

    def "settings override the defaults"() {
        given: hub.settings.bathFanStartDelta = 20
        when: humidity(55)
        then: fan.calls.isEmpty()
        when: humidity(61)
        then: fan.commandNames() == ["on"]
    }

    def "blink restores the configured LED mode on the channel device"() {
        given:
        def parent = new FakeDevice(id: 256, displayName: "ZEN30")
        hub.settings.ledDevice_1 = parent
        hub.settings.ledChannel_1 = "Relay"
        hub.state.b1 = [blinkStep: 6, blinkTotal: 6]
        when: hub.script.blinkStep([i: 1])
        then: parent.calls == [["setLEDMode", "Relay", "Default"]]
    }

    def "a fast rise starts the fan before the full start delta"() {
        given: humidity(42)                      // 2% above reference
        when: hub.advance(120); humidity(45); hub.advance(60); humidity(47)   // +5 in 3 min, 7% above
        then:
        fan.commandNames() == ["on"]
        st().holding
        hub.logsMatching("rose 5")
    }

    def "a slow rise does not trigger it"() {
        given: humidity(42)
        when: [43, 44, 45, 46, 47].each { hub.advance(180); humidity(it) }
        then: fan.calls.isEmpty()
    }

    def "a fast rise while still within the stop delta does not start the fan"() {
        given: ref.states.humidity = 50; humidity(40)
        when: hub.advance(60); humidity(46)      // +6, but still below the reference
        then: fan.calls.isEmpty()
    }

    def "a rise setting of 0 turns the trigger off"() {
        given: hub.settings.bathFanRiseDelta = 0; humidity(42)
        when: hub.advance(60); humidity(48)
        then: fan.calls.isEmpty()
    }

    def "a fan started by a fast rise turns off when dry"() {
        given: humidity(42); hub.advance(60); humidity(48); echoOwnCommand(); fan.calls.clear()
        when: hub.advance(600); humidity(43)
        then: fan.commandNames() == ["off"]
    }

    def "a colder bathroom holding the same moisture as the house does not start the fan"() {
        given: "house 37% at 74°F, which is ~50% at 65°F"
        ref.states.humidity = 37; ref.states.temperature = 74
        bath.states.temperature = 65
        when: humidity(49)
        then: fan.calls.isEmpty()
    }

    def "a shower in a colder bathroom still starts the fan"() {
        given: ref.states.humidity = 37; ref.states.temperature = 74
        bath.states.temperature = 65
        when: humidity(61)                       // ~11 above the temperature-corrected 50
        then: fan.commandNames() == ["on"]
    }

    def "without a bathroom temperature the raw reference is used"() {
        given: ref.states.humidity = 37; ref.states.temperature = 74
        when: humidity(49)
        then: fan.commandNames() == ["on"]
    }

    // ── Several bathrooms in one app ─────────────────────────────────────────

    private void guestHumidity(Number v) { hub.script.humidityHandler(hub.event(guestBath, "humidity", v.toString())) }

    def "a shower in one bathroom starts only that bathroom's fan"() {
        when: guestHumidity(55)
        then:
        guestFan.commandNames() == ["on"]
        fan.calls.isEmpty()
        guest().holding
        !st().holding
        hub.logsMatching("Guest Bathroom: humidity")
    }

    def "an off in one bathroom is refused without touching the other"() {
        given: guestHumidity(60); hub.script.fanHandler(hub.event(guestFan, "switch", "on", "digital")); guestFan.calls.clear()
        when: hub.script.fanHandler(hub.event(guestFan, "switch", "off", "physical"))
        then:
        guestFan.commandNames().first() == "on"
        fan.calls.isEmpty()
    }

    def "a reference change re-evaluates every bathroom"() {
        given: ref.states.humidity = 30
        when: hub.script.refHandler(hub.event(ref, "humidity", "30"))
        then: "both are now 10+ above the reference"
        fan.commandNames() == ["on"]
        guestFan.commandNames() == ["on"]
    }

    def "each bathroom's time limit is its own"() {
        given: humidity(60); echoOwnCommand()
        hub.advance(1800)
        guestHumidity(60); hub.script.fanHandler(hub.event(guestFan, "switch", "on", "digital"))
        fan.calls.clear(); guestFan.calls.clear()

        when: "the master's hour is up, the guest's isn't"
        hub.advance(1801); hub.script.checkTimeLimits()

        then:
        fan.commandNames() == ["off"]
        st().expired
        guestFan.calls.isEmpty()
        guest().holding
        hub.scheduled.findAll { it.method == "checkTimeLimits" }.last().delay == 1800 - 1   // the guest's deadline is next
    }

    def "events from devices that aren't a configured bathroom are ignored"() {
        given: def other = new FakeDevice(id: 999, displayName: "Kitchen Sensor", states: [humidity: 90])
        when: hub.script.humidityHandler(hub.event(other, "humidity", "90"))
        then: fan.calls.isEmpty() && guestFan.calls.isEmpty()
    }

    def "a one-bathroom setup ignores leftover settings for bathroom 2"() {
        given: hub.settings.bathroomCount = 1
        when: hub.script.updated()
        then:
        hub.subscriptions.count { it[1] == "switch" } == 1
        !hub.state.containsKey("b2")
    }

    // ── Control switch (fan switch in smart bulb mode) ───────────────────────

    FakeDevice ctrl = new FakeDevice(id: 900, displayName: "Master Shower Fan Control", states: [switch: "off"])

    private void proxy(String type = "updown") {
        hub.settings.control_1 = ctrl; hub.settings.paddleType_1 = type
        fan.states.pushed = null
    }
    private void press(int b, String name = "pushed") { hub.script.buttonHandler(hub.event(fan, name, b.toString())) }
    private void ctrlEvent(String v, String type = "digital") { hub.script.fanHandler(hub.event(ctrl, "switch", v, type)) }
    private void relayEvent(String v, String type = "digital") { hub.script.relayHandler(hub.event(fan, "switch", v, type)) }
    private void humidOn() {
        humidity(60); ctrlEvent("on"); relayEvent("on")    // echoes of the app's own commands
        fan.calls.clear(); ctrl.calls.clear()
    }

    def "subscribes to the control switch, the relay and its buttons"() {
        given: proxy()
        when: hub.script.updated()
        then:
        hub.subscriptions.any { it[0].is(ctrl) && it[1] == "switch" }
        hub.subscriptions.any { it[0].is(fan) && it[1] == "pushed" }
        hub.subscriptions.any { it[0].is(fan) && it[1] == "doubleTapped" }
        !hub.subscriptions.any { it[0].is(fan) && it[1] == "switch" && it[2] == "fanHandler" }
    }

    def "auto-on switches the control switch and the fan"() {
        given: proxy()
        when: humidity(60)
        then:
        ctrl.commandNames() == ["on"]
        fan.commandNames() == ["on"]
    }

    def "a refused paddle off never switches the fan off"() {
        given: proxy(); humidOn()
        when: press(2)
        then:
        !fan.calls.any { it[0] == "off" }
        ctrl.states.switch == "on"
        fan.calls.any { it[0] == "setLEDMode" }
        hub.logsMatching("keeping the fan on")
    }

    def "a refused virtual off turns the control back on and leaves the fan running"() {
        given: proxy(); humidOn()
        when: ctrl.states.switch = "off"; ctrlEvent("off")
        then:
        ctrl.commandNames() == ["on"]
        !fan.calls.any { it[0] == "off" }
        !fan.calls.any { it[0] == "setLEDMode" }
    }

    def "a second paddle off within the window turns the fan off until dry"() {
        given: proxy(); humidOn()
        press(2); ctrlEvent("on"); relayEvent("on"); hub.advance(3)
        fan.calls.clear(); ctrl.calls.clear()
        when: press(2)
        then:
        fan.commandNames() == ["off"]
        ctrl.commandNames() == ["off"]
        st().override
    }

    def "double-tap down turns the fan off at once and leaves it off until dry"() {
        given: proxy(); humidOn()
        when: press(2, "doubleTapped")
        then:
        fan.commandNames() == ["off"]
        ctrl.states.switch == "off"
        st().override
        when: humidity(70)
        then: !fan.calls.any { it[0] == "on" }
    }

    def "paddle off is obeyed when it's dry, paddle on turns the fan on"() {
        given: proxy(); bath.states.humidity = 41
        when: press(1)
        then: fan.commandNames() == ["on"]; ctrl.states.switch == "on"
        when: fan.calls.clear(); press(2)
        then: fan.commandNames() == ["off"]; ctrl.states.switch == "off"
    }

    def "a paddle-on run is turned off after the time limit, fan and control switch both"() {
        given: proxy(); bath.states.humidity = 41
        when: press(1); fan.calls.clear(); ctrl.calls.clear()
        hub.advance(3601); hub.script.checkTimeLimits()
        then:
        ctrl.commandNames() == ["off"]
        fan.commandNames() == ["off"]
    }

    def "a virtual on from Google turns the fan on"() {
        given: proxy()
        when: ctrl.states.switch = "on"; ctrlEvent("on")
        then: fan.commandNames() == ["on"]
    }

    def "single-button toggle: press toggles, double-press forces off"() {
        given: proxy("toggle")
        when: press(1)
        then: ctrl.states.switch == "on"; fan.states.switch == "on"
        when: humidity(60); fan.calls.clear(); press(1)
        then: "refused while humid"
        !fan.calls.any { it[0] == "off" }
        when: press(1, "doubleTapped")
        then: fan.states.switch == "off"; st().override
    }

    def "multi-tap pushes and held events are ignored"() {
        given: proxy()
        when: press(4); press(3); press(2, "held")
        then: fan.calls.isEmpty() && ctrl.calls.isEmpty()
    }

    def "a direct relay command is passed to the control switch"() {
        given: proxy()
        when: relayEvent("on")
        then: ctrl.commandNames() == ["on"]
    }

    def "the app's own relay echo is ignored"() {
        given: proxy(); humidity(60); ctrl.calls.clear()
        when: relayEvent("on")
        then: ctrl.calls.isEmpty()
    }

    def "a relay report right after a paddle press is left to the button handler"() {
        given: proxy(); humidOn(); press(2); ctrl.calls.clear()
        when: relayEvent("off", "physical")
        then: ctrl.calls.isEmpty()
    }

    def "presses still work when the humidity readings are unavailable"() {
        given: proxy(); ref.states.healthStatus = "offline"
        when: press(1); press(2)
        then: fan.commandNames() == ["on", "off"]
    }
}
