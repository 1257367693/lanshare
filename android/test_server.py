# -*- coding: utf-8 -*-
"""内置 Java 服务端（安卓内置主机）端到端测试。"""
import hashlib
import json
import os
import re
import socket
import sys
import threading
import time
import urllib.request

BASE = sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8081"
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import qr as qrpy  # 仅用于校验二维码矩阵

ok_all = True


def check(name, cond, extra=""):
    global ok_all
    ok_all = ok_all and cond
    print(("  ✓ " if cond else "  ✗ ") + name + (("  " + str(extra)) if extra else ""))


def req(method, path, data=None, headers=None, timeout=120):
    r = urllib.request.Request(BASE + path, data=data, method=method, headers=headers or {})
    try:
        with urllib.request.urlopen(r, timeout=timeout) as x:
            return x.status, x.read(), dict(x.headers)
    except urllib.error.HTTPError as e:
        return e.code, e.read(), dict(e.headers)


print("== 静态页面 ==")
st, body, _ = req("GET", "/")
html = body.decode("utf-8", "replace")
check("GET / 200", st == 200)
check("页面含文件选择入口", 'id="filePicker"' in html)
st, css, _ = req("GET", "/style.css")
check("style.css 200", st == 200 and len(css) > 1000)
st, js, _ = req("GET", "/app.js")
check("app.js 200", st == 200 and b"enqueueFiles" in js)
st, _, _ = req("GET", "/../server.py")
check("路径穿越被拒", st in (400, 404))

print("== API ==")
st, body, _ = req("GET", "/api/info")
info = json.loads(body)
check("/api/info", st == 200 and "port" in info and isinstance(info.get("urls"), list), info.get("primary"))
st, body, _ = req("GET", "/api/files")
check("/api/files 初始为空", st == 200 and json.loads(body)["files"] == [])

print("== 二维码 ==")
target = info.get("primary") or "http://127.0.0.1:8081"
st, svg, hd = req("GET", "/api/qr?u=" + urllib.parse.quote(target, safe=""))
svg = svg.decode()
check("/api/qr 200", st == 200 and hd.get("Content-Type", "").startswith("image/svg+xml"))
mod, border = 6, 3
dim = int(re.search(r'width="(\d+)"', svg).group(1))
n = dim // mod - border * 2
grid = [[0] * n for _ in range(n)]
for m in re.finditer(r"M(\d+) (\d+)h(\d+)v(\d+)h-(\d+)z", svg):
    x, y, hh, v, _ = map(int, m.groups())
    r0, c0 = y // mod - border, x // mod - border
    for dc in range(hh // mod):
        grid[r0][c0 + dc] = 1
ref = qrpy.encode(target)
check("二维码矩阵与参考实现一致", grid == ref, "v%d size=%d" % ((n - 17) // 4, n))
st, _, _ = req("GET", "/api/qr?u=javascript:alert(1)")
check("非法地址被拒", st == 400)

print("== 上传（6 路并行分片）==")
size = 96 * 1024 * 1024 + 777
payload = os.urandom(size)
st, body, _ = req("POST", "/api/upload/init",
                  json.dumps({"name": "安卓互传 测试.bin", "size": size, "uploader": "TEST-HOST"}).encode(),
                  {"Content-Type": "application/json"})
j = json.loads(body)
fid, ch, total = j["id"], j["chunkSize"], j["total"]
check("upload/init", st == 200 and total > 0, "分片 %.1f MB × %d" % (ch / 2**20, total))

# SSE 先连上，验证完成时会推送 added 事件
sse_events = []
sse_ready = threading.Event()
sse_stop = threading.Event()


def sse_reader():
    s = socket.create_connection((urllib.parse.urlparse(BASE).hostname, urllib.parse.urlparse(BASE).port), 5)
    s.sendall(b"GET /api/events?device=TEST-CLIENT HTTP/1.1\r\nHost: x\r\nAccept: text/event-stream\r\n\r\n")
    s.settimeout(20)
    buf = b""
    sse_ready.set()
    try:
        while not sse_stop.is_set():
            chunk = s.recv(4096)
            if not chunk:
                break
            buf += chunk
            while b"\n\n" in buf:
                line, buf = buf.split(b"\n\n", 1)
                for ln in line.split(b"\n"):
                    if ln.startswith(b"data: "):
                        sse_events.append(json.loads(ln[6:].decode()))
    except Exception:
        pass
    s.close()


t = threading.Thread(target=sse_reader, daemon=True)
t.start()
sse_ready.wait(3)

errors = []


def put_chunk(i):
    off = i * ch
    data = payload[off:off + ch]
    st, b, _ = req("PUT", "/api/upload/%s/%d" % (fid, i), data, {"Content-Type": "application/octet-stream"})
    if st != 200:
        errors.append((i, st, b[:100]))


t0 = time.time()
pool = []
for i in range(total):
    th = threading.Thread(target=put_chunk, args=(i,))
    th.start()
    pool.append(th)
    if len(pool) >= 6:
        pool.pop(0).join()
for th in pool:
    th.join()
el = time.time() - t0
check("分片全部写入", not errors, errors[:2])
check("上传吞吐", True, "%.1f MB/s" % (size / 2**20 / el))

st, body, _ = req("POST", "/api/upload/%s/complete" % fid, b"{}", {"Content-Type": "application/json"})
j = json.loads(body)
check("upload/complete", st == 200 and j["ok"], j.get("file", {}).get("name"))
new_id = j["file"]["id"]

print("== 下载校验 ==")
st, data, hd = req("GET", "/dl/" + new_id)
check("整文件下载", st == 200 and len(data) == size)
check("md5 一致", hashlib.md5(data).hexdigest() == hashlib.md5(payload).hexdigest())
check("Content-Disposition 带文件名", "filename*=UTF-8''" in hd.get("Content-Disposition", ""),
      hd.get("Content-Disposition"))

st, part, hd = req("GET", "/dl/" + new_id, headers={"Range": "bytes=1048576-5242879"})
check("Range 206", st == 206 and len(part) == 4194304)
check("Range 内容正确", hashlib.md5(part).hexdigest() == hashlib.md5(payload[1048576:5242880]).hexdigest())
check("Content-Range", hd.get("Content-Range") == "bytes 1048576-5242879/%d" % size, hd.get("Content-Range"))

st, tail, _ = req("GET", "/dl/" + new_id, headers={"Range": "bytes=-1024"})
check("尾部 Range", st == 206 and tail == payload[-1024:])
st, _, _ = req("GET", "/dl/" + new_id, headers={"Range": "bytes=999999999999-"})
check("越界 Range 416", st == 416)
st, _, _ = req("GET", "/dl/deadbeef1234")
check("不存在文件 404", st == 404)

print("== 列表 / SSE ==")
st, body, _ = req("GET", "/api/files")
lst = json.loads(body)["files"]
check("列表含新文件", any(f["id"] == new_id for f in lst), [f["name"] for f in lst])
before = len(sse_events)
# 再上传一个小文件触发 added 事件
small = b"hello lanshare"
st, body, _ = req("POST", "/api/upload/init",
                  json.dumps({"name": "小文件.txt", "size": len(small), "uploader": "TEST-CLIENT"}).encode(),
                  {"Content-Type": "application/json"})
j2 = json.loads(body)
req("PUT", "/api/upload/%s/0" % j2["id"], small, {"Content-Type": "application/octet-stream"})
st, body, _ = req("POST", "/api/upload/%s/complete" % j2["id"], b"{}", {"Content-Type": "application/json"})
check("小文件完成", st == 200, body[:80])
time.sleep(1.5)
new_events = [e.get("type") for e in sse_events[before:]]
all_types = [e.get("type") for e in sse_events]
check("SSE 推送 added", "added" in new_events, new_events)
check("SSE 推送 presence", "presence" in all_types, all_types)
sse_stop.set()

print("== 删除 ==")
st, body, _ = req("DELETE", "/api/files/" + new_id)
check("删除成功", st == 200 and json.loads(body)["ok"])
st, _, _ = req("DELETE", "/api/files/" + new_id)
check("重复删除 404", st == 404)
req("DELETE", "/api/files/" + j2["id"])

print("== UDP 自动发现 ==")
host = urllib.parse.urlparse(BASE).hostname
port = urllib.parse.urlparse(BASE).port or 80
s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
s.settimeout(3)
s.sendto(b"LANSHARE-DISCOVER/1", (host, port))
try:
    data, addr = s.recvfrom(4096)
    d = json.loads(data)
    check("UDP 回复", d.get("app") == "lanshare" and d.get("port") == port, d.get("url"))
except socket.timeout:
    check("UDP 回复", False, "超时")

print()
print("全部通过" if ok_all else "存在失败项")
sys.exit(0 if ok_all else 1)
