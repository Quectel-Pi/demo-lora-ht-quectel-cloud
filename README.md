# LoRa 温湿度监控（Quectel M2 + 移远云）

基于 **Quectel M2 设备 + SX1302 LoRaWAN HAT + RP2040-LoRa 节点 + DHT22** 的温湿度采集 Demo：
节点每 60 秒上报一次，经网关进入本机 ChirpStack，再由桥接服务推送到移远云，手机 App 从云端拉取历史曲线。

```
RP2040 + DHT22 ──LoRa──► SX1302 HAT ──UDP/1700──► ChirpStack（M2 本机）
                                                        │ MQTT
                                                        ▼
                                              telemetry-api（REST :8000）
                                                        │
                                              bridge（每 60 秒读一次）
                                                        │ MQTT
                                                        ▼
                                              移远云 IoT 平台
                                                        │ EndUserAPI
                                                        ▼
                                              安卓 App（历史曲线）
```

## 仓库结构

| 目录 | 内容 |
|---|---|
| `node/` | RP2040 节点固件源码（`main.c` / `config.example.h` / `CMakeLists.txt`） |
| `gateway/` | 网关 `global_conf.json`（需按实际填写 `gateway_ID`） |
| `lns/` | ChirpStack v4 部署（`docker-compose.yml` + `configuration/`） |
| `api/` | `telemetry_api.py`：订阅 MQTT → 写 PostgreSQL → 提供 REST |
| `bridge/` | 温湿度 → 移远云 桥接（`main_lora.py` / `mqtt_client.py` / 配置模板 / systemd 单元） |
| `systemd/` | `lora-pkt-fwd.service`、`telemetry-api.service` |
| `android/` | 安卓 App 源码（Kotlin + Compose，`DemoConfig.kt` 已配置为本 Demo） |

## 资源准备

### 硬件

| 名称 | 规格 | 数量 |
|---|---|---|
| M2 主控 | Debian 13 (trixie) aarch64 | 1 |
| LoRaWAN 网关 | SX1302 868M HAT（M.2） | 1 |
| LoRa 节点 | RP2040-LoRa-HF Kit（SX1262） | 1 |
| 温湿度传感器 | DHT22，数据脚接节点 GP28 | 1 |
| 天线 | 868 MHz | 2 |

### 软件

```bash
# 建议使用国内镜像源
sed -i 's|mirrors.tuna.tsinghua.edu.cn|mirrors.ustc.edu.cn|g' /etc/apt/sources.list
apt-get update

# 交叉编译与构建工具
apt-get install -y gcc-arm-none-eabi libnewlib-arm-none-eabi binutils-arm-none-eabi \
                   libstdc++-arm-none-eabi-newlib cmake ninja-build picotool git

# 容器运行时
apt-get install -y docker.io docker-compose-plugin
```

### 移远云资源

| 项 | 值 |
|---|---|
| 产品 | `lora-env-demo` |
| ProductKey | 控制台生成（本文以 `p11zNu` 为例） |
| 设备 | `lora144` |
| 物模型 | `temperature`（id=1，DOUBLE，只读）、`humidity`（id=2，DOUBLE，只读） |

---

# 一、移远云操作

## 1.1 创建产品

登录 https://iot.quectelcn.com ，进入 **产品开发 → 产品管理 → 创建产品**，按六步完成：

| 步骤 | 选择 |
|---|---|
| 产品品类 | 传感 → 温湿度传感器（标准品类会自动带出物模型） |
| 推荐方案 | 自定义方案 |
| 设备类型 | 单品设备 |
| 连网方式 | 以太网(MQTT) |
| 数据格式 | 物模型（TSL） |
| 产品信息 | 产品名称填 `lora-env-demo` |

创建完成后记录 **ProductKey**；ProductSecret 会发送到注册邮箱，控制台默认为掩码显示。

## 1.2 物模型

产品详情 → **功能定义**，确认已有两个属性：

| 功能ID | 标识符 | 类型 | 读写 |
|---|---|---|---|
| 1 | `temperature` | DOUBLE | 只读 |
| 2 | `humidity` | DOUBLE | 只读 |

若为自定义产品，点「物模型编辑」添加属性后**必须点「发布」**，否则设备上报的数据不会被接收。

## 1.3 分配激活码

左侧 **资源管理 → 激活码管理**，把至少 1 个激活码分配到本产品（可从其它产品「转移」）。

激活码在**设备首次成功接入平台**时消耗一个 —— 本 Demo 中即「步骤 6 部署桥接」后，
桥接服务以设备身份（`DeviceKey`）连上 MQTT 的那一刻。

> 手机 App 使用**终端用户**身份，登录与绑定设备都**不消耗激活码**；
> App 的查询请求消耗的是平台的接口调用额度，与激活码无关。

## 1.4 添加设备与获取凭据

左侧 **设备管理 → 设备运维 → 添加设备 → 单个添加**：

| 字段 | 填写 |
|---|---|
| 所属产品 | `lora-env-demo` |
| 认证类型 | 静态认证（设备密钥） |
| DeviceKey | `lora144` |
| 设备名称 / 设备SN | 任意，SN 可点「生成SN」 |

设备创建后记录四个凭据：

| 凭据 | 位置 |
|---|---|
| ProductKey | 产品详情页顶部 |
| ProductSecret | 产品详情 →「更多信息」，或控制台发送到邮箱查看完整值 |
| DeviceKey | 添加设备时填写，如 `lora144` |
| DeviceSecret | 设备详情 →「更多信息」→ DeviceSecret 右侧「查看」 |

## 1.5 验证数据是否入云

设备上报后，**设备详情 → 属性日志** 可以看到每个属性的最新值与时间；
**设备详情 → 查看曲线** 可以看到历史趋势。这两个页面能出数据，说明上报链路正常。

---

# 二、硬件连接

1. SX1302 HAT 插入 M2 的 M.2 插槽，连接 868 MHz 天线；
2. RP2040-LoRa 节点通过 USB 接到 M2，连接节点天线；
3. 两根天线之间保持 1 米以上距离；
4. 确认设备节点存在：

```bash
ls /dev/spidev1.0      # 网关 HAT
ls /dev/ttyACM0        # 节点
```

---

# 三、编译与部署步骤

以下命令均以 `/opt/lora` 作为部署根目录。

## 步骤 1：获取代码

```bash
mkdir -p /opt && cd /opt
git clone <本仓库地址> lora
cd /opt/lora
```

## 步骤 2：部署 ChirpStack（LNS）

```bash
cd /opt/lora/lns
docker compose up -d
docker ps
```

应看到 `chirpstack`、`chirpstack-gateway-bridge`、`chirpstack-rest-api`、`postgres`、`redis`、`mosquitto`。

控制台地址：`http://<设备IP>:8080`，REST 接口：`http://<设备IP>:8090/api`。

## 步骤 3：注册网关与设备

```bash
# 创建 API Key（--config 必须放在子命令之前）
KEY=$(docker exec lns-chirpstack-1 chirpstack --config /etc/chirpstack create-api-key --name deploy | tail -1)
KEY=${KEY#token: }
API=http://127.0.0.1:8090/api

# 查询可用的应用与设备模板 ID
curl -s -H "Authorization: Bearer $KEY" "$API/applications?limit=5"
curl -s -H "Authorization: Bearer $KEY" "$API/device-profiles?limit=5"
```

记录返回中的 `applicationId` 与 `deviceProfileId`，然后登记设备：

```bash
EUI=<DevEUI>                  # 换成你的 DevEUI
APP_ID=<applicationId>
PROFILE_ID=<deviceProfileId>
APPKEY=<AppKey，32 位十六进制>

curl -s -X POST "$API/devices" \
  -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" \
  -d "{\"device\":{\"devEui\":\"$EUI\",\"name\":\"rp2040-dht22\",
        \"applicationId\":\"$APP_ID\",\"deviceProfileId\":\"$PROFILE_ID\",
        \"joinEui\":\"0000000000000000\",\"skipFcntCheck\":true}}"

curl -s -X POST "$API/devices/$EUI/keys" \
  -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" \
  -d "{\"deviceKeys\":{\"devEui\":\"$EUI\",\"nwkKey\":\"$APPKEY\",\"appKey\":\"$APPKEY\"}}"
```

网关注册（把 `GATEWAY_EUI` 换成 HAT 的实际 EUI）：

```bash
curl -s -X POST "$API/gateways" \
  -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" \
  -d '{"gateway":{"gatewayId":"<GATEWAY_EUI>","name":"sx1302-gateway"}}'
```

## 步骤 4：部署网关转发

网关转发程序基于上游 `sx1302_hal`（微雪 `siuwahzhong/sx1302_hal` fork，支持 L76x GPS），
在 M2 上需要**一处源码修改 + 三处配置适配**。

**4.1 获取源码（固定版本）**

```bash
mkdir -p /opt/lora/src && cd /opt/lora/src
git clone https://github.com/siuwahzhong/sx1302_hal.git
cd sx1302_hal
git checkout fd68203        # 已验证版本
```

**4.2 修改 I2C 设备号（源码级，编译前必须改）**

M2 上 HAT 的 I2C 挂在 `i2c-3`（上游默认 `i2c-1`）：

```bash
sed -i 's|/dev/i2c-1|/dev/i2c-3|' libloragw/inc/loragw_i2c.h
grep I2C_DEVICE libloragw/inc/loragw_i2c.h
# 应输出: #define I2C_DEVICE          "/dev/i2c-3"
```

I2C 用于读取 HAT 上的温度传感器与 LBT（SX1261）控制，设备号不对会导致启动自检失败。

**4.3 配置 SPI 设备名**

M2 上 HAT 挂在 `/dev/spidev1.1`（上游默认 `spidev0.0`），该值在 `global_conf.json` 中配置，无需改代码：

```bash
cp /opt/lora/gateway/global_conf.json packet_forwarder/global_conf.json
ls /dev/spidev*
# 若实际设备为 spidev1.0，把 "spi_path" 改成 /dev/spidev1.0
```

**4.4 复位脚本**

M2 是 RK3576 平台，引脚编号与树莓派不同，且内核启用 `CONFIG_GPIO_SYSFS`（不是 `pinctrl`）。
仓库中的 `gateway/reset_lgw.sh` 已按 M2 引脚映射写好：

| 用途 | 树莓派 BCM | M2 引脚 | 全局编号 |
|---|---|---|---|
| SX1302 power enable | GPIO18 | GPIO2_C7 | 87 |
| SX1261 reset | GPIO22 | GPIO2_B6 | 78 |
| SX1302 reset | GPIO23 | GPIO4_A4 | 132 |
| AD5338R reset | GPIO13 | GPIO2_D3 | 91 |

```bash
cp /opt/lora/gateway/reset_lgw.sh packet_forwarder/reset_lgw.sh
chmod +x packet_forwarder/reset_lgw.sh
```

**4.5 释放被占用的引脚**

`pin16` 默认被 CAN0 占用（该脚用于 SX1302 复位）：

```bash
systemctl disable --now m2-can0-overlay.service
```

**4.6 编译**

```bash
make
ls -l packet_forwarder/lora_pkt_fwd
```

**4.7 填写网关 EUI 与服务地址**

编辑 `packet_forwarder/global_conf.json`：

```json
{
  "gateway_conf": {
    "gateway_ID": "<HAT 的 16 位十六进制 EUI>",
    "server_address": "127.0.0.1",
    "serv_port_up": 1700,
    "serv_port_down": 1700
  }
}
```

`gateway_ID` 必须与 ChirpStack 中注册的网关 EUI 一致。

**4.8 启动服务**

```bash
cp /opt/lora/systemd/lora-pkt-fwd.service /etc/systemd/system/
systemctl daemon-reload && systemctl enable --now lora-pkt-fwd
journalctl -u lora-pkt-fwd -f
```

日志中应出现

```
INFO: found temperature sensor on port 0x39
INFO: concentrator EUI: 0x<你的 EUI>
INFO: [up] PUSH_ACK received in 0 ms
INFO: [down] PULL_ACK received in 0 ms
```

> `systemd/lora-pkt-fwd.service` 中的路径指向 `/opt/lora/src/sx1302_hal/packet_forwarder/`，
> 请与上面的部署目录保持一致，或直接修改单元文件中的 `ExecStartPre` / `ExecStart`。

## 步骤 5：部署遥测服务

```bash
cp /opt/lora/api/telemetry_api.py /opt/lora/api/
cp /opt/lora/systemd/telemetry-api.service /etc/systemd/system/
systemctl daemon-reload && systemctl enable --now telemetry-api

curl "http://127.0.0.1:8000/api/latest?devEui=<DevEUI>"
```

设备首次上报前该接口会返回 404，属正常等待状态。

## 步骤 6：部署移远云桥接

```bash
cp /opt/lora/bridge/config.example.env /etc/lora-cloud.env
vim /etc/lora-cloud.env      # 填 PK / PS / DK / DS
chmod 600 /etc/lora-cloud.env

cp /opt/lora/bridge/lora-cloud-bridge.service /etc/systemd/system/
systemctl daemon-reload && systemctl enable --now lora-cloud-bridge
journalctl -u lora-cloud-bridge -f
```

正常输出：

```
[mqtt] connected  clientId=qd<PK><DK>
[16:22:13] temp= 26.4C hum= 24.0% rssi=-103 fCnt=1  OK
```

## 步骤 7：编译节点固件

节点固件基于 `pico-sdk` + `pico-lorawan`（LoRaMac-node）工程，本仓库只保存应用层源码，
基础工程取自 Waveshare RP2040-LoRa 示例包。

**7.1 准备 pico-sdk**

```bash
cd /opt
git clone https://github.com/raspberrypi/pico-sdk.git
cd pico-sdk && git submodule update --init
export PICO_SDK_PATH=/opt/pico-sdk
```

**7.2 准备基础工程**

将 Waveshare RP2040-LoRa 示例工程放到 `/opt/rp2040-lora`，其目录结构应为：

```
/opt/rp2040-lora/
├── CMakeLists.txt          根构建脚本（定义 LORAMAC_NODE_PATH = lib/LoRaMac-node）
├── lib/LoRaMac-node/       LoRaWAN 协议栈
├── src/                    板级与射频驱动（boards/rp2040、radio/sx126x、lorawan.c）
└── examples/otaa_temperature_led/
    ├── CMakeLists.txt
    ├── main.c
    └── config.h
```

**7.3 覆盖应用层源码**

```bash
cd /opt/rp2040-lora/examples/otaa_temperature_led
cp /opt/lora/node/main.c ./main.c
cp /opt/lora/node/CMakeLists.txt ./CMakeLists.txt
cp /opt/lora/node/config.example.h ./config.h
```

编辑 `config.h`，填入设备凭据（与 ChirpStack 中登记的 DevEUI / JoinEUI / AppKey 一致）：

```c
#define LORAWAN_DEVICE_EUI      "<你的 DevEUI，16 位十六进制>"
#define LORAWAN_APP_EUI         "<你的 JoinEUI，通常全 0>"
#define LORAWAN_APP_KEY         "<你的 AppKey，32 位十六进制>"
```

**7.4 应用构建补丁**

```bash
cd /opt/rp2040-lora
bash /opt/lora/node/patches/apply.sh /opt/rp2040-lora
```

脚本处理两处（幂等，重复执行无副作用）：

| 文件 | 修改 |
|---|---|
| `src/boards/rp2040/gpio-board.c` | 中断回调加 `(gpio_irq_callback_t)` 类型转换（GCC 14 起不兼容指针视为错误） |
| `src/boards/rp2040/sx126x-board.c` | `SX126xWaitOnBusy()` 增加 500 ms 超时，芯片无响应时打印错误而不是死等 |

**7.5 编译**

```bash
cd /opt/rp2040-lora
cmake -B build -S . -G Ninja       -DPICO_SDK_PATH=$PICO_SDK_PATH       -DPICO_BOARD=pico       -DPICOTOOL_FORCE_FETCH_FROM_GIT=1
cmake --build build -j4
```

> `-DPICOTOOL_FORCE_FETCH_FROM_GIT=1` 会让 SDK 自行下载并编译匹配版本的 picotool
> （系统自带版本可能低于 SDK 要求）。

**7.6 生成 uf2**

```bash
picotool uf2 convert -t elf \
  build/examples/otaa_temperature_led/pico_lorawan_otaa_temperature_led.elf \
  /tmp/node.uf2
ls -lh /tmp/node.uf2
```

## 步骤 8：烧写节点固件

按住节点 **BOOT** 键并插入 USB，进入 BOOTSEL 模式后：

```bash
mount /dev/sda1 /mnt/rp2
cp build/examples/otaa_temperature_led/*.uf2 /mnt/rp2/
sync && umount /mnt/rp2
```

设备自动重启并开始 OTAA 入网。

## 步骤 9：构建并安装 App

**9.1 准备移远云 Android SDK**

本仓库不包含移远云官方 Android SDK 的二进制文件（`*.aar`）。SDK 包（v1.12.0，2.4 MB）
可直接下载，无需登录：

```bash
curl -LO https://iot-oss.quectelcn.com/paas2/65/1339954443830951936/DOWNLOAD/android_iot_sdk_1.12.0.zip
```

也可以在移远云下载中心获取：https://iot.quectelcn.com/download （App开发 → Android IoT SDK）

解压其中的 `.aar` 到 `android/app/libs/`：

```bash
mkdir -p /opt/lora/android/app/libs
unzip -j android_iot_sdk_1.12.0.zip '*.aar' -d /opt/lora/android/app/libs/
ls /opt/lora/android/app/libs/*.aar | wc -l      # 应为 28
```



**9.2 编译**

```bash
cd /opt/lora/android
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk
export ANDROID_SDK_ROOT=$HOME/android-sdk
$HOME/gradle-8.7/bin/gradle :app:assembleDebug --no-daemon --no-watch-fs
```

产物：`app/build/outputs/apk/debug/app-debug.apk`。

**9.3 安装到手机**

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

**9.4 修改演示参数**

产品与设备参数集中在
`android/app/src/main/java/com/quectel/cloudviewer/DemoConfig.kt`：

```kotlin
object Demo {
    const val PK = "p11zNu"          // 产品 ProductKey
    const val DK = "lora144"         // 设备 DeviceKey
    const val SN = "<设备SN>"        // 控制台设备详情中的 SN，用于首次登录绑定
    const val CODE_A = "temperature"
    const val CODE_B = "humidity"
    ...
}
```

更换设备时只需改这一个文件，App 其余逻辑通用。

## 步骤 10：端到端验证

| 检查点 | 命令/位置 | 期望结果 |
|---|---|---|
| 网关收包 | `journalctl -u lora-pkt-fwd` | `rxnb`、`rxok` 递增 |
| 设备在线 | ChirpStack 控制台 → 设备 | `last_seen_at` 持续更新 |
| 本地数据 | `curl :8000/api/latest?devEui=...` | 返回 `temperature`、`humidity`、`fCnt` |
| 云端数据 | 移远云控制台 → 设备 → 属性日志 | 有温湿度上行记录 |
| 手机 App | App 主页 | 显示数值与曲线 |

---

# 四、App 使用说明

- 登录：使用移远云账号（邮箱 + 密码），App 为终端用户身份，不消耗激活码；
- 首次登录若提示「没有权限」，App 会自动绑定设备（仅建立用户与设备的关联）；
- 主页展示温度、湿度大数字与「数据入云时间」（取自云端 `createTime`）；
- 窗口切换：1 小时 / 6 小时 / 24 小时；
- 曲线上可点击或拖动查看任意点数值；
- 顶部「刷新」按钮立即拉取，默认每 60 秒自动刷新；
- 数据中断区间以虚线连接，与正常数据区分。

![App 主界面](media/app-home.png)


