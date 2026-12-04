# -*- coding: utf-8 -*-
"""hippo-webTran v2 端到端测试：推送 + ensure + 元数据历史 + ! 三选一 + net_id 隔离 + GUI。"""
import json, os, subprocess, sys, tempfile, time, urllib.request, urllib.parse, urllib.error
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PY = sys.executable
TMP = Path(tempfile.mkdtemp(prefix="webtran_v2_"))
DL = TMP / "downloads"
DL.mkdir()
env = dict(os.environ, WEBTRAN_DL_DIR=str(DL), PYTHONIOENCODING="utf-8")
urllib.request.install_opener(urllib.request.build_opener(urllib.request.ProxyHandler({})))

A, B, C, D = ("127.0.0.2", 8601), ("127.0.0.3", 8602), ("127.0.0.4", 8603), ("127.0.0.5", 8604)
fails = []


def check(name, cond, extra=""):
    print(f"[{'PASS' if cond else 'FAIL'}] {name} {extra}")
    if not cond: fails.append(name)


def api(host, path, obj=None, raw=None):
    url = f"http://{host[0]}:{host[1]}{path}"
    if raw is not None:
        req = urllib.request.Request(url, data=raw, method="POST")
    elif obj is not None:
        req = urllib.request.Request(url, data=json.dumps(obj).encode("utf-8"),
                                     headers={"Content-Type": "application/json"})
    else:
        req = url
    with urllib.request.urlopen(req, timeout=20) as r:
        data = r.read()
        try: return json.loads(data.decode("utf-8"))
        except UnicodeDecodeError: return data


def wait_up(host, t=15):
    end = time.time() + t
    while time.time() < end:
        try:
            api(host, "/api/me"); return True
        except Exception: time.sleep(0.3)
    return False


def msgs(host, peer):
    return api(host, f"/api/messages?peer={peer}")


def launch(ip, port, netid, peers=(), data=None):
    args = [PY, str(ROOT / "main.py"), f"--ip={ip}", f"--port={port}", "--no-mdns",
            f"--netid={netid}", f"--name=N{port}"]
    args += [f"--peer={p}" for p in peers]
    if data: args.append(f"--datadir={data}")
    return subprocess.Popen(args, cwd=str(ROOT), env=env,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT)


procs = []
try:
    procs.append(launch(*A, "net_a", [f"{B[0]}:{B[1]}", f"{C[0]}:{C[1]}"], TMP / "a"))
    procs.append(launch(*B, "net_a", [f"{A[0]}:{A[1]}"], TMP / "b"))
    check("A/B 启动", wait_up(A) and wait_up(B))
    ma, mb = api(A, "/api/me"), api(B, "/api/me")
    check("uid=环境/IP", ma["uid"] == "net_a/127.0.0.2" and mb["uid"] == "net_a/127.0.0.3",
          f'{ma["uid"]} / {mb["uid"]}')

    # 文本推送 + ensure
    r = api(A, "/api/send", {"peer": B[0], "type": "text", "text": "你好B"})
    time.sleep(2)
    out = [m for m in msgs(A, B[0]) if m["msg_id"] == r["msg_id"]][0]
    inn = msgs(B, A[0])
    check("推送到达 B（历史元数据）", len(inn) == 1 and inn[0]["type"] == "text", str(inn))
    check("ensure 后 A 状态 done", out["status"] == "done" and out["ack_count"] == 1, out["status"])

    # 文件推送：原文件不复制；历史只有元数据；B 落下载文件夹
    orig = TMP / "origin.dat"
    blob = bytes(range(256)) * 300
    orig.write_bytes(blob)
    url = ("/api/send_file?peer=127.0.0.3&type=file&filename=origin.dat&src="
           + urllib.parse.quote(str(orig), safe=""))
    r = api(A, url, raw=blob)
    time.sleep(3)
    out = [m for m in msgs(A, B[0]) if m["msg_id"] == r["msg_id"]][0]
    inn = [m for m in msgs(B, A[0]) if m["filename"] == "origin.dat"][0]
    check("A 历史=元数据（大小/类型/时间）", out["filesize"] == len(blob) and out["src"] == str(orig)
          and out["status"] == "done", f'{out["filesize"]}/{out["status"]}')
    check("B 历史=元数据（不存文件本体）", inn["filesize"] == len(blob) and inn["type"] == "file", str(inn["filesize"]))
    check("A 数据目录无文件副本", [p.name for p in (TMP / "a").iterdir()] == ["chat.db"],
          str(list((TMP / "a").iterdir())))
    check("B 数据目录无文件副本", [p.name for p in (TMP / "b").iterdir()] == ["chat.db"],
          str(list((TMP / "b").iterdir())))
    check("B 收到文件落下载文件夹", (DL / "origin.dat").is_file()
          and (DL / "origin.dat").read_bytes() == blob, str(list(DL.iterdir())))

    # 图片/视频只内存缓存，不落下载文件夹
    api(A, "/api/send_file?peer=127.0.0.3&type=image&filename=pic.png&src=", raw=blob)
    api(A, "/api/send_file?peer=127.0.0.3&type=video&filename=vid.mp4&src=", raw=blob)
    time.sleep(3)
    types = [m["type"] for m in msgs(B, A[0])]
    check("B 收到 image+video", types.count("image") == 1 and types.count("video") == 1, str(types))
    check("图片/视频不落下载文件夹", len(list(DL.iterdir())) == 1)
    fid = [m for m in msgs(B, A[0]) if m["type"] == "image"][0]["file_id"]
    check("预览走内存缓存 /api/file", api(B, f"/api/file/{fid}") == blob)

    # 失败 → ! → 忽略 / 重试 / 删除
    r = api(A, "/api/send", {"peer": C[0], "type": "text", "text": "给离线设备的消息"})
    time.sleep(8)
    failed = [m for m in msgs(A, C[0]) if m["msg_id"] == r["msg_id"]][0]
    check("超时无 ensure → failed（UI 显示 !）", failed["status"] == "failed", failed["status"])
    api(A, f"/api/ignore?id={failed['id']}", {})
    check("忽略", [m for m in msgs(A, C[0]) if m["id"] == failed["id"]][0]["status"] == "ignored")
    procs.append(launch(*C, "net_a", [f"{A[0]}:{A[1]}"], TMP / "c"))
    check("C 上线", wait_up(C))
    api(A, f"/api/retry?id={failed['id']}", {})
    time.sleep(2)
    retried = [m for m in msgs(A, C[0]) if m["id"] == failed["id"]][0]
    check("重试后收到 ensure → done", retried["status"] == "done", retried["status"])
    check("C 历史收到重试消息", any(m["text"] == "给离线设备的消息" for m in msgs(C, A[0])))
    api(A, f"/api/delete?id={failed['id']}", {})
    check("删除", not any(m["id"] == failed["id"] for m in msgs(A, C[0])))

    # net_id 隔离
    procs.append(launch(*D, "net_z", [], TMP / "d"))
    check("D 上线", wait_up(D))
    check("net_id 写入身份", api(D, "/api/me")["net_id"] == "net_z")
    try:
        api(D, "/api/push", {"msg_id": "cross", "from_ip": A[0], "from_port": A[1],
                             "net_id": "net_a", "type": "text", "text": "跨环境", "ts": time.time()})
        check("跨环境推送被拒", False, "未报错")
    except urllib.error.HTTPError as e:
        check("跨环境推送被拒", e.code == 403, str(e.code))
    check("D 历史保持空", msgs(D, A[0]) == [])

    # 群聊
    g = api(A, "/api/groups", {"name": "测试群", "members": [B[0], C[0]]})
    time.sleep(1)
    check("B/C 收到群邀请", any(x["gid"] == g["gid"] for x in api(B, "/api/groups"))
          and any(x["gid"] == g["gid"] for x in api(C, "/api/groups")))
    gm = api(A, "/api/send", {"peer": "g:" + g["gid"], "type": "text", "text": "群消息"})
    time.sleep(2)
    gout = [m for m in msgs(A, "g:" + g["gid"]) if m["msg_id"] == gm["msg_id"]][0]
    check("群消息双方收到且 ACK 完成", gout["status"] == "done"
          and any(m["text"] == "群消息" for m in msgs(B, "g:" + g["gid"]))
          and any(m["text"] == "群消息" for m in msgs(C, "g:" + g["gid"])),
          f'{gout["status"]}/{gout["ack_count"]}')

    # Android 端邀请 payload 格式（gid/name/members/creator/creator_name/net_id）→ Windows 接收
    agid = "android-abc123"
    api(B, "/api/group_invite", {"gid": agid, "name": "安卓群",
                                 "members": [B[0], A[0]], "creator": A[0],
                                 "creator_name": ma["name"], "net_id": "net_a"})
    time.sleep(0.4)
    agroups = [x for x in api(B, "/api/groups") if x["gid"] == agid]
    check("Android 邀请格式被 Windows 接收",
          bool(agroups) and agroups[0]["name"] == "安卓群"
          and any(m["type"] == "system" for m in msgs(B, "g:" + agid)))

    # GUI 冒烟（offscreen）
    os.environ["QT_QPA_PLATFORM"] = "offscreen"
    sys.path.insert(0, str(ROOT))
    import gui as gmod
    gmod.API = f"http://{A[0]}:{A[1]}"
    from PySide6.QtWidgets import QApplication
    from PySide6.QtCore import QTimer
    app = QApplication.instance() or QApplication([])
    w = gmod.ChatWindow(); w.show(); w.open_chat(B[0], "test")
    result = {}
    def finish():
        result["count"] = w.msgs_lay.count(); result["me"] = w.me_label.text(); app.quit()
    QTimer.singleShot(4000, finish); app.exec()
    check("GUI 显示 uid（含环境）", "net_a/127.0.0.2" in result.get("me", ""), result.get("me", ""))
    check("GUI 渲染消息气泡", result.get("count", 0) >= 2, str(result.get("count")))
    w.close()
finally:
    for p in procs:
        p.terminate()
    for p in procs:
        try: p.wait(timeout=5)
        except Exception: p.kill()

r = subprocess.run([PY, str(ROOT / "tests" / "t_mdns.py")], capture_output=True, text=True, timeout=40, env=env)
check("mDNS 自注册+发现", r.returncode == 0, r.stdout.strip() or r.stderr[-100:])
print(f"\n{'全部通过 PASS' if not fails else '失败 ' + str(len(fails)) + ' 项: ' + ', '.join(fails)}")
sys.exit(1 if fails else 0)
