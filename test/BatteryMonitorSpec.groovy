import spock.lang.Specification
import support.AppHarness
import support.FakeDevice

class BatteryMonitorSpec extends Specification {
    FakeDevice sensor = new FakeDevice(id: 53, displayName: "Washing Machine", states: [battery: 60])
    FakeDevice phone = new FakeDevice(id: 159, displayName: "David's SMS")
    AppHarness hub

    def setup() {
        hub = new AppHarness("battery-monitor.groovy", [batteryDevices: [sensor], notificationDevices: [phone],
                             highThreshold: 75, mediumThreshold: 50, lowThreshold: 25, criticalThreshold: 5, enableDebug: false])
        hub.script.installed()
    }

    private void report(String v) { hub.script.batteryHandler(hub.event(sensor, "battery", v)) }
    private List texts() { phone.calls.findAll { it[0] == "deviceNotification" }.collect { it[1] } }

    def "dropping into a lower level texts once"() {
        when: report("50")
        then: texts().size() == 1
    }

    def "a battery jittering on a boundary texts once, not on every dip"() {
        when: report("50"); report("51"); report("50"); report("52"); report("49")
        then: texts().size() == 1
    }

    def "a real recovery past the boundary counts, so a later drop texts again"() {
        when: report("50"); report("60"); report("50")
        then: texts().size() == 3   // dropped, back up to high, dropped again
    }

    def "decimal battery values are read instead of failing"() {
        when: report("49.6")
        then:
        texts().size() == 1
        hub.state.deviceStates["53"].lastBattery == 50
    }
}
