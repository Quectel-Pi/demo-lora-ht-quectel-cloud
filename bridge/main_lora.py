#!/usr/bin/env python3
"""LoRa 温湿度 -> 移远云 桥接服务

链路：telemetry-api(本机 8000) -> 本程序 -> 移远云 MQTT 物模型
与 quectel-cloud-demo(CPU/内存) 同一套认证与报文格式，指标换成 temperature/humidity。

数据新鲜度：
  telemetry-api 的 /api/latest 返回的是库里"最后一条"记录，并不保证它还是新的。
  节点离线、网关掉线、HAT 被拔掉之后，这条记录会一直不变，若照常上报就会把
  同一个旧值反复写进云端，表现为"设备早已不在但曲线还在走"。
  因此这里必须按时间戳判断是否过期（MAX_AGE），过期就跳过本次上报。
"""
import json, os, signal, time, urllib.request
from datetime import datetime, timezone
from mqtt_client import CloudClient

INTERVAL = float(os.environ.get("INTERVAL", "60"))
SRC = os.environ.get("TELEMETRY_URL", "http://127.0.0.1:8000/api/latest")
DEVEUI = os.environ.get("DEV_EUI", "e663b0359711822a")
# 超过该秒数没有新数据就不上报。节点 60s 一包，留 2 个周期余量。
MAX_AGE = float(os.environ.get("MAX_AGE", "180"))


class DataStale(Exception):
    """数据超过 MAX_AGE，不应上报云端。"""


def _parse_ts(value):
    """解析 telemetry-api 返回的 ISO8601 时间；失败返回 None。"""
    if not value:
        return None
    try:
        s = str(value).replace("Z", "+00:00")
        ts = datetime.fromisoformat(s)
    except ValueError:
        return None
    if ts.tzinfo is None:
        ts = ts.replace(tzinfo=timezone.utc)
    return ts


def read_lora():
    """返回最新样本；若数据已过期则抛出异常，调用方不会上报。"""
    url = "%s?devEui=%s" % (SRC, DEVEUI)
    with urllib.request.urlopen(url, timeout=10) as r:
        d = json.loads(r.read().decode())

    ts = _parse_ts(d.get("time"))
    if ts is None:
        raise ValueError("missing/invalid timestamp: %r" % (d.get("time"),))
    age = (datetime.now(timezone.utc) - ts).total_seconds()
    if age > MAX_AGE:
        raise DataStale("data is %.0fs old (limit %.0fs, last=%s)"
                        % (age, MAX_AGE, ts.isoformat()))

    return {
        "temperature": round(float(d["temperature"]), 1),
        "humidity": round(float(d["humidity"]), 1),
        "rssi": d.get("rssi"),
        "fCnt": d.get("fCnt"),
        "ts": ts.isoformat(),
        "age": age,
    }


def main():
    client = CloudClient()
    stop = {"v": False}
    signal.signal(signal.SIGTERM, lambda *a: stop.update(v=True))
    signal.signal(signal.SIGINT, lambda *a: stop.update(v=True))

    print("[bridge] every %.0fs  src=%s devEui=%s max_age=%.0fs  mode=on-demand"
          % (INTERVAL, SRC, DEVEUI, MAX_AGE), flush=True)
    while not stop["v"]:
        started = time.time()
        try:
            # 先取数据：没有新鲜数据就完全不碰云端。
            # 这样 HAT 在哪台机器上，就只有那台会连上云端；
            # 两台机器用同一个 DeviceKey 也不会长期抢占同一个 clientId。
            s = read_lora()
            if client.start():
                ok = client.publish_properties({"temperature": s["temperature"],
                                                "humidity": s["humidity"]})
                # 发完即断，把连接让出来给另一台机器（如果 HAT 换过去了）
                client.stop()
            else:
                ok = False
                print("[%s] cloud connect failed" % time.strftime("%H:%M:%S"),
                      flush=True)
            print("[%s] temp=%5.1fC hum=%5.1f%% rssi=%s fCnt=%s age=%.0fs  %s" % (
                time.strftime("%H:%M:%S"), s["temperature"], s["humidity"],
                s["rssi"], s["fCnt"], s["age"], "OK" if ok else "FAIL"), flush=True)
        except DataStale as e:
            # 节点/网关没在出新数据：绝对不能把旧值再发一次。
            # 下次循环会重新检查，节点恢复后自动续上。
            print("[%s] SKIP (no fresh data): %s" % (time.strftime("%H:%M:%S"), e),
                  flush=True)
        except Exception as e:
            ts_ = time.strftime("%H:%M:%S")
            if getattr(e, "code", None) == 404:
                # /api/latest 在库里没有数据时返回 404，属正常等待状态
                print("[%s] waiting: no data on server yet (%s)" % (ts_, getattr(e, "url", "")), flush=True)
            else:
                print("[%s] error: %s" % (ts_, e), flush=True)
        time.sleep(max(1.0, INTERVAL - (time.time() - started)))

    client.stop()


if __name__ == "__main__":
    main()
