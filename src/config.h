#pragma once

// TexTek USB detector identity and protocol
#define DEVICE_ID             "textek-xiao-01"
#define FIRMWARE_VERSION      "3.0.0"
#define USB_PROTOCOL_VERSION  1
#define USB_BAUD              115200

// Local alerts
#define USE_BUZZER            1
#define USE_LED               1
#define BUZZER_PIN            3
#define LED_PIN               21
#define LED_ACTIVE_HIGH       0
#define LED_FLASH_MS          150

// Detection tuning
#define RSSI_MIN              -95
#define ALERT_COOLDOWN_MS     5000UL
#define CHANNEL_DWELL_MS      250UL
#define STATUS_INTERVAL_MS    2000UL
#define ALERT_QUEUE_SIZE      64
#define MAX_CANDIDATES        128

// Common North American 2.4 GHz channels. Keeping longer dwell on
// 1/6/11 is more useful in a moving vehicle than briefly visiting all 11.
static const uint8_t SCAN_CHANNELS[] = {11, 6, 1};
static const size_t SCAN_CHANNEL_COUNT = sizeof(SCAN_CHANNELS) / sizeof(SCAN_CHANNELS[0]);
