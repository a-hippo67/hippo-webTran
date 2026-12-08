#!/usr/bin/env python3
# hippo-webTran v1.0 客户端逻辑层（无 GUI）
# 不当服务器：不监听端口。mDNS 发现基站 → join → POST 上行 / GET 轮询拉取。
# 本地 SQLite 只存元数据历史（dir=out/in）；文件本体不复制（file 落下载文件夹，
# image/video 内存缓存预览，src 留原路径）。
import json, os, socket, sqlite3, threading, time, uuid
import urllib.request
from pathlib import Path
from urllib.parse import urlencode

MDNS_TYPE = "_hippowebtran10._tcp.local."
ACK_TIMEOUT = 6


def _opener():
    return urllib.request.build_opener(urllib.request.ProxyHandler({}))  # 局域网直连不走系统代理


OPENER = _opener()


def discover_stations(timeout=4.0):
    """mDNS 浏览基站，返回 [{name, ip, port, net_id}]"""
    from zeroconf import Zeroconf, ServiceBrowser
    found = []

    class L:
        def add_service(self, zc, t, name):
            si = zc.get_service_info(t, name, 2500)
            if si and si.addresses:
                ip = socket.inet_ntoa(si.addresses[0])
                props = si.properties or {}
                nid = (props.get(b"net_id") or b"").decode()
                found.append({"name": (props.get(b"name") or name.encode()).decode(),
                              "ip": ip, "port": si.port, "net_id": nid})

        def update_service(self, *a):
            pass

        def remove_service(self, *a):
            pass

    zc = Zeroconf()
    ServiceBrowser(zc, MDNS_TYPE, L())
    deadline = time.time() + timeout
    while time.time() < deadline and not found:
        time.sleep(0.2)
    zc.close()
    return found


def hinted_ip():
    """本机局域网 IP：基站据此区分本机多客户端/测试实例（loopback 时）。"""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        return s.getsockname()[0]
    except Exception:
        return "127.0.0.1"
    finally:
        s.close()


class Client:
    def __init__(self, base, datadir, name=None, hinted=None):
        self.base = base.rstrip("/")
        self.data = Path(datadir)
        (self.data / "cache").mkdir(parents=True, exist_ok=True)
        self.hinted = hinted or hinted_ip()   # 基站视角的本机 IP（loopback/测试时显式给）
        self.name = name or (os.getlogin() + self.hinted.split(".")[-1])
        self.ip = ""            # 基站视角的本机 IP（join 后确定）
        self.net_id = ""
        self.after = 0          # inbox 拉取水位
        self.blobs = {}         # fid -> bytes（image/video 预览缓存）
        self.devices = []       # 基站返回的其他设备 [{ip,name,last_seen}]
        self.on_message = None  # 回调（GUI 绑定）
        self.on_status = None
        self._stop = threading.Event()
        self._lock = threading.Lock()
        self._db_init()
        self._restore_watermark()

    # ---- 本地历史 ----
    def _db_init(self):
        with sqlite3.connect(self.data / "chat.db") as c:
            c.execute("""CREATE TABLE IF NOT EXISTS messages(
                id INTEGER PRIMARY KEY AUTOINCREMENT, peer TEXT, dir TEXT, from_ip TEXT,
                from_name TEXT, type TEXT, text TEXT, filename TEXT, file_id TEXT,
                filesize INTEGER DEFAULT 0, src TEXT DEFAULT '', msg_id TEXT,
                status TEXT DEFAULT 'done', ts REAL)""")
            c.execute("CREATE TABLE IF NOT EXISTS groups(gid TEXT PRIMARY KEY, name TEXT, members TEXT)")
            c.execute("CREATE TABLE IF NOT EXISTS kv(k TEXT PRIMARY KEY, v TEXT)")

    def _kv(self, k, v=None):
        with sqlite3.connect(self.data / "chat.db") as c:
            if v is None:
                r = c.execute("SELECT v FROM kv WHERE k=?", (k,)).fetchone()
                return r[0] if r else ""
            c.execute("INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)", (k, str(v)))

    def _restore_watermark(self):
        self.after = int(self._kv("after") or 0)

    def db_exec(self, sql, args=()):
        with self._lock, sqlite3.connect(self.data / "chat.db") as c:
            c.execute(sql, args)

    def db_query(self, sql, args=()):
        with self._lock, sqlite3.connect(self.data / "chat.db") as c:
            c.row_factory = sqlite3.Row
            return [dict(r) for r in c.execute(sql, args).fetchall()]

    def messages(self, peer):
        return self.db_query("SELECT * FROM messages WHERE peer=? ORDER BY id LIMIT 500", (peer,))

    def groups(self):
        return self.db_query("SELECT * FROM groups")

    def group_members(self, gid):
        for g in self.groups():
            if g["gid"] == gid:
                return json.loads(g["members"])
        return []

    # ---- HTTP ----
    def _get(self, path):
        req = urllib.request.Request(self.base + path)
        with OPENER.open(req, timeout=15) as r:
            return json.loads(r.read().decode("utf-8"))

    def _post(self, path, obj=None, raw=None):
        if raw is not None:
            req = urllib.request.Request(self.base + path, data=raw, method="POST")
        else:
            req = urllib.request.Request(self.base + path,
                                         data=json.dumps(obj).encode("utf-8"), method="POST",
                                         headers={"Content-Type": "application/json"})
        with OPENER.open(req, timeout=60 if raw else 15) as r:
            return json.loads(r.read().decode("utf-8"))

    # ---- 生命周期 ----
    def join(self):
        me = self._post("/api/join", {"name": self.name, "hinted_ip": self.hinted})
        self.ip = me["ip"]
        self.net_id = me["net_id"]
        return me

    def start_polling(self):
        threading.Thread(target=self._poll_loop, daemon=True, name="webtran-poll").start()

    def stop(self):
        self._stop.set()

    # ---- 上行 ----
    def send_text(self, to, typ, text, filename="", filesize=0):
        msg_id = uuid.uuid4().hex[:16]
        ts = time.time()
        self.db_exec("""INSERT INTO messages(peer,dir,from_ip,from_name,type,text,filename,
                       file_id,filesize,src,msg_id,status,ts) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                     (to, "out", self.ip, self.name, typ, text, filename, "", filesize,
                      "", msg_id, "pending", ts))
        self._post("/api/send", {"to": to, "type": typ, "text": text, "filename": filename,
                                 "filesize": filesize, "msg_id": msg_id,
                                 "from_name": self.name, "hinted_ip": self.hinted, "ts": ts})
        return msg_id

    def send_file(self, to, typ, filename, data, src=""):
        msg_id = uuid.uuid4().hex[:16]
        ts = time.time()
        self.db_exec("""INSERT INTO messages(peer,dir,from_ip,from_name,type,text,filename,
                       file_id,filesize,src,msg_id,status,ts) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                     (to, "out", self.ip, self.name, typ, "", filename, "", len(data),
                      src, msg_id, "pending", ts))
        q = urlencode({"to": to, "type": typ, "filename": filename, "filesize": len(data),
                       "msg_id": msg_id, "from_name": self.name,
                       "hinted_ip": self.hinted, "ts": ts})
        self._post(f"/api/send_file?{q}", raw=data)
        return msg_id

    def retry(self, row):
        """重试：同 msg_id 重推（基站 INSERT OR REPLACE 覆盖，状态回 pending）"""
        data = None
        if row["type"] == "file" or row["type"] == "image" or row["type"] == "video":
            if row["src"] and Path(row["src"]).is_file():
                data = Path(row["src"]).read_bytes()
            elif row["file_id"] in self.blobs:
                data = self.blobs[row["file_id"]]
        self.db_exec("UPDATE messages SET status='pending', ts=? WHERE id=?",
                     (time.time(), row["id"]))
        if data is None:
            self._post("/api/send", {"to": row["peer"], "type": row["type"], "text": row["text"],
                                     "filename": row["filename"], "filesize": row["filesize"],
                                     "msg_id": row["msg_id"], "from_name": self.name,
                                     "hinted_ip": self.hinted, "ts": time.time()})
        else:
            q = urlencode({"to": row["peer"], "type": row["type"], "filename": row["filename"],
                           "filesize": len(data), "msg_id": row["msg_id"],
                           "from_name": self.name, "hinted_ip": self.hinted, "ts": time.time()})
            self._post(f"/api/send_file?{q}", raw=data)

    def create_group(self, name, members):
        r = self._post("/api/groups", {"name": name, "members": members,
                                       "creator_name": self.name, "hinted_ip": self.hinted})
        gid = r["gid"]
        self.db_exec("INSERT OR REPLACE INTO groups(gid,name,members) VALUES(?,?,?)",
                     (gid, name, json.dumps(members + [self.ip])))
        return gid

    def fetch_file(self, fid):
        req = urllib.request.Request(f"{self.base}/api/file/{fid}")
        with OPENER.open(req, timeout=120) as r:
            return r.read()

    def downloads_dir(self):
        d = Path(os.environ.get("WEBTRAN_DL_DIR") or (Path.home() / "Downloads"))
        d.mkdir(parents=True, exist_ok=True)
        return d

    # ---- 下行轮询 ----
    def _poll_loop(self):
        while not self._stop.is_set():
            try:
                self.poll_once()
            except Exception:
                pass
            self._stop.wait(1.2)

    def poll_once(self):
        r = self._get(f"/api/poll?ip={self.ip}&after={self.after}")
        for m in r["inbox"]:
            self._store_inbox(m)
            self.after = max(self.after, m["id"])
        for o in r["outbox"]:
            self.db_exec("UPDATE messages SET status=? WHERE msg_id=? AND peer=? AND dir='out'",
                         (o["status"], o["msg_id"], o["peer"]))
        self.devices = r.get("devices", [])
        self._kv("after", self.after)
        for m in r["inbox"]:
            try:
                self._post("/api/ack", {"msg_id": m["msg_id"], "peer": m["peer"]})
            except Exception:
                pass
        if self.on_message:
            self.on_message()

    def _store_inbox(self, m):
        # 收件去重（重装/水位重置后重拉不会重复入库；与 Android 端 hasInbox 一致）
        if m.get("msg_id"):
            dup = self.db_query("SELECT 1 FROM messages WHERE msg_id=? AND dir='in'",
                                (m["msg_id"],))
            if dup:
                return
        # 基站行的 peer 是接收目标；客户端本地会话 peer 用发送方（群聊用 g:gid）
        peer = m["peer"] if m["peer"].startswith("g:") else m["from_ip"]
        fid = m["file_id"] or ""
        if fid and m["type"] in ("image", "video"):
            try:
                self.blobs[fid] = self.fetch_file(fid)
            except Exception:
                pass
        elif fid and m["type"] == "file":
            try:
                data = self.fetch_file(fid)
                dd = self.downloads_dir()
                fn = dd / (m["filename"] or "webTran_file")
                i, stem, ext = 1, fn.stem, fn.suffix
                while fn.exists():
                    fn = dd / f"{stem}({i}){ext}"
                    i += 1
                fn.write_bytes(data)
            except Exception:
                pass
        self.db_exec("""INSERT INTO messages(peer,dir,from_ip,from_name,type,text,filename,
                       file_id,filesize,src,msg_id,status,ts) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                     (peer, "in", m["from_ip"], m["from_name"], m["type"], m["text"],
                      m["filename"], fid, m["filesize"], "", m["msg_id"], "done", m["ts"]))

    def expire(self, before_ts):
        self.db_exec("UPDATE messages SET status='failed' WHERE dir='out' AND status='pending' AND ts<?",
                     (before_ts,))
