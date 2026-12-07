#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""TCL 电视「多屏互动」推送安装（TCL 固件拒绝一切 adb install 时的唯一自助通道）。

用法:
    python tools/tcast-push.py <电视IP> <APK的URL> <包名> <显示名> <versionCode> [超时秒数]

前置：
    1. 电视上 com.tcl.MultiScreenInteraction_TV 在跑（6553 端口监听）；
    2. URL 必须是电视能访问的 **局域网** 地址，例如
       http://192.168.31.196:8765/minitv.apk
       在 APK 目录里 `python -m http.server 8765 --bind 0.0.0.0` 即可。
       不要用 adb reverse 造出来的 http://127.0.0.1:8765/ —— 电视的下载器
       会报 `network: null`，进度条走到 2% 就失败。
    3. 电视会弹「多屏互动：正在发起应用推送…」确认框（焦点默认在「拒绝」，
       遥控器按右再 OK）。

退出码 0 表示电视回报 stage=5（装好了）；stage=4 是被 TCL 的安装校验拒绝，
stage=2 是下载或安装失败。
"""
import hashlib
import socket
import struct
import sys
import time

PORT = 6553


def send(sock, text):
    data = text.encode()
    sock.sendall(struct.pack(">i", len(data)) + data)


def messages(buf):
    out = []
    while len(buf) >= 4:
        n = struct.unpack(">i", buf[:4])[0]
        if n < 0:
            raise ValueError("negative length %d" % n)
        if len(buf) < 4 + n:
            break
        out.append(buf[4:4 + n].decode("utf-8", "replace"))
        buf = buf[4 + n:]
    return out, buf


def main():
    if len(sys.argv) < 6:
        print(__doc__, file=sys.stderr)
        return 2
    tv, url, package, label, version = sys.argv[1:6]
    timeout = float(sys.argv[6]) if len(sys.argv) > 6 else 240

    with socket.create_connection((tv, PORT), timeout=5) as sock:
        sock.settimeout(1)
        send(sock, "159>>1>>0")
        path_md5 = hashlib.md5(url.encode()).hexdigest()
        send(sock, ">>".join(["223", "INSTALL", package, label, url, "2", version,
                              "20", "", "", "", path_md5]))

        buf = b""
        last_beat = time.monotonic()
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                chunk = sock.recv(65536)
                if not chunk:
                    print("TV closed the connection.", file=sys.stderr)
                    return 1
                buf += chunk
            except socket.timeout:
                pass
            found, buf = messages(buf)
            for msg in found:
                parts = msg.split(">>")
                if len(parts) < 5 or parts[0] != "223" or parts[2] != package:
                    continue
                if parts[1] == "INSTALL":
                    state = parts[4]
                    print("INSTALL state=%s" % state, flush=True)
                    if state == "denied":
                        print("Refused on the TV.", file=sys.stderr)
                        return 1
                elif parts[1] == "PROGRESS":
                    stage = parts[4]
                    pct = parts[5] if len(parts) > 5 else "?"
                    print("PROGRESS stage=%s pct=%s" % (stage, pct), flush=True)
                    if stage == "5":
                        print("RESULT=INSTALLED", flush=True)
                        return 0
                    if stage == "2":
                        print("RESULT=FAILED (download or install error)", file=sys.stderr)
                        return 1
                    if stage == "4":
                        print("RESULT=REFUSED_BY_VERIFIER", file=sys.stderr)
                        return 1
            if time.monotonic() - last_beat > 5:
                send(sock, "150>>")
                last_beat = time.monotonic()
    print("RESULT=TIMEOUT", file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
