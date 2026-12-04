# -*- coding: utf-8 -*-
"""hippo-webTran v2 — 推送式局域网 IM。
- 发送：HTTP POST 把消息/文件字节直接推给对端（/api/push、/api/push_file）
- 确认：接收方处理完用 HTTP POST 回 /api/ensure
- 历史：只记元数据（name/type/size/time/status），不复制原文件
- 超时：未收到 ensure 的消息显示 !，可 ignore / retry / delete
uid = 局域网 IP；默认端口 1246。
"""
import json, os, socket, sqlite3, sys, threading, time, uuid
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse, parse_qs, urlencode

# PyInstaller onefile 下 __file__ 在临时解压目录，数据必须落到 exe 旁边
APP = Path(sys.executable).resolve().parent if getattr(sys, "frozen", False) \
    else Path(__file__).resolve().parent
PORT_DEFAULT = 1246
MDNS_TYPE = "_hippowebtran._tcp.local."
ACK_TIMEOUT = 6  # 秒：超过此时间没收到 ensure → failed（UI 显示 !）

ARGS = {"port": PORT_DEFAULT, "ip": None, "name": None, "no_mdns": False,
        "peer": [], "datadir": None, "netid": None}
for a in sys.argv[1:]:
    if a == "--no-mdns":
        ARGS["no_mdns"] = True
    elif a.startswith("--port="):
        ARGS["port"] = int(a.split("=", 1)[1])
    elif a.startswith("--ip="):
        ARGS["ip"] = a.split("=", 1)[1]
    elif a.startswith("--name="):
        ARGS["name"] = a.split("=", 1)[1]
    elif a.startswith("--peer="):
        ARGS["peer"].append(a.split("=", 1)[1])
    elif a.startswith("--datadir="):
        ARGS["datadir"] = a.split("=", 1)[1]
    elif a.startswith("--netid="):
        ARGS["netid"] = a.split("=", 1)[1]


def public_ip():
    """公网出口 IP 用来区分不同局域网环境；失败回退子网前缀。"""
    try:
        with urllib.request.urlopen("https://api.ipify.org", timeout=3) as r:
            ip = r.read().decode().strip()
            if ip and len(ip) < 64:
                return ip
    except Exception:
        pass
    return ""


def compute_netid(lan_ip):
    if ARGS["netid"]:
        return ARGS["netid"]
    cache = APP / "data" / "netid.txt"
    if cache.is_file():
        return cache.read_text(encoding="utf-8").strip()
    pub = public_ip()
    subnet = ".".join(lan_ip.split(".")[:3])
    nid = pub or subnet
    nid = "".join(c if c.isalnum() or c in "._-" else "_" for c in nid)
    cache.parent.mkdir(parents=True, exist_ok=True)
    cache.write_text(nid, encoding="utf-8")
    return nid


def detect_ip():
    if ARGS["ip"]:
        return ARGS["ip"]
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("223.5.5.5", 80))
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


SELF_IP = detect_ip()
SELF_NAME = ARGS["name"] or (os.getlogin() + SELF_IP.split(".")[-1])
SELF_PORT = ARGS["port"]
NET_ID = compute_netid(SELF_IP)
DATA = Path(ARGS["datadir"]) if ARGS["datadir"] else APP / "data" / NET_ID
DATA.mkdir(parents=True, exist_ok=True)
SELF = {"ip": SELF_IP, "name": SELF_NAME, "port": SELF_PORT,
        "net_id": NET_ID, "uid": f"{NET_ID}/{SELF_IP}"}

# 局域网直连不走代理
OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))
urllib.request.install_opener(OPENER)

DEVICES = {}
DEV_LOCK = threading.Lock()
# 收到的文件字节只放内存（预览用），历史/磁盘不保存文件本体
BLOBS = {}
BLOB_LOCK = threading.Lock()

DB_LOCK = threading.Lock()
DB = sqlite3.connect(str(DATA / "chat.db"), check_same_thread=False)
DB.execute("""CREATE TABLE IF NOT EXISTS messages(
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    peer TEXT NOT NULL, dir TEXT NOT NULL,
    from_ip TEXT, from_name TEXT,
    type TEXT NOT NULL, text TEXT DEFAULT '',
    filename TEXT DEFAULT '', file_id TEXT DEFAULT '',
    filesize INTEGER DEFAULT 0, src TEXT DEFAULT '',
    msg_id TEXT DEFAULT '', status TEXT DEFAULT 'done',
    ack_count INTEGER DEFAULT 0, ack_expected INTEGER DEFAULT 1,
    ts REAL NOT NULL)""")
DB.execute("""CREATE TABLE IF NOT EXISTS groups(
    gid TEXT PRIMARY KEY, name TEXT, members TEXT, creator TEXT)""")
# 老库平滑升级
_cols = {r[1] for r in DB.execute("PRAGMA table_info(messages)")}
for _c, _ddl in (("msg_id", "TEXT"), ("filesize", "INTEGER"), ("src", "TEXT"),
                 ("status", "TEXT DEFAULT 'done'"), ("ack_count", "INTEGER DEFAULT 0"),
                 ("ack_expected", "INTEGER DEFAULT 1")):
    if _c not in _cols:
        DB.execute(f"ALTER TABLE messages ADD COLUMN {_c} {_ddl}")
DB.commit()


def db_exec(sql, args=()):
    with DB_LOCK:
        DB.execute(sql, args)
        DB.commit()


def db_query(sql, args=()):
    with DB_LOCK:
        cur = DB.execute(sql, args)
        cols = [c[0] for c in cur.description]
        return [dict(zip(cols, r)) for r in cur.fetchall()]


def downloads_dir():
    d = Path(os.environ.get("WEBTRAN_DL_DIR") or Path.home() / "Downloads")
    if not d.is_dir():
        d = Path.home() / "webTran_downloads"
        d.mkdir(exist_ok=True)
    return d


def http_json(url, obj, timeout=15):
    req = urllib.request.Request(url, data=json.dumps(obj).encode("utf-8"),
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8"))


def http_post(url, data, timeout=60):
    req = urllib.request.Request(url, data=data, method="POST")
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8"))


def push_msg(peer, meta, blob=None):
    """HTTP POST 推送到对端。不改历史。"""
    with DEV_LOCK:
        dev = DEVICES.get(peer)
    if not dev:
        return False, f"unknown peer {peer}"
    base = f"http://{dev['host']}:{dev['port']}"
    try:
        if blob is None:
            http_json(base + "/api/push", meta)
        else:
            http_post(base + "/api/push_file?" + urlencode(meta), blob)
        return True, "ok"
    except Exception as e:
        return False, str(e)


def send_ensure(to_ip, to_port, msg_id):
    """收到消息后用 HTTP POST 回确认。"""
    url = f"http://{to_ip}:{to_port or PORT_DEFAULT}/api/ensure"
    try:
        http_json(url, {"msg_id": msg_id, "from_ip": SELF_IP, "ts": time.time()})
    except Exception as e:
        print(f"[ensure] 回执失败 {to_ip}:{to_port}: {e}")


def targets_for(peer):
    if peer.startswith("g:"):
        row = db_query("SELECT members FROM groups WHERE gid=?", (peer[2:],))
        if not row:
            return []
        return [m for m in json.loads(row[0]["members"]) if m != SELF_IP]
    return [peer]


def start_send(peer, typ, text, filename, blob=None, src=""):
    """发送：本机历史只记元数据；原文件不复制；后台 POST 推送。"""
    msg_id = uuid.uuid4().hex[:16]
    ts = time.time()
    targets = targets_for(peer)
    db_exec("""INSERT INTO messages(peer,dir,from_ip,from_name,type,text,filename,
               file_id,filesize,src,msg_id,status,ack_count,ack_expected,ts)
               VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
            (peer, "out", SELF_IP, SELF_NAME, typ, text, filename, "",
             len(blob) if blob is not None else 0, src, msg_id, "pending", 0,
             max(1, len(targets)), ts))
    meta = {"msg_id": msg_id, "from_ip": SELF_IP, "from_name": SELF_NAME,
            "from_port": SELF_PORT, "net_id": NET_ID, "type": typ, "text": text,
            "filename": filename, "filesize": len(blob) if blob is not None else 0,
            "ts": ts}
    if peer.startswith("g:"):
        meta["gid"] = peer[2:]

    def worker():
        for t in targets:
            push_msg(t, meta, blob)
        if not targets:
            db_exec("UPDATE messages SET status='failed' WHERE msg_id=?", (msg_id,))

    threading.Thread(target=worker, daemon=True).start()
    return {"msg_id": msg_id, "targets": targets}


def recv_push(meta, blob=None):
    """收到推送：历史只记元数据；file 落下载文件夹；其他类型仅内存缓存供预览；回 ensure。"""
    peer = f"g:{meta['gid']}" if meta.get("gid") else meta["from_ip"]
    fid = uuid.uuid4().hex[:16]
    if blob is not None:
        with BLOB_LOCK:
            BLOBS[fid] = blob
        if meta.get("type") == "file":
            dd = downloads_dir()
            fn = dd / (meta.get("filename") or "webTran_file")
            i = 1
            stem, ext = fn.stem, fn.suffix
            while fn.exists():
                fn = dd / f"{stem}({i}){ext}"
                i += 1
            fn.write_bytes(blob)
    db_exec("""INSERT INTO messages(peer,dir,from_ip,from_name,type,text,filename,
               file_id,filesize,src,msg_id,status,ack_count,ack_expected,ts)
               VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
            (peer, "in", meta["from_ip"], meta.get("from_name", ""),
             meta.get("type", "text"), meta.get("text", ""),
             meta.get("filename", ""), fid, int(meta.get("filesize") or 0), "",
             meta.get("msg_id", ""), "done", 0, 1,
             float(meta.get("ts") or time.time())))
    threading.Thread(target=send_ensure,
                     args=(meta["from_ip"], meta.get("from_port"), meta.get("msg_id", "")),
                     daemon=True).start()


def recv_group_invite(payload):
    gid, name = payload["gid"], payload["name"]
    db_exec("INSERT OR REPLACE INTO groups(gid,name,members,creator) VALUES(?,?,?,?)",
            (gid, name, json.dumps(payload["members"]), payload["creator"]))
    db_exec("""INSERT INTO messages(peer,dir,from_ip,from_name,type,text,ts)
               VALUES(?,?,?,?,?,?,?)""",
            (f"g:{gid}", "in", payload["creator"], payload.get("creator_name", ""),
             "system", f"你被邀请加入群「{name}」", time.time()))


def watchdog():
    """超时未 ensure → failed（GUI 显示 !）。"""
    while True:
        db_exec("UPDATE messages SET status='failed' WHERE dir='out' AND status='pending' AND ts<?",
                (time.time() - ACK_TIMEOUT,))
        time.sleep(1)


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def _send(self, code, body, ctype="application/json; charset=utf-8"):
        data = body.encode("utf-8") if isinstance(body, str) else body
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _json(self, obj, code=200):
        self._send(code, json.dumps(obj, ensure_ascii=False))

    def do_GET(self):
        p, q = urlparse(self.path).path, parse_qs(urlparse(self.path).query)
        if p in ("/", "/api/me"):
            self._json(SELF)
        elif p == "/api/devices":
            with DEV_LOCK:
                devs = [{"ip": ip, **d} for ip, d in DEVICES.items() if ip != SELF_IP]
            self._json(devs)
        elif p == "/api/groups":
            rows = db_query("SELECT * FROM groups")
            for r in rows:
                r["members"] = json.loads(r["members"])
            self._json(rows)
        elif p == "/api/messages":
            peer = q.get("peer", [""])[0]
            # 全量返回：status / ack_count 变化也要让 UI 看到
            rows = db_query("SELECT * FROM messages WHERE peer=? ORDER BY id LIMIT 500", (peer,))
            self._json(rows)
        elif p.startswith("/api/file/"):
            fid = p.split("/")[-1]
            with BLOB_LOCK:
                data = BLOBS.get(fid)
            if data is not None:
                self._send(200, data, "application/octet-stream")
            else:
                self._json({"err": "no file"}, 404)
        else:
            self._json({"err": "not found"}, 404)

    def do_POST(self):
        p, q = urlparse(self.path).path, parse_qs(urlparse(self.path).query)
        try:
            if p == "/api/send":
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                self._json(start_send(body["peer"], body["type"],
                                      body.get("text", ""), "", src=body.get("src", "")))
            elif p == "/api/send_file":
                meta = {k: v[0] for k, v in q.items()}
                blob = self.rfile.read(int(self.headers["Content-Length"]))
                self._json(start_send(meta["peer"], meta.get("type", "file"), "",
                                      meta.get("filename", "file"), blob,
                                      src=meta.get("src", "")))
            elif p == "/api/push":
                meta = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                if meta.get("net_id") != NET_ID:
                    self._json({"err": "different LAN environment"}, 403)
                else:
                    recv_push(meta)
                    self._json({"ok": True})
            elif p == "/api/push_file":
                meta = {k: v[0] for k, v in q.items()}
                blob = self.rfile.read(int(self.headers["Content-Length"]))
                if meta.get("net_id") != NET_ID:
                    self._json({"err": "different LAN environment"}, 403)
                else:
                    recv_push(meta, blob)
                    self._json({"ok": True})
            elif p == "/api/ensure":
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                row = db_query("SELECT id,ack_count,ack_expected FROM messages WHERE msg_id=?",
                               (body.get("msg_id", ""),))
                if row:
                    r = row[0]
                    n = r["ack_count"] + 1
                    db_exec("UPDATE messages SET ack_count=?,status=? WHERE id=?",
                            (n, "done" if n >= r["ack_expected"] else "pending", r["id"]))
                self._json({"ok": True})
            elif p in ("/api/ignore", "/api/delete", "/api/retry"):
                mid = int(q.get("id", ["0"])[0])
                rows = db_query("SELECT * FROM messages WHERE id=?", (mid,))
                if not rows:
                    self._json({"err": "no message"}, 404)
                else:
                    r = rows[0]
                    if p == "/api/ignore":
                        db_exec("UPDATE messages SET status='ignored' WHERE id=?", (mid,))
                        self._json({"ok": True})
                    elif p == "/api/delete":
                        db_exec("DELETE FROM messages WHERE id=?", (mid,))
                        self._json({"ok": True})
                    else:  # retry
                        blob = None
                        if r["src"] and Path(r["src"]).is_file():
                            blob = Path(r["src"]).read_bytes()
                        elif r["file_id"] and r["file_id"] in BLOBS:
                            blob = BLOBS[r["file_id"]]
                        meta = {"msg_id": r["msg_id"], "from_ip": SELF_IP,
                                "from_name": SELF_NAME, "from_port": SELF_PORT,
                                "net_id": NET_ID,
                                "type": r["type"], "text": r["text"],
                                "filename": r["filename"], "filesize": r["filesize"],
                                "ts": r["ts"]}
                        if r["peer"].startswith("g:"):
                            meta["gid"] = r["peer"][2:]
                        db_exec("UPDATE messages SET status='pending',ack_count=0,ts=? WHERE id=?",
                                (time.time(), mid))
                        for t in targets_for(r["peer"]):
                            threading.Thread(target=push_msg, args=(t, meta, blob),
                                             daemon=True).start()
                        self._json({"ok": True})
            elif p == "/api/groups":
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                gid = f"{SELF_IP}-{uuid.uuid4().hex[:6]}"
                members = [m for m in body["members"] if m != SELF_IP] + [SELF_IP]
                db_exec("INSERT INTO groups(gid,name,members,creator) VALUES(?,?,?,?)",
                        (gid, body["name"], json.dumps(members), SELF_IP))
                inv = {"gid": gid, "name": body["name"], "members": members,
                       "creator": SELF_IP, "creator_name": SELF_NAME}
                for m in members:
                    if m != SELF_IP:
                        with DEV_LOCK:
                            dev = DEVICES.get(m)
                        if dev:
                            threading.Thread(target=http_json,
                                             args=(f"http://{dev['host']}:{dev['port']}/api/group_invite",
                                                   inv), daemon=True).start()
                self._json({"gid": gid})
            elif p == "/api/group_invite":
                payload = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                recv_group_invite(payload)
                self._json({"ok": True})
            else:
                self._json({"err": "not found"}, 404)
        except Exception as e:
            self._json({"err": str(e)}, 500)


def start_mdns():
    from zeroconf import Zeroconf, ServiceInfo, ServiceBrowser
    zc = Zeroconf()

    def info_from(z, t, name):
        si = z.get_service_info(t, name, timeout=2000)
        if not si or not si.addresses:
            return
        ip = socket.inet_ntoa(si.addresses[0])
        with DEV_LOCK:
            DEVICES[ip] = {"name": (si.properties.get(b"name") or b"").decode() or f"设备{ip.split('.')[-1]}",
                           "host": ip, "port": si.port, "last_seen": time.time()}

    class L:
        def add_service(self, z, t, name):
            threading.Thread(target=info_from, args=(z, t, name), daemon=True).start()

        def update_service(self, z, t, name):
            threading.Thread(target=info_from, args=(z, t, name), daemon=True).start()

        def remove_service(self, z, t, name):
            pass

    ServiceBrowser(zc, MDNS_TYPE, L())
    si = ServiceInfo(MDNS_TYPE, f"{SELF_NAME}.{MDNS_TYPE}", port=SELF_PORT,
                     properties={"name": SELF_NAME}, parsed_addresses=[SELF_IP])
    try:
        zc.register_service(si)
    except Exception as e:
        print(f"[mdns] 注册失败: {e}")
    return zc


def main():
    for pe in ARGS["peer"]:
        host, port = pe.rsplit(":", 1)
        with DEV_LOCK:
            DEVICES[host] = {"name": f"设备{host.split('.')[-1]}", "host": host,
                             "port": int(port), "last_seen": time.time()}
    zc = start_mdns() if not ARGS["no_mdns"] else None
    threading.Thread(target=watchdog, daemon=True).start()
    srv = ThreadingHTTPServer(("0.0.0.0", SELF_PORT), Handler)
    print(f"[webTran] {SELF_NAME} @ {SELF_IP}:{SELF_PORT}  UI: http://localhost:{SELF_PORT}")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        if zc:
            zc.close()


if __name__ == "__main__":
    main()
