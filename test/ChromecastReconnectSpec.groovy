import spock.lang.Specification
import support.AppHarness
import support.FakeDevice

class ChromecastReconnectSpec extends Specification {
	FakeDevice entry = new FakeDevice(id: 85, displayName: "Entryway speaker", states: [networkStatus: "online"])
	FakeDevice kitchen = new FakeDevice(id: 89, displayName: "Kitchen display", states: [networkStatus: "online"])
	AppHarness hub

	def setup() {
		hub = new AppHarness("chromecast-reconnect.groovy",
			[speakers: [entry, kitchen], reconnectDelaySeconds: 60, retryMinutes: 15, logEnable: false, wakeVolume: null, dailyVolumeTime: null])
		hub.state.clear()
	}

	private void status(FakeDevice d, String v) { hub.script.networkStatusHandler(hub.event(d, "networkStatus", v)) }

	def "an offline report schedules a reconnect after the delay"() {
		when: status(entry, "offline")
		then: hub.scheduled.find { it.method == "reconnectOffline" }?.delay == 60
	}

	def "an online report schedules nothing"() {
		when: status(entry, "online")
		then: hub.scheduled.isEmpty()
	}

	def "reconnect initializes only the speakers still offline, then schedules a retry"() {
		given: entry.states.networkStatus = "offline"
		when: hub.script.reconnectOffline()
		then:
		entry.commandNames() == ["initialize"]
		kitchen.calls.isEmpty()
		hub.scheduled.find { it.method == "reconnectOffline" }?.delay == 900
		hub.state.lastReconnect["85"] == hub.clock
		hub.logsMatching("Entryway speaker is offline")
	}

	def "a speaker that came back on its own is left alone and nothing is rescheduled"() {
		given: status(entry, "offline"); hub.scheduled.clear(); entry.states.networkStatus = "online"
		when: hub.script.reconnectOffline()
		then:
		entry.calls.isEmpty()
		hub.scheduled.isEmpty()
	}

	def "install subscribes to networkStatus and hub restarts, and checks right away"() {
		when: hub.script.installed()
		then:
		hub.subscriptions.any { it[1] == "networkStatus" }
		hub.subscriptions.any { it[1] == "systemStart" }
		hub.isScheduled("reconnectOffline")
	}

	def "a hub restart checks the speakers two minutes later"() {
		when: hub.script.startupHandler([name: "systemStart"])
		then: hub.scheduled.find { it.method == "reconnectOffline" }?.delay == 120
	}

	def "several speakers offline are all reconnected in one pass"() {
		given: entry.states.networkStatus = "offline"; kitchen.states.networkStatus = "offline"
		when: hub.script.reconnectOffline()
		then:
		entry.commandNames() == ["initialize"]
		kitchen.commandNames() == ["initialize"]
		hub.scheduled.count { it.method == "reconnectOffline" } == 1
	}

	def "a reconnected speaker is set to 25% when it comes back online"() {
		given: entry.states.networkStatus = "offline"; entry.states.volume = 12
		hub.script.reconnectOffline(); entry.calls.clear()
		when: status(entry, "online")
		then:
		entry.calls == [["setVolume", 25]]
		hub.logsMatching("volume 12% -> 25%")
	}

	def "a speaker that reconnects on its own keeps its volume"() {
		given: entry.states.volume = 12
		when: status(entry, "online")
		then: entry.calls.isEmpty()
	}

	def "a playing speaker keeps its volume"() {
		given: entry.states.networkStatus = "offline"; entry.states.volume = 40; entry.states.transportStatus = "playing"
		hub.script.reconnectOffline(); entry.calls.clear()
		when: status(entry, "online")
		then: entry.calls.isEmpty()
	}

	def "the volume setting is used, and 0 turns it off"() {
		given: entry.states.networkStatus = "offline"; entry.states.volume = 12
		hub.settings.wakeVolume = v
		hub.script.reconnectOffline(); entry.calls.clear()
		when: status(entry, "online")
		then: entry.calls == expected
		where:
		v  | expected
		40 | [["setVolume", 40]]
		0  | []
	}

	def "set now / daily reset sets every online speaker"() {
		given: entry.states.volume = 12; kitchen.states.volume = 25
		when: hub.script.appButtonHandler("setVolumeNow")
		then:
		entry.calls == [["setVolume", 25]]
		kitchen.calls.isEmpty()
	}

	def "a daily time schedules the reset"() {
		given: hub.settings.dailyVolumeTime = "2026-11-30T07:00:00.000-0600"
		when: hub.script.updated()
		then: hub.isScheduled("resetVolumes")
	}
}
