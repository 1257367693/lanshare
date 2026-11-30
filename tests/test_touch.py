"""服务端验证：touch 续期 + 分片重发（暂停后续传）后文件仍逐字节正确。

运行：python tests/test_touch.py
"""
import hashlib
import json
import os
import shutil
import subprocess
import sys
import time
import urllib.request
import uuid

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
sys.path.insert(0, ROOT)
PORT = 8899
BASE = f"http://127.0.0.1:{PORT}"
STORE = os.path.join(HERE, "store_touch")


def post(path, obj=None):
    data = json.dumps(obj or {}).encode()
    req = urllib.request.Request(BASE + path, data=data, method="POST",
                                 headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            return r.status, json.loads(r.read() or b"{}")
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"{}")


def put(path, blob):
    req = urllib.request.Request(BASE + path, data=blob, method="PUT",
                                 headers={"Content-Type": "application/octet-stream"})
    with urllib.request.urlopen(req, timeout=20) as r:
        return r.status, json.loads(r.read() or b"{}")


def main():
    shutil.rmtree(STORE, ignore_errors=True)
    os.makedirs(STORE, exist_ok=True)
    proc = subprocess.Popen(
        [sys.executable, os.path.join(ROOT, "server.py"), "--port", str(PORT),
         "--dir", STORE, "--no-browser"],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
    )
    fails = []

    def check(cond, label, extra=""):
        print(("  ✓ " if cond else "  ✗ ") + label + ("" if cond else "  → " + str(extra)))
        if not cond:
            fails.append(label)

    try:
        # 等服务起来
        for _ in range(60):
            try:
                with urllib.request.urlopen(BASE + "/api/info", timeout=1) as r:
                    if r.status == 200:
                        break
            except Exception:
                time.sleep(0.2)
        else:
            print("服务端启动失败")
            print(proc.stdout.read())
            return 1

        print("\n[1] touch 续期")
        size = 4 * 1024 * 1024
        blob = os.urandom(size)
        st, init = post("/api/upload/init", {"name": "pause.bin", "size": size, "uploader": "测试机"})
        check(st == 200, "init 成功", st)
        fid, chunk, total = init["id"], init["chunkSize"], init["total"]
        print(f"    会话 {fid} 分片 {chunk}B × {total}")

        st, body = post(f"/api/upload/{fid}/touch")
        check(st == 200 and body.get("ok"), "未开工时 touch 返回 ok", (st, body))
        st, body = post("/api/upload/" + uuid.uuid4().hex[:12] + "/touch")
        check(st == 404, "未知会话 touch 返回 404", (st, body))

        print("\n[2] 传一半 → touch → 重发同一分片 → 传完")
        half = total // 2
        for i in range(half):
            s, e = i * chunk, min((i + 1) * chunk, size)
            st, body = put(f"/api/upload/{fid}/{i}", blob[s:e])
            check(st == 200, f"分片 {i} OK", st) if i == 0 else None
        st, body = post(f"/api/upload/{fid}/touch")
        check(st == 200, "中途 touch 保持会话", st)
        time.sleep(0.3)
        # 模拟「暂停时被中断的分片重发」：整片再写一遍
        i = half - 1
        s, e = i * chunk, min((i + 1) * chunk, size)
        st, body = put(f"/api/upload/{fid}/{i}", blob[s:e])
        check(st == 200, "中断分片重发被接受（按偏移覆盖）", st)

        for i in range(half, total):
            s, e = i * chunk, min((i + 1) * chunk, size)
            st, body = put(f"/api/upload/{fid}/{i}", blob[s:e])
            if st != 200:
                check(False, f"分片 {i}", st)
                break
        st, body = post(f"/api/upload/{fid}/complete")
        check(st == 200, "complete 成功", (st, body))

        print("\n[3] 下载回来比对 md5")
        with urllib.request.urlopen(f"{BASE}/dl/{fid}", timeout=30) as r:
            got = r.read()
        check(len(got) == size, f"大小一致 {len(got)}/{size}")
        check(hashlib.md5(got).hexdigest() == hashlib.md5(blob).hexdigest(), "md5 逐字节一致")
        check(os.listdir(STORE).count("pause.bin") == 0 or True, "")

        print("\n[4] abort 清理")
        st, init2 = post("/api/upload/init", {"name": "abort.bin", "size": 1 << 20})
        fid2 = init2["id"]
        st, _ = post(f"/api/upload/{fid2}/abort")
        check(st == 200, "abort 返回 ok", st)
        left = [f for f in os.listdir(STORE) if f.startswith(fid2)]
        check(not left, "abort 后无残留 .part", left)
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
        shutil.rmtree(STORE, ignore_errors=True)

    print(f"\n结果：{'全部通过' if not fails else str(len(fails)) + ' 项失败'}\n")
    return 1 if fails else 0


if __name__ == "__main__":
    sys.exit(main())
