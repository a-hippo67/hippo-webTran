#!/usr/bin/env python3
# hippo-webTran v1.0 客户端 GUI（PySide6）
# 本机不当服务器。可选 --station：本机兼当基站（起 station.py 子进程，同 datadir）。
# 用法:
#   python gui.py                  发现基站加入
#   python gui.py --base=http://192.168.1.5:1246   直连基站
#   python gui.py --station        本机当基站 + 客户端
import os, subprocess, sys, threading
from pathlib import Path

APP = Path(__file__).resolve().parent
sys.path.insert(0, str(APP))
ARGS = {"base": None, "station": False, "datadir": None}
for a in sys.argv[1:]:
    if a == "--station":
        ARGS["station"] = True
    elif a.startswith("--base="):
        ARGS["base"] = a.split("=", 1)[1]
    elif a.startswith("--datadir="):
        ARGS["datadir"] = a.split("=", 1)[1]

# exe 打包（PyInstaller onefile）下 __file__ 在临时目录，历史必须落 exe 旁
def _exe_dir():
    if getattr(sys, "frozen", False):
        return Path(sys.executable).resolve().parent
    return APP

EXE_DIR = _exe_dir()

from PySide6.QtCore import Qt, Signal
from PySide6.QtGui import QPixmap
from PySide6.QtWidgets import (QApplication, QWidget, QListWidget, QListWidgetItem,
                               QHBoxLayout, QVBoxLayout, QLineEdit, QPushButton,
                               QLabel, QScrollArea, QFileDialog, QMessageBox,
                               QInputDialog, QDialog, QCheckBox, QTextBrowser,
                               QPlainTextEdit)

import client as cl
STATION_PORT = 1246


def ensure_station():
    """--station: 本机起基站（同进程线程），返回 base url"""
    import station as st
    datadir = ARGS["datadir"] or str(EXE_DIR / "data")
    st.ARGS["datadir"] = datadir
    st.SELF_PORT = STATION_PORT
    st.DATA = Path(datadir) / st.NET_ID
    st.FILES = st.DATA / "files"
    for d in (st.DATA, st.FILES):
        d.mkdir(parents=True, exist_ok=True)
    st.init_db()
    from http.server import ThreadingHTTPServer
    srv = ThreadingHTTPServer(("0.0.0.0", STATION_PORT), st.H)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    threading.Thread(target=st.start_mdns, daemon=True).start()
    return f"http://{st.SELF_IP}:{STATION_PORT}"


def find_base():
    if ARGS["base"]:
        return ARGS["base"]
    if ARGS["station"]:
        return ensure_station()
    found = cl.discover_stations(timeout=5)
    if not found:
        return None
    return f"http://{found[0]['ip']}:{found[0]['port']}"


def get_json(url, timeout=15):
    import json, urllib.request
    op = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    with op.open(url, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8"))


class Bubble(QWidget):
    def __init__(self, row, win):
        super().__init__()
        self.row, self.win = row, win
        outer = QHBoxLayout(self)
        outer.setContentsMargins(4, 4, 4, 4)
        box = QVBoxLayout()
        w = QWidget()
        w.setStyleSheet("background:%s;border-radius:10px;padding:8px;" %
                        ("#dcf8c6" if row["dir"] == "out" else "#ffffff"))
        il = QVBoxLayout(w)
        il.setContentsMargins(0, 0, 0, 0)
        if row["dir"] == "in":
            who = QLabel(f"{row['from_name']} · {row['from_ip']}")
            who.setStyleSheet("color:#6b7280;font-size:11px;")
            il.addWidget(who)
        typ = row["type"]
        if typ == "image":
            lab = QLabel()
            data = win.client.blobs.get(row["file_id"])
            if data:
                pm = QPixmap()
                pm.loadFromData(data)
                lab.setPixmap(pm.scaledToWidth(240, Qt.SmoothTransformation))
            else:
                lab.setText("🖼 图片未缓存")
            il.addWidget(lab)
        elif typ == "video":
            b = QPushButton("▶ " + (row["filename"] or "视频"))
            b.clicked.connect(lambda: win.play_video(row["file_id"]))
            il.addWidget(b)
        elif typ == "file":
            il.addWidget(QLabel(f"📄 {row['filename']}"))
            tip = QLabel(f"{row['filesize']} 字节 · 已存下载文件夹")
            tip.setStyleSheet("font-size:11px;color:#6b7280;")
            il.addWidget(tip)
            btn = QPushButton("打开文件夹")
            btn.clicked.connect(lambda: os.startfile(str(cl.Client.downloads_dir(win.client))))
            il.addWidget(btn)
        elif typ == "system":
            lab = QLabel(row["text"])
            lab.setStyleSheet("color:#9ca3af;font-size:12px;")
            il.addWidget(lab)
        else:
            tb = QTextBrowser()
            tb.setOpenExternalLinks(True)
            if typ == "md":
                tb.setMarkdown(row["text"])
            else:
                tb.setPlainText(row["text"])
            tb.setStyleSheet("background:transparent;border:none;")
            # idealWidth() 在未布局时算出来极小（曾导致一行只放 4 个字），
            # 改为按最长文本的像素宽估算，下限 240 / 上限 420
            lines = (row["text"] or "").splitlines() or [""]
            wpx = max(tb.fontMetrics().horizontalAdvance(x) for x in lines) + 40
            tb.setFixedWidth(max(240, min(420, wpx)))
            il.addWidget(tb)
        st_lab = {"pending": "…", "failed": "!"}.get(row["status"], "")
        if row["dir"] == "out" and st_lab:
            fb = QPushButton(("! 未确认（点击处理）" if st_lab == "!" else "… 发送中"))
            fb.setStyleSheet("color:#dc2626;font-size:11px;border:none;background:transparent;")
            fb.clicked.connect(lambda: win.fail_menu(row))
            il.addWidget(fb)
        box.addWidget(w)
        outer.addLayout(box)
        if row["dir"] == "out":
            outer.addStretch(1)
        else:
            outer.insertStretch(0, 1)


IMG_EXT = {"png", "jpg", "jpeg", "gif", "webp", "bmp"}
VID_EXT = {"mp4", "webm", "mkv", "avi", "mov"}


class InputBox(QPlainTextEdit):
    """Enter 发送、Shift+Enter 换行"""
    def __init__(self, panel):
        super().__init__()
        self.panel = panel
        self.setPlaceholderText("消息（Enter 发送 · Shift+Enter 换行）")
        self.setFixedHeight(64)

    def keyPressEvent(self, ev):
        if ev.key() in (Qt.Key_Return, Qt.Key_Enter) and not (ev.modifiers() & Qt.ShiftModifier):
            self.panel.send()
            return
        super().keyPressEvent(ev)


class ChatPanel(QWidget):
    """右侧聊天区：气泡流 + 输入行"""
    def __init__(self, win):
        super().__init__()
        self.win = win
        v = QVBoxLayout(self)
        v.setContentsMargins(0, 0, 0, 0)
        self.scroll = QScrollArea()
        self.scroll.setWidgetResizable(True)
        inner = QWidget()
        self.lay = QVBoxLayout(inner)
        self.lay.addStretch(1)
        self.scroll.setWidget(inner)
        v.addWidget(self.scroll, 1)
        bar = QHBoxLayout()
        att = QPushButton("📎")
        att.setFixedWidth(40)
        att.clicked.connect(self.pick_file)
        bar.addWidget(att)
        self.md_check = QCheckBox("MD")
        self.md_check.setToolTip("勾选后按 Markdown 发送")
        bar.addWidget(self.md_check)
        self.input = InputBox(self)
        bar.addWidget(self.input, 1)
        send = QPushButton("发送")
        send.clicked.connect(self.send)
        bar.addWidget(send)
        v.addLayout(bar)

    def send(self):
        t = self.input.toPlainText().strip()
        if not t or not self.win.cur:
            return
        self.input.setPlainText("")
        if self.md_check.isChecked() or t.startswith("#"):
            typ = "md"
            if t.startswith("#") and not self.md_check.isChecked():
                t = t[1:]
        else:
            typ = "text"
        self.win.client.send_text(self.win.cur, typ, t)
        self.win.render()

    def pick_file(self):
        if not self.win.cur:
            return
        fn, _ = QFileDialog.getOpenFileName(self, "选择文件")
        if not fn:
            return
        p = Path(fn)
        ext = p.suffix.lstrip(".").lower()
        typ = "image" if ext in IMG_EXT else "video" if ext in VID_EXT else "file"
        self.win.client.send_file(self.win.cur, typ, p.name, p.read_bytes(), src=str(p))
        self.win.render()


class NetImgExt:  # noqa - 与 client 保持一致集合
    pass


class MainWindow(QWidget):
    refresh_sig = Signal()

    def __init__(self):
        super().__init__()
        base = find_base()
        if not base:
            QMessageBox.critical(None, "hippo-webTran", "未发现基站。\n请先在一台电脑上运行 station.py（或 gui.py --station）。")
            sys.exit(1)
        # 客户端数据固定放 local/ 子目录（--station 时与基站数据同根但隔离）
        data_root = Path(ARGS["datadir"] or EXE_DIR / "data")
        self.client = cl.Client(base, data_root / "local")
        me = self.client.join()
        self.client.start_polling()
        self.client.on_message = lambda: self.refresh_sig.emit()

        self.setWindowTitle(f"hippo-webTran v1.0 · {self.client.name} (uid={me['ip']}) · 基站 {base}")
        self.resize(900, 620)
        h = QHBoxLayout(self)
        left = QVBoxLayout()
        self.me_label = QLabel(f"<b>{self.client.name}</b><br>uid = {me['ip']}<br>net = {me['net_id']}")
        left.addWidget(self.me_label)
        self.sess_list = QListWidget()
        self.sess_list.itemClicked.connect(self.pick_sess)
        left.addWidget(self.sess_list, 1)
        newg = QPushButton("＋ 新建群聊")
        newg.clicked.connect(self.new_group)
        left.addWidget(newg)
        h.addLayout(left, 1)
        self.chat = ChatPanel(self)
        h.addWidget(self.chat, 3)

        self.cur = None
        self.sess_peers = {}   # list row -> peer
        self.last_sig = ""
        self.refresh_sig.connect(self.render)
        self.render()

    # ---- 会话列表 ----
    def render(self):
        self.client.expire(__import__("time").time() - cl.ACK_TIMEOUT)  # 6s 未确认 → failed
        cur_sel = self.cur
        self.sess_list.clear()
        self.sess_peers = {}
        for d in self.client.devices:
            it = QListWidgetItem(f"🖥 {d.get('name') or '设备'}  {d['ip']}")
            it.setData(Qt.UserRole, d["ip"])   # QListWidgetItem 不可哈希，不能用 dict key
            self.sess_list.addItem(it)
        for g in self.client.groups():
            n = len(__import__("json").loads(g["members"]))
            it = QListWidgetItem(f"👥 群·{g['name']} ({n}人)")
            it.setData(Qt.UserRole, "g:" + g["gid"])
            self.sess_list.addItem(it)
        for i in range(self.sess_list.count()):
            if self.sess_list.item(i).data(Qt.UserRole) == cur_sel:
                self.sess_list.setCurrentRow(i)
        if self.cur:
            self.render_chat()

    def render_chat(self):
        if not self.cur:
            return
        rows = self.client.messages(self.cur)
        sig = "|".join(f"{r['id']}:{r['status']}" for r in rows)
        if sig == self.last_sig:
            return
        self.last_sig = sig
        lay = self.chat.lay
        while lay.count() > 1:
            it = lay.takeAt(0)
            if it.widget():
                it.widget().deleteLater()
        for r in rows:
            lay.insertWidget(lay.count() - 1, Bubble(r, self))
        QApplication.processEvents()
        sb = self.chat.scroll.verticalScrollBar()
        sb.setValue(sb.maximum())

    def pick_sess(self, item):
        self.cur = item.data(Qt.UserRole)
        self.last_sig = ""
        self.render_chat()

    # ---- 失败三选一 ----
    def fail_menu(self, row):
        choice = QMessageBox.question(self, "未收到接收确认",
                                      f"消息「{(row['text'] or row['filename'])[:20]}…」未确认",
                                      QMessageBox.Ignore | QMessageBox.Retry | QMessageBox.Destructive)
        if choice == QMessageBox.Retry:
            self.client.retry(row)
        elif choice == QMessageBox.Destructive:
            self.client.db_exec("DELETE FROM messages WHERE id=?", (row["id"],))
        else:
            self.client.db_exec("UPDATE messages SET status='ignored' WHERE id=?", (row["id"],))
        self.last_sig = ""
        self.render_chat()

    def play_video(self, fid):
        data = self.client.blobs.get(fid)
        if not data:
            QMessageBox.information(self, "提示", "视频未缓存")
            return
        tmp = Path(self.client.data) / "cache" / f"v_{fid}.mp4"
        tmp.write_bytes(data)
        from PySide6.QtMultimediaWidgets import QVideoWidget
        from PySide6.QtMultimedia import QMediaPlayer, QAudioOutput
        d = QDialog(self)
        d.resize(640, 400)
        vw = QVideoWidget(d)
        lay = QVBoxLayout(d)
        lay.addWidget(vw)
        player = QMediaPlayer()
        player.setAudioOutput(QAudioOutput())
        from PySide6.QtCore import QUrl
        player.setSource(QUrl.fromLocalFile(str(tmp)))
        player.play()
        d.show()

    # ---- 建群 ----
    def new_group(self):
        devs = [d for d in self.client.devices if d["ip"] != self.client.ip]
        if not devs:
            QMessageBox.information(self, "提示", "暂无其他在线设备")
            return
        name, ok = QInputDialog.getText(self, "新建群聊", "群名称：")
        if not ok or not name.strip():
            return
        items = [f"{d.get('name') or d['ip']}  {d['ip']}" for d in devs]
        dlg = QDialog(self)
        dlg.setWindowTitle("选择成员")
        v = QVBoxLayout(dlg)
        boxes = [QCheckBox(t) for t in items]
        for b in boxes:
            v.addWidget(b)
        okb = QPushButton("创建")
        v.addWidget(okb)

        def do():
            members = [devs[i]["ip"] for i, b in enumerate(boxes) if b.isChecked()]
            if not members:
                return
            self.client.create_group(name.strip(), members)
            dlg.accept()
            self.last_sig = ""
            self.render()
        okb.clicked.connect(do)
        dlg.exec()


def main():
    app = QApplication(sys.argv)
    w = MainWindow()
    w.show()
    sys.exit(app.exec())


if __name__ == "__main__":
    main()
