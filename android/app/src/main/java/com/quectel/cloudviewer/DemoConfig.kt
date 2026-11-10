package com.quectel.cloudviewer

/** 演示参数（LoRa 温湿度版）：产品 lora-env-demo / 设备 lora144 */
object Demo {
    const val TITLE         = "移远云 · 温湿度监控"
    const val DEVICE_NAME   = "lora-env-node"
    const val PRODUCT_LABEL = "lora-env-demo · p11zNu"

    const val PK = "p11zNu"
    const val DK = "lora144"
    const val SN = "3963510CDC1511F19D8F831C9800C6CB"

    const val CODE_A = "temperature"
    const val CODE_B = "humidity"
    const val LABEL_A = "温度"
    const val LABEL_B = "湿度"
    const val UNIT_A = " °C"
    const val UNIT_B = " %"
    const val VMAX_A = 50f
    const val VMAX_B = 100f
    const val FMT_A = "%.1f °C"
    const val FMT_B = "%.1f %%"
}
