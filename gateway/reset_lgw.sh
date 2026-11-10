#!/bin/sh
# reset_lgw.sh — Quectel PI M2 (RK3576) 版
#
# 与树莓派原版的差异：
#   1. 引脚编号用 RK3576 的全局 GPIO 编号（bank*32+pin），不是 BCM 编号
#   2. 用 sysfs (/sys/class/gpio) 而非 pinctrl —— M2 内核 CONFIG_GPIO_SYSFS=y
#   3. 引脚映射见下表（从 144 运行态反推 + M2 40Pin 表核对）
#
# | 用途               | RPi BCM | 物理脚 | M2 引脚      | 全局编号 |
# |--------------------|---------|--------|--------------|----------|
# | SX1302 power enable| GPIO18  | pin12  | GPIO2_C7     |   87     |
# | SX1261 reset (LBT) | GPIO22  | pin15  | GPIO2_B6     |   78     |
# | SX1302 reset       | GPIO23  | pin16  | GPIO4_A4     |  132     |
# | AD5338R reset      | GPIO13  | pin33  | GPIO2_D3     |   91     |
#
# 前置条件：
#   - pin16 原为 CAN0_TX，需先 `systemctl disable --now m2-can0-overlay.service`
#   - pin33 原为 PWM2_CH3，PWM 未 export 时该脚可直接作 GPIO
#
# 时序与 Semtech / 微雪官方 reset_lgw.sh 保持一致。

SX1302_RESET_PIN=132      # SX1302 reset   (高脉冲, 结束为低)
SX1302_POWER_EN_PIN=87    # SX1302 power enable
SX1261_RESET_PIN=78       # SX1261 reset   (低脉冲)
AD5338R_RESET_PIN=91      # AD5338R reset  (低脉冲)

GPIO_DIR=/sys/class/gpio

W() { sleep 0.1; }

# gpio_out <gpio_num> <0|1>
gpio_out() {
    num="$1"; val="$2"
    [ -d "$GPIO_DIR/gpio$num" ] || echo "$num" > "$GPIO_DIR/export" 2>/dev/null
    # 等 udev 建好节点（最多 1s），避免紧跟的 direction 写入失败
    i=0
    while [ ! -e "$GPIO_DIR/gpio$num/direction" ] && [ "$i" -lt 10 ]; do
        sleep 0.1; i=$((i + 1))
    done
    echo out > "$GPIO_DIR/gpio$num/direction" 2>/dev/null || {
        echo "WARN: gpio$num set direction failed" >&2
        return 1
    }
    echo "$val" > "$GPIO_DIR/gpio$num/value" 2>/dev/null || {
        echo "WARN: gpio$num set value $val failed" >&2
        return 1
    }
}

gpio_release() {
    num="$1"
    [ -d "$GPIO_DIR/gpio$num" ] && echo "$num" > "$GPIO_DIR/unexport" 2>/dev/null
}

reset() {
    echo "CoreCell reset(M2): pwr=$SX1302_POWER_EN_PIN rst=$SX1302_RESET_PIN sx1261=$SX1261_RESET_PIN adc=$AD5338R_RESET_PIN"
    # 与官方时序一致：先使能 LDO，再给 SX1302 高脉冲复位，然后 SX1261 / AD5338R 低脉冲
    gpio_out "$SX1302_POWER_EN_PIN" 1; W
    gpio_out "$SX1302_RESET_PIN"    1; W
    gpio_out "$SX1302_RESET_PIN"    0; W
    gpio_out "$SX1261_RESET_PIN"    0; W
    gpio_out "$SX1261_RESET_PIN"    1; W
    gpio_out "$AD5338R_RESET_PIN"   0; W
    gpio_out "$AD5338R_RESET_PIN"   1; W
    sleep 0.1
}

case "${1:-}" in
    start|stop)
        reset
        # 复位完成后保留 power-enable 为高；其余三个复位脚释放，
        # 避免长期占住 GPIO（SX1302 已通过 power-enable 保持上电）。
        gpio_release "$SX1302_RESET_PIN"
        gpio_release "$SX1261_RESET_PIN"
        gpio_release "$AD5338R_RESET_PIN"
        ;;
    *)
        echo "Usage: $0 {start|stop}" >&2
        exit 1
        ;;
esac
exit 0
