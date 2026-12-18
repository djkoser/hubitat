/*
 * Stove Catalyst Probe - ESP32-C6 Zigbee firmware
 *
 * Hardware: SparkFun Thing Plus ESP32-C6 (22924) + SparkFun Qwiic MCP9600 (16295) on the Qwiic port,
 * K-type mineral-insulated probe in the Ambiance Hipster 20's catalyst thermometer port.
 * Hubitat driver: stove-catalyst-probe.groovy in this repo (installed through HPM).
 *
 * Zigbee router (mains powered), two Analog Input endpoints, values in °C:
 *   endpoint 1 = catalyst (thermocouple hot junction)
 *   endpoint 2 = board (MCP9600 cold junction, i.e. inside the electronics box)
 * Analog Input rather than Temperature Measurement because that cluster stops at 327.67 °C.
 * If the MCP9600 stops answering, or reports its input range exceeded, the catalyst reads NaN and
 * the driver shows a fault. An OPEN probe is NOT detected: the MCP9600 has no open-circuit check, and
 * with nothing on the terminals it reads close to the board temperature (seen on the bench Dec 18 2026).
 *
 * Hold BOOT for 3 s to leave the network (factory reset) before pairing it again.
 *
 * Build (Arduino IDE: Tools > Zigbee mode "ZCZR", Partition Scheme "Zigbee ZCZR 4MB with spiffs"):
 *   arduino-cli compile -b esp32:esp32:sparkfun_esp32c6_thing_plus:ZigbeeMode=zczr,PartitionScheme=zigbee_zczr
 * Written against arduino-esp32 core 3.3.x (its Zigbee API changes in 4.0).
 */
#ifndef ZIGBEE_MODE_ZCZR
#error "Select Tools > Zigbee mode > Zigbee ZCZR (coordinator/router)"
#endif

#include <Wire.h>
#include "Zigbee.h"
#include <SparkFun_MCP9600.h>

// ---- Zigbee identity (the Hubitat driver's fingerprint matches these) ----
static const char *ZB_MANUFACTURER = "djkoser";
static const char *ZB_MODEL = "StoveCatalystProbe";
static const uint8_t EP_CATALYST = 1;
static const uint8_t EP_BOARD = 2;
static const bool REQUIRE_TC_LINK_KEY_EXCHANGE = false;  // see setup(): Hubitat doesn't finish it

// ---- Reporting defaults; the Hubitat driver's Configure overrides them with its preferences ----
static const uint16_t REPORT_MIN_SECONDS = 10;
static const uint16_t REPORT_MAX_SECONDS = 300;
static const float CATALYST_REPORT_CHANGE_C = 2.0f;
static const float BOARD_REPORT_CHANGE_C = 0.5f;

// ---- Sensor ----
static const uint8_t MCP9600_ADDRESS = 0x60;          // SparkFun board default (address jumpers open)
static const uint8_t MCP9600_FILTER = 3;              // on-chip moving average, 0 = off .. 7 = heaviest
static const float K_TYPE_MIN_C = -200.0f;            // K-type thermocouple range
static const float K_TYPE_MAX_C = 1372.0f;
static const float CATALYST_RESOLUTION_C = 0.1f;
static const float BOARD_RESOLUTION_C = 0.1f;
static const uint32_t SAMPLE_INTERVAL_MS = 2000;
static const uint32_t SENSOR_RETRY_MS = 10000;        // how often to retry a missing MCP9600

// ---- Factory reset button ----
static const uint8_t RESET_BUTTON = BOOT_PIN;
static const uint32_t RESET_HOLD_MS = 3000;

static const uint32_t SERIAL_BAUD = 115200;

ZigbeeAnalog zbCatalyst(EP_CATALYST);
ZigbeeAnalog zbBoard(EP_BOARD);
MCP9600 thermocouple;

bool sensorReady = false;
bool reportingSet = false;
uint32_t lastSampleMs = 0;
uint32_t lastSensorTryMs = 0;

bool startSensor() {
  lastSensorTryMs = millis();
  if (!thermocouple.begin(MCP9600_ADDRESS) || !thermocouple.isConnected() || !thermocouple.checkDeviceID()) {
    Serial.println("MCP9600 not found on the Qwiic bus");
    return false;
  }
  thermocouple.setThermocoupleType(TYPE_K);
  thermocouple.setFilterCoefficient(MCP9600_FILTER);
  Serial.println("MCP9600 ready (K-type)");
  return true;
}

void setupEndpoint(ZigbeeAnalog &ep, const char *description, float resolution) {
  ep.addAnalogInput();
  ep.setAnalogInputApplication(ESP_ZB_ZCL_AI_TEMPERATURE_OTHER);
  ep.setAnalogInputDescription(description);
  ep.setAnalogInputResolution(resolution);
  ep.setAnalogInputMinMax(K_TYPE_MIN_C, K_TYPE_MAX_C);
}

bool faultPublished = false;

void publish(float catalystC, float boardC) {
  bool fault = isnan(catalystC);
  if (!(fault && faultPublished)) zbCatalyst.setAnalogInput(catalystC);  // a fault is sent once, not every sample
  faultPublished = fault;
  if (!isnan(boardC)) zbBoard.setAnalogInput(boardC);
}

void sample() {
  if (!sensorReady) {
    if (millis() - lastSensorTryMs >= SENSOR_RETRY_MS) sensorReady = startSensor();
    if (!sensorReady) {
      publish(NAN, NAN);
      return;
    }
  }
  // A device-ID register read, not isConnected(): that empty probe write upsets the ESP32's I2C
  // driver on the following read, which then fails once and needs the library's retry.
  if (!thermocouple.checkDeviceID()) {
    Serial.println("MCP9600 stopped answering");
    sensorReady = false;
    publish(NAN, NAN);
    return;
  }
  float boardC = thermocouple.getAmbientTemp();
  if (thermocouple.isInputRangeExceeded()) {
    Serial.printf("Thermocouple input range exceeded, board %.1f C\r\n", boardC);
    publish(NAN, boardC);
    return;
  }
  float catalystC = thermocouple.getThermocoupleTemp();
  Serial.printf("Catalyst %.1f C, board %.1f C\r\n", catalystC, boardC);
  publish(catalystC, boardC);
}

void checkResetButton() {
  if (digitalRead(RESET_BUTTON) != LOW) return;
  uint32_t pressedMs = millis();
  while (digitalRead(RESET_BUTTON) == LOW) {
    delay(50);
    if (millis() - pressedMs > RESET_HOLD_MS) {
      Serial.println("Leaving the Zigbee network (factory reset) and rebooting");
      delay(1000);
      Zigbee.factoryReset();
    }
  }
}

void setup() {
  Serial.begin(SERIAL_BAUD);
  pinMode(RESET_BUTTON, INPUT_PULLUP);
  Wire.begin();  // Qwiic: SDA 6, SCL 7 on this board
  sensorReady = startSensor();

  zbCatalyst.setManufacturerAndModel(ZB_MANUFACTURER, ZB_MODEL);
  zbCatalyst.setPowerSource(ZB_POWER_SOURCE_MAINS);
  setupEndpoint(zbCatalyst, "Catalyst", CATALYST_RESOLUTION_C);
  setupEndpoint(zbBoard, "Board", BOARD_RESOLUTION_C);
  Zigbee.addEndpoint(&zbCatalyst);
  Zigbee.addEndpoint(&zbBoard);

  if (!Zigbee.begin(ZIGBEE_ROUTER)) {
    Serial.println("Zigbee failed to start, rebooting");
    delay(1000);
    ESP.restart();
  }
  // Hubitat doesn't complete the Zigbee 3.0 trust-center link-key exchange that the Espressif stack
  // requires by default: without this the board joins, then leaves ~4 s later ("Leave without rejoin")
  // and reboots, forever (tested Dec 18 2026 beside the hub). The flag is read on each steering
  // attempt, so setting it after begin() is in time.
  esp_zb_lock_acquire(portMAX_DELAY);
  esp_zb_secur_link_key_exchange_required_set(REQUIRE_TC_LINK_KEY_EXCHANGE);
  esp_zb_lock_release();
  Serial.println("Zigbee started; joining (put the hub in Zigbee pairing mode)");
}

void loop() {
  checkResetButton();

  if (!reportingSet && Zigbee.connected()) {
    // Reporting can only be set once joined. The hub's Configure replaces these defaults.
    zbCatalyst.setAnalogInputReporting(REPORT_MIN_SECONDS, REPORT_MAX_SECONDS, CATALYST_REPORT_CHANGE_C);
    zbBoard.setAnalogInputReporting(REPORT_MIN_SECONDS, REPORT_MAX_SECONDS, BOARD_REPORT_CHANGE_C);
    reportingSet = true;
    Serial.println("Joined the Zigbee network");
  }

  if (millis() - lastSampleMs >= SAMPLE_INTERVAL_MS) {
    lastSampleMs = millis();
    sample();
  }
  delay(10);
}
