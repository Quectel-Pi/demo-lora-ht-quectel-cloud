/*
 * LoRaWAN OTAA settings for this lab (ChirpStack @ 10.66.84.90)
 */

#define LORAWAN_REGION          LORAMAC_REGION_EU868

/* DevEUI = RP2040 芯片序列号 */
#define LORAWAN_DEVICE_EUI     ""   /* 填入真实值，例如 0011223344556677 */

/* JoinEUI / AppEUI */
#define LORAWAN_APP_EUI        ""   /* 填入真实值，例如 0011223344556677 */

/* AppKey (nwkKey) —— 与 ChirpStack 里 rp2040-dht22 设备一致 */
#define LORAWAN_APP_KEY        ""   /* 填入真实值，例如 0011223344556677 */

#define LORAWAN_CHANNEL_MASK   ""   /* 填入真实值，例如 0011223344556677 */
