# 概述

本项目基于 **Quectel M2 设备 + SX1302 LoRaWAN HAT + RP2040-LoRa 节点 + DHT22 温湿度传感器**，构建一条完整的低功耗广域网数据链路：

```
RP2040 + DHT22 ──LoRa(OTAA)──► SX1302 HAT ──UDP/1700──► ChirpStack（M2 本机）
                                                              │ MQTT
                                                              ▼
                                                    遥测服务（REST :8000）
                                                              │
                                                    桥接服务（每 60 秒）
                                                              │ MQTT
                                                              ▼
                                                    移远云 IoT 平台
                                                              │ OpenAPI/EndUserAPI
                                                              ▼
                                                    安卓 App：历史曲线
```

节点每 60 秒上报一次温湿度，数据经网关进入本地 ChirpStack，再由桥接服务推送到移远云；手机 App 通过移远云拉取历史数据，支持 1 小时 / 6 小时 / 24 小时窗口与曲线拖动查看。

# 开发资源汇总

## 开发配件清单

| 名称 | 型号/规格 | 数量 | 说明 |
|---|---|---|---|
| M2 主控设备 | Quectel M2（Debian 13 trixie，aarch64，内核 6.1） | 1 | 承载网关转发、ChirpStack、遥测与桥接服务 |
| LoRaWAN 网关 | Waveshare SX1302 868M HAT（M.2 接口） | 1 | 8 通道收发，接 M2 的 M.2 插槽 |
| LoRa 节点 | Waveshare RP2040-LoRa-HF Kit（SX1262） | 1 | USB 连接主控，OTAA 入网 |
| 温湿度传感器 | DHT22（AM2302） | 1 | 数据脚接节点 GP28 |
| 天线 | 868MHz 天线 ×2 | 2 | 网关与节点各一根 |

## 软件资源

| 组件 | 版本/说明 |
|---|---|
| 操作系统 | Debian GNU/Linux 13（trixie），aarch64 |
| 交叉编译器 | `gcc-arm-none-eabi` 14.2.1 + `libstdc++-arm-none-eabi-newlib` |
| 构建工具 | `cmake` 3.31、`ninja`、`picotool`（SDK 需 2.3.0，会自建） |
| 容器 | Docker + docker compose（运行 ChirpStack v4） |
| 固件 SDK | pico-sdk + pico-lorawan（LoRaMac-node） |

## 云端资源

| 项 | 值 |
|---|---|
| 产品 | `lora-env-demo`，ProductKey 形如 `p11zNu` |
| 设备 | `lora144`，静态认证（设备密钥） |
| 物模型 | `temperature`（id=1，DOUBLE，只读）、`humidity`（id=2，DOUBLE，只读） |
| 接入点 | `iot-south.quectelcn.com:1883`（MQTT） |

# 快速上手

## 开发准备

建议先更换软件源：默认源在国内环境实测出现超时，换用中科大源速度提升约 20 倍。

```bash
sed -i 's|mirrors.tuna.tsinghua.edu.cn|mirrors.ustc.edu.cn|g' /etc/apt/sources.list
apt-get update
```

安装工具链与容器环境：

```bash
apt-get install -y \
  gcc-arm-none-eabi libnewlib-arm-none-eabi binutils-arm-none-eabi \
  libstdc++-arm-none-eabi-newlib cmake ninja-build picotool git \
  docker.io docker-compose-plugin
```

> 注意：软件源中**没有** `g++-arm-none-eabi` 包，C++ 标准库需安装 `libstdc++-arm-none-eabi-newlib`，否则编译 pico-sdk 会报 `fatal error: cassert: No such file or directory`。

## 硬件连接

1. 将 SX1302 HAT 插入 M2 设备的 M.2 插槽，连接 868MHz 天线；
2. 将 RP2040-LoRa 节点通过 USB 接到 M2，连接节点天线；
3. **两根天线保持 1~3 米距离**，过近会造成接收端阻塞（表现为网关一帧都收不到）；
4. 确认设备节点出现 `/dev/spidev1.0`（HAT）与 `/dev/ttyACM0`（节点）。

## 项目实现

### 获取代码

```bash
cd /opt
git clone https://github.com/Quectel-Pi/demo-lora-ht-quectel-cloud demo-lora-ht-quectel-cloud
cd demo-lora-ht-quectel-cloud
```

### 部署网关（packet forwarder）

```bash
systemctl enable --now lora-pkt-fwd
journalctl -u lora-pkt-fwd -f
```

正常日志应包含：

```
INFO: concentrator EUI: 0x0016c001f1800a68
INFO: [up] PUSH_ACK received in 0 ms
INFO: [down] PULL_ACK received in 0 ms
```

> 必须核对 `global_conf.json` 的 `gateway_ID`：出厂默认是占位值 `AA555A0000000000`，必须改成 HAT 的真实 EUI（如 `0016c001f1800a68`），否则上行会被 LNS 丢弃，而 PUSH_ACK 仍显示正常，极难排查。

### 部署 ChirpStack（LNS）

```bash
cd lns && docker compose up -d
docker ps          # 应看到 chirpstack / postgres / redis / mosquitto / gateway-bridge / rest-api
```

控制台地址：`http://<设备IP>:8080`。

> ChirpStack v4 的 `8080` 只提供 gRPC 与 gRPC-web；REST（`/api/*`）由**独立的 `chirpstack-rest-api` 容器**提供，默认端口 8090。缺少该容器时访问 `/api/*` 会返回 404。

### 注册设备

推荐用 REST（先建 API Key）：

```bash
KEY=$(docker exec lns-chirpstack-1 chirpstack --config /etc/chirpstack create-api-key --name deploy | tail -1)
KEY=${KEY#token: }
API=http://127.0.0.1:8090/api

curl -s -X POST "$API/devices" -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" \
  -d '{"device":{"devEui":"<DevEUI>","name":"rp2040-dht22","applicationId":"<APP_ID>","deviceProfileId":"<PROFILE_ID>","joinEui":"0000000000000000","skipFcntCheck":true}}'

curl -s -X POST "$API/devices/<DevEUI>/keys" -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" \
  -d '{"deviceKeys":{"devEui":"<DevEUI>","nwkKey":"<AppKey>","appKey":"<AppKey>"}}'
```

### 部署遥测服务

```bash
systemctl enable --now telemetry-api
curl "http://127.0.0.1:8000/api/latest?devEui=<DevEUI>"
```

> 库中没有该设备数据时，`/api/latest` 返回 `404 {"error":"no data"}`，属正常等待状态。

### 部署移远云桥接

```bash
cp bridge/config.example.env /etc/lora-cloud.env   # 填 PK/PS/DK/DS
chmod 600 /etc/lora-cloud.env
systemctl enable --now lora-cloud-bridge
journalctl -u lora-cloud-bridge -f
```

正常输出：

```
[mqtt] connected  clientId=qd<PK><DK>
[16:22:13] temp= 26.4C hum= 24.0% rssi=-103 fCnt=1  OK
```

### 编译与烧写节点固件

```bash
cd /opt/lora-build/firmware/rp2040-lora
cmake -B build -S . -G Ninja \
      -DPICO_SDK_PATH=/opt/lora-build/pico-sdk \
      -DPICO_BOARD=pico \
      -DPICOTOOL_FORCE_FETCH_FROM_GIT=1
cmake --build build -j4
```

编译前需要三处补丁（详见仓库 `docs/M2-DEPLOY.md`）：

1. 示例 `CMakeLists.txt` 增加 `lib/LoRaMac-node/src/radio/sx126x` 头文件路径；
2. `src/boards/rp2040/gpio-board.c` 的回调加 `(gpio_irq_callback_t)` 强转（GCC 14 将其视为错误）；
3. `src/boards/rp2040/sx126x-board.c` 的 `SX126xWaitOnBusy()` 增加 500ms 超时，避免芯片无响应时死等。

烧写：按住节点 **BOOT** 键插入 USB 进入 BOOTSEL，挂载后写入：

```bash
mount /dev/sda1 /mnt/rp2
cp build/examples/otaa_temperature_led/*.uf2 /mnt/rp2/ && sync
umount /mnt/rp2
```

> 请确认 `mount` 成功再复制。若挂载失败而目录存在，文件会写到本地目录，看似成功实际未烧录。

### 构建安卓 App

```bash
cd android
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk
export ANDROID_SDK_ROOT=$HOME/android-sdk
gradle :app:assembleDebug --no-daemon --no-watch-fs
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

App 使用移远云账号登录，首次登录会自动绑定设备（`bindDeviceSn`），随后从云端拉取历史数据。

## 验证链路

| 检查点 | 命令/位置 | 期望 |
|---|---|---|
| 网关收包 | `journalctl -u lora-pkt-fwd` | `rxnb / rxok` 递增 |
| 设备入网 | ChirpStack 控制台 → 设备 | `last_seen_at` 持续更新 |
| 本地数据 | `curl :8000/api/latest?devEui=...` | 返回温湿度与 `fCnt` |
| 云端数据 | 移远云控制台 → 设备 → 属性日志 | 有 `temperature`/`humidity` 上行记录 |
| 手机 | App 主页 | 显示数值与曲线 |

# 应用演示

打开 App 后可见：

- **温度 / 湿度** 大数字，下方标注「数据入云时间」（取云端 `createTime`，非手机时间）；
- **1 小时 / 6 小时 / 24 小时** 三档窗口切换；
- 两条历史曲线，Y 轴按数据自适应（温湿度变化小时也能看出趋势）；
- 曲线可**拖动**查看任意点的数值，也可点击单点；
- 顶部「刷新」按钮可立即拉取，不必等待轮询；
- 数据中断时段以**虚线**连接，直观区分"无数据"与"数据平稳"。

![手机 App 主界面](https://quectel.feishu.cn/wiki/IO5bwUJygipnPNk2dhMckkoUnEe)

> 截图见上方飞书文档（App 主界面：温度 26.0 °C / 湿度 24.4 %，数据入云时间 16:50:48）。

# 常见问题及解决方案

## 网关 rxnb 一直为 0

先看节点串口是否持续输出 `[radio] try` 或 `[sx126x] BUSY stuck >500ms`：

- 有 `BUSY stuck`：SX1262 芯片无响应（供电不足、模块脱焊、复位线断开），检查模块与供电；
- 串口正常但网关仍为 0：检查两端天线是否拧紧、距离是否过近（<1 米会阻塞接收）。

## 设备始终入不了网，日志报 dev_nonces 类型错误

```
ERROR Handle join-request error
 error=Error deserializing field 'dev_nonces': invalid type: sequence, expected a map
```

原因是用 SQL 直接插入设备密钥时把 `dev_nonces` 写成了数组 `[]`，而该字段要求 JSON 对象。修正：

```sql
UPDATE device_keys SET dev_nonces='{}' WHERE dev_eui=decode('<DevEUI>','hex');
```

## 网关 PUSH_ACK 正常，但 LNS 里设备没有数据

检查 `global_conf.json` 的 `gateway_ID` 是否仍是占位值 `AA555A0000000000`，需改成真实 EUI。

## 访问 `/api/*` 返回 404

ChirpStack v4 的 REST 由独立容器提供，需在 `docker-compose.yml` 增加：

```yaml
  chirpstack-rest-api:
    image: chirpstack/chirpstack-rest-api:4
    command: --server chirpstack:8080 --bind 0.0.0.0:8090 --insecure
    ports: ["8090:8090"]
```

## 桥接一直报 HTTP Error 404

`/api/latest` 在数据库没有该设备数据时返回 404，说明节点尚未成功入网上报，先按上面两条排查射频与入网。

## App 显示的数据不变，但时间一直在更新

说明桥接在把本地库里**最后一条旧记录**反复推送。检查本地 `/api/latest` 的 `fCnt` 是否停止增长——若停止，问题在节点/网关侧，而不是 App。

## 手机时间与数据时间相差几分钟

App 查询窗口右端已额外留 5 分钟余量，可覆盖手机时钟偏慢的情况；若偏差超过 5 分钟，建议校准手机时间。

## 主控整机失联（ping 不通、SSH 拒绝）

多为主控供电不足（USB 与以太网共用总线，HAT + 节点同时取电时电流超额）。建议使用 5V/3A 电源，或为节点使用带独立供电的 USB HUB。

# 技术支持与贡献

- 仓库：https://github.com/Quectel-Pi/demo-lora-ht-quectel-cloud
- 部署细节与踩坑记录：`docs/M2-DEPLOY.md`
- 硬件问题反馈时请附上：`journalctl -u lora-pkt-fwd` 输出、`lsusb`、节点串口日志、ChirpStack 设备 `last_seen_at`

