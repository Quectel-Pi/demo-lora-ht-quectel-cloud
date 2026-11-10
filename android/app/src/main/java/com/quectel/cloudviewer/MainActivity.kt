package com.quectel.cloudviewer

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material3.*
import androidx.compose.material3.Divider
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import kotlin.math.roundToInt
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.quectel.app.device.utils.DeviceServiceFactory
import com.quectel.app.device.deviceservice.IDevService
import com.quectel.app.device.bean.DeviceChartListBean
import com.quectel.app.device.bean.DeviceCodeList
import com.quectel.app.quecnetwork.httpservice.IHttpCallBack
import com.quectel.app.quecnetwork.httpservice.IResponseCallBack
import com.quectel.app.usersdk.userservice.IUserService
import com.quectel.app.usersdk.utils.UserServiceFactory
import org.json.JSONObject
import java.util.Date

const val WINDOW_MS = 60 * 60 * 1000L   // 图表 X 轴窗口：1 小时
const val GAP_MS = 3 * 60 * 1000L            // 相邻点间隔超过 3 分钟视为数据中断（画虚线）
const val CLOCK_MARGIN_MS = 5 * 60 * 1000L   // 查询窗口右端安全余量（防手机时钟偏慢）
const val MAX_POINTS = 240               // 本地累积最多保留的点数

/** 调试用：把关键节点写到应用私有目录 poll.log */
private fun dbg(dir: java.io.File, msg: String) {
    try {
        java.io.File(dir, "poll.log").appendText(
            java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date()) +
            " " + msg + "\n")
    } catch (t: Throwable) { }
}


/** 调试用：穷举 getPropertyChartList 的参数组合，把返回写进 poll.log */
data class Pt(val t: Long, val v: Float)


/* ---------- 服务端 OpenAPI：拉取历史属性（AK/SK 换 token） ---------- */
private const val OA_AK = ""   // 填入你的 AccessKey（控制台 SaaS 详情页）
private const val OA_SK = ""   // 填入你的 AccessSecret

private fun httpJson(url: String, body: String? = null, token: String? = null): String {
    val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
    conn.connectTimeout = 15000
    conn.readTimeout = 20000
    if (body != null) {
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
    }
    if (token != null) conn.setRequestProperty("Authorization", token)
    if (body != null) conn.outputStream.use { it.write(body.toByteArray()) }
    return conn.inputStream.bufferedReader().use { it.readText() }
}

private fun sha256Hex(s: String): String =
    java.security.MessageDigest.getInstance("SHA-256")
        .digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

/**
 * 通过 SDK 用户态接口取物模型最新值（不依赖 OpenAPI 历史服务）。
 * temperature/humidity 从返回 JSON 中按字段名提取，时间戳优先用云端返回的字段。
 */
/**
 * 拉取云端历史明细（EndUserAPI「获取设备属性统计数据」）：
 *   GET /v2/quecdatastorage/enduserapi/property/data/aggregate
 *   productKey / deviceKey / identifier(attributeCode) / startTimestamp / endTimestamp / page / pageSize
 * 返回 data.list[{propertyValue, createTime(云端毫秒)}]，分页取全。
 */
private fun fetchSeries(dir: java.io.File?, svc: IDevService,
                        pk: String, dk: String, code: String,
                        startMs: Long, endMs: Long): List<Pt> {
    val out = ArrayList<Pt>()
    var page = 1
    var total = -1
    while (page <= 20) {
        var raw = "TIMEOUT"
        val latch = java.util.concurrent.CountDownLatch(1)
        try {
            val b = DeviceCodeList().apply {
                this.pk = pk
                this.dk = dk
                this.attributeCode = code
                this.startTimestamp = startMs.toString()
                this.endTimestamp = endMs.toString()
                this.page = page
                this.pageSize = 500
            }
            svc.getPropertyDataList(b, object : IHttpCallBack {
                override fun onSuccess(x: String) { raw = x; latch.countDown() }
                override fun onFail(t: Throwable?) { raw = "ERR:" + (t?.message ?: ""); latch.countDown() }
            })
        } catch (t: Throwable) {
            raw = "EXC:" + t.message
            latch.countDown()
        }
        latch.await(20, java.util.concurrent.TimeUnit.SECONDS)
        if (page == 1) dir?.let { dbg(it, "[$code] " + raw.take(200)) }
        if (raw.startsWith("ERR:") || raw.startsWith("EXC:") || raw == "TIMEOUT")
            throw RuntimeException(raw.take(160))

        val jo = org.json.JSONObject(raw)
        val data = jo.optJSONObject("data") ?: break
        if (total < 0) total = data.optInt("total", 0)
        val list = data.optJSONArray("list") ?: break
        for (k in 0 until list.length()) {
            val o = list.optJSONObject(k) ?: continue
            val v = o.optString("propertyValue").toFloatOrNull() ?: continue
            var t = o.optLong("createTime", 0L)
            if (t in 1..9999999999L) t *= 1000
            if (t > 0) out.add(Pt(t, v))
        }
        if (list.length() == 0 || out.size >= total) break
        page++
    }
    out.sortBy { it.t }
    return out
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val userSvc = UserServiceFactory.getInstance().getService(IUserService::class.java)
        val devSvc = DeviceServiceFactory.getInstance().getService(IDevService::class.java)
        val prefs = getSharedPreferences("qc", MODE_PRIVATE)
        fun readDiag(): String {
            val a = java.io.File(filesDir, "crash.txt")
            val b = java.io.File(filesDir, "init.txt")
            return buildString {
                if (a.exists()) append("【上次崩溃】\n").append(a.readText().take(1500)).append("\n\n")
                if (b.exists()) append("【初始化】\n").append(b.readText().take(800))
            }
        }

        setContent {
            MaterialTheme {
                Surface(color = Color.White) {
                    var logged by remember { mutableStateOf(prefs.getBoolean("logged", false)) }
                    var email by remember { mutableStateOf(prefs.getString("email", "") ?: "") }
                    var pwd by remember { mutableStateOf(prefs.getString("pwd", "") ?: "") }
                    var status by remember { mutableStateOf("") }
                    var cpu by remember { mutableStateOf<Float?>(null) }
                    var mem by remember { mutableStateOf<Float?>(null) }
                    var cpuHist by remember { mutableStateOf<List<Pt>>(emptyList()) }
                    var memHist by remember { mutableStateOf<List<Pt>>(emptyList()) }
                    var lastUpdate by remember { mutableStateOf("") }
                    var rangeMin by remember { mutableStateOf(60) }

                    val handler = remember { Handler(Looper.getMainLooper()) }

                    var bindTried = false
                    fun tryBind() {
                        try {
                            devSvc.bindDeviceSn(Demo.PK, Demo.SN, Demo.DK,
                                object : IHttpCallBack {
                                    override fun onSuccess(s: String) {}
                                    override fun onFail(t: Throwable?) {}
                                })
                        } catch (t: Throwable) {
                        }
                    }

                    fun loadOnce() {
                        // 手机时钟可能比服务器慢：窗口右端多要 5 分钟余量，
                        // 避免"永远差 N 分钟、拿不到最新那条数据"
                        val endMs = System.currentTimeMillis() + CLOCK_MARGIN_MS
                        val startMs = endMs - CLOCK_MARGIN_MS - rangeMin * 60_000L
                        val tPts = fetchSeries(filesDir, devSvc, Demo.PK, Demo.DK, Demo.CODE_A, startMs, endMs)
                        val hPts = fetchSeries(filesDir, devSvc, Demo.PK, Demo.DK, Demo.CODE_B, startMs, endMs)
                        handler.post {
                            if (tPts.isNotEmpty()) { cpuHist = tPts; cpu = tPts.last().v }
                            if (hPts.isNotEmpty()) { memHist = hPts; mem = hPts.last().v }
                            val lastT = (tPts.lastOrNull()?.t ?: 0L)
                                .coerceAtLeast(hPts.lastOrNull()?.t ?: 0L)
                            if (lastT > 0) {
                                status = ""
                                // 曲线时间全部使用云端 createTime
                                lastUpdate = fmtTime(lastT)
                            } else {
                                status = "暂无数据（设备可能离线）"
                            }
                        }
                    }

                    fun poll() {
                        dbg(filesDir, "poll start range=$rangeMin")
                        handler.post { status = "轮询中…" }
                        Thread {
                            try {
                                loadOnce()
                            } catch (e: Exception) {
                                val msg = e.message ?: ""
                                if (!bindTried && (msg.contains("权限") || msg.contains("5041"))) {
                                    bindTried = true
                                    tryBind()
                                    Thread.sleep(2000)
                                    handler.post { status = "已发起设备绑定，重试…" }
                                    try {
                                        loadOnce()
                                    } catch (e2: Exception) {
                                        handler.post { status = "刷新失败: " + (e2.message ?: "") }
                                    }
                                    return@Thread
                                }
                                handler.post { status = "刷新失败: " + msg }
                            }
                        }.start()
                    }

                    var probed = false

                    fun startPolling() {
                        handler.post(object : Runnable {
                            override fun run() {
                                poll()
                                handler.postDelayed(this, 60000)
                            }
                        })
                    }

                    if (!logged) {
                                                
                        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            Text(Demo.TITLE, fontSize = 22.sp)
                            Text("用你的移远云账号登录（邮箱）", fontSize = 12.sp, color = Color.Gray)
                            OutlinedTextField(email, { email = it }, label = { Text("邮箱") },
                                singleLine = true, modifier = Modifier.fillMaxWidth(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email))
                            OutlinedTextField(pwd, { pwd = it }, label = { Text("密码") }, singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                            var remember by remember { mutableStateOf(prefs.getBoolean("remember", true)) }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = remember, onCheckedChange = { remember = it })
                                Text("记住密码", fontSize = 12.sp)
                            }
                            Button(onClick = {
                                status = "登录中…"
                                try {
                                userSvc.emailPwdLogin(email, pwd, object : IResponseCallBack {
                                    override fun onSuccess() {
                                        run {
                                            val e = prefs.edit().putBoolean("logged", true).putString("email", email)
                                            if (remember) e.putString("pwd", pwd).putBoolean("remember", true)
                                            else e.remove("pwd").putBoolean("remember", false)
                                            e.apply()
                                        }
                                        logged = true
                                        status = ""
                                        startPolling()
                                    }
                                    override fun onFail(t: Throwable?) { status = "登录失败: " + t?.message }
                                    override fun onError(code: Int, msg: String?) { status = "登录失败($code): $msg" }
                                })
                                } catch (t: Throwable) {
                                    status = "调用异常: " + android.util.Log.getStackTraceString(t).take(600)
                                }
                            }, modifier = Modifier.fillMaxWidth()) { Text("登录") }

                            Divider()
                            Text("首次使用需先注册（会往邮箱发验证码）", fontSize = 12.sp, color = Color.Gray)
                            var code by remember { mutableStateOf("") }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(code, { code = it }, label = { Text("邮箱验证码") },
                                    singleLine = true, modifier = Modifier.weight(1f))
                                OutlinedButton(onClick = {
                                    status = "发送验证码中…"
                                    userSvc.sendEmailRegisterCode(email, object : IHttpCallBack {
                                        override fun onSuccess(result: String?) { status = "验证码已发送，请查收邮箱" }
                                        override fun onFail(t: Throwable?) { status = "发送失败: " + t?.message }
                                    })
                                }) { Text("获取验证码") }
                            }
                            Button(onClick = {
                                status = "注册中…"
                                try {
                                    val udBefore = runCatching {
                                        com.quectel.app.common.tools.utils.QuecCommonManager.getInstance().getUserDomain()
                                    }.getOrElse { "" }
                                    if (udBefore.isNullOrBlank()) {
                                        com.quectel.app.common.tools.utils.QuecCommonManager.getInstance()
                                            .configUserDomain("C.DM.1566946936217176.2")
                                    }
                                    status = "注册中… (domain=" + udBefore + ")"
                                    val ags = listOf(
                                        com.quectel.app.usersdk.bean.RegisterEmailParams.AgreementList().apply {
                                            privacyVersion = "1.0"; protocolType = 1
                                        },
                                        com.quectel.app.usersdk.bean.RegisterEmailParams.AgreementList().apply {
                                            privacyVersion = "1.0"; protocolType = 2
                                        }
                                    )
                                    userSvc.emailPwdRegister2(code, email, pwd, 374, 336, 98, ags, object : IHttpCallBack {
                                        override fun onSuccess(result: String?) {
                                            val r = result ?: "(空)"
                                            status = if (r.contains("\"code\":200") || r.contains("\"code\": 200"))
                                                "✅ 注册成功 [raw] " + r.take(200)
                                            else "注册返回: " + r.take(300)
                                        }
                                        override fun onFail(t: Throwable?) {
                                            status = "注册异常: " + (t?.message ?: "") + " | " +
                                                    android.util.Log.getStackTraceString(t).take(250)
                                        }
                                    })
                                } catch (t: Throwable) {
                                    status = "注册异常: " + android.util.Log.getStackTraceString(t).take(400)
                                }
                            }, modifier = Modifier.fillMaxWidth()) { Text("注册账号") }
                            if (status.isNotEmpty()) Text(status, fontSize = 13.sp, color = Color(0xFFE53935))

                        }
                    } else {
                        LaunchedEffect(Unit) { status = "启动轮询…"; startPolling() }
                        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Column {
                                    Text(Demo.DEVICE_NAME, fontSize = 18.sp)
                                    Text(Demo.PRODUCT_LABEL, fontSize = 10.sp, color = Color.Gray)
                                }
                                TextButton(onClick = { status = "刷新中…"; poll() }) { Text("刷新") }
                                TextButton(onClick = {
                                    // 退出即忘记密码（不保留账号信息）
                                    prefs.edit().remove("email").remove("pwd").remove("remember")
                                        .putBoolean("logged", false).apply()
                                    logged = false
                                    email = ""
                                    pwd = ""
                                }) { Text("退出") }
                            }
                            Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceAround) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text(Demo.LABEL_A, fontSize = 12.sp, color = Color.Gray)
                                        Text(cpu?.let { String.format(Demo.FMT_A, it) } ?: "--",
                                            fontSize = 26.sp, color = Color(0xFFE53935))
                                    }
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text(Demo.LABEL_B, fontSize = 12.sp, color = Color.Gray)
                                        Text(mem?.let { String.format(Demo.FMT_B, it) } ?: "--",
                                            fontSize = 26.sp, color = Color(0xFF1E88E5))
                                    }
                                }
                                Text("数据更新于 " + if (lastUpdate.isNotEmpty()) lastUpdate else "--:--:--",
                                    fontSize = 10.sp, color = Color.Gray,
                                    modifier = Modifier.align(Alignment.CenterHorizontally))
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                listOf(60 to "1 小时", 360 to "6 小时", 1440 to "24 小时").forEach { (m, label) ->
                                    TextButton(onClick = { rangeMin = m; poll() },
                                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp)) {
                                        Text(label, fontSize = 12.sp,
                                            color = if (rangeMin == m) Color(0xFF1976D2) else Color.Gray)
                                    }
                                }
                            }
                            Text(Demo.LABEL_A + "趋势", fontSize = 12.sp, color = Color(0xFFE53935))
                            MiniChart(cpuHist, Color(0xFFE53935), Demo.UNIT_A, Demo.VMAX_A, rangeMin * 60_000L, Modifier.fillMaxWidth())
                            Text(Demo.LABEL_B + "趋势", fontSize = 12.sp, color = Color(0xFF1E88E5))
                            MiniChart(memHist, Color(0xFF1E88E5), Demo.UNIT_B, Demo.VMAX_B, rangeMin * 60_000L, Modifier.fillMaxWidth())
                            Text(if (status.isNotEmpty()) status else "每 60 秒刷新 · 上次 $lastUpdate",
                                fontSize = 10.sp, color = if (status.isNotEmpty()) Color(0xFFE53935) else Color.Gray)
                        }
                    }
                }
            }
        }
    }
}

private fun fmtTime(ms: Long): String =
    java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(ms))

@Composable
fun MiniChart(points: List<Pt>, color: Color, unit: String, vmax: Float = 100f,
              winMs: Long = WINDOW_MS, modifier: Modifier = Modifier) {
    var selIdx by remember { mutableStateOf<Int?>(null) }
    // 数据刷新后点数会变，旧选中索引可能越界 —— 直接重置
    LaunchedEffect(points.size) { selIdx = null }

    Column(modifier) {
        if (points.size < 2) {
            Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
                Text("等待数据…", fontSize = 11.sp, color = Color.Gray)
            }
            return@Column
        }

        // Y 轴固定从 0 开始；上限取当前最大值并留 10% 余量
        // Y 轴自适应：按数据范围上下各留 15% 余量（温湿度变化小，固定 0~100 会看成一条直线）
        val dMin = points.minOf { it.v }
        val dMax = points.maxOf { it.v }
        var lo = dMin
        var hi = dMax
        if (hi - lo < 0.5f) { val mid = (hi + lo) / 2f; lo = mid - 0.5f; hi = mid + 0.5f }
        val padY = (hi - lo) * 0.15f
        val vmin = lo - padY
        val vmaxD = hi + padY
        val span = (vmaxD - vmin).coerceAtLeast(0.001f)

        // 选中的点
        val sel: Pt? = selIdx?.let { points.getOrNull(it) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(if (sel != null) "选中 ${fmtTime(sel.t)} → ${String.format("%.1f", sel.v)}$unit"
                 else "点击曲线查看数值", fontSize = 10.sp,
                 color = if (sel != null) color else Color.Gray)

        }

        Canvas(
            Modifier.fillMaxWidth().height(120.dp)
                .background(Color(0xFFFAFAFA))
                .pointerInput(points) {
                    detectDragGestures { change, _ ->
                        val w2 = size.width.toFloat()
                        val padL2 = 46f
                        val gw2 = w2 - padL2 - 8f
                        val ratio2 = ((change.position.x - padL2) / gw2).coerceIn(0f, 1f)
                        val tEnd2 = points.last().t
                        val t2 = (tEnd2 - winMs) + (ratio2 * winMs).toLong()
                        var bi = 0
                        var bd = Long.MAX_VALUE
                        points.forEachIndexed { i2, pt ->
                            val d2 = kotlin.math.abs(pt.t - t2)
                            if (d2 < bd) { bd = d2; bi = i2 }
                        }
                        selIdx = bi
                    }
                }
                .pointerInput(points) {
                    detectTapGestures { off ->
                        val w = size.width.toFloat()
                        val padL = 46f
                        val gw = w - padL - 8f
                        val ratio = ((off.x - padL) / gw).coerceIn(0f, 1f)
                        val tEnd = points.last().t
                        val t = (tEnd - winMs) + (ratio * winMs).toLong()
                        var best = 0
                        var bestD = Long.MAX_VALUE
                        points.forEachIndexed { i, pt ->
                            val d = kotlin.math.abs(pt.t - t)
                            if (d < bestD) { bestD = d; best = i }
                        }
                        selIdx = if (selIdx == best) null else best
                    }
                }
        ) {
            val w = size.width
            val h = size.height
            val padL = 46f      // 左侧留给刻度文字
            val padR = 8f
            val padT = 8f
            val padB = 26f
            val gw = w - padL - padR
            val gh = h - padT - padB

            val paint = android.graphics.Paint().also {
                it.color = 0xFF888888.toInt()
                it.textSize = 22f
                it.isAntiAlias = true
            }

            // 3 条刻度线 + 数值
            val levels = listOf(vmin, (vmin + vmaxD) / 2f, vmaxD)
            levels.forEachIndexed { k, lv ->
                val y = padT + gh * (1f - k / 2f)
                drawLine(Color(0xFFE0E0E0), Offset(padL, y), Offset(w - padR, y), strokeWidth = 1f)
                drawIntoCanvas { c ->
                    c.nativeCanvas.drawText(String.format("%.1f", lv), 4f, y + 7f, paint)
                }
            }

            // 曲线：按时间比例绘制（固定窗口，老点从左侧滚出）
            val tEnd = points.last().t
            val tStart = tEnd - winMs
            fun xOf(t: Long): Float = padL + gw * ((t - tStart).toFloat() / winMs)
            val path = Path()
            var started = false
            var prevT = 0L
            var prevX = 0f
            var prevY = 0f
            val dash = android.graphics.DashPathEffect(floatArrayOf(10f, 8f), 0f)
            points.forEach { p ->
                if (p.t < tStart) return@forEach
                val x = xOf(p.t)
                val y = padT + gh * (1f - (p.v - vmin) / span)

                val isGap = started && (p.t - prevT) > GAP_MS
                if (isGap) {
                    // 先把已有的实线段画掉
                    drawPath(path, color, style = Stroke(width = 3f))
                    path.reset()
                    // 缺口处用虚线连接（表示这段时间没有数据）
                    val seg = Path().apply { moveTo(prevX, prevY); lineTo(x, y) }
                    drawPath(seg, color.copy(alpha = 0.55f),
                        style = Stroke(width = 2f, pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(8f, 7f))))
                    path.moveTo(x, y)
                } else if (!started) {
                    path.moveTo(x, y)
                    started = true
                } else {
                    path.lineTo(x, y)
                }
                prevT = p.t; prevX = x; prevY = y
            }
            drawPath(path, color, style = Stroke(width = 3f))
            // 当前值圆点
            points.lastOrNull()?.let { p ->
                if (p.t >= tStart) {
                    val y = padT + gh * (1f - (p.v - vmin) / span)
                    drawCircle(color, 5f, Offset(xOf(p.t), y))
                }
            }

            // X 轴：最多 5 个"固定时间点"标签，随时间窗口一起左移（数字不跳动）
            run {
                val tp = android.graphics.Paint().also {
                    it.color = 0xFF888888.toInt(); it.textSize = 20f; it.isAntiAlias = true
                }
                val tEnd2 = points.last().t
                val tStart2 = tEnd2 - winMs
                val step = winMs / 4                  // 窗口均分 4 段（10 分钟→2.5 分，1 小时→15 分）
                var tick = ((tStart2 + step - 1) / step) * step   // 向上取整到边界
                var n = 0
                while (tick <= tEnd2 && n < 5) {
                    val x = padL + gw * ((tick - tStart2).toFloat() / winMs)
                    drawLine(Color(0xFFE8E8E8), Offset(x, padT), Offset(x, padT + gh), strokeWidth = 1f)
                    drawIntoCanvas { c ->
                        val label = fmtTime(tick)
                        val tw = tp.measureText(label)
                        val tx = (x - tw / 2f).coerceIn(padL, w - padR - tw)
                        c.nativeCanvas.drawText(label, tx, h - 6f, tp)
                    }
                    tick += step
                    n++
                }
            }

            // 选中标记
            selIdx?.let { i ->
                val p = points.getOrNull(i) ?: points.last()
                val x = padL + gw * ((p.t - (points.last().t - winMs)).toFloat() / winMs)
                val y = padT + gh * (1f - (p.v - vmin) / span)
                drawLine(color.copy(alpha = 0.5f), Offset(x, padT), Offset(x, padT + gh),
                    strokeWidth = 1.5f)
                drawCircle(color, 6f, Offset(x, y))
                drawIntoCanvas { c ->
                    val tp = android.graphics.Paint().also {
                        it.color = 0xFF333333.toInt(); it.textSize = 22f; it.isAntiAlias = true
                    }
                    val label = String.format("%.1f%s", p.v, unit)
                    val tw = tp.measureText(label)
                    val tx = (x + 8f).coerceAtMost(w - padR - tw)
                    c.nativeCanvas.drawText(label, tx, (y - 10f).coerceAtLeast(padT + 20f), tp)
                }
            }
        }

    }
}
