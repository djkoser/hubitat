import spock.lang.Specification
import support.AppHarness
import support.FakeDevice

class ScenesSpec extends Specification {
    FakeDevice kitchen = new FakeDevice(id: 1, displayName: "Kitchen Chandelier", states: [switch: "on"])
    FakeDevice tv = new FakeDevice(id: 2, displayName: "TV Stand Light", states: [switch: "off"], commands: ["on", "off"] as Set)
    FakeDevice cabinet = new FakeDevice(id: 3, displayName: "Upper Cabinet Lights", states: [switch: "off"])
    FakeDevice headboard = new FakeDevice(id: 4, displayName: "David Headboard Light", states: [switch: "on"])
    FakeDevice guestLamp = new FakeDevice(id: 5, displayName: "Guest Bedroom Lamp", states: [switch: "on"])
    FakeDevice nightLight = new FakeDevice(id: 6, displayName: "Living Room Night Light", states: [switch: "off"], commands: ["on", "off"] as Set)
    FakeDevice sleepSwitch = new FakeDevice(id: 50, displayName: "Sleep", states: [switch: "off"])
    FakeDevice relaxSwitch = new FakeDevice(id: 51, displayName: "Relax", states: [switch: "off"])
    FakeDevice lock = new FakeDevice(id: 60, displayName: "Front Door Lock")
    FakeDevice camera = new FakeDevice(id: 70, displayName: "Driveway (SW)")
    AppHarness hub

    def setup() {
        Map s = [logEnable: false, pool: [kitchen, tv, cabinet, headboard, guestLamp, nightLight], sceneCount: 2,
                 name_1: "Sleep", trigger_1: sleepSwitch, offAll_1: true, keepRooms_1: ["Master Bedroom"], keepDevs_1: null,
                 offDevs_1: null, onDevs_1: null, dimDevs_1: null, locks_1: null, garageClose_1: null, spotlights_1: [camera],
                 name_2: "Relax", trigger_2: relaxSwitch, offAll_2: false, keepRooms_2: null, keepDevs_2: null,
                 offDevs_2: ["1"], onDevs_2: ["2"], dimDevs_2: ["3"], level_2_3: 40, locks_2: null, garageClose_2: null, spotlights_2: null]
        hub = new AppHarness("scenes.groovy", s)
        hub.rooms = [[id: 1L, name: "Master Bedroom", deviceIds: [4L]], [id: 2L, name: "Guest Bedroom", deviceIds: [5L]],
                     [id: 3L, name: "Kitchen", deviceIds: [1L, 3L]]]
        hub.state.clear()
        hub.script.updated()
    }

    private void press(FakeDevice sw) { hub.script.triggerHandler(hub.event(sw, "switch", "on")) }

    def "subscribes to each scene's switch turning on"() {
        expect:
        hub.subscriptions.count { it[1] == "switch.on" } == 2
    }

    def "all-off scene turns off the whole pool except the kept room"() {
        when: press(sleepSwitch)
        then:
        [kitchen, tv, cabinet, guestLamp, nightLight].every { it.commandNames() == ["off"] }
        headboard.calls.isEmpty()
        camera.calls == [["setSpotlight", "off"]]
    }

    def "a light added to the pool later is included automatically"() {
        given:
        FakeDevice newLight = new FakeDevice(id: 7, displayName: "New Porch Light")
        hub.settings.pool = hub.settings.pool + [newLight]
        when: press(sleepSwitch)
        then: newLight.commandNames() == ["off"]
    }

    def "a light moved into a kept room is kept"() {
        given: hub.rooms[0].deviceIds = [4L, 5L]
        when: press(sleepSwitch)
        then: guestLamp.calls.isEmpty()
    }

    def "kept lights and lights the scene turns on are never turned off"() {
        given:
        hub.settings.keepDevs_1 = ["5"]
        hub.settings.onDevs_1 = ["6"]
        when: press(sleepSwitch)
        then:
        guestLamp.calls.isEmpty()
        nightLight.commandNames() == ["on"]
        kitchen.commandNames() == ["off"]
    }

    def "list scene turns off, on and dims only its own lights"() {
        when: press(relaxSwitch)
        then:
        kitchen.commandNames() == ["off"]
        tv.commandNames() == ["on"]
        cabinet.calls == [["setLevel", 40]]
        [headboard, guestLamp, nightLight].every { it.calls.isEmpty() }
    }

    def "locks locks"() {
        given: hub.settings.locks_2 = [lock]
        when: press(relaxSwitch)
        then: lock.commandNames() == ["lock"]
    }

    def "closes open garage doors and leaves closed ones alone"() {
        given:
        FakeDevice openDoor = new FakeDevice(id: 80, displayName: "Front Garage Door", states: [door: "open"])
        FakeDevice shutDoor = new FakeDevice(id: 81, displayName: "Rear Garage Door", states: [door: "closed"])
        hub.settings.garageClose_2 = [openDoor, shutDoor]
        when: press(relaxSwitch)
        then:
        openDoor.commandNames() == ["close"]
        shutDoor.calls.isEmpty()
        hub.script.preview(2).contains("Closes garage doors:</b> Front Garage Door, Rear Garage Door")
    }

    def "a switch that isn't a scene trigger does nothing"() {
        when: hub.script.triggerHandler(hub.event(lock, "switch", "on"))
        then: [kitchen, tv, cabinet, headboard, guestLamp, nightLight].every { it.calls.isEmpty() }
    }

    def "the Run button runs its scene"() {
        when: hub.script.appButtonHandler("run_2")
        then: tv.commandNames() == ["on"]
    }

    def "a camera without a spotlight command is skipped"() {
        given: camera.commands = ["refresh"] as Set
        when: press(sleepSwitch)
        then: camera.calls.isEmpty()
    }

    def "preview lists what the scene turns off and leaves alone"() {
        when: String p = hub.script.preview(1)
        then:
        p.contains("Turns off (5):")
        p.contains("Leaves alone (1):</b> David Headboard Light")
        p.contains("Spotlights off:</b> Driveway (SW)")
    }

    def "dimmer choices are only lights that can set a level"() {
        expect:
        hub.script.dimOptions().keySet() == ["1", "3", "4", "5"] as Set
    }
}
