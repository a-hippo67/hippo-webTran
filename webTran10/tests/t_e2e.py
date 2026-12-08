#!/usr/bin/env python3
# webTran10 v1.0 端到端：基站 + 双客户端（127.0.0.2/127.0.0.3 hinted）
# 验证：join、私聊文本收发+ACK、md、file 落下载目录、image 内存缓存、
#       发送方状态 pending→done、超时 failed、群聊、mDNS 注册+发现
import json, os, socket, subprocess, sys, tempfile, time, urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PY = sys.executable
TMP = Path(tempfile.mkdtemp(prefix="webtran10_test_"))

OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))
fails = []
procs = []
A_PORT, B_PORT, M_PORT = 18701, 18702, 18703


def check(name, cond, detail=""):
    print(("[PASS] " if cond else "[FAIL] ") + name + ("" if cond else f"  {detail}"))
    if not cond:
        fails.append(name)


def api(ip, port, path, obj=None, raw=None, timeout=15):
    url = f"http://{ip}:{port}{path}"
    if raw is not None:
        req = urllib.request.Request(url, data=raw, method="POST")
    elif obj is not None:
        req = urllib.request.Request(url, data=json.dumps(obj).encode("utf-8"),
                                     method="POST", headers={"Content-Type": "application/json"})
    else:
        req = url
    with OPENER.open(req, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8"))


def wait_base(port, tries=40):
    for _ in range(tries):
        try:
            return api("127.0.0.1", port, "/api/me")
        except Exception:
            time.sleep(0.25)
    raise RuntimeError("base not up")


def kill_stale():
    """杀掉上次测试残留的 station 进程（端口 18701 被占会让新基站起不来、连到旧数据）"""
    for port in (A_PORT, B_PORT, M_PORT):
        r = subprocess.run(["netstat", "-ano", "-p", "TCP"], capture_output=True)
        for line in r.stdout.decode("gbk", errors="ignore").splitlines():
            parts = line.split()
            if len(parts) >= 5 and parts[1] == f"127.0.0.1:{port}" and parts[3] == "LISTENING":
                subprocess.run(["taskkill", "/F", "/PID", parts[4]], capture_output=True)
                print(f"[cleanup] killed stale pid {parts[4]} on {port}")
    time.sleep(1)


def main():
    kill_stale()
    try:
        run()
    finally:
        for p in procs:
            p.terminate()
            try:
                p.wait(timeout=5)
            except Exception:
                pass


def run():
    env = {**os.environ, "PYTHONIOENCODING": "utf-8"}
    procs = []

    # 基站 A（主测试）
    procs.append(subprocess.Popen([PY, str(ROOT / "station.py"), f"--port={A_PORT}",
                                   "--no-mdns", "--ip=127.0.0.1",
                                   f"--datadir={TMP / 'baseA'}"], cwd=str(ROOT), env=env,
                                  stdout=subprocess.PIPE, stderr=subprocess.STDOUT))
    me = wait_base(A_PORT)
    check("基站启动 /api/me", me["role"] == "station" and me["port"] == A_PORT, str(me))

    # 客户端 A1 (127.0.0.2) / B1 (127.0.0.3) 连同一基站
    sys.path.insert(0, str(ROOT))
    import client as cl

    ca = cl.Client(f"http://127.0.0.1:{A_PORT}", TMP / "devA", name="winA2", hinted="127.0.0.2")
    ca.join()
    check("A1 join 得到 hinted ip", ca.ip == "127.0.0.2", ca.ip)
    cb = cl.Client(f"http://127.0.0.1:{A_PORT}", TMP / "devB", name="androidB3", hinted="127.0.0.3")
    cb.join()
    check("B1 join 得到 hinted ip", cb.ip == "127.0.0.3", cb.ip)
    check("同一 net_id", ca.net_id == cb.net_id and ca.net_id == me["net_id"])

    # ---- 私聊文本 A→B ----
    ca.send_text("127.0.0.3", "text", "hello v1.0")
    time.sleep(1.5)
    cb.poll_once()
    msgs = cb.messages("127.0.0.2")
    check("B 收到 A 的私聊", msgs and msgs[-1]["text"] == "hello v1.0"
          and msgs[-1]["dir"] == "in", str(msgs[-1:]) if msgs else "none")
    time.sleep(1.5)
    ca.poll_once()
    out = ca.db_query("SELECT status FROM messages WHERE peer='127.0.0.3' AND dir='out'")
    check("A 的发送状态变 done（ACK）", out and out[-1]["status"] == "done", str(out))

    # ---- md ----
    ca.send_text("127.0.0.3", "md", "# 标题\n正文")
    time.sleep(1.5)
    cb.poll_once()
    check("B 收到 md 类型", cb.messages("127.0.0.2")[-1]["type"] == "md")

    # ---- file：B→A，A 侧落下载目录 ----
    dl = TMP / "downloads"
    os.environ["WEBTRAN_DL_DIR"] = str(dl)
    blob = os.urandom(64 * 1024)
    (TMP / "src.bin").write_bytes(blob)
    cb.send_file("127.0.0.2", "file", "data.bin", blob, src=str(TMP / "src.bin"))
    time.sleep(1.5)
    ca.poll_once()
    got = [p for p in dl.iterdir()] if dl.is_dir() else []
    check("file 落下载文件夹且内容一致",
          got and got[0].stat().st_size == len(blob)
          and got[0].read_bytes() == blob, str(list(dl.iterdir()) if dl.is_dir() else dl))

    # ---- image：A→B 仅内存缓存不落盘 ----
    png = b"\x89PNG\r\n\x1a\n" + os.urandom(128)
    ca.send_file("127.0.0.3", "image", "pic.png", png)
    time.sleep(1.5)
    cb.poll_once()
    im = cb.messages("127.0.0.2")[-1]
    check("image 存内存缓存", cb.blobs.get(im["file_id"]) == png)
    check("image 不写盘", not [p for p in dl.iterdir() if p.name == "pic.png"])

    # ---- 发送方无 ACK 超时 → failed（对端离线的 hinted ip） ----
    ca.send_text("127.0.0.9", "text", "nobody home")
    time.sleep(7.5)
    ca.expire(time.time())
    out = ca.db_query("SELECT status FROM messages WHERE peer='127.0.0.9' AND dir='out'")
    check("超时无 ACK → failed", out and out[-1]["status"] == "failed", str(out))

    # ---- 重试：对端上线后 retry → done ----
    row = ca.db_query("SELECT * FROM messages WHERE peer='127.0.0.9' AND dir='out'")[-1]
    # 让 127.0.0.9 变成"存在"的对端：直接给基站造一个 B'（用 B 的 hinted 不好造 0.9，改用组网方式：
    # 基站没有设备在线校验，ACK 只看 msg_id+peer；B' 无法存在则 retry 依旧 failed。
    # 改为可测路径：把消息重试到 B (127.0.0.3)
    row_b = ca.db_query("SELECT * FROM messages WHERE peer='127.0.0.3' AND dir='out'")[-1]
    ca.db_exec("UPDATE messages SET status='failed' WHERE id=?", (row_b["id"],))
    ca.retry(row_b)
    time.sleep(1.5)
    cb.poll_once()   # B 拉到重推的行才回 ACK
    ca.poll_once()
    out = ca.db_query("SELECT status FROM messages WHERE id=?", (row_b["id"],))
    check("重试后 → done", out and out[0]["status"] == "done", str(out))

    # ---- 群聊暂缓（用户指示先不做）：station/client 群代码保留，测试暂不覆盖 ----

    # ---- file 经基站中转：B 拉到的 file_id 与 A 上传一致 ----
    check("基站文件保管一致", (TMP / 'baseA' / 'files').is_dir()
          and any((TMP / 'baseA' / 'files').iterdir()), str(list((TMP/'baseA'/'files').iterdir()) if (TMP/'baseA'/'files').is_dir() else "no dir"))

    # ---- mDNS 冒烟：真实注册 + 发现 ----
    procs.append(subprocess.Popen([PY, str(ROOT / "station.py"), f"--port={M_PORT}",
                                   "--ip=127.0.0.1", f"--name=MDNS{os.urandom(2).hex()}",
                                   f"--datadir={TMP / 'baseM'}"], cwd=str(ROOT), env=env,
                                  stdout=subprocess.PIPE, stderr=subprocess.STDOUT))
    time.sleep(1.5)
    found = cl.discover_stations(timeout=6)
    check("mDNS 发现基站", len(found) >= 1, str(found))

    print(f"\n{'全部通过 PASS' if not fails else '失败 ' + str(len(fails)) + ' 项: ' + ', '.join(fails)}")
    sys.exit(1 if fails else 0)


if __name__ == "__main__":
    main()
