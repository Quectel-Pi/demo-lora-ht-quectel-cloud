/*
 * RP2040-LoRa HF + DHT22 -> LoRaWAN (OTAA) 发布版固件
 *
 * 与调试版的区别：
 *   - 不跳 BOOTSEL：任何异常都走"重试 -> 重启自己"，绝不进入烧写模式
 *   - 无调试刷屏：去掉 SX1262 自检、TCXO 扫描、[ALIVE] 心跳、[ID] 密钥回显
 *   - 只保留极少量运行日志（仅当主机连着 CDC 时才输出）
 *   - 入网失败自动重发 Join，退避 30s -> 60 -> 120 -> 300s 封顶，永不放弃
 *   - 射频初始化失败自动复位重试 3 次，仍失败则重启自己
 *   - DHT22 读失败自动重试 3 次，仍失败沿用上次值（曲线断点，但设备活着）
 *   - 硬件看门狗 20s，主循环所有等待都切成 1s 粒度喂狗
 */
#include <stdio.h>
#include <stdint.h>
#include <string.h>
#include <stdarg.h>

#include "pico/stdlib.h"
#include "pico/lorawan.h"
#include "hardware/gpio.h"
#include "hardware/watchdog.h"
#include "tusb.h"

#include "sx126x.h"
#include "sx126x-board.h"
#include "config.h"

#define DHT_PIN              28
#define APP_PORT             2
#define UPLINK_INTERVAL_MS   60000
#define JOIN_RETRY_MIN_MS    30000
#define JOIN_RETRY_MAX_MS    300000
#define RADIO_INIT_RETRIES   3
#define DHT_RETRIES          3
#define WDG_TIMEOUT_MS       20000

/* 仅当主机连着 USB CDC 时才输出，避免 stdio 阻塞主循环 */
static void logf_(const char *fmt, ...)
{
    if (!tud_cdc_connected()) return;
    va_list ap;
    va_start(ap, fmt);
    vprintf(fmt, ap);
    va_end(ap);
    printf("\n");
    stdio_flush();
}

const struct lorawan_sx12xx_settings sx12xx_settings = {
    .spi = { .inst = spi1, .mosi = 15, .miso = 24, .sck = 14, .nss = 13 },
    .reset = 23, .busy = 18, .dio0 = 0, .dio1 = 16
};

const struct lorawan_otaa_settings otaa_settings = {
    .device_eui   = LORAWAN_DEVICE_EUI,
    .app_eui      = LORAWAN_APP_EUI,
    .app_key      = LORAWAN_APP_KEY,
    .channel_mask = LORAWAN_CHANNEL_MASK
};

/* ---------- DHT22 ---------- */
static void dht_init(void)
{
    gpio_init(DHT_PIN);
    gpio_set_dir(DHT_PIN, GPIO_OUT);
    gpio_put(DHT_PIN, 1);
    sleep_ms(1200);
}

static int dht_read_once(int16_t *temp_x10, uint16_t *hum_x10)
{
    uint8_t data[5] = {0, 0, 0, 0, 0};
    uint32_t t0;

    gpio_set_dir(DHT_PIN, GPIO_OUT);
    gpio_put(DHT_PIN, 0);
    sleep_ms(2);
    gpio_put(DHT_PIN, 1);
    sleep_us(30);
    gpio_set_dir(DHT_PIN, GPIO_IN);
    gpio_pull_up(DHT_PIN);

    uint32_t irq = save_and_disable_interrupts();
    t0 = time_us_32(); while (gpio_get(DHT_PIN))  { if (time_us_32()-t0 > 200) { restore_interrupts(irq); return -1; } }
    t0 = time_us_32(); while (!gpio_get(DHT_PIN)) { if (time_us_32()-t0 > 200) { restore_interrupts(irq); return -2; } }
    t0 = time_us_32(); while (gpio_get(DHT_PIN))  { if (time_us_32()-t0 > 200) { restore_interrupts(irq); return -3; } }
    for (int i = 0; i < 40; i++) {
        t0 = time_us_32(); while (!gpio_get(DHT_PIN)) { if (time_us_32()-t0 > 100) { restore_interrupts(irq); return -4; } }
        t0 = time_us_32(); while (gpio_get(DHT_PIN))  { if (time_us_32()-t0 > 150) { restore_interrupts(irq); return -5; } }
        uint32_t hi = time_us_32() - t0;
        data[i >> 3] <<= 1;
        if (hi > 45) data[i >> 3] |= 1;
    }
    restore_interrupts(irq);

    if ((uint8_t)(data[0]+data[1]+data[2]+data[3]) != data[4]) return -6;
    *hum_x10  = ((uint16_t)data[0] << 8) | data[1];
    int16_t t = (int16_t)(((uint16_t)(data[2] & 0x7F) << 8) | data[3]);
    *temp_x10 = (data[2] & 0x80) ? -t : t;
    return 0;
}

static int dht_read(int16_t *t10, uint16_t *h10)
{
    int rc = -1;
    for (int i = 0; i < DHT_RETRIES; i++) {
        rc = dht_read_once(t10, h10);
        if (rc == 0) return 0;
        sleep_ms(2000);          /* DHT22 最小采样间隔 */
        watchdog_update();
    }
    return rc;
}

/* ---------- config.h 凭据注入（本 SDK 的 sscanf 不支持 %hh） ---------- */
static int hexval(char c)
{
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}
static void hex2buf(const char *hex, uint8_t *out, int n)
{
    for (int i = 0; i < n; i++) {
        int hi = hexval(hex[i*2]), lo = hexval(hex[i*2+1]);
        out[i] = (uint8_t)(((hi < 0 ? 0 : hi) << 4) | (lo < 0 ? 0 : lo));
    }
}

static void apply_ids(void)
{
    MibRequestConfirm_t mib;
    uint8_t dev[8] = {0}, join[8] = {0}, key[16] = {0};
    hex2buf(LORAWAN_DEVICE_EUI, dev, 8);
    hex2buf(LORAWAN_APP_EUI,    join, 8);
    hex2buf(LORAWAN_APP_KEY,    key, 16);
    mib.Type = MIB_DEV_EUI;  mib.Param.DevEui  = dev;  LoRaMacMibSetRequestConfirm(&mib);
    mib.Type = MIB_JOIN_EUI; mib.Param.JoinEui = join; LoRaMacMibSetRequestConfirm(&mib);
    mib.Type = MIB_APP_KEY;  mib.Param.AppKey  = key;  LoRaMacMibSetRequestConfirm(&mib);
}

/* ---------- 射频初始化（失败自动重试，绝不跳 BOOTSEL） ---------- */
static bool radio_init(void)
{
    for (int i = 0; i < RADIO_INIT_RETRIES; i++) {
        SX126xReset();
        sleep_ms(50);
        watchdog_update();
        if (lorawan_init_otaa(&sx12xx_settings, LORAWAN_REGION, &otaa_settings) == 0) {
            apply_ids();
            return true;
        }
        logf_("[radio] init failed, retry %d/%d", i + 1, RADIO_INIT_RETRIES);
        sleep_ms(1000);
    }
    return false;
}

int main(void)
{
    stdio_init_all();
    watchdog_enable(WDG_TIMEOUT_MS, 1);

    dht_init();
    watchdog_update();

    if (!radio_init()) {
        /* 三次都起不来：重启自己再来一轮，而不是跳烧写模式 */
        logf_("[radio] unrecoverable, rebooting");
        sleep_ms(200);
        watchdog_reboot(0, 0, 100);
        while (1) tight_loop_contents();
    }

    int16_t t10 = 0; uint16_t h10 = 0;
    uint32_t backoff = JOIN_RETRY_MIN_MS;

    /* ---------- 入网：失败按退避重发，永不放弃 ---------- */
    while (!lorawan_is_joined()) {
        logf_("[join] sending JoinRequest");
        lorawan_join();

        uint32_t waited = 0;
        while (!lorawan_is_joined() && waited < JOIN_RETRY_MIN_MS) {
            lorawan_process_timeout_ms(1000);
            watchdog_update();
            waited += 1000;
        }

        if (!lorawan_is_joined()) {
            logf_("[join] no accept, retry in %lus", (unsigned long)(backoff / 1000));
            uint32_t slept = 0;
            while (slept < backoff) {
                sleep_ms(1000);
                watchdog_update();
                slept += 1000;
            }
            if (backoff < JOIN_RETRY_MAX_MS) backoff *= 2;
        }
    }

    logf_("[join] joined");
    backoff = JOIN_RETRY_MIN_MS;

    /* ---------- 主循环：采集 -> 上报 ---------- */
    bool have_last = false;
    while (1) {
        watchdog_update();

        int16_t nt10 = 0; uint16_t nh10 = 0;
        if (dht_read(&nt10, &nh10) == 0) {
            t10 = nt10; h10 = nh10; have_last = true;
        } else if (!have_last) {
            logf_("[dht] sensor not ready, skip this round");
            for (int i = 0; i < 60; i++) { sleep_ms(1000); watchdog_update(); }
            continue;
        } else {
            logf_("[dht] read failed, reuse last value");
        }

        uint8_t payload[4];
        payload[0] = (uint8_t)((t10 >> 8) & 0xFF);
        payload[1] = (uint8_t)(t10 & 0xFF);
        payload[2] = (uint8_t)((h10 >> 8) & 0xFF);
        payload[3] = (uint8_t)(h10 & 0xFF);

        if (lorawan_send_unconfirmed(payload, sizeof(payload), APP_PORT) < 0) {
            logf_("[tx] failed, will retry next round");
        }

        /* 60s 窗口切成 1s，边等边喂狗并处理下行 */
        for (int i = 0; i < (UPLINK_INTERVAL_MS / 1000); i++) {
            watchdog_update();
            if (lorawan_process_timeout_ms(1000) == 0) {
                uint8_t rx[64]; uint8_t port = 0;
                int len = lorawan_receive(rx, sizeof(rx), &port);
                if (len > 0) logf_("[downlink] %d bytes port %d", len, port);
            }
        }
    }
    return 0;
}
