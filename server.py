#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
LAN Share —— 极简局域网文件互传服务（纯 Python 标准库，零依赖）

用法:
    python server.py                 # 默认 8080 端口，自动打开浏览器
    python server.py --port 9000     # 指定端口
    python server.py --dir D:/share  # 指定存储目录
    python server.py --no-browser    # 不自动打开浏览器

浏览器访问 http://<本机局域网IP>:<端口> ，手机连同一个 Wi-Fi 即可。
"""

import argparse
import ipaddress
import json
import mimetypes
import os
import queue
import re
import shutil
import socket
import subprocess
import sys
import threading
import time
import traceback
import uuid
import urllib.request
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, quote, unquote, urlparse

import qr

BASE_DIR = os.path.dirname(os.path.abspath(__file__))

# 打包成单文件 exe 后，资源解压在 _MEIPASS，数据目录放在 exe 同级
if getattr(sys, "frozen", False):
    RES_DIR = getattr(sys, "_MEIPASS", os.path.dirname(os.path.abspath(sys.executable)))
    DATA_HOME = os.path.dirname(os.path.abspath(sys.executable))
else:
    RES_DIR = BASE_DIR
    DATA_HOME = BASE_DIR

WEB_DIR = os.path.join(RES_DIR, "web")
DEFAULT_STORAGE = os.path.join(DATA_HOME, "storage")

MIN_CHUNK = 2 << 20          # 最小分片 2 MiB
MAX_CHUNK = 24 << 20         # 最大分片 24 MiB
CHUNKS_PER_FILE = 16         # 期望每个文件切成的片数（用于自适应分片大小）
BUF = 1 << 20                # 1 MiB 读写缓冲
MAX_CHUNK_BODY = MAX_CHUNK + (1 << 20)

VERBOSE = False
START_TS = time.time()

# --------------------------------------------------------------------------- #
#  工具函数
# --------------------------------------------------------------------------- #

_ILLEGAL = re.compile(r'[\\/:*?"<>|\x00-\x1f]')
_WIN_RESERVED = {
    "CON", "PRN", "AUX", "NUL",
    *(f"COM{i}" for i in range(1, 10)),
    *(f"LPT{i}" for i in range(1, 10)),
}


def safe_name(name: str, default: str = "未命名文件") -> str:
    """清洗文件名，保留中文，剔除路径分隔符与非法字符。"""
    name = (name or "").strip().replace("\r", "").replace("\n", "")
    name = name.replace("\\", "_").replace("/", "_")
    name = _ILLEGAL.sub("_", name)
    name = name.strip(" .")
    if not name:
        name = default
    stem, ext = os.path.splitext(name)
    if stem.upper() in _WIN_RESERVED:
        stem = "_" + stem
    # 控制总长度（Windows 限制 255 字节，中文占 3 字节）
    while len((stem + ext).encode("utf-8")) > 200 and len(stem) > 1:
        stem = stem[:-1]
    return stem + ext


def human_size(n: int) -> str:
    v, unit = float(n), "B"
    for u in ("KB", "MB", "GB", "TB"):
        if v < 1024:
            break
        v /= 1024.0
        unit = u
    return f"{v:.1f} {unit}" if unit != "B" else f"{int(v)} B"


def _usable_ip(ip: str) -> bool:
    try:
        a = ipaddress.IPv4Address(ip)
    except ValueError:
        return False
    if a.is_loopback or a.is_link_local or a.is_multicast or a.is_unspecified:
        return False
    # 198.18.0.0/15 等保留段（部分代理软件/虚拟网卡会占用）
    if a in ipaddress.IPv4Network("198.18.0.0/15"):
        return False
    if a in ipaddress.IPv4Network("240.0.0.0/4"):
        return False
    return True


def _ip_rank(ip: str):
    """内网常见网段优先，虚拟网卡靠后。"""
    if ip.startswith("192.168."):
        return 0
    if ip.startswith("10."):
        return 1
    if ip.startswith("172."):
        try:
            if 16 <= int(ip.split(".")[1]) <= 31:
                return 2
        except (ValueError, IndexError):
            pass
    return 3


def local_ips():
    """自动侦测本机所有可用于局域网访问的 IPv4 地址（按可用性排序）。"""
    found = []

    def add(ip):
        if ip and _usable_ip(ip) and ip not in found:
            found.append(ip)

    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            add(info[4][0])
    except OSError:
        pass

    # 通过 UDP 探测默认出口地址（不会真正发包），通常就是当前上网用的网卡
    primary = None
    for target in ("223.5.5.5", "8.8.8.8"):
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.settimeout(0.25)
            s.connect((target, 80))
            primary = s.getsockname()[0]
            s.close()
            break
        except OSError:
            pass

    if primary and _usable_ip(primary):
        found = [primary] + [ip for ip in found if ip != primary]

    found.sort(key=lambda ip: (0 if ip == primary else 1, _ip_rank(ip), ip))
    return found


def lan_urls(port: int):
    return [f"http://{ip}:{port}" for ip in local_ips()]


# --------------------------------------------------------------------------- #
#  网络状态：定期侦测本机地址，切换 Wi-Fi / DHCP 续租后自动更新
# --------------------------------------------------------------------------- #

NET = {"ips": [], "urls": []}
NET_LOCK = threading.Lock()
STOP = threading.Event()


def net_snapshot():
    with NET_LOCK:
        return list(NET["urls"])


def refresh_net(port: int, notify: bool = True):
    ips = local_ips()
    urls = [f"http://{ip}:{port}" for ip in ips]
    with NET_LOCK:
        changed = urls != NET["urls"]
        NET["ips"] = ips
        NET["urls"] = urls
    if changed and notify:
        broadcast({"type": "net", "urls": urls})
    return urls


def net_watcher(port: int):
    """每 3 秒复核一次网卡地址：换网、重新拨号、DHCP 续租都能及时反映。"""
    while not STOP.is_set():
        try:
            refresh_net(port)
        except Exception:
            pass
        STOP.wait(3)


# --------------------------------------------------------------------------- #
#  UDP 自动发现：安卓 APP 广播探测包即可拿到服务地址，无需扫码/输入
# --------------------------------------------------------------------------- #

DISCOVER_MAGIC = b"LANSHARE-DISCOVER"


def discovery_responder(port: int):
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        sock.bind(("", port))
    except OSError as e:
        print(f"  [提示] UDP 自动发现不可用（端口 {port}: {e}），扫码/手输地址仍可正常使用")
        return

    sock.settimeout(1.0)
    host = socket.gethostname()
    while not STOP.is_set():
        try:
            data, addr = sock.recvfrom(2048)
        except socket.timeout:
            continue
        except OSError:
            break
        if not data.startswith(DISCOVER_MAGIC):
            continue

        # 选择与请求方同网段的本机地址（而不是笼统给出全部网卡）
        local_ip = ""
        try:
            probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            probe.connect(addr)
            local_ip = probe.getsockname()[0]
            probe.close()
        except OSError:
            pass
        if not _usable_ip(local_ip):
            urls = net_snapshot()
            local_ip = urls[0].split("//")[1].split(":")[0] if urls else ""

        payload = json.dumps({
            "app": "lanshare",
            "name": host,
            "port": port,
            "ip": local_ip,
            "url": f"http://{local_ip}:{port}" if local_ip else "",
            "urls": net_snapshot(),
        }, ensure_ascii=False).encode("utf-8")
        try:
            sock.sendto(payload, addr)
        except OSError:
            pass


def open_browser(url: str):
    """优先用它自带的应用窗口模式打开，观感更接近独立 App。"""
    if sys.platform == "win32":
        candidates = [
            os.path.expandvars(r"%ProgramFiles(x86)%\Microsoft\Edge\Application\msedge.exe"),
            os.path.expandvars(r"%ProgramFiles%\Microsoft\Edge\Application\msedge.exe"),
            os.path.expandvars(r"%LOCALAPPDATA%\Google\Chrome\Application\chrome.exe"),
            os.path.expandvars(r"%ProgramFiles%\Google\Chrome\Application\chrome.exe"),
            os.path.expandvars(r"%ProgramFiles(x86)%\Google\Chrome\Application\chrome.exe"),
        ]
        for exe in candidates:
            if exe and os.path.isfile(exe):
                try:
                    subprocess.Popen(
                        [exe, f"--app={url}", "--window-size=1120,880"],
                        stdout=subprocess.DEVNULL,
                        stderr=subprocess.DEVNULL,
                    )
                    return
                except OSError:
                    continue
    try:
        webbrowser.open(url)
    except Exception:
        pass


# --------------------------------------------------------------------------- #
#  存储与索引
# --------------------------------------------------------------------------- #

class Store:
    def __init__(self, root: str):
        self.root = os.path.abspath(root)
        os.makedirs(self.root, exist_ok=True)
        self.index_path = os.path.join(self.root, "_index.json")
        self.lock = threading.RLock()
        self.files = {}          # id -> meta
        self.pending = {}        # id -> 上传中的分片会话
        self._load()
        self._sweep()

    # ---- 索引 ----
    def _load(self):
        try:
            with open(self.index_path, "r", encoding="utf-8") as f:
                self.files = json.load(f).get("files", {})
        except Exception:
            self.files = {}
        changed = False
        for fid in list(self.files):
            if not os.path.exists(self.path_of(self.files[fid])):
                self.files.pop(fid, None)
                changed = True
        if changed:
            self._persist()

    def _persist(self):
        with self.lock:
            tmp = self.index_path + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump({"files": self.files}, f, ensure_ascii=False)
            os.replace(tmp, self.index_path)

    def _sweep(self):
        """启动时清理无主的 .part 残片。

        分片会话只存在于内存，进程重启后所有 .part 都不可能再续传，
        一律删除，避免大文件放弃上传后留下整块空壳占满磁盘。
        """
        for fn in os.listdir(self.root):
            if fn.endswith(".part"):
                try:
                    os.remove(os.path.join(self.root, fn))
                except OSError:
                    pass

    def purge_stale(self, idle_sec=1800):
        """回收长时间没有分片写入的僵尸会话（用户关页面/换网络后留下的）。"""
        now = time.time()
        for fid, p in list(STORE.pending.items()):
            if now - p.get("atm", p["ctime"]) < idle_sec:
                continue
            STORE.pending.pop(fid, None)
            try:
                os.remove(p["part"])
            except OSError:
                pass

    # ---- 元数据 ----
    def path_of(self, entry) -> str:
        return os.path.join(self.root, entry["stored"])

    def public(self, fid: str, entry: dict) -> dict:
        return {
            "id": fid,
            "name": entry["name"],
            "size": entry["size"],
            "time": entry["time"],
            "uploader": entry.get("uploader", ""),
            "mime": entry.get("mime", "application/octet-stream"),
        }

    def listing(self):
        with self.lock:
            items = [self.public(fid, e) for fid, e in self.files.items()]
        items.sort(key=lambda x: x["time"], reverse=True)
        return items

    def unique_display_name(self, name: str) -> str:
        used = {e["name"] for e in self.files.values()}
        if name not in used:
            return name
        stem, ext = os.path.splitext(name)
        for i in range(1, 500):
            cand = f"{stem} ({i}){ext}"
            if cand not in used:
                return cand
        return f"{stem}-{uuid.uuid4().hex[:4]}{ext}"


STORE: Store = None  # type: ignore
QR_CACHE = {}

# --------------------------------------------------------------------------- #
#  SSE 客户端
# --------------------------------------------------------------------------- #

CLIENTS = []           # list[queue.Queue]
CLIENTS_LOCK = threading.Lock()


def broadcast(event: dict):
    data = json.dumps(event, ensure_ascii=False)
    with CLIENTS_LOCK:
        for q in list(CLIENTS):
            try:
                q.put_nowait(data)
            except queue.Full:
                pass


def presence_event():
    with CLIENTS_LOCK:
        names = []
        for q in CLIENTS:
            d = getattr(q, "device", "")
            if d and d not in names:
                names.append(d)
    return {"type": "presence", "devices": names}


# --------------------------------------------------------------------------- #
#  HTTP 处理
# --------------------------------------------------------------------------- #

class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "LANShare/1.0"

    # ---------- 基础 ----------
    def setup(self):
        super().setup()
        try:
            self.connection.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except OSError:
            pass

    def log_message(self, fmt, *args):
        if VERBOSE:
            sys.stderr.write(f"[{time.strftime('%H:%M:%S')}] {self.address_string()} {fmt % args}\n")

    def _json(self, obj, status=200):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _body_json(self):
        try:
            n = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            n = 0
        if n <= 0:
            return {}
        raw = self.rfile.read(n)
        try:
            return json.loads(raw.decode("utf-8"))
        except Exception:
            return {}

    def _drain(self, limit=0):
        """丢弃未读取的请求体，保证 keep-alive 连接可用。"""
        try:
            n = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            n = 0
        n = min(n, limit) if limit else n
        while n > 0:
            chunk = self.rfile.read(min(BUF, n))
            if not chunk:
                break
            n -= len(chunk)

    # ---------- 路由 ----------
    def do_GET(self):
        try:
            self._route_get()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            self.close_connection = True
        except Exception:
            traceback.print_exc()
            try:
                self._json({"error": "internal error"}, 500)
            except Exception:
                self.close_connection = True

    do_HEAD = do_GET

    def do_POST(self):
        try:
            self._route_post()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            self.close_connection = True
        except Exception:
            traceback.print_exc()
            try:
                self._json({"error": "internal error"}, 500)
            except Exception:
                self.close_connection = True

    def do_PUT(self):
        try:
            self._route_put()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            self.close_connection = True
        except Exception:
            traceback.print_exc()
            try:
                self._json({"error": "internal error"}, 500)
            except Exception:
                self.close_connection = True

    def do_DELETE(self):
        try:
            self._route_delete()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            self.close_connection = True
        except Exception:
            traceback.print_exc()

    # ---------- GET ----------
    def _route_get(self):
        u = urlparse(self.path)
        path = u.path
        if path == "/api/files":
            return self._json({"files": STORE.listing()})
        if path == "/api/info":
            port = self.server.server_address[1]
            urls = net_snapshot() or lan_urls(port)
            return self._json({
                "urls": urls,
                "primary": urls[0] if urls else f"http://127.0.0.1:{port}",
                "port": port,
                "uptime": int(time.time() - START_TS),
                "count": len(STORE.files),
            })
        if path == "/api/qr":
            return self._serve_qr(u.query)
        if path == "/api/events":
            return self._sse(u)
        if path.startswith("/dl/"):
            return self._serve_download(unquote(path[4:]), parse_qs(u.query))
        return self._serve_static(path)

    def _serve_qr(self, query):
        """把访问地址渲染成二维码 SVG，手机扫一下即可打开，无需输入地址。"""
        qs = parse_qs(query)
        target = (qs.get("u") or [""])[0].strip()
        if not re.match(r"^https?://[A-Za-z0-9\-._~:/%?#\[\]@!$&'()*+,;=]+$", target) or len(target) > 100:
            return self._json({"error": "地址参数不合法"}, 400)
        svg = QR_CACHE.get(target)
        if svg is None:
            try:
                svg = qr.to_svg(target, module=6, border=3)
            except ValueError as e:
                return self._json({"error": str(e)}, 400)
            if len(QR_CACHE) > 64:
                QR_CACHE.clear()
            QR_CACHE[target] = svg
        body = svg.encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "image/svg+xml; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "public, max-age=3600")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def _serve_static(self, path):
        if path in ("/", ""):
            path = "/index.html"
        rel = path.lstrip("/")
        if ".." in rel or "\\" in rel:
            return self._json({"error": "bad path"}, 400)
        full = os.path.join(WEB_DIR, rel)
        if not os.path.isfile(full):
            return self._json({"error": "not found"}, 404)
        ctype, _ = mimetypes.guess_type(full)
        ctype = ctype or "application/octet-stream"
        if ctype.startswith("text/") or ctype in ("application/javascript", "application/json"):
            ctype += "; charset=utf-8"
        with open(full, "rb") as f:
            data = f.read()
        self.send_response(200)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-cache")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(data)

    def _serve_download(self, fid, qs):
        with STORE.lock:
            entry = STORE.files.get(fid)
        if not entry:
            return self._json({"error": "文件不存在或已被删除"}, 404)
        path = STORE.path_of(entry)
        try:
            f = open(path, "rb")
        except OSError:
            return self._json({"error": "文件已丢失"}, 404)

        with f:
            size = os.fstat(f.fileno()).st_size
            start, end, partial = 0, size - 1, False
            rng = self.headers.get("Range")
            if rng:
                m = re.match(r"bytes=(\d*)-(\d*)$", rng.strip())
                if m and size > 0:
                    a, b = m.group(1), m.group(2)
                    if a == "" and b == "":
                        pass
                    elif a == "":
                        start = max(0, size - int(b))
                        if start >= size:
                            self.send_response(416)
                            self.send_header("Content-Range", f"bytes */{size}")
                            self.send_header("Content-Length", "0")
                            self.end_headers()
                            return
                    else:
                        start = int(a)
                        end = int(b) if b else size - 1
                        if start >= size:
                            self.send_response(416)
                            self.send_header("Content-Range", f"bytes */{size}")
                            self.send_header("Content-Length", "0")
                            self.end_headers()
                            return
                        end = min(end, size - 1)
                    partial = start != 0 or end != size - 1
                elif rng:
                    self.send_response(416)
                    self.send_header("Content-Range", f"bytes */{size}")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return

            length = 0 if size == 0 else end - start + 1
            self.send_response(206 if partial else 200)
            self.send_header("Content-Type", entry.get("mime") or "application/octet-stream")
            self.send_header("Content-Length", str(length))
            self.send_header("Accept-Ranges", "bytes")
            if partial:
                self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
            disp = "attachment" if qs.get("dl") else "inline"
            self.send_header(
                "Content-Disposition",
                f"{disp}; filename*=UTF-8''{quote(entry['name'])}",
            )
            self.send_header("Cache-Control", "private, max-age=0")
            self.end_headers()

            if self.command == "HEAD" or length == 0:
                return

            f.seek(start)
            remaining = length
            mv = memoryview(bytearray(BUF))
            while remaining > 0:
                n = f.readinto(mv[: min(BUF, remaining)])
                if not n:
                    break
                self.wfile.write(mv[:n])
                remaining -= n

    def _sse(self, u):
        qs = parse_qs(u.query)
        device = (qs.get("device") or [""])[0][:40]
        q = queue.Queue(maxsize=256)
        q.device = device  # type: ignore[attr-defined]
        with CLIENTS_LOCK:
            CLIENTS.append(q)

        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Cache-Control", "no-cache, no-transform")
        self.send_header("Connection", "keep-alive")
        self.send_header("X-Accel-Buffering", "no")
        self.end_headers()

        try:
            self.wfile.write(b"retry: 2000\n\n")
            self._sse_send(presence_event())
            last = time.time()
            while True:
                try:
                    data = q.get(timeout=5)
                    self.wfile.write(b"data: " + data.encode("utf-8") + b"\n\n")
                    self.wfile.flush()
                    last = time.time()
                except queue.Empty:
                    if time.time() - last > 15:
                        self.wfile.write(b": ping\n\n")
                        self.wfile.flush()
                        last = time.time()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
            pass
        finally:
            with CLIENTS_LOCK:
                if q in CLIENTS:
                    CLIENTS.remove(q)
            broadcast(presence_event())
            self.close_connection = True

    def _sse_send(self, event):
        self.wfile.write(b"data: " + json.dumps(event, ensure_ascii=False).encode("utf-8") + b"\n\n")
        self.wfile.flush()

    # ---------- POST ----------
    def _route_post(self):
        path = urlparse(self.path).path
        if path == "/api/upload/init":
            return self._upload_init()
        m = re.match(r"^/api/upload/([0-9a-f]+)/(complete|abort|touch)$", path)
        if m:
            fid, action = m.group(1), m.group(2)
            if action == "complete":
                return self._upload_complete(fid)
            if action == "touch":
                return self._upload_touch(fid)
            return self._upload_abort(fid)
        if path == "/api/clear":
            return self._clear_all()
        self._drain()
        self._json({"error": "not found"}, 404)

    def _upload_init(self):
        data = self._body_json()
        try:
            size = int(data.get("size") or 0)
        except (TypeError, ValueError):
            size = 0
        if size < 0:
            return self._json({"error": "size 非法"}, 400)
        name = safe_name(str(data.get("name") or "未命名文件"))
        uploader = safe_name(str(data.get("uploader") or "未知设备"))[:40]

        fid = uuid.uuid4().hex[:12]
        chunk = -(-size // CHUNKS_PER_FILE) if size else MIN_CHUNK
        chunk = max(MIN_CHUNK, min(MAX_CHUNK, chunk))
        total = -(-size // chunk) if size else 0

        # 磁盘余量校验：大文件不再按体积预分配，但要保证收得下，
        # 否则会出现「会话建好了、写盘全失败」的假进度。
        if size:
            try:
                free = shutil.disk_usage(STORE.root).free
            except OSError:
                free = 0
            if free and free < size + (256 << 20):
                return self._json({
                    "error": f"磁盘空间不足：需要 {human_size(size)}，可用 {human_size(free)}",
                }, 507)

        part = os.path.join(STORE.root, fid + ".part")
        # 只建空文件占位（不 truncate）。缺的分片由写入时按偏移补洞，
        # 这样中途放弃的上传最多浪费已收的字节，不会瞬间吃掉整个磁盘。
        with open(part, "wb"):
            pass

        STORE.pending[fid] = {
            "name": name,
            "size": size,
            "chunk": chunk,
            "total": total,
            "part": part,
            "uploader": uploader,
            "received": set(),
            "lock": threading.Lock(),
            "ctime": time.time(),
            "atm": time.time(),      # 最近一次活动时间，用于回收僵尸会话
        }
        self._json({"id": fid, "chunkSize": chunk, "total": total, "size": size})

    # ---------- PUT ----------
    def _route_put(self):
        m = re.match(r"^/api/upload/([0-9a-f]+)/(\d+)$", urlparse(self.path).path)
        if not m:
            self._drain()
            return self._json({"error": "not found"}, 404)
        self._upload_chunk(m.group(1), int(m.group(2)))

    def _upload_chunk(self, fid, idx):
        p = STORE.pending.get(fid)
        if not p:
            self._drain()
            return self._json({"error": "上传会话不存在或已过期"}, 404)

        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            length = -1
        if length < 0 or length > MAX_CHUNK_BODY:
            self.close_connection = True
            return self._json({"error": "分片大小非法"}, 400)
        if idx >= p["total"]:
            self._drain()
            return self._json({"error": "分片索引越界"}, 400)

        offset = idx * p["chunk"]
        expect = min(p["chunk"], p["size"] - offset)
        if length != expect:
            # 内容长度不符（可能是用户中途取消或客户端异常），直接断开连接
            self.close_connection = True
            return self._json({"error": f"分片长度不符: 期望 {expect} 收到 {length}"}, 400)

        f = open(p["part"], "r+b")
        try:
            f.seek(offset)
            remaining = length
            mv = memoryview(bytearray(BUF))
            while remaining > 0:
                n = self.rfile.readinto(mv[: min(BUF, remaining)])
                if not n:
                    raise ConnectionError("请求体不完整")
                f.write(mv[:n])
                remaining -= n
            f.flush()
            p["atm"] = time.time()
        finally:
            f.close()

        with p["lock"]:
            p["received"].add(idx)

        self._json({"ok": True, "index": idx, "received": len(p["received"]), "total": p["total"]})

    def _upload_complete(self, fid):
        self._drain()
        p = STORE.pending.get(fid)
        if not p:
            return self._json({"error": "上传会话不存在"}, 404)
        missing = [i for i in range(p["total"]) if i not in p["received"]]
        if missing:
            return self._json({"error": "分片未传完", "missing": missing[:50], "count": len(missing)}, 409)

        try:
            with open(p["part"], "r+b") as f:
                f.flush()
                os.fsync(f.fileno())
        except OSError:
            pass

        with STORE.lock:
            display = STORE.unique_display_name(p["name"])
            stored = f"{fid}__{display}"
            final = os.path.join(STORE.root, stored)
            try:
                os.replace(p["part"], final)
            except OSError:
                return self._json({"error": "写入磁盘失败"}, 500)
            entry = {
                "name": display,
                "stored": stored,
                "size": p["size"],
                "time": int(time.time()),
                "uploader": p["uploader"],
                "mime": mimetypes.guess_type(display)[0] or "application/octet-stream",
            }
            STORE.files[fid] = entry
            STORE._persist()
        STORE.pending.pop(fid, None)

        public = STORE.public(fid, entry)
        broadcast({"type": "added", "file": public})
        self._json({"ok": True, "file": public})

    def _upload_touch(self, fid):
        """续期：客户端暂停后每隔一分钟报到一次，避免被当成僵尸会话回收。"""
        self._drain()
        p = STORE.pending.get(fid)
        if not p:
            return self._json({"error": "上传会话不存在"}, 404)
        p["atm"] = time.time()
        self._json({"ok": True})

    def _upload_abort(self, fid):
        self._drain()
        p = STORE.pending.pop(fid, None)
        if p:
            try:
                os.remove(p["part"])
            except OSError:
                pass
        self._json({"ok": True})

    def _clear_all(self):
        self._drain()
        # 连未完成的上传一起清掉，否则大文件会话会留下整块空壳占满磁盘
        for fid, p in list(STORE.pending.items()):
            STORE.pending.pop(fid, None)
            try:
                os.remove(p["part"])
            except OSError:
                pass
        with STORE.lock:
            ids = list(STORE.files.keys())
        for fid in ids:
            self._delete_one(fid)
        self._json({"ok": True, "removed": len(ids)})

    # ---------- DELETE ----------
    def _route_delete(self):
        m = re.match(r"^/api/files/([0-9a-f]+)$", urlparse(self.path).path)
        if not m:
            return self._json({"error": "not found"}, 404)
        ok = self._delete_one(m.group(1))
        self._json({"ok": ok} if ok else {"error": "文件不存在"}, 200 if ok else 404)

    def _delete_one(self, fid):
        with STORE.lock:
            entry = STORE.files.pop(fid, None)
            if entry:
                STORE._persist()
        if not entry:
            return False
        try:
            os.remove(STORE.path_of(entry))
        except OSError:
            pass
        broadcast({"type": "deleted", "id": fid})
        return True


class Server(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True
    request_queue_size = 128


# --------------------------------------------------------------------------- #
#  启动
# --------------------------------------------------------------------------- #

def banner(port):
    ips = local_ips()
    line = "─" * 52
    print(line)
    print("  LAN Share · 局域网文件互传已启动")
    print(line)
    print(f"  本机访问   http://127.0.0.1:{port}")
    if ips:
        print(f"  局域网访问 http://{ips[0]}:{port}   ← 手机/其他电脑用这个")
        for ip in ips[1:]:
            print(f"             http://{ip}:{port}")
    else:
        print("  未检测到局域网地址，请确认已连接 Wi-Fi/网线")
    print(f"  存储目录   {STORE.root}")
    print(line)
    print("  手机与电脑连同一个 Wi-Fi：扫码即可打开，安卓 APP 可自动发现本机")
    print("  换上新的网络环境后地址会自动重新侦测，无需重启")
    print("  按 Ctrl+C 停止服务")
    print(line, flush=True)


def janitor():
    """后台回收：长时间没有分片写入的会话连同其 .part 一起删除。"""
    while not STOP.wait(60):
        try:
            if STORE is not None:
                STORE.purge_stale()
        except Exception:
            pass


def running_instance(lock_path: str):
    """探测同一数据目录下是否已有实例在跑，返回其端口。"""
    try:
        with open(lock_path, "r", encoding="utf-8") as f:
            port = int(json.load(f).get("port") or 0)
    except Exception:
        return None
    if not port:
        return None
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{port}/api/info", timeout=0.8) as r:
            if r.status == 200:
                return port
    except Exception:
        return None
    return None


def write_lock(lock_path: str, port: int):
    try:
        with open(lock_path, "w", encoding="utf-8") as f:
            json.dump({"port": port, "pid": os.getpid()}, f)
    except OSError:
        pass


def clear_lock(lock_path: str):
    try:
        os.remove(lock_path)
    except OSError:
        pass


def main():
    global STORE, VERBOSE
    ap = argparse.ArgumentParser(description="极简局域网文件互传服务")
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument("--port", type=int, default=8080)
    ap.add_argument("--dir", default=DEFAULT_STORAGE)
    ap.add_argument("--no-browser", action="store_true")
    ap.add_argument("-v", "--verbose", action="store_true")
    args = ap.parse_args()

    VERBOSE = args.verbose

    # 单实例保护：多个进程共享同一个数据目录时，各自的内存索引会互相覆盖，
    # 后启动的实例还会把正在上传的 .part 当成残片删掉。这里先探活。
    lock_path = os.path.join(os.path.abspath(args.dir), ".lanshare.lock")
    running = running_instance(lock_path)
    if running:
        url = f"http://127.0.0.1:{running}"
        print(f"服务已在运行：{url}")
        for u in lan_urls(running):
            print(f"  局域网地址 {u}")
        print("（同一数据目录只允许一个实例，本次不再重复启动）")
        if not args.no_browser:
            open_browser(url)
        return 0

    STORE = Store(args.dir)

    httpd = None
    port = args.port
    for _ in range(12):
        try:
            httpd = Server((args.host, port), Handler)
            break
        except OSError as e:
            print(f"端口 {port} 不可用（{e}），尝试 {port + 1} ...")
            port += 1
    if httpd is None:
        print("无法绑定任何端口，退出。")
        return 1

    refresh_net(port, notify=False)
    banner(port)
    write_lock(lock_path, port)

    threading.Thread(target=net_watcher, args=(port,), daemon=True).start()
    threading.Thread(target=discovery_responder, args=(port,), daemon=True).start()
    threading.Thread(target=janitor, daemon=True).start()

    if not args.no_browser:
        threading.Timer(0.5, lambda: open_browser(f"http://127.0.0.1:{port}")).start()

    try:
        httpd.serve_forever(poll_interval=0.2)
    except KeyboardInterrupt:
        print("\n正在停止 ...")
    finally:
        STOP.set()
        httpd.server_close()
        clear_lock(lock_path)
    return 0


if __name__ == "__main__":
    sys.exit(main())
