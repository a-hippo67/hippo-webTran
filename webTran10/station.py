#!/usr/bin/env python3
# hippo-webTran v1.0 基站（station）
# 一台电脑当服务器：持续 mDNS 广播 + HTTP 中心 API + 全量历史 + 文件保管。
# 其他设备不当服务器：只上行 POST（join/send/ack/groups）、下行 GET（poll/file）。
#
# API（loopback 来源且带 hinted_ip 时用 hinted，供本机/测试多客户端）：
#   GET  /api/me                              基站身份 {ip,name,port,net_id,role:"station"}
#   POST /api/join   {name, hinted_ip?}       设备上线 → {ip, net_id}
#   POST /api/send   {to, type, text, filename, filesize, msg_id, from_name, hinted_ip?}
#                                             to=IP 或 g:gid；为每个接收者入一行 status=pending
#   POST /api/send_file?to=&type=&filename=&filesize=&msg_id=&from_name=&hinted_ip=  +裸字节
#   POST /api/ack    {msg_id, peer}           接收方拉到后确认 → status=done
#   GET  /api/poll?ip=&after=                  inbox(新收) + outbox(自己发的状态) + groups
#   GET  /api/file/<fid>                       文件字节
#   GET  /api/groups?ip=                       我所在的群
#   POST /api/groups  {name, members, creator_name, hinted_ip?}   建群（基站代发系统消息）
import json, os, socket, sqlite3, sys, threading, time, uuid
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse, parse_qs

APP = Path(__file__).resolve().parent
PORT_DEFAULT = 1246
MDNS_TYPE = "_hippowebtran10._tcp.local."
ACK_TIMEOUT = 6  # 客户端侧超时用；基站只管入库与状态

ARGS = {"port": PORT_DEFAULT, "ip": None, "name": None, "no_mdns": False, "datadir": None}
for a in sys.argv[1:]:
    if a == "--no-mdns":
        ARGS["no_mdns"] = True
    elif a.startswith("--port="):
        ARGS["port"] = int(a.split("=", 1)[1])
    elif a.startswith("--ip="):
        ARGS["ip"] = a.split("=", 1)[1]
    elif a.startswith("--name="):
        ARGS["name"] = a.split("=", 1)[1]
    elif a.startswith("--datadir="):
        ARGS["datadir"] = a.split("=", 1)[1]


def detect_ip():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        return s.getsockname()[0]
    except Exception:
        return "127.0.0.1"
    finally:
        s.close()


SELF_IP = ARGS["ip"] or detect_ip()
SELF_NAME = ARGS["name"] or (os.getlogin() + SELF_IP.split(".")[-1])
SELF_PORT = ARGS["port"]


def compute_netid():
    """不同局域网环境隔离：公网出口 IP 优先，失败回退子网前缀。"""
    try:
        with urllib.request.urlopen("https://api.ipify.org", timeout=3) as r:
            pub = r.read().decode().strip()
        if pub:
            return pub
    except Exception:
        pass
    return SELF_IP.rsplit(".", 1)[0]


NET_ID = compute_netid()

DATA = Path(ARGS["datadir"]) if ARGS["datadir"] else APP / "data" / NET_ID
FILES = DATA / "files"
for d in (DATA, FILES):
    d.mkdir(parents=True, exist_ok=True)

DB_LOCK = threading.Lock()


def db_exec(sql, args=()):
    with DB_LOCK, sqlite3.connect(DATA / "chat.db") as c:
        c.execute(sql, args)


def db_query(sql, args=()):
    with DB_LOCK, sqlite3.connect(DATA / "chat.db") as c:
        c.row_factory = sqlite3.Row
        return [dict(r) for r in c.execute(sql, args).fetchall()]


def init_db():
    db_exec("""CREATE TABLE IF NOT EXISTS messages(
    id INTEGER PRIMARY KEY AUTOINCREMENT, peer TEXT, from_ip TEXT, from_name TEXT,
    type TEXT, text TEXT, filename TEXT, file_id TEXT, filesize INTEGER DEFAULT 0,
    msg_id TEXT, status TEXT DEFAULT 'pending', ts REAL)""")
    db_exec("CREATE UNIQUE INDEX IF NOT EXISTS ix_msg ON messages(msg_id, peer)")
    db_exec("""CREATE TABLE IF NOT EXISTS groups(
    gid TEXT PRIMARY KEY, name TEXT, members TEXT, creator TEXT)""")
    db_exec("""CREATE TABLE IF NOT EXISTS devices(
    ip TEXT PRIMARY KEY, name TEXT, last_seen REAL)""")


init_db()


def members_of(gid):
    rows = db_query("SELECT members FROM groups WHERE gid=?", (gid,))
    return json.loads(rows[0]["members"]) if rows else []


def targets_for(to, sender):
    if to.startswith("g:"):
        return [m for m in members_of(to[2:]) if m != sender]
    return [to]


def inbox_for(ip, after):
    out = []
    for g in db_query("SELECT * FROM groups"):
        if ip in json.loads(g["members"]):
            out += db_query("SELECT * FROM messages WHERE peer=? AND id>? ORDER BY id",
                            ("g:" + g["gid"], after))
    out += db_query("SELECT * FROM messages WHERE peer=? AND id>? ORDER BY id", (ip, after))
    out.sort(key=lambda r: r["id"])
    return out


class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *a):
        pass

    def _client_ip(self, hinted):
        addr = self.client_address[0]
        # loopback 来源：本机浏览器/客户端/测试（测试带 hinted_ip 区分多实例）
        if addr.startswith("127."):
            return hinted or SELF_IP
        return addr

    def _head(self, code, ctype, length):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(length))
        self.send_header("Connection", "close")
        self.end_headers()

    def _send(self, code, obj):
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self._head(code, "application/json; charset=utf-8", len(data))
        self.wfile.write(data)

    def _raw(self, code, data, ctype="application/octet-stream"):
        self._head(code, ctype, len(data))
        self.wfile.write(data)

    def _body(self):
        return self.rfile.read(int(self.headers.get("Content-Length", 0)))

    def do_GET(self):
        p, q = urlparse(self.path).path, parse_qs(urlparse(self.path).query)
        try:
            if p == "/" or p == "/web":
                # 网页版客户端：给 MacOS / Linux / iOS 等没有专用客户端的系统用
                self._raw(200, (APP / "web.html").read_bytes(), "text/html; charset=utf-8")
            elif p == "/admin":
                self._raw(200, admin_page().encode("utf-8"), "text/html; charset=utf-8")
            elif p == "/api/history":
                ip = q.get("ip", [""])[0]
                peer = q.get("peer", [""])[0]
                rows = db_query("SELECT * FROM messages WHERE (from_ip=? AND peer=?) OR (peer=? AND from_ip=?)",
                                (ip, peer, ip, peer))
                self._send(200, rows)
            elif p == "/api/me":
                self._send(200, {"ip": SELF_IP, "name": SELF_NAME, "port": SELF_PORT,
                                 "net_id": NET_ID, "role": "station"})
            elif p == "/api/poll":
                ip = q.get("ip", [""])[0]
                after = int(q.get("after", ["0"])[0])
                if ip:
                    db_exec("INSERT INTO devices(ip,name,last_seen) VALUES(?,?,?) "
                            "ON CONFLICT(ip) DO UPDATE SET last_seen=excluded.last_seen",
                            (ip, "", time.time()))
                outbox = db_query("SELECT msg_id,peer,status FROM messages WHERE from_ip=? LIMIT 1000", (ip,))
                devs = db_query("SELECT ip,name,last_seen FROM devices WHERE ip!=? ORDER BY last_seen DESC", (ip,))
                self._send(200, {"inbox": inbox_for(ip, after), "outbox": outbox, "devices": devs,
                                 "groups": [g for g in db_query("SELECT * FROM groups")
                                            if ip in json.loads(g["members"])],
                                 "net_id": NET_ID, "now": time.time()})
            elif p.startswith("/api/file/"):
                f = FILES / Path(p).name
                if f.is_file():
                    self._raw(200, f.read_bytes())
                else:
                    self._send(404, {"err": "no file"})
            elif p == "/api/groups":
                ip = q.get("ip", [""])[0]
                self._send(200, [g for g in db_query("SELECT * FROM groups")
                                 if ip in json.loads(g["members"])])
            else:
                self._send(404, {"err": "not found"})
        except Exception as e:
            self._send(500, {"err": str(e)})

    def do_POST(self):
        p, q = urlparse(self.path).path, parse_qs(urlparse(self.path).query)
        try:
            if p == "/api/join":
                j = json.loads(self._body().decode("utf-8"))
                ip = self._client_ip(j.get("hinted_ip", ""))
                db_exec("INSERT INTO devices(ip,name,last_seen) VALUES(?,?,?) "
                        "ON CONFLICT(ip) DO UPDATE SET name=excluded.name, last_seen=excluded.last_seen",
                        (ip, j.get("name") or ip, time.time()))
                self._send(200, {"ip": ip, "net_id": NET_ID, "station": SELF_NAME})
            elif p == "/api/send":
                j = json.loads(self._body().decode("utf-8"))
                self._store_message(self._client_ip(j.get("hinted_ip", "")), j.get("to", ""), j, None)
                self._send(200, {"ok": True})
            elif p == "/api/send_file":
                meta = {k: v[0] for k, v in q.items()}
                self._store_message(self._client_ip(meta.get("hinted_ip", "")),
                                    meta.get("to", ""), meta, self._body())
                self._send(200, {"ok": True})
            elif p == "/api/ack":
                j = json.loads(self._body().decode("utf-8"))
                db_exec("UPDATE messages SET status='done' WHERE msg_id=? AND peer=?",
                        (j.get("msg_id", ""), j.get("peer", "")))
                self._send(200, {"ok": True})
            elif p == "/api/groups":
                j = json.loads(self._body().decode("utf-8"))
                sender = self._client_ip(j.get("hinted_ip", ""))
                gid = sender + "-" + uuid.uuid4().hex[:6]
                members = [m for m in j.get("members", []) if m != sender]
                members.append(sender)
                db_exec("INSERT OR REPLACE INTO groups(gid,name,members,creator) VALUES(?,?,?,?)",
                        (gid, j.get("name", "群聊"), json.dumps(members), sender))
                for m in members:  # 基站代发系统消息，成员拉取可见；creator 本地自记
                    if m == sender:
                        continue
                    db_exec("INSERT INTO messages(peer,from_ip,from_name,type,text,msg_id,status,ts) "
                            "VALUES(?,?,?,?,?,?,?,?)",
                            ("g:" + gid, sender, j.get("creator_name", ""), "system",
                             f"你被邀请加入群「{j.get('name','群聊')}」",
                             uuid.uuid4().hex[:16], "pending", time.time()))
                self._send(200, {"gid": gid})
            else:
                self._send(404, {"err": "not found"})
        except Exception as e:
            self._send(500, {"err": str(e)})

    def _store_message(self, sender, to, meta, blob):
        fid = ""
        if blob is not None:
            fid = meta.get("msg_id") or uuid.uuid4().hex[:16]
            (FILES / fid).write_bytes(blob)
        # 群消息保留 g:gid 归属（接收方靠它分组）；私聊 peer=接收者
        peer_key = to if to.startswith("g:") else None
        for t in targets_for(to, sender):
            db_exec("""INSERT OR REPLACE INTO messages(peer,from_ip,from_name,type,text,
                       filename,file_id,filesize,msg_id,status,ts) VALUES(?,?,?,?,?,?,?,?,?,?,?)""",
                    (peer_key or t, sender, meta.get("from_name", ""), meta.get("type", "text"),
                     meta.get("text", ""), meta.get("filename", ""), fid,
                     int(meta.get("filesize") or (len(blob) if blob else 0)),
                     meta.get("msg_id", ""), "pending", float(meta.get("ts") or time.time())))


def admin_page():
    """网页管理页：连接者局域网 IP / 名称 / 最后在线 / 所在群。浏览器开 http://基站IP:1246/"""
    import html as H_
    rows = ""
    for d in db_query("SELECT * FROM devices ORDER BY last_seen DESC"):
        gs = ", ".join(g["name"] for g in db_query("SELECT * FROM groups")
                       if d["ip"] in json.loads(g["members"])) or "—"
        ago = f"{time.time() - d['last_seen']:.0f}s 前" if d["last_seen"] else "—"
        online = "🟢" if d["last_seen"] and time.time() - d["last_seen"] < 5 else "⚪"
        rows += (f"<tr><td>{H_.escape(d['ip'])}</td><td>{H_.escape(d['name'] or '')}</td>"
                 f"<td>{online} {ago}</td><td>{H_.escape(gs)}</td></tr>")
    return f"""<!DOCTYPE html><html><head><meta charset="utf-8">
<title>hippo-webTran 基站</title><meta http-equiv="refresh" content="3">
<style>body{{font-family:system-ui;background:#f4f5f7;margin:40px}}
table{{border-collapse:collapse;background:#fff;box-shadow:0 1px 4px rgba(0,0,0,.12)}}
td,th{{padding:10px 18px;border-bottom:1px solid #eee;text-align:left}}
h1{{font-size:20px}} .muted{{color:#888;font-size:13px}}</style></head><body>
<h1> hippo-webTran 基站 · {H_.escape(SELF_NAME)}</h1>
<p class="muted">net_id={H_.escape(NET_ID)} · 监听 {SELF_IP}:{SELF_PORT} · 3 秒自动刷新</p>
<table><tr><th>局域网 IP</th><th>设备名</th><th>最后在线</th><th>所在群</th></tr>{rows}</table>
</body></html>"""


def start_mdns():
    from zeroconf import Zeroconf, ServiceInfo
    si = ServiceInfo(MDNS_TYPE, f"{SELF_NAME}.{MDNS_TYPE}", port=SELF_PORT,
                     properties={"net_id": NET_ID, "name": SELF_NAME},
                     parsed_addresses=[SELF_IP])
    zc = Zeroconf()
    zc.register_service(si)  # 注册即持续广播，进程存活期间有效
    return zc, si


def main():
    srv = ThreadingHTTPServer(("0.0.0.0", SELF_PORT), H)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    zc = None
    if not ARGS["no_mdns"]:
        zc, info = start_mdns()
        print(f"[station] mDNS 广播 {SELF_NAME} @ {SELF_IP}:{SELF_PORT} net_id={NET_ID}")
    print(f"[station] 就绪 http://{SELF_IP}:{SELF_PORT}  data={DATA}")
    try:
        while True:
            time.sleep(3600)
    except KeyboardInterrupt:
        pass
    finally:
        if zc:
            zc.unregister_service(info)
            zc.close()
        srv.shutdown()


if __name__ == "__main__":
    main()
