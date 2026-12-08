# LoRa 温湿度监控 [English](README.md) | 中文

本项目是基于[移远 Quectel Pi 智能单板计算机](https://www.quectel.com.cn/quectel-pi/documentation-center)实现的 LoRa 温湿度采集监控 demo：RP2040 节点连接 DHT22 传感器，每 60 秒通过 LoRaWAN 上报一次；板载 ChirpStack 网络服务器接收数据，桥接服务推送到移远云 IoT 平台，手机 App 从云端查看温湿度历史曲线。

```
RP2040 + DHT22 ──LoRa──► SX1302 HAT ──UDP/1700──► ChirpStack（板载）
                                                        │ MQTT
                                                        ▼
                                              telemetry-api（REST）
                                                        │ bridge（每 60 秒）
                                                        ▼
                                              移远云 IoT 平台
                                                        │ EndUserAPI
                                                        ▼
                                              安卓 App（历史曲线）
```

## 功能特性

- DHT22 温湿度采集，60 秒周期上报
- SX1302 网关 HAT 承载 LoRaWAN 上行链路
- ChirpStack v4 网络服务器（Docker 部署在板端）
- telemetry-api：订阅 MQTT → 写入 PostgreSQL → 提供 REST 查询
- 桥接服务按物模型（temperature / humidity）推送数据到移远云
- 安卓 App（Kotlin + Compose）登录终端用户账号查看云端历史曲线
- 传感器到手机 App 的端到端完整链路

## 硬件要求

| 名称 | 规格 | 数量 |
|---|---|---|
| Quectel Pi M2 主控 | Debian 13 (trixie) aarch64 | 1 |
| LoRaWAN 网关 | SX1302 868M HAT（M.2） | 1 |
| LoRa 节点 | RP2040-LoRa-HF Kit（SX1262） | 1 |
| 温湿度传感器 | DHT22，数据脚接节点 GP28 | 1 |
| 天线 | 868 MHz | 2 |

## 软件环境

- 操作系统：Debian 13（Quectel Pi M2 默认系统）
- Docker + Docker Compose（ChirpStack v4）
- Python 3（telemetry-api、bridge）
- Kotlin + Jetpack Compose（安卓 App）
- 交叉编译工具链（gcc-arm-none-eabi、CMake，RP2040 节点固件）

## 仓库结构

```text
demo-lora-ht-quectel-cloud/
├── node/      # RP2040 节点固件（传感器驱动 + LoRa 上报）
├── gateway/    # 网关配置（global_conf.json）
├── lns/       # ChirpStack v4 部署（docker-compose）
├── api/       # telemetry API：MQTT → PostgreSQL → REST
├── bridge/     # 移远云桥接服务
├── systemd/    # 服务单元（lora-pkt-fwd、telemetry-api）
└── android/    # 安卓 App 源码（Kotlin + Compose）
```

## 运行程序

1. 在移远云控制台完成产品、物模型与设备创建。
2. 板端启动 ChirpStack 及各服务（`lora-pkt-fwd`、`telemetry-api`、bridge）。
3. 烧录节点固件并接好传感器，ChirpStack 中即可看到上行数据。
4. 安装安卓 App，用终端用户账号登录即可查看温湿度曲线。

## 问题反馈

使用过程中如遇问题，请在[移远官方论坛](https://forumschinese.quectel.com/c/quectel-pi/58)提交技术咨询，我们的技术支持团队会及时回复。欢迎提交 Issue 与 Pull Request 帮助完善本项目。
