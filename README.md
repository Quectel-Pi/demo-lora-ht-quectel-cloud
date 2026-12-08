# LoRa Temperature & Humidity Monitor [中文](README_zh.md) | English

This project is a LoRa temperature and humidity monitoring demo implemented on the [Quectel Pi Smart Single-Board Computer](https://www.quectel.com.cn/quectel-pi/documentation-center). An RP2040 LoRa node with a DHT22 sensor reports readings every 60 seconds over LoRaWAN; a ChirpStack network server running on the board receives the uplinks, a bridge service pushes the data to the Quectel Cloud IoT platform, and an Android app displays the historical curves.

```
RP2040 + DHT22 ──LoRa──► SX1302 HAT ──UDP/1700──► ChirpStack (on board)
                                                        │ MQTT
                                                        ▼
                                              telemetry-api (REST)
                                                        │ bridge (every 60 s)
                                                        ▼
                                              Quectel Cloud IoT platform
                                                        │ EndUser API
                                                        ▼
                                              Android app (history charts)
```

## Features

- DHT22 temperature and humidity acquisition with a 60-second reporting interval
- LoRaWAN uplink via an SX1302 gateway HAT
- ChirpStack v4 network server deployed with Docker on the board
- Telemetry API: MQTT subscription → PostgreSQL storage → REST queries
- Bridge service pushing data to the Quectel Cloud IoT platform (thing model: temperature / humidity)
- Android app (Kotlin + Jetpack Compose) showing historical curves from the cloud
- Complete end-to-end chain from sensor to mobile app

## Hardware Requirements

|Name|Spec|Qty|
|----------|---------|---------|
|Quectel Pi M2 board|Debian 13 (trixie) aarch64|1|
|LoRaWAN gateway|SX1302 868M HAT (M.2)|1|
|LoRa node|RP2040-LoRa-HF Kit (SX1262)|1|
|Temperature & humidity sensor|DHT22, data pin to GP28|1|
|Antenna|868 MHz|2|

## Software Environment

- Operating System: Debian 13 (default OS for Quectel Pi M2)
- Docker + Docker Compose (ChirpStack v4)
- Python 3 (telemetry API, bridge)
- Kotlin + Jetpack Compose (Android app)
- Cross toolchain for the RP2040 node firmware (gcc-arm-none-eabi, CMake)

## Project Structure

```text
demo-lora-ht-quectel-cloud/
├── node/      # RP2040 node firmware (sensor driver + LoRa uplink)
├── gateway/    # Gateway configuration (global_conf.json)
├── lns/       # ChirpStack v4 deployment (docker-compose)
├── api/       # Telemetry API: MQTT -> PostgreSQL -> REST
├── bridge/     # Quectel Cloud bridge service
├── systemd/    # Service units (lora-pkt-fwd, telemetry-api)
└── android/    # Android app source (Kotlin + Compose)
```

## Run the program

1. Provision the product, thing model, and device on the Quectel Cloud console.
2. Start ChirpStack and the on-board services (`lora-pkt-fwd`, `telemetry-api`, bridge).
3. Flash the node firmware and connect the sensor; uplinks appear in ChirpStack.
4. Install the Android app and log in with an end-user account to view the curves.

## Reporting Issues

If you encounter any issues during use, please submit technical inquiries on the [Quectel Official Forum](https://forumschinese.quectel.com/c/quectel-pi/58). Our technical support team will respond promptly. Issues and Pull Requests are welcome to help improve this project.
