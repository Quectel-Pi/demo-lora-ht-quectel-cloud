package com.quectel.cloudviewer

import android.app.Application
import android.util.Log
import com.quectel.app.common.tools.utils.QuecCommonManager
import com.quectel.app.common.tools.utils.UserModulePreferences
import com.quectel.sdk.iot.QuecIotAppSdk
import com.quectel.sdk.iot.QuecCloudServiceType
import com.quectel.sdk.iot.bean.QuecPublicConfigBean
import java.io.File

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        installCrashCatcher()

        val cfg = QuecPublicConfigBean(
            "C.DM.1566946936217176.2",            // userDomain（cpudemo 专属）
            "579WiQfLhgGVwMstPgL4nLbhLtd2yjrB9uNVKse61B32",  // userDomainSecret
            "https://iot-api.quectelcn.com",      // baseUrl
            "wss://iot-south.quectelcn.com:8443/ws/v2",  // websocketV2Url（SDK 内置值）
            "460",                                // mcc
            "iot-south.quectelcn.com:1883",       // tcpAddr
            "iot-south.quectelcn.com:8886",       // pskAddr
            "iot-south.quectelcn.com:8883",       // tlsAddr
            "iot-south.quectelcn.com:8884"        // cerAddr
        )
        try {
            // 必须先初始化公共组件，否则 UserModulePreferences 里的 SharedPreferences 为 null
            UserModulePreferences.init(this)
            QuecCommonManager.getInstance().init(this)
            QuecCommonManager.getInstance()
                .configServiceType(QuecCloudServiceType.QuecCloudServiceTypeChina.value)
            QuecCommonManager.getInstance().configUserDomain("C.DM.1566946936217176.2")
            QuecIotAppSdk.getInstance().startWithQuecPublicConfigBean(this, cfg)
            val f = File(filesDir, "init.txt")
            f.writeText("init ok")
        } catch (t: Throwable) {
            File(filesDir, "init.txt").writeText("INIT FAIL: " + Log.getStackTraceString(t))
        }
    }

    private fun installCrashCatcher() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                File(filesDir, "crash.txt").writeText(
                    "thread=" + thread.name + "\n" + Log.getStackTraceString(throwable)
                )
            } catch (_: Throwable) {}
            prev?.uncaughtException(thread, throwable)
        }
    }
}
