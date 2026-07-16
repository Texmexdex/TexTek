// TexTek USB detector firmware for Seeed Studio XIAO ESP32-S3.
// Streams newline-delimited JSON over native USB CDC; no Wi-Fi AP is created.
#include <Arduino.h>
#include <WiFi.h>
#include "esp_wifi.h"
#include <string.h>
#include "config.h"

#pragma pack(push, 1)
typedef struct {
  uint16_t frame_ctrl;
  uint16_t duration_id;
  uint8_t addr1[6];
  uint8_t addr2[6];
  uint8_t addr3[6];
  uint16_t seq_ctrl;
} wifi_ieee80211_mac_hdr_t;
#pragma pack(pop)

static const uint8_t TARGET_OUIS[][3] = {
  {0x70,0xc9,0x4e},{0x3c,0x91,0x80},{0xd8,0xf3,0xbc},{0x80,0x30,0x49},
  {0xb8,0x35,0x32},{0x14,0x5a,0xfc},{0x74,0x4c,0xa1},{0x08,0x3a,0x88},
  {0x9c,0x2f,0x9d},{0xc0,0x35,0x32},{0x94,0x08,0x53},{0xe4,0xaa,0xea},
  {0xf4,0x6a,0xdd},{0xf8,0xa2,0xd6},{0x24,0xb2,0xb9},{0x00,0xf4,0x8d},
  {0xd0,0x39,0x57},{0xe8,0xd0,0xfc},{0xe0,0x4f,0x43},{0xb8,0x1e,0xa4},
  {0x70,0x08,0x94},{0x58,0x8e,0x81},{0xec,0x1b,0xbd},{0x3c,0x71,0xbf},
  {0x58,0x00,0xe3},{0x90,0x35,0xea},{0x5c,0x93,0xa2},{0x64,0x6e,0x69},
  {0x48,0x27,0xea},{0xa4,0xcf,0x12},{0x82,0x6b,0xf2}
};
static const size_t TARGET_OUI_COUNT = sizeof(TARGET_OUIS) / sizeof(TARGET_OUIS[0]);

enum AlertType : uint8_t { ALERT_WILDCARD_PROBE_IE_SIG = 1 };

struct AlertEntry {
  AlertType type;
  uint8_t mac[6];
  int8_t rssi;
  uint8_t channel;
};

static volatile AlertEntry alertQueue[ALERT_QUEUE_SIZE];
static volatile size_t alertHead = 0;
static volatile size_t alertTail = 0;
static volatile uint32_t droppedPackets = 0;
static portMUX_TYPE queueMux = portMUX_INITIALIZER_UNLOCKED;

struct Candidate {
  bool used;
  uint8_t mac[6];
  uint32_t firstSeenMs;
  uint32_t lastSeenMs;
  uint32_t lastEmittedMs;
  uint16_t count;
  int8_t strongestRssi;
};

static Candidate candidates[MAX_CANDIDATES] = {};
static uint16_t candidateCount = 0;
static uint32_t emittedDetections = 0;
static uint32_t eventSequence = 0;
static uint8_t currentChannel = 1;
static size_t channelIndex = 0;
static uint32_t lastHopMs = 0;
static uint32_t lastStatusMs = 0;
static bool sniffingPaused = false;
static uint32_t ledOffAt = 0;
static String commandBuffer;

static uint8_t audioStage = 0;
static uint32_t audioStageAt = 0;

static inline void ledSet(bool on) {
#if USE_LED
#if LED_ACTIVE_HIGH
  digitalWrite(LED_PIN, on ? HIGH : LOW);
#else
  digitalWrite(LED_PIN, on ? LOW : HIGH);
#endif
#endif
}

static void flashLed() {
#if USE_LED
  ledSet(true);
  ledOffAt = millis() + LED_FLASH_MS;
#endif
}

static void startAlertChirp() {
#if USE_BUZZER
  tone(BUZZER_PIN, 2000);
  audioStage = 1;
  audioStageAt = millis() + 60;
#endif
}

static void tickOutputs() {
  const uint32_t now = millis();
#if USE_LED
  if (ledOffAt && (int32_t)(now - ledOffAt) >= 0) {
    ledSet(false);
    ledOffAt = 0;
  }
#endif
#if USE_BUZZER
  if (audioStage && (int32_t)(now - audioStageAt) >= 0) {
    if (audioStage == 1) {
      noTone(BUZZER_PIN);
      audioStage = 2;
      audioStageAt = now + 30;
    } else if (audioStage == 2) {
      tone(BUZZER_PIN, 2800);
      audioStage = 3;
      audioStageAt = now + 70;
    } else {
      noTone(BUZZER_PIN);
      audioStage = 0;
    }
  }
#endif
}

static bool IRAM_ATTR matchesTargetOui(const uint8_t *mac) {
  if (mac[0] & 0x01) return false;
  for (size_t i = 0; i < TARGET_OUI_COUNT; ++i) {
    if (mac[0] == TARGET_OUIS[i][0] && mac[1] == TARGET_OUIS[i][1] &&
        mac[2] == TARGET_OUIS[i][2]) return true;
  }
  return false;
}

static bool IRAM_ATTR matchesProbeSignature(const uint8_t *payload, uint16_t length) {
  bool wildcardSsid = false;
  bool supportedRates = false;
  bool vendorIe = false;
  uint8_t ieCount = 0;
  uint16_t position = 0;
  while (position + 2 <= length) {
    const uint8_t tag = payload[position];
    const uint8_t tagLength = payload[position + 1];
    if (position + 2 + tagLength > length) break;
    ++ieCount;
    if (tag == 0 && tagLength == 0) wildcardSsid = true;
    if (tag == 1) supportedRates = true;
    if (tag == 221) vendorIe = true;
    position += 2 + tagLength;
  }
  return wildcardSsid && supportedRates && !vendorIe && ieCount >= 2 && ieCount <= 8;
}

static void IRAM_ATTR enqueueAlert(const uint8_t *mac, int8_t rssi, uint8_t channel) {
  portENTER_CRITICAL_ISR(&queueMux);
  const size_t next = (alertHead + 1) % ALERT_QUEUE_SIZE;
  if (next == alertTail) {
    ++droppedPackets;
    portEXIT_CRITICAL_ISR(&queueMux);
    return;
  }
  AlertEntry *entry = (AlertEntry *)&alertQueue[alertHead];
  entry->type = ALERT_WILDCARD_PROBE_IE_SIG;
  memcpy((void *)entry->mac, mac, 6);
  entry->rssi = rssi;
  entry->channel = channel;
  alertHead = next;
  portEXIT_CRITICAL_ISR(&queueMux);
}

static void IRAM_ATTR wifiSniffer(void *buffer, wifi_promiscuous_pkt_type_t type) {
  if (sniffingPaused || type != WIFI_PKT_MGMT) return;
  const wifi_promiscuous_pkt_t *packet = (wifi_promiscuous_pkt_t *)buffer;
  const uint16_t frameLength = packet->rx_ctrl.sig_len;
  if (packet->rx_ctrl.rssi < RSSI_MIN || frameLength < sizeof(wifi_ieee80211_mac_hdr_t)) return;

  const uint8_t *frame = packet->payload;
  const wifi_ieee80211_mac_hdr_t *header = (const wifi_ieee80211_mac_hdr_t *)frame;
  const uint16_t frameControl = header->frame_ctrl;
  const uint8_t frameType = (frameControl >> 2) & 0x03;
  const uint8_t frameSubtype = (frameControl >> 4) & 0x0f;
  if (frameType != 0 || frameSubtype != 4 || !matchesTargetOui(header->addr2)) return;

  const uint16_t bodyOffset = sizeof(wifi_ieee80211_mac_hdr_t);
  if (bodyOffset < frameLength &&
      matchesProbeSignature(frame + bodyOffset, frameLength - bodyOffset)) {
    enqueueAlert(header->addr2, packet->rx_ctrl.rssi, packet->rx_ctrl.channel);
  }
}

static Candidate *updateCandidate(const AlertEntry &alert, bool &isNew, bool &shouldEmit) {
  const uint32_t now = millis();
  Candidate *freeSlot = nullptr;
  for (size_t i = 0; i < MAX_CANDIDATES; ++i) {
    Candidate &candidate = candidates[i];
    if (!candidate.used) {
      if (!freeSlot) freeSlot = &candidate;
      continue;
    }
    if (memcmp(candidate.mac, alert.mac, 6) == 0) {
      candidate.lastSeenMs = now;
      if (candidate.count < UINT16_MAX) ++candidate.count;
      if (alert.rssi > candidate.strongestRssi) candidate.strongestRssi = alert.rssi;
      isNew = false;
      shouldEmit = now - candidate.lastEmittedMs >= ALERT_COOLDOWN_MS;
      if (shouldEmit) candidate.lastEmittedMs = now;
      return &candidate;
    }
  }

  if (!freeSlot) {
    size_t oldest = 0;
    for (size_t i = 1; i < MAX_CANDIDATES; ++i) {
      if (candidates[i].lastSeenMs < candidates[oldest].lastSeenMs) oldest = i;
    }
    freeSlot = &candidates[oldest];
  } else {
    ++candidateCount;
  }
  *freeSlot = {};
  freeSlot->used = true;
  memcpy(freeSlot->mac, alert.mac, 6);
  freeSlot->firstSeenMs = now;
  freeSlot->lastSeenMs = now;
  freeSlot->lastEmittedMs = now;
  freeSlot->count = 1;
  freeSlot->strongestRssi = alert.rssi;
  isNew = true;
  shouldEmit = true;
  return freeSlot;
}

static void emitStatus(const char *eventName = "status") {
  uint32_t dropped;
  portENTER_CRITICAL(&queueMux);
  dropped = droppedPackets;
  portEXIT_CRITICAL(&queueMux);
  Serial.printf(
    "{\"protocol\":%d,\"event\":\"%s\",\"device\":\"%s\","
    "\"firmware\":\"%s\",\"uptime_ms\":%lu,\"sequence\":%lu,"
    "\"channel\":%u,\"detections\":%lu,\"unique\":%u,"
    "\"dropped\":%lu,\"paused\":%s}\n",
    USB_PROTOCOL_VERSION, eventName, DEVICE_ID, FIRMWARE_VERSION,
    (unsigned long)millis(), (unsigned long)eventSequence, currentChannel,
    (unsigned long)emittedDetections, candidateCount, (unsigned long)dropped,
    sniffingPaused ? "true" : "false");
}

static void emitDetection(const AlertEntry &alert, const Candidate &candidate, bool isNew) {
  ++eventSequence;
  ++emittedDetections;
  const uint16_t frequency = alert.channel <= 14 ? 2407 + 5 * alert.channel : 0;
  Serial.printf(
    "{\"protocol\":%d,\"event\":\"detection\",\"device\":\"%s\","
    "\"sequence\":%lu,\"uptime_ms\":%lu,"
    "\"mac\":\"%02x:%02x:%02x:%02x:%02x:%02x\","
    "\"oui\":\"%02x:%02x:%02x\",\"rssi\":%d,\"channel\":%u,"
    "\"frequency\":%u,\"method\":\"wifi_wildcard_probe_ie_sig\","
    "\"observations\":%u,\"strongest_rssi\":%d,\"new\":%s}\n",
    USB_PROTOCOL_VERSION, DEVICE_ID, (unsigned long)eventSequence,
    (unsigned long)millis(), alert.mac[0], alert.mac[1], alert.mac[2],
    alert.mac[3], alert.mac[4], alert.mac[5], alert.mac[0], alert.mac[1],
    alert.mac[2], alert.rssi, alert.channel, frequency, candidate.count,
    candidate.strongestRssi, isNew ? "true" : "false");
}

static void drainAlertQueue() {
  while (alertTail != alertHead) {
    AlertEntry alert;
    portENTER_CRITICAL(&queueMux);
    memcpy(&alert, (const void *)&alertQueue[alertTail], sizeof(alert));
    alertTail = (alertTail + 1) % ALERT_QUEUE_SIZE;
    portEXIT_CRITICAL(&queueMux);

    bool isNew = false;
    bool shouldEmit = false;
    Candidate *candidate = updateCandidate(alert, isNew, shouldEmit);
    if (!shouldEmit || !candidate) continue;
    emitDetection(alert, *candidate, isNew);
    flashLed();
    startAlertChirp();
  }
}

static void applyChannel(uint8_t channel) {
  currentChannel = channel;
  esp_wifi_set_channel(channel, WIFI_SECOND_CHAN_NONE);
  lastHopMs = millis();
}

static void tickChannelHop() {
  if (sniffingPaused || millis() - lastHopMs < CHANNEL_DWELL_MS) return;
  channelIndex = (channelIndex + 1) % SCAN_CHANNEL_COUNT;
  applyChannel(SCAN_CHANNELS[channelIndex]);
}

static void processCommand(const String &command) {
  String normalized = command;
  normalized.trim();
  normalized.toUpperCase();
  if (normalized == "PAUSE" || normalized.indexOf("\"COMMAND\":\"PAUSE\"") >= 0) {
    sniffingPaused = true;
    emitStatus("paused");
  } else if (normalized == "RESUME" || normalized.indexOf("\"COMMAND\":\"RESUME\"") >= 0) {
    sniffingPaused = false;
    lastHopMs = millis();
    emitStatus("resumed");
  } else if (normalized == "PING" || normalized == "STATUS" ||
             normalized.indexOf("\"COMMAND\":\"STATUS\"") >= 0) {
    emitStatus("status");
  }
}

static void readUsbCommands() {
  while (Serial.available()) {
    const char value = (char)Serial.read();
    if (value == '\n' || value == '\r') {
      if (!commandBuffer.isEmpty()) processCommand(commandBuffer);
      commandBuffer = "";
    } else if (commandBuffer.length() < 160) {
      commandBuffer += value;
    } else {
      commandBuffer = "";
    }
  }
}

static bool startScanner() {
  WiFi.mode(WIFI_STA);
  WiFi.disconnect(false, true);
  delay(80);

  wifi_promiscuous_filter_t filter = {};
  filter.filter_mask = WIFI_PROMIS_FILTER_MASK_MGMT;
  if (esp_wifi_set_promiscuous(false) != ESP_OK) return false;
  if (esp_wifi_set_promiscuous_filter(&filter) != ESP_OK) return false;
  if (esp_wifi_set_promiscuous_rx_cb(wifiSniffer) != ESP_OK) return false;
  channelIndex = 0;
  applyChannel(SCAN_CHANNELS[channelIndex]);
  return esp_wifi_set_promiscuous(true) == ESP_OK;
}

void setup() {
  Serial.begin(USB_BAUD);
  delay(300);
#if USE_LED
  pinMode(LED_PIN, OUTPUT);
  ledSet(false);
#endif
#if USE_BUZZER
  pinMode(BUZZER_PIN, OUTPUT);
  digitalWrite(BUZZER_PIN, LOW);
#endif

  const bool scannerReady = startScanner();
  Serial.printf(
    "{\"protocol\":%d,\"event\":\"ready\",\"device\":\"%s\","
    "\"firmware\":\"%s\",\"scanner_ready\":%s,"
    "\"channel_count\":%u,\"rssi_min\":%d}\n",
    USB_PROTOCOL_VERSION, DEVICE_ID, FIRMWARE_VERSION,
    scannerReady ? "true" : "false", (unsigned)SCAN_CHANNEL_COUNT, RSSI_MIN);
  flashLed();
  lastStatusMs = millis();
}

void loop() {
  readUsbCommands();
  tickChannelHop();
  drainAlertQueue();
  tickOutputs();
  if (millis() - lastStatusMs >= STATUS_INTERVAL_MS) {
    lastStatusMs = millis();
    emitStatus();
  }
  delay(1);
}
