"""
移远云（Quectel Cloud / 公有云）MQTT 接入 —— 已实测可连（CONNACK rc=0）

认证算法来自官方 SDK 源码 qthsdk/cloud/common/qth_secure.c：

    clientId = "qd" + ProductKey + DeviceKey
    username = (空)
    random   = 16 位随机字符 [0-9a-zA-Z]
    sign     = BASE64( SHA256( f"{DeviceSecret};{ProductSecret};{random}" ) )   # 静态认证(有 DS)
               （无 DS 时走 AES-CBC 的 AuthSign，见原 C 代码 Qth_secureGenAuthSign）
    password = f"{action};0002;{random};{sign}"      # action: 0=认证 1=连接 2=重置

Topic：
    上行  q/2/d/<clientId>/sys
    下行  q/1/d/<clientId>/+
报文：TTLV（二进制），格式见 quos_ttlv.c
"""
import base64
import hashlib
import json
import os
import random
import string
import struct
import threading
import time

import socket

ACTION_AUTH, ACTION_CONN, ACTION_RESET = 0, 1, 2

# ---- TTLV 类型 ----
T_BOOL_FALSE, T_BOOL_TRUE, T_ENUM_NUM, T_TEXT, T_STRUCT, T_RAW = 0, 1, 2, 3, 4, 5


def gen_password(pk: str, ps: str, dk: str, ds: str, action: int = ACTION_CONN) -> str:
    """按官方算法生成 MQTT password"""
    rnd = ''.join(random.choices(string.ascii_letters + string.digits, k=16))
    if not ds:
        raise NotImplementedError("动态认证(AES-AuthSign)暂未实现，请使用静态认证的 DeviceSecret")
    body = f"{ds};{ps};{rnd}"
    sign = base64.b64encode(hashlib.sha256(body.encode()).digest()).decode()
    return f"{action};0002;{rnd};{sign}"


# ---- TTLV 编码（对应 Quos_ttlvFormat）----
def _uint_bytes(v: int) -> bytes:
    if v == 0:
        return b"\x00"
    out = []
    while v > 0:
        out.append(v & 0xFF)
        v >>= 8
    return bytes(reversed(out))


def ttlv_float(pid: int, value: float) -> bytes:
    """float 节点：id<<3 + type(2) + [符号|小数位数|长度-1] + 大端整数"""
    neg = 1 if value < 0 else 0
    v = abs(value)
    amp = 0
    while amp < 6 and round(v, amp) != v:
        amp += 1
    scaled = int(round(v * (10 ** amp)))
    data = _uint_bytes(scaled)
    if len(data) > 8:
        raise ValueError("数值过大")
    head = (pid << 3)
    b0 = (head >> 8) & 0xFF
    b1 = (head & 0xFF) | T_ENUM_NUM
    b2 = (neg << 7) | ((amp & 0x0F) << 3) | ((len(data) - 1) & 0x07)
    return bytes([b0, b1, b2]) + data


def ttlv_text(pid: int, text: str) -> bytes:
    raw = text.encode()
    head = (pid << 3)
    return bytes([(head >> 8) & 0xFF, (head & 0xFF) | T_TEXT]) + struct.pack("!H", len(raw)) + raw




# ---- 链路层封装（qth_dataProtocal.c: Qth_cmdFormatPkg / unformPkg）----
DP_HEADER = 0xAA
DP_ESC = 0x55
CMD_TSL_EVENT = 0x0014


def pack_packet(pkg_id: int, cmd: int, data: bytes) -> bytes:
    """AA AA | LEN(2,大端,=总长-4) | CRC8 | pkgId(2) | cmd(2) | data
    CRC8 = sum(pkgId+cmd+data) & 0xFF；0xAA 需转义为 AA 55"""
    body = struct.pack("!HH", pkg_id & 0xFFFF, cmd & 0xFFFF) + data
    crc = sum(body) & 0xFF
    logical = bytes([DP_HEADER, DP_HEADER]) + struct.pack("!H", len(body) + 1) + bytes([crc]) + body
    out = bytearray(logical[:2])
    for b in logical[2:]:
        out.append(b)
        if b == DP_HEADER:
            out.append(DP_ESC)
    return bytes(out)


class MiniMqtt:
    """最小 MQTT 3.1.1 客户端：只为移远云这种"有 password、无 username"的 CONNECT 服务"""

    def __init__(self, host, port, client_id, password, keepalive=60):
        self.host, self.port = host, port
        self.client_id, self.password = client_id, password
        self.keepalive = keepalive
        self.sock = None
        self._buf = b""

    # ---------- 编码 ----------
    @staticmethod
    def _len(n):
        out = bytearray()
        while True:
            b = n % 128
            n //= 128
            out.append(b | (0x80 if n else 0))
            if not n:
                return bytes(out)

    @staticmethod
    def _str(s):
        b = s.encode()
        return struct.pack("!H", len(b)) + b

    def _packet(self, header, body):
        return bytes([header]) + self._len(len(body)) + body

    # ---------- 动作 ----------
    def connect(self):
        self.sock = socket.create_connection((self.host, self.port), timeout=10)
        flags = 0x02 | 0x40          # clean session + password(no username)
        var = self._str("MQTT") + bytes([4, flags]) + struct.pack("!H", self.keepalive)
        payload = self._str(self.client_id) + self._str(self.password)
        self.sock.sendall(self._packet(0x10, var + payload))
        head = self.sock.recv(4)
        if len(head) >= 4 and head[0] == 0x20:
            return head[3]
        return -1

    def publish(self, topic, payload, qos=0):
        body = self._str(topic) + payload
        self.sock.sendall(self._packet(0x30 | (qos << 1), body))
        return True

    def ping(self):
        self.sock.sendall(b"\xc0\x00")

    def close(self):
        try:
            self.sock and self.sock.close()
        except Exception:
            pass


class CloudClient:
    def __init__(self):
        self.host = os.environ.get("MQTT_HOST", "iot-south.quectelcn.com")
        self.port = int(os.environ.get("MQTT_PORT", "1883"))
        self.pk = os.environ["PK"]
        self.dk = os.environ["DK"]
        self.ps = os.environ.get("PS", "")
        self.ds = os.environ.get("DS", "")
        self.qos = int(os.environ.get("QOS", "0"))
        # 物模型「功能ID」映射，如 {"cpu":1,"mem":2}
        self.ids = json.loads(os.environ.get("PROP_IDS", '{"cpu": 1, "mem": 2}'))

        self.client_id = f"qd{self.pk}{self.dk}"
        self.pub_topic = f"q/2/d/{self.client_id}/sys"

        self._connected = False
        self._lock = threading.Lock()
        self._want = False
        self._stop_evt = threading.Event()

        self.c = None

    def _on_connect(self, client, userdata, flags, rc, properties=None, *a):
        if rc == 0:
            self._connected = True
            print(f"[mqtt] connected  clientId={self.client_id}")
            client.subscribe(f"q/1/d/{self.client_id}/+")
        else:
            self._connected = False
            print(f"[mqtt] refused rc={rc}")

    def _on_disconnect(self, client, userdata, flags=None, rc=None, properties=None, *a):
        self._connected = False
        print(f"[mqtt] disconnected rc={rc}")

    def _on_message(self, client, userdata, msg, *a):
        try:
            print(f"[mqtt] downlink {msg.topic}: {len(msg.payload)}B")
        except Exception:
            pass

    def start(self):
        """连接云端并等待就绪；返回是否连上。

        连接循环由 _want 控制：stop() 置位后线程退出，可再次 start()。
        """
        self._want = True
        self._stop_evt = threading.Event()

        def loop():
            while self._want:
                try:
                    pw = gen_password(self.pk, self.ps, self.dk, self.ds, ACTION_CONN)
                    c = MiniMqtt(self.host, self.port, self.client_id, pw)
                    rc = c.connect()
                    if rc == 0:
                        self.c = c
                        self._connected = True
                        print(f"[mqtt] connected  clientId={self.client_id}")
                        # 心跳期间也要能被打断，否则 stop() 最多要等 30s
                        while self._want:
                            if self._stop_evt.wait(30):
                                break
                            c.ping()
                        c.close()
                        self._connected = False
                        print("[mqtt] closed by request")
                        return
                    else:
                        print(f"[mqtt] refused rc={rc}; retry 5s")
                        c.close()
                        self._connected = False
                        self._stop_evt.wait(5)
                except Exception as e:
                    print(f"[mqtt] error: {e}; retry 5s")
                    self._connected = False
                    self._stop_evt.wait(5)

        threading.Thread(target=loop, daemon=True).start()
        for _ in range(60):
            if self._connected:
                return True
            time.sleep(0.1)
        return False

    def publish_properties(self, props: dict) -> bool:
        """props: {属性名: 数值}，按 PROP_IDS 映射成功能ID 后编码成 TTLV"""
        if not self._connected:
            return False
        data = b""
        for name, val in props.items():
            pid = self.ids.get(name)
            if pid is None:
                continue
            data += ttlv_float(pid, float(val))
        if not data:
            return False
        self._pkg_id = (getattr(self, "_pkg_id", 0) + 1) & 0xFFFF
        if self._pkg_id in (0, 0xFFFF):
            self._pkg_id = 1
        pkt = pack_packet(self._pkg_id, CMD_TSL_EVENT, data)
        try:
            return self.c.publish(self.pub_topic, pkt, qos=self.qos)
        except Exception as e:
            print("[mqtt] publish error:", e)
            self._connected = False
            return False

    def stop(self):
        """主动断开；可再次 start()。"""
        self._want = False
        if getattr(self, "_stop_evt", None):
            self._stop_evt.set()
        try:
            self.c and self.c.close()
        except Exception:
            pass
        self._connected = False
