/**
 * Stove Catalyst Probe
 *
 * Driver for the homemade Zigbee catalyst thermometer on the Ambiance Hipster 20: a K-type probe in the
 * catalyst thermometer port, read by an MCP9600 thermocouple amplifier on an ESP32-C6
 * (firmware: firmware/stove-catalyst-probe in this repo).
 *
 * The device reports in °C over the Analog Input cluster (0x000C, PresentValue 0x0055, single float),
 * because the standard Temperature Measurement cluster tops out at 327.67 °C and a catalyst runs hotter.
 *   Endpoint 1: catalyst (thermocouple hot junction)
 *   Endpoint 2: board (MCP9600 cold junction), i.e. the temperature inside the electronics box
 * A reading of NaN means the firmware can't read the MCP9600 (or its input range was exceeded); the driver
 * reports a fault. A disconnected probe is not detected: it reads close to the board temperature.
 *
 * catalystStatus follows the stove manual's zones with hysteresis: "active" at or above the active
 * threshold, back to "inactive" below it minus the deadband; "too hot" only once a too-hot threshold
 * is set (the manual gives no number: calibrate against the factory dial first).
 *
 * catalystZone repeats the status as a label that carries the thresholds ("Active, 600 to 1300°F"), and
 * catalystZoneValues lists every label as JSON. Both are for Google Home (Google Home Community Modes
 * trait, values "@catalystZoneValues"), so Google can say where the catalyst sits between good and bad.
 *
 * Reporting restores itself: the probe can stop sending reports while still answering reads (seen when the hub
 * restarted for a platform update, Dec 22 2026). The driver sends the binding and reporting setup again after every
 * hub start, and whenever the catalyst has missed two heartbeats.
 */
import groovy.transform.Field

@Field static final String DRIVER_VERSION = '1.2.0'
@Field static final int CLUSTER_ANALOG_INPUT = 0x000C
@Field static final int ATTR_PRESENT_VALUE = 0x0055
@Field static final int ENDPOINT_CATALYST = 0x01
@Field static final int ENDPOINT_BOARD = 0x02
@Field static final String ZCL_TYPE_FLOAT = '39'

// Preference defaults (the stove manual: catalyst healthy above 500 °F; no numeric "too hot")
@Field static final BigDecimal DEFAULT_ACTIVE_ABOVE = 500
@Field static final BigDecimal DEFAULT_STATUS_DEADBAND = 25
@Field static final BigDecimal DEFAULT_CATALYST_OFFSET = 0
@Field static final Integer DEFAULT_REPORT_MIN_SECONDS = 10     // same defaults as the firmware
@Field static final Integer DEFAULT_REPORT_MAX_SECONDS = 300
@Field static final BigDecimal DEFAULT_CATALYST_REPORT_CHANGE_C = 2
@Field static final BigDecimal DEFAULT_BOARD_REPORT_CHANGE_C = 0.5
@Field static final Integer DEFAULT_OFFLINE_AFTER_MINUTES = 15  // three missed max-interval reports
@Field static final int LOGS_OFF_SECONDS = 1800
@Field static final int HEALTH_CHECK_SECONDS = 300
@Field static final int ZIGBEE_COMMAND_DELAY_MS = 200
@Field static final int STARTUP_CONFIGURE_SECONDS = 120         // let the Zigbee radio settle after a hub start
@Field static final int MISSED_HEARTBEATS_BEFORE_RESTORE = 2
@Field static final int HEARTBEAT_GRACE_SECONDS = 60

metadata {
    definition(name: 'Stove Catalyst Probe', namespace: 'djkoser', author: 'David Koser', singleThreaded: true,
               importUrl: 'https://raw.githubusercontent.com/djkoser/hubitat/refs/heads/main/stove-catalyst-probe.groovy') {
        capability 'Sensor'
        capability 'TemperatureMeasurement'
        capability 'Configuration'
        capability 'Refresh'
        capability 'HealthCheck'
        capability 'Initialize'     // the hub runs initialize() at startup

        attribute 'catalystStatus', 'enum', ['inactive', 'active', 'too hot', 'fault']
        attribute 'catalystZone', 'string'
        attribute 'catalystZoneValues', 'string'    // JSON list of every catalystZone label (for Google Home)
        attribute 'boardTemperature', 'number'
        attribute 'healthStatus', 'enum', ['online', 'offline']
        attribute 'lastReading', 'date'

        fingerprint profileId: '0104', endpointId: '01', inClusters: '0000,0003,000C', outClusters: '',
                    manufacturer: 'djkoser', model: 'StoveCatalystProbe', deviceJoinName: 'Stove Catalyst Probe'
    }

    preferences {
        input 'activeAbove', 'decimal', title: 'Catalyst active at or above (hub temperature scale)', defaultValue: DEFAULT_ACTIVE_ABOVE
        input 'tooHotAbove', 'decimal', title: 'Catalyst too hot at or above (hub temperature scale; blank = off until calibrated)'
        input 'statusDeadband', 'decimal', title: 'Status deadband (degrees below a threshold before the status drops back)', defaultValue: DEFAULT_STATUS_DEADBAND
        input 'catalystOffset', 'decimal', title: 'Catalyst calibration offset (degrees, added to the reading)', defaultValue: DEFAULT_CATALYST_OFFSET
        input 'reportMinSeconds', 'number', title: 'Fastest report interval (seconds)', defaultValue: DEFAULT_REPORT_MIN_SECONDS
        input 'reportMaxSeconds', 'number', title: 'Report at least every (seconds)', defaultValue: DEFAULT_REPORT_MAX_SECONDS
        input 'catalystReportChange', 'decimal', title: 'Catalyst: report a change of (°C)', defaultValue: DEFAULT_CATALYST_REPORT_CHANGE_C
        input 'boardReportChange', 'decimal', title: 'Board: report a change of (°C)', defaultValue: DEFAULT_BOARD_REPORT_CHANGE_C
        input 'offlineAfterMinutes', 'number', title: 'Mark offline after no reports for (minutes)', defaultValue: DEFAULT_OFFLINE_AFTER_MINUTES
        input 'logEnable', 'bool', title: 'Debug logging (turns itself off after 30 minutes)', defaultValue: false
        input 'txtEnable', 'bool', title: 'Description text logging', defaultValue: true
    }
}

void installed() {
    log.info "${device.displayName}: installed (driver ${DRIVER_VERSION})"
    sendEvent(name: 'catalystStatus', value: 'inactive')
    publishZones()
    scheduleHealthCheck()
}

/** Pairing runs installed() and configure(), not updated(), so both paths start the offline check. */
void scheduleHealthCheck() {
    runIn(HEALTH_CHECK_SECONDS, 'healthCheck')
}

/** Hub startup: reports may not survive a hub restart, so set them up again once Zigbee has settled. */
void initialize() {
    scheduleHealthCheck()
    runIn(STARTUP_CONFIGURE_SECONDS, 'restoreReporting')
}

void restoreReporting() {
    log.info "${device.displayName}: sending the binding and reporting setup"
    sendZigbee(configure())
}

void updated() {
    unschedule()
    if (logEnable) runIn(LOGS_OFF_SECONDS, 'logsOff')
    publishZones()
    sendZigbee(configure())
}

void sendZigbee(List<String> cmds) {
    sendHubCommand(new hubitat.device.HubMultiAction(cmds, hubitat.device.Protocol.ZIGBEE))
}

void logsOff() {
    device.updateSetting('logEnable', [value: 'false', type: 'bool'])
    log.info "${device.displayName}: debug logging off"
}

/** Binds both endpoints to the hub and sets their reporting; the firmware's own defaults apply until this runs. */
List<String> configure() {
    scheduleHealthCheck()
    String dni = device.deviceNetworkId
    String hubIeee = device.zigbeeId
    int minS = (reportMinSeconds ?: DEFAULT_REPORT_MIN_SECONDS) as int
    int maxS = (reportMaxSeconds ?: DEFAULT_REPORT_MAX_SECONDS) as int
    List<String> cmds = []
    [[ENDPOINT_CATALYST, catalystReportChange ?: DEFAULT_CATALYST_REPORT_CHANGE_C], [ENDPOINT_BOARD, boardReportChange ?: DEFAULT_BOARD_REPORT_CHANGE_C]].each { ep, change ->
        String epHex = hex2(ep as int)
        cmds << "zdo bind 0x${dni} 0x${epHex} 0x01 0x${hex4(CLUSTER_ANALOG_INPUT)} {${hubIeee}} {}"
        cmds << "delay ${ZIGBEE_COMMAND_DELAY_MS}"
        cmds << "he cr 0x${dni} 0x${epHex} 0x${hex4(CLUSTER_ANALOG_INPUT)} 0x${hex4(ATTR_PRESENT_VALUE)} 0x${ZCL_TYPE_FLOAT} " +
                "${minS} ${maxS} {${floatHexLittleEndian(change as float)}} {}"
        cmds << "delay ${ZIGBEE_COMMAND_DELAY_MS}"
    }
    if (logEnable) log.debug "configure: ${cmds}"
    return cmds + refresh()
}

List<String> refresh() {
    return [ENDPOINT_CATALYST, ENDPOINT_BOARD].collectMany { ep ->
        zigbee.readAttribute(CLUSTER_ANALOG_INPUT, ATTR_PRESENT_VALUE, [destEndpoint: ep])
    }
}

/** HealthCheck */
List<String> ping() { return refresh() }

void parse(String description) {
    if (logEnable) log.debug "parse: ${description}"
    Map msg = zigbee.parseDescriptionAsMap(description)
    if (msg == null) return
    handleMessage(msg)
}

void handleMessage(Map msg) {
    if (msg.clusterInt != CLUSTER_ANALOG_INPUT && msg.cluster != hex4(CLUSTER_ANALOG_INPUT)) return
    List<Map> attrs = [msg] + (msg.additionalAttrs ?: [])
    attrs.each { Map a ->
        if ((a.attrId ?: msg.attrId)?.toUpperCase() != hex4(ATTR_PRESENT_VALUE) || a.value == null) return
        int ep = Integer.parseInt((msg.endpoint ?: '01') as String, 16)
        handleReading(ep, hexToFloat(a.value as String))
    }
}

void handleReading(int endpoint, Float celsius) {
    markOnline()
    if (endpoint == ENDPOINT_CATALYST) {
        state.lastCatalystReport = now()
        if (celsius == null || celsius.isNaN()) {
            if (device.currentValue('catalystStatus') != 'fault') {
                sendEvent(name: 'catalystStatus', value: 'fault', descriptionText: "${device.displayName}: can't read the thermocouple amplifier")
                publishZone('fault')
                log.warn "${device.displayName}: probe fault (the firmware can't read the MCP9600)"
            }
            return
        }
        BigDecimal t = toHubScale(celsius) + ((catalystOffset ?: DEFAULT_CATALYST_OFFSET) as BigDecimal)
        t = t.setScale(0, BigDecimal.ROUND_HALF_UP)
        String unit = "°${location.temperatureScale}"
        sendEvent(name: 'temperature', value: t, unit: unit, descriptionText: "${device.displayName} catalyst is ${t}${unit}")
        if (txtEnable) log.info "${device.displayName} catalyst is ${t}${unit}"
        updateStatus(t)
    } else if (endpoint == ENDPOINT_BOARD) {
        if (celsius == null || celsius.isNaN()) return
        BigDecimal t = toHubScale(celsius).setScale(1, BigDecimal.ROUND_HALF_UP)
        String unit = "°${location.temperatureScale}"
        sendEvent(name: 'boardTemperature', value: t, unit: unit, descriptionText: "${device.displayName} board is ${t}${unit}")
    }
}

/** Status with hysteresis: rising crosses a threshold at its value, falling needs to go below it minus the deadband. */
void updateStatus(BigDecimal t) {
    String current = device.currentValue('catalystStatus') ?: 'inactive'
    BigDecimal active = (activeAbove ?: DEFAULT_ACTIVE_ABOVE) as BigDecimal
    BigDecimal tooHot = tooHotAbove != null ? tooHotAbove as BigDecimal : null
    BigDecimal band = (statusDeadband != null ? statusDeadband : DEFAULT_STATUS_DEADBAND) as BigDecimal
    String next
    if (tooHot != null && (t >= tooHot || (current == 'too hot' && t >= tooHot - band))) {
        next = 'too hot'
    } else if (t >= active || ((current == 'active' || current == 'too hot') && t >= active - band)) {
        next = 'active'
    } else {
        next = 'inactive'
    }
    if (next != current) {
        sendEvent(name: 'catalystStatus', value: next, descriptionText: "${device.displayName} catalyst is ${next}")
        if (txtEnable) log.info "${device.displayName} catalyst is ${next} (${t}°${location.temperatureScale})"
    }
    if (next != current || device.currentValue('catalystZone') == null) publishZone(next)
}

/** Each status's label, with the thresholds in it, in order from cold to fault */
Map<String, String> zoneLabels() {
    String unit = "°${location.temperatureScale}"
    String active = formatDegrees((activeAbove ?: DEFAULT_ACTIVE_ABOVE) as BigDecimal)
    String tooHot = tooHotAbove != null ? formatDegrees(tooHotAbove as BigDecimal) : null
    Map<String, String> labels = [inactive: "Inactive, below ${active}${unit}".toString()]
    if (tooHot != null) {
        labels.active = "Active, ${active} to ${tooHot}${unit}".toString()
        labels['too hot'] = "Too hot, ${tooHot}${unit} and up".toString()
    } else {
        labels.active = "Active, ${active}${unit} and up".toString()
    }
    labels.fault = 'Probe fault'
    return labels
}

static String formatDegrees(BigDecimal d) { d.stripTrailingZeros().toPlainString() }

void publishZone(String status) {
    String label = zoneLabels()[status]
    if (label != null) sendEvent(name: 'catalystZone', value: label)
}

/** Publishes the label list, then relabels the current status (thresholds may have changed) */
void publishZones() {
    sendEvent(name: 'catalystZoneValues', value: groovy.json.JsonOutput.toJson(zoneLabels().values() as List))
    publishZone(device.currentValue('catalystStatus') ?: 'inactive')
}

void markOnline() {
    state.lastReport = now()
    sendEvent(name: 'lastReading', value: new Date())
    if (device.currentValue('healthStatus') != 'online') sendEvent(name: 'healthStatus', value: 'online')
}

void healthCheck() {
    runIn(HEALTH_CHECK_SECONDS, 'healthCheck')
    long limitMs = ((offlineAfterMinutes ?: DEFAULT_OFFLINE_AFTER_MINUTES) as long) * 60000L
    if (state.lastReport != null && now() - (state.lastReport as long) > limitMs &&
            device.currentValue('healthStatus') != 'offline') {
        sendEvent(name: 'healthStatus', value: 'offline')
        log.warn "${device.displayName}: no reports for over ${offlineAfterMinutes ?: DEFAULT_OFFLINE_AFTER_MINUTES} minutes"
    }
    if (catalystReportsMissing()) {
        log.warn "${device.displayName}: the catalyst missed ${MISSED_HEARTBEATS_BEFORE_RESTORE} heartbeat reports"
        restoreReporting()
    }
}

/** The probe reports at least every reportMaxSeconds even when nothing changes, so a longer silence means reporting stopped. */
boolean catalystReportsMissing() {
    Long last = (state.lastCatalystReport ?: state.lastReport) as Long
    if (last == null) return false
    long maxS = (reportMaxSeconds ?: DEFAULT_REPORT_MAX_SECONDS) as long
    return now() - last > (maxS * MISSED_HEARTBEATS_BEFORE_RESTORE + HEARTBEAT_GRACE_SECONDS) * 1000L
}

BigDecimal toHubScale(Float celsius) {
    BigDecimal c = new BigDecimal(celsius.toString())
    return location.temperatureScale == 'F' ? c * 9 / 5 + 32 : c
}

/** ZCL single float as the hub shows it (most significant byte first) to a Float */
static Float hexToFloat(String hex) {
    return Float.intBitsToFloat(Long.parseLong(hex, 16).intValue())
}

/** A float's bytes least significant first, as a Configure Reporting change field wants them */
static String floatHexLittleEndian(float f) {
    String be = String.format('%08X', Float.floatToIntBits(f))
    return be[6..7] + be[4..5] + be[2..3] + be[0..1]
}

static String hex2(int v) { String.format('%02X', v) }
static String hex4(int v) { String.format('%04X', v) }
