/**
 * Door Activity Status — Hubitat Driver (view only)
 *
 * Created and kept up to date by the Door Activity app. Shows the latest door event, which
 * tracked doors are open now, and an HTML tile for a classic dashboard Attribute tile (recent
 * events plus the doors open now). It has no commands.
 */

metadata {
	definition(name: "Door Activity Status", namespace: "djkoser", author: "David Koser",
			   importUrl: "https://raw.githubusercontent.com/djkoser/hubitat/refs/heads/main/door-activity-status.groovy") {
		capability "Sensor"
		attribute "lastEvent", "string"    // e.g. "William's Door opened 11:42 PM"
		attribute "openDoors", "string"    // comma-separated labels of tracked doors open now, or "None"
		attribute "openCount", "number"    // how many tracked doors are open now
		attribute "tile", "string"         // HTML for a dashboard Attribute tile (kept under 1024 characters)
	}
}

def installed() { }
def updated() { }
