#!/usr/bin/env python3
"""
telemetry_api.py — LoRaWAN 遥测数据采集 + HTTP 查询接口

职责：
  1. 订阅 ChirpStack 的 MQTT 应用事件（application/+/device/+/event/up）
  2. 解析解码后的字段（温度/湿度）和射频信息（rssi/snr），写入 PostgreSQL
  3. 提供 REST 接口给 App / 网页读取时间序列

接口：
  GET /api/devices
  GET /api/latest?devEui=<eui>
  GET /api/series?devEui=<eui>&metric=temperature|humidity|rssi|snr&from=ISO&to=ISO&step=秒

依赖：python3-paho-mqtt python3-psycopg2
"""
import base64
import json
import os
import struct
import sys
import threading
import time
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

import paho.mqtt.client as mqtt
import psycopg2
import psycopg2.pool

MQTT_HOST = os.environ.get("MQTT_HOST", "127.0.0.1")
MQTT_PORT = int(os.environ.get("MQTT_PORT", "1883"))
MQTT_TOPIC = os.environ.get("MQTT_TOPIC", "application/+/device/+/event/up")

PG_DSN = os.environ.get("PG_DSN",
    "host=127.0.0.1 port=5432 dbname=telemetry user=chirpstack password=chirpstack")
HTTP_ADDR = os.environ.get("HTTP_ADDR", "0.0.0.0")
HTTP_PORT = int(os.environ.get("HTTP_PORT", "8000"))

ALLOWED_METRICS = {"temperature", "humidity", "rssi", "snr"}

pool = psycopg2.pool.SimpleConnectionPool(1, 8, PG_DSN)


# ---------------- 数据落库 ----------------
def decode_fallback(data_b64):
    """没有 payload codec 时，按本项目约定解：int16 温度x10 + uint16 湿度x10（大端）"""
    try:
        raw = base64.b64decode(data_b64)
        if len(raw) < 4:
            return None, None
        if raw[0] == 0x80 and raw[1] == 0x00 and raw[2] == 0x80 and raw[3] == 0x00:
            return None, None          # 传感器读取失败的特殊值
        t = struct.unpack(">h", raw[0:2])[0] / 10.0
        h = struct.unpack(">H", raw[2:4])[0] / 10.0
        return t, h
    except Exception:
        return None, None


def store(evt):
    dev = evt.get("deviceInfo", {}).get("devEui")
    if not dev:
        return
    obj = evt.get("object") or {}
    temp = obj.get("temperature")
    hum = obj.get("humidity")
    if temp is None or hum is None:
        t2, h2 = decode_fallback(evt.get("data", ""))
        temp = temp if temp is not None else t2
        hum = hum if hum is not None else h2

    rx = (evt.get("rxInfo") or [{}])[0]
    rssi = rx.get("rssi")
    snr = rx.get("snr")

    ts = evt.get("time")
    conn = pool.getconn()
    try:
        with conn, conn.cursor() as cur:
            cur.execute(
                """INSERT INTO telemetry (dev_eui, ts, f_cnt, temperature, humidity, rssi, snr)
                   VALUES (%s, COALESCE(%s::timestamptz, now()), %s, %s, %s, %s, %s)""",
                (dev, ts, evt.get("fCnt"), temp, hum, rssi, snr))
    except Exception as e:
        print("DB insert failed:", e, file=sys.stderr)
    finally:
        pool.putconn(conn)


# ---------------- MQTT ----------------
def on_connect(client, userdata, flags, rc, properties=None):
    print(f"[mqtt] connected rc={rc}, subscribe {MQTT_TOPIC}")
    client.subscribe(MQTT_TOPIC)


def on_message(client, userdata, msg):
    try:
        evt = json.loads(msg.payload.decode("utf-8", "ignore"))
    except Exception:
        return
    if evt.get("deviceInfo"):
        store(evt)
        print(f"[mqtt] stored {evt['deviceInfo'].get('devEui')} "
              f"t={evt.get('object', {}).get('temperature')}")


def mqtt_thread():
    while True:
        try:
            c = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id="telemetry-api")
            c.on_connect = on_connect
            c.on_message = on_message
            c.connect(MQTT_HOST, MQTT_PORT, 30)
            c.loop_forever()
        except Exception as e:
            print("[mqtt] error:", e, file=sys.stderr)
            time.sleep(5)


# ---------------- HTTP ----------------
class Handler(BaseHTTPRequestHandler):
    server_version = "telemetry-api/1.0"

    def _send(self, code, payload):
        body = json.dumps(payload, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, fmt, *args):
        pass

    def do_GET(self):
        u = urlparse(self.path)
        q = {k: v[0] for k, v in parse_qs(u.query).items()}

        if u.path in ("/", "/healthz"):
            return self._send(200, {"ok": True, "time": datetime.now(timezone.utc).isoformat()})

        if u.path == "/api/devices":
            conn = pool.getconn()
            try:
                with conn.cursor() as cur:
                    cur.execute("""SELECT dev_eui, count(*), max(ts)
                                   FROM telemetry GROUP BY dev_eui ORDER BY dev_eui""")
                    rows = cur.fetchall()
            finally:
                pool.putconn(conn)
            return self._send(200, {"devices": [
                {"devEui": r[0], "count": r[1], "lastSeen": r[2].isoformat()} for r in rows]})

        if u.path == "/api/latest":
            dev = q.get("devEui")
            if not dev:
                return self._send(400, {"error": "devEui required"})
            conn = pool.getconn()
            try:
                with conn.cursor() as cur:
                    cur.execute("""SELECT ts, temperature, humidity, rssi, snr, f_cnt
                                   FROM telemetry WHERE dev_eui=%s ORDER BY ts DESC LIMIT 1""", (dev,))
                    r = cur.fetchone()
            finally:
                pool.putconn(conn)
            if not r:
                return self._send(404, {"error": "no data"})
            # age 让调用方无需自行解析时间即可判断数据是否新鲜。
            # max_age 给定时，超过该秒数直接 409，避免消费方把旧值当新数据。
            age = (datetime.now(timezone.utc) - r[0]).total_seconds()
            max_age = q.get("max_age")
            if max_age:
                try:
                    if age > float(max_age):
                        return self._send(409, {"error": "data too old",
                                                "devEui": dev,
                                                "time": r[0].isoformat(),
                                                "age": round(age)})
                except ValueError:
                    return self._send(400, {"error": "max_age must be a number"})
            return self._send(200, {"devEui": dev, "time": r[0].isoformat(),
                                    "age": round(age),
                                    "temperature": r[1], "humidity": r[2],
                                    "rssi": r[3], "snr": r[4], "fCnt": r[5]})

        if u.path == "/api/series":
            dev = q.get("devEui")
            metric = q.get("metric", "temperature")
            if not dev:
                return self._send(400, {"error": "devEui required"})
            if metric not in ALLOWED_METRICS:
                return self._send(400, {"error": f"metric must be one of {sorted(ALLOWED_METRICS)}"})
            step = max(1, int(q.get("step", "60")))
            frm = q.get("from") or "1970-01-01T00:00:00Z"
            to = q.get("to") or "2100-01-01T00:00:00Z"
            sql = f"""
                SELECT to_timestamp(floor(extract(epoch from ts) / %(step)s) * %(step)s) AS bucket,
                       avg({metric}) AS v, min({metric}) AS vmin, max({metric}) AS vmax, count(*)
                FROM telemetry
                WHERE dev_eui = %(dev)s AND ts >= %(frm)s::timestamptz AND ts <= %(to)s::timestamptz
                  AND {metric} IS NOT NULL
                GROUP BY bucket ORDER BY bucket
            """
            conn = pool.getconn()
            try:
                with conn.cursor() as cur:
                    cur.execute(sql, {"step": step, "dev": dev, "frm": frm, "to": to})
                    rows = cur.fetchall()
            finally:
                pool.putconn(conn)
            return self._send(200, {
                "devEui": dev, "metric": metric, "step": step, "unit":
                    {"temperature": "°C", "humidity": "%", "rssi": "dBm", "snr": "dB"}[metric],
                "points": [{"t": r[0].isoformat(), "v": None if r[1] is None else round(float(r[1]), 2),
                            "min": None if r[2] is None else round(float(r[2]), 2),
                            "max": None if r[3] is None else round(float(r[3]), 2),
                            "n": r[4]} for r in rows]})

        self._send(404, {"error": "not found"})


def main():
    threading.Thread(target=mqtt_thread, daemon=True).start()
    print(f"[http] listening on {HTTP_ADDR}:{HTTP_PORT}")
    ThreadingHTTPServer((HTTP_ADDR, HTTP_PORT), Handler).serve_forever()


if __name__ == "__main__":
    main()
