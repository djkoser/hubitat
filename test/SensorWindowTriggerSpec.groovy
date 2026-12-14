import spock.lang.Specification
import support.AppHarness
import support.FakeDevice

class SensorWindowTriggerSpec extends Specification {
    FakeDevice m1 = new FakeDevice(id: 1, displayName: "Hall Motion North", states: [motion: "inactive"])
    FakeDevice m2 = new FakeDevice(id: 2, displayName: "Hall Motion South", states: [motion: "inactive"])
    FakeDevice door = new FakeDevice(id: 3, displayName: "Front Door", states: [contact: "closed"])
    FakeDevice light = new FakeDevice(id: 10, displayName: "Hall Light", states: [switch: "off"])
    FakeDevice phone = new FakeDevice(id: 11, displayName: "Phone")
    FakeDevice enable = new FakeDevice(id: 12, displayName: "Enable", states: [switch: "on"])
    AppHarness hub

    def setup() {
        Map s = [logEnable: false, windowSeconds: 30, requiredCount: null, stillTriggered: false, firstSensor: null,
                 cooldownSeconds: 60, switchesOn: [light], autoOffSeconds: null, switchesOff: null,
                 notifiers: [phone], message: null, modes: null, enableSwitch: null,
                 timeRestrict: false, startType: null, startTime: null, startOffset: null,
                 endType: null, endTime: null, endOffset: null,
                 sensors_motion: [m1, m2], state_motion: "active", sensors_contact: [door], state_contact: "open"]
        ["acceleration", "water", "presence", "switch", "lock", "button"].each { s["sensors_$it"] = null; s["state_$it"] = null }
        hub = new AppHarness("sensor-window-trigger.groovy", s)
        hub.state.clear()
        hub.script.updated()
    }

    private void trip(FakeDevice d, String attr = "motion", String v = "active") { hub.script.sensorHandler(hub.event(d, attr, v)) }
    private void openDoor() { trip(door, "contact", "open") }

    def "subscribes to every chosen sensor"() {
        expect:
        hub.subscriptions.any { it[1] == "motion" }
        hub.subscriptions.any { it[1] == "contact" }
    }

    def "fires when every sensor triggers within the window"() {
        when: trip(m1); hub.advance(10); openDoor(); hub.advance(10)
        then: light.calls.isEmpty()
        when: trip(m2)
        then:
        light.commandNames() == ["on"]
        phone.calls[0][1].contains("Hall Motion North")
        hub.logsMatching("running the actions")
    }

    def "does not fire when one is outside the window"() {
        when: trip(m1); hub.advance(20); openDoor(); hub.advance(15); trip(m2)
        then: light.calls.isEmpty()
        when: "m1 again brings all three within 30 s"
        hub.advance(1); trip(m1)
        then: light.commandNames() == ["on"]
    }

    def "the wrong state does not count"() {
        when: trip(m1); openDoor(); trip(m2, "motion", "inactive")
        then: light.calls.isEmpty()
    }

    def "repeat triggers from one sensor count once"() {
        when: trip(m1); trip(m1); trip(m1); openDoor()
        then: light.calls.isEmpty()
    }

    def "how many: fires when that many trigger"() {
        given: hub.settings.requiredCount = 2
        when: trip(m1); openDoor()
        then: light.commandNames() == ["on"]
    }

    def "still triggered: a sensor that has gone back no longer counts"() {
        given: hub.settings.stillTriggered = true
        when: openDoor(); door.states.contact = "closed"; trip(m1); trip(m2)
        then: light.calls.isEmpty()
    }

    def "first sensor: others before it are ignored"() {
        given: hub.settings.firstSensor = "3"
        when: trip(m1); trip(m2); openDoor()
        then: light.calls.isEmpty()
        when: trip(m1); trip(m2)
        then: light.commandNames() == ["on"]
    }

    def "the window restarts after firing, and cooldown blocks a quick repeat"() {
        given: trip(m1); trip(m2); openDoor(); light.calls.clear(); light.states.switch = "off"
        when: hub.advance(10); trip(m1); trip(m2); openDoor()
        then: light.calls.isEmpty()
        when: hub.advance(60); trip(m1); trip(m2); openDoor()
        then: light.commandNames() == ["on"]
    }

    def "enable switch off blocks the actions"() {
        given: hub.settings.enableSwitch = enable; enable.states.switch = "off"
        when: trip(m1); trip(m2); openDoor()
        then:
        light.calls.isEmpty()
        hub.logsMatching("Enable is off")
    }

    def "auto-off schedules the switches back off"() {
        given: hub.settings.autoOffSeconds = 120
        when: trip(m1); trip(m2); openDoor()
        then: hub.scheduled.any { it.method == "autoOff" && it.delay == 120 }
        when: hub.script.autoOff()
        then: light.commandNames() == ["on", "off"]
    }

    def "test button runs the actions"() {
        when: hub.script.appButtonHandler("testActions")
        then: light.commandNames() == ["on"]
    }

    private void at(String hhmm) {
        hub.clock = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").parse("2026-11-24 " + hhmm).time
    }
    private void hours(String start, String end) {
        hub.settings.timeRestrict = true
        hub.settings.startType = "time"; hub.settings.startTime = "2026-11-24T${start}:00.000-0600"
        hub.settings.endType = "time"; hub.settings.endTime = "2026-11-24T${end}:00.000-0600"
    }
    private void allThree() { trip(m1); trip(m2); openDoor() }

    def "time of day: fires inside the window, not outside it"() {
        given: hours("09:00", "17:00")
        when: at("08:59"); allThree()
        then:
        light.calls.isEmpty()
        hub.logsMatching("outside 9:00 AM – 5:00 PM")
        when: at("09:00"); allThree()
        then: light.commandNames() == ["on"]
    }

    def "time of day: the end is exclusive"() {
        given: hours("09:00", "17:00")
        when: at("17:00"); allThree()
        then: light.calls.isEmpty()
    }

    def "time of day: a window can cross midnight"() {
        given: hours("22:00", "06:00")
        when: at("12:00"); allThree()
        then: light.calls.isEmpty()
        when: at("23:30"); allThree()
        then: light.commandNames() == ["on"]
        when: "early next morning"
        light.calls.clear(); light.states.switch = "off"; hub.state.remove("cooldownUntil"); at("05:59"); allThree()
        then: light.commandNames() == ["on"]
    }

    def "time of day: sunset with an offset until sunrise"() {
        given:
        hub.settings.timeRestrict = true
        hub.settings.startType = "sunset"; hub.settings.startOffset = -30   // 4:00 PM
        hub.settings.endType = "sunrise"; hub.settings.endOffset = 0         // 7:00 AM
        when: at("15:59"); allThree()
        then: light.calls.isEmpty()
        when: at("16:00"); allThree()
        then: light.commandNames() == ["on"]
    }

    def "time of day: plain HH:mm settings (as the hub stores them) work"() {
        given:
        hub.settings.timeRestrict = true
        hub.settings.startType = "sunset"; hub.settings.startOffset = 30    // 5:00 PM
        hub.settings.endType = "time"; hub.settings.endTime = "02:00"
        when: at("12:00"); allThree()
        then: light.calls.isEmpty()
        when: at("17:00"); allThree()
        then: light.commandNames() == ["on"]
    }

    def "time of day: off by default, so any time works"() {
        when: at("03:00"); allThree()
        then: light.commandNames() == ["on"]
    }

    private void switchEvt(FakeDevice d, String v) { hub.script.switchHandler(hub.event(d, "switch", v, "physical")) }

    def "auto-off: a light that was already on stays on"() {
        given: hub.settings.autoOffSeconds = 300; light.states.switch = "on"
        when: allThree()
        then: !hub.isScheduled("autoOff")
        when: hub.script.autoOff()
        then:
        light.calls.isEmpty()
        light.states.switch == "on"
    }

    def "auto-off: a light turned on by hand meanwhile stays on"() {
        given: hub.settings.autoOffSeconds = 300
        when: allThree()
        then: light.commandNames() == ["on"]
        when: "someone presses on at the wall a minute later"
        hub.advance(60); switchEvt(light, "on")
        hub.script.autoOff()
        then: light.commandNames() == ["on"]
    }

    def "auto-off: the app's own on event doesn't cancel it"() {
        given: hub.settings.autoOffSeconds = 300
        when: allThree(); switchEvt(light, "on"); hub.advance(300); hub.script.autoOff()
        then: light.commandNames() == ["on", "off"]
    }

    def "auto-off: off then on by hand stays on"() {
        given: hub.settings.autoOffSeconds = 300
        when: allThree(); hub.advance(30); switchEvt(light, "off"); light.states.switch = "on"; switchEvt(light, "on")
        hub.script.autoOff()
        then: light.commandNames() == ["on"]
    }
}
