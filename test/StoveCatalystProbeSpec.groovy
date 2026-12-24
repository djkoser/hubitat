import spock.lang.Specification
import spock.lang.Unroll
import support.DeviceHarness

class StoveCatalystProbeSpec extends Specification {
    List<List<String>> sent = []    // each batch of Zigbee commands the driver sends

    DeviceHarness probe(Map settings = [:]) {
        def h = new DeviceHarness("stove-catalyst-probe.groovy", [activeAbove: 500, statusDeadband: 25, catalystOffset: 0,
                                                          offlineAfterMinutes: 15, txtEnable: false, logEnable: false] + settings)
        // hubitat_ci can't supply the hub's zigbee object, so reads are stubbed and sent commands captured
        def mc = new ExpandoMetaClass(h.script.getClass(), false, true)
        mc.refresh = { -> [] }
        mc.sendZigbee = { List cmds -> sent << cmds }
        mc.initialize()
        h.script.setMetaClass(mc)
        return h
    }

    static String floatHex(float f) { String.format('%08X', Float.floatToIntBits(f)) }

    @Unroll
    def "ZCL single float #hex is #value"() {
        expect: DeviceHarness.class && new DeviceHarness("stove-catalyst-probe.groovy").script.hexToFloat(hex) == value
        where:
        hex        | value
        '44A28000' | 1300.0f
        '43F00000' | 480.0f
        'C1200000' | -10.0f
    }

    def "a NaN reading decodes as NaN"() {
        expect: probe().script.hexToFloat('7FC00000').isNaN()
    }

    @Unroll
    def "Configure Reporting change #change is sent least significant byte first as #hex"() {
        expect: probe().script.floatHexLittleEndian(change as float) == hex
        where:
        change | hex
        2.0    | '00000040'   // 0x40000000
        0.5    | '0000003F'   // 0x3F000000
    }

    def "catalyst report becomes a °F temperature and the board report a board temperature"() {
        given: def h = probe()
        when:
        h.script.handleMessage([cluster: '000C', clusterInt: 0x000C, attrId: '0055', endpoint: '01', value: floatHex(704.5f)])
        h.script.handleMessage([cluster: '000C', clusterInt: 0x000C, attrId: '0055', endpoint: '02', value: floatHex(31.25f)])
        then:
        h.last('temperature') == 1300      // 704.5 °C = 1300.1 °F, whole degrees
        h.last('boardTemperature') == 88.3 // 31.25 °C = 88.25 °F
        h.last('healthStatus') == 'online'
        h.last('catalystStatus') == 'active'
    }

    def "ignores other clusters and attributes"() {
        given: def h = probe()
        when:
        h.script.handleMessage([cluster: '0000', clusterInt: 0x0000, attrId: '0005', endpoint: '01', value: '41'])
        h.script.handleMessage([cluster: '000C', clusterInt: 0x000C, attrId: '0051', endpoint: '01', value: '00'])
        then: h.events.isEmpty()
    }

    def "calibration offset is added to the catalyst reading"() {
        given: def h = probe(catalystOffset: 40)
        when: h.script.handleReading(1, 260.0f)    // 500 °F
        then: h.last('temperature') == 540
    }

    def "status rises at the threshold and falls only below threshold minus deadband"() {
        given: def h = probe()
        expect:
        status(h, 499) == 'inactive'
        status(h, 500) == 'active'
        status(h, 480) == 'active'      // inside the 25° deadband
        status(h, 474) == 'inactive'
        status(h, 490) == 'inactive'    // rising again needs the full threshold
    }

    def "too hot only once a threshold is set, with the same deadband"() {
        given: def h = probe(tooHotAbove: 1400)
        expect:
        status(h, 1399) == 'active'
        status(h, 1400) == 'too hot'
        status(h, 1380) == 'too hot'
        status(h, 1370) == 'active'
        probeStatusAt(probe(), 1600) == 'active'   // no too-hot threshold: never "too hot"
    }

    def "a NaN catalyst reading is a fault, logged once; a good reading clears it"() {
        given: def h = probe()
        when: 2.times { h.script.handleReading(1, Float.NaN) }
        then:
        h.last('catalystStatus') == 'fault'
        h.logsMatching('probe fault').size() == 1
        h.last('temperature') == null
        when: h.script.handleReading(1, 100.0f)
        then: h.last('catalystStatus') == 'inactive'
    }

    def "offline after the configured minutes without reports"() {
        given: def h = probe()
        h.script.handleReading(2, 30.0f)
        when: h.clock += 14 * 60000L; h.script.healthCheck()
        then: h.last('healthStatus') == 'online'
        when: h.clock += 2 * 60000L; h.script.healthCheck()
        then: h.last('healthStatus') == 'offline'
        when: h.script.handleReading(2, 30.0f)
        then: h.last('healthStatus') == 'online'
    }

    def "pairing (installed) starts the offline check without a preferences save"() {
        given: def h = probe()
        when: h.script.installed()
        then: h.scheduled*.method.contains('healthCheck')
    }

    def "hub startup schedules the reporting setup and the offline check"() {
        given: def h = probe()
        when: h.script.initialize()
        then: h.scheduled*.method.containsAll(['restoreReporting', 'healthCheck'])
    }

    def "a silent catalyst gets its reporting set up again, even while the board still reports"() {
        given: def h = probe(reportMaxSeconds: 300)
        h.script.handleReading(1, 100.0f)
        when: h.clock += 10 * 60000L; h.script.healthCheck()
        then: sent.isEmpty()
        when: h.clock += 2 * 60000L; h.script.handleReading(2, 30.0f); h.script.healthCheck()
        then:
        sent.size() == 1
        sent[0].findAll { it.startsWith('zdo bind') }.size() == 2
        sent[0].any { it.startsWith('he cr') && it.contains('0x01 0x000C 0x0055 0x39 10 300 {00000040}') }
        sent[0].any { it.startsWith('he cr') && it.contains('0x02 0x000C 0x0055 0x39 10 300 {0000003F}') }
        when: h.script.handleReading(1, 100.0f); h.script.healthCheck()
        then: sent.size() == 1
    }

    def "zone labels carry the thresholds and follow the status"() {
        given: def h = probe(activeAbove: 600, tooHotAbove: 1300, statusDeadband: 50)
        when: h.script.publishZones()
        then:
        new groovy.json.JsonSlurper().parseText(h.last('catalystZoneValues') as String) ==
                ['Inactive, below 600°F', 'Active, 600 to 1300°F', 'Too hot, 1300°F and up', 'Probe fault']
        h.last('catalystZone') == 'Inactive, below 600°F'
        when: status(h, 650)
        then: h.last('catalystZone') == 'Active, 600 to 1300°F'
        when: status(h, 1310)
        then: h.last('catalystZone') == 'Too hot, 1300°F and up'
        when: h.script.handleReading(1, Float.NaN)
        then: h.last('catalystZone') == 'Probe fault'
    }

    def "without a too-hot threshold the active zone is open-ended"() {
        given: def h = probe(activeAbove: 600)
        when: h.script.publishZones()
        then: new groovy.json.JsonSlurper().parseText(h.last('catalystZoneValues') as String) ==
                ['Inactive, below 600°F', 'Active, 600°F and up', 'Probe fault']
    }

    /** Feed a °F value through the catalyst endpoint and return the status */
    String status(DeviceHarness h, BigDecimal fahrenheit) {
        h.script.handleReading(1, ((fahrenheit - 32) * 5 / 9) as float)
        return h.current.catalystStatus ?: 'inactive'
    }
    String probeStatusAt(DeviceHarness h, BigDecimal f) { status(h, f) }
}
