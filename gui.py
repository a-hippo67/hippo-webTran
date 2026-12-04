# -*- coding: utf-8 -*-
"""hippo-webTran 桌面客户端（PySide6）。用法：
   python gui.py --server=http://127.0.0.1:1246
   输入框以 # 开头 = Markdown 发送。"""
import json, sys, time, urllib.request, urllib.parse
from pathlib import Path

from PySide6.QtCore import Qt, QTimer, QUrl
from PySide6.QtGui import QPixmap, QFont
from PySide6.QtMultimedia import QMediaPlayer, QAudioOutput
from PySide6.QtMultimediaWidgets import QVideoWidget
from PySide6.QtWidgets import (
    QApplication, QMainWindow, QWidget, QListWidget, QVBoxLayout, QHBoxLayout,
    QLabel, QLineEdit, QPushButton, QFileDialog, QScrollArea, QDialog,
    QCheckBox, QTextBrowser, QMessageBox, QInputDialog, QMenu)

API = "http://127.0.0.1:1246"
for a in sys.argv[1:]:
    if a.startswith("--server="):
        API = a.split("=", 1)[1]

IMG_EXT = {"png", "jpg", "jpeg", "gif", "webp", "bmp"}
VID_EXT = {"mp4", "webm", "mkv", "avi", "mov"}
MD_EXT = {"md", "markdown"}

BUBBLE_ME = "background:#3b82f6;color:#fff;border-radius:10px;padding:8px;"
BUBBLE_OTHER = "background:#ffffff;border-radius:10px;padding:8px;"


def get_json(path):
    with urllib.request.urlopen(API + path, timeout=5) as r:
        return json.loads(r.read().decode("utf-8"))


def post_json(path, obj):
    req = urllib.request.Request(API + path, data=json.dumps(obj).encode("utf-8"),
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.loads(r.read().decode("utf-8"))


def post_raw(path, data):
    req = urllib.request.Request(API + path, data=data, method="POST")
    with urllib.request.urlopen(req, timeout=60) as r:
        return json.loads(r.read().decode("utf-8"))


class VideoWindow(QDialog):
    def __init__(self, url, parent=None):
        super().__init__(parent)
        self.setWindowTitle("视频预览")
        self.resize(800, 520)
        self.player = QMediaPlayer(self)
        self.audio = QAudioOutput(self)
        self.player.setAudioOutput(self.audio)
        self.video = QVideoWidget(self)
        lay = QVBoxLayout(self)
        lay.addWidget(self.video)
        btn = QPushButton("关闭")
        btn.clicked.connect(self.close)
        lay.addWidget(btn)
        self.player.setVideoOutput(self.video)
        self.player.setSource(QUrl(url))
        self.audio.setVolume(0.8)
        self.player.play()


class ImageWindow(QDialog):
    def __init__(self, url, parent=None):
        super().__init__(parent)
        self.setWindowTitle("图片预览")
        lab = QLabel(self)
        img = QPixmap()
        with urllib.request.urlopen(url, timeout=10) as r:
            img.loadFromData(r.read())
        lab.setPixmap(img)
        lab.resize(img.size())
        lay = QVBoxLayout(self)
        lay.addWidget(lab)
        self.resize(min(900, img.width()), min(650, img.height()))


class MdView(QTextBrowser):
    """Markdown 气泡"""
    def __init__(self, text, mine, parent=None):
        super().__init__(parent)
        self.setMarkdown(text)
        self.setOpenExternalLinks(True)
        self.setStyleSheet(
            (BUBBLE_ME if mine else BUBBLE_OTHER) + "border:none;")
        self.setFrameShape(QTextBrowser.NoFrame)
        self.setReadOnly(True)
        self.setLineWidth(0)
        doc_h = self.document().size().height()
        self.setFixedHeight(int(min(420, max(30, doc_h + 12))))
        self.setMaximumWidth(480)


class Bubble(QWidget):
    def __init__(self, row, win, parent=None):
        super().__init__(parent)
        mine = row["dir"] == "out"
        lay = QHBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        box = QVBoxLayout()
        box.setSpacing(2)
        if not mine:
            who = QLabel(f'{row["from_name"]} · {row["from_ip"]}')
            who.setStyleSheet("color:#9ca3af;font-size:11px;")
            box.addWidget(who)
        typ = row["type"]
        style = BUBBLE_ME if mine else BUBBLE_OTHER
        inner = QWidget()
        inner.setStyleSheet(style)
        il = QVBoxLayout(inner)
        il.setContentsMargins(6, 4, 6, 4)
        if typ == "text":
            t = QLabel(row["text"])
            t.setWordWrap(True)
            t.setMaximumWidth(460)
            t.setTextInteractionFlags(Qt.TextSelectableByMouse)
            il.addWidget(t)
        elif typ == "md":
            il.addWidget(MdView(row["text"], mine))
        elif typ == "image":
            lab = QLabel()
            img = QPixmap()
            try:
                with urllib.request.urlopen(f'{API}/api/file/{row["file_id"]}', timeout=10) as r:
                    img.loadFromData(r.read())
            except Exception:
                pass
            if not img.isNull():
                lab.setPixmap(img.scaledToWidth(280, Qt.SmoothTransformation))
                lab.setCursor(Qt.PointingHandCursor)

                def open_img(_=None, u=f'{API}/api/file/{row["file_id"]}'):
                    ImageWindow(u, win).exec()
                lab.mousePressEvent = open_img
            else:
                lab.setText("🖼 图片加载失败")
            il.addWidget(lab)
        elif typ == "video":
            b = QPushButton(f"▶ 播放视频 {row['filename']}")
            b.clicked.connect(lambda _=None, u=f'{API}/api/file/{row["file_id"]}':
                              VideoWindow(u, win).exec())
            il.addWidget(b)
        elif typ == "file":
            il.addWidget(QLabel(f"📄 {row['filename']}"))
            tip = QLabel(Bubble.meta_text(row))
            tip.setStyleSheet("font-size:11px;color:#6b7280;")
            tip.setTextInteractionFlags(Qt.TextSelectableByMouse)
            il.addWidget(tip)
            if row.get("dir") == "in":
                btn = QPushButton("另存为…")
                btn.clicked.connect(lambda _=None, fid=row["file_id"], fn=row["filename"]:
                                    Bubble.save_as(win, fid, fn))
                il.addWidget(btn)
        elif typ == "system":
            inner.setStyleSheet("")
            lab = QLabel(row["text"])
            lab.setStyleSheet("color:#9ca3af;font-size:12px;")
            lab.setAlignment(Qt.AlignCenter)
            il.addWidget(lab)
        box.addWidget(inner)
        # 发送失败（未收到 ensure）显示 ! → 忽略 / 重试 / 删除
        if mine and row.get("status") in ("failed", "pending"):
            mark = QPushButton("!" if row["status"] == "failed" else "…")
            mark.setFixedWidth(20)
            mark.setStyleSheet("background:#ef4444;color:#fff;border-radius:10px;font-weight:bold;" \
                               if row["status"] == "failed" else "background:#9ca3af;color:#fff;border-radius:10px;")
            mark.setToolTip("未收到接收确认" if row["status"] == "failed" else "等待确认中")
            mid = row["id"]
            mark.clicked.connect(lambda _=None, b=mark, i=mid: Bubble.show_menu(win, b, i))
            box.addWidget(mark)
        w = QWidget()
        w.setLayout(box)
        if mine:
            lay.addStretch(1)
            lay.addWidget(w)
        else:
            lay.addWidget(w)
            lay.addStretch(1)

    @staticmethod
    def meta_text(row):
        def fmt(n):
            n = int(n or 0)
            return f"{n/1048576:.1f}MB" if n >= 1048576 else f"{n/1024:.0f}KB" if n >= 1024 else f"{n}B"
        t = time.strftime("%m-%d %H:%M", time.localtime(row.get("ts") or 0))
        return f"{row.get('type','')} · {fmt(row.get('filesize'))} · {t}"

    @staticmethod
    def show_menu(win, button, mid):
        m = QMenu(win)
        m.addAction("忽略", lambda: post_json(f"/api/ignore?id={mid}", {}))
        m.addAction("重试", lambda: post_json(f"/api/retry?id={mid}", {}))
        m.addAction("删除", lambda: post_json(f"/api/delete?id={mid}", {}))
        m.exec(button.mapToGlobal(button.rect().bottomLeft()))

    @staticmethod
    def save_as(win, fid, fn):
        path, _ = QFileDialog.getSaveFileName(win, "保存文件", fn)
        if not path:
            return
        try:
            with urllib.request.urlopen(f"{API}/api/file/{fid}", timeout=60) as r:
                Path(path).write_bytes(r.read())
            QMessageBox.information(win, "webTran", "已保存")
        except Exception as e:
            QMessageBox.warning(win, "webTran", f"保存失败：{e}")


class GroupDialog(QDialog):
    def __init__(self, devices, parent=None):
        super().__init__(parent)
        self.setWindowTitle("新建群聊")
        self.devices = devices
        lay = QVBoxLayout(self)
        lay.addWidget(QLabel("群名称："))
        self.name = QLineEdit()
        lay.addWidget(self.name)
        lay.addWidget(QLabel("选择成员："))
        self.cbs = []
        for d in devices:
            cb = QCheckBox(f"{d['name']} ({d['ip']})")
            lay.addWidget(cb)
            self.cbs.append(cb)
        btn = QPushButton("创建")
        btn.clicked.connect(self.accept)
        lay.addWidget(btn)

    def result_members(self):
        return [d["ip"] for d, cb in zip(self.devices, self.cbs) if cb.isChecked()]


class ChatWindow(QMainWindow):
    def __init__(self):
        super().__init__()
        self.setWindowTitle("hippo-webTran")
        self.resize(960, 640)
        self.cur = None
        self.last_id = 0
        self.msg_sig = []
        self.groups = []

        central = QWidget()
        lay = QHBoxLayout(central)
        self.setCentralWidget(central)

        # 左侧
        side = QWidget()
        side.setFixedWidth(250)
        sl = QVBoxLayout(side)
        self.me_label = QLabel("加载中…")
        self.me_label.setStyleSheet("font-size:13px;")
        sl.addWidget(self.me_label)
        ng = QPushButton("+ 新建群聊")
        ng.clicked.connect(self.new_group)
        sl.addWidget(ng)
        self.list = QListWidget()
        self.list.itemClicked.connect(self.on_item)
        sl.addWidget(self.list, 1)
        lay.addWidget(side)

        # 右侧
        right = QVBoxLayout()
        self.title = QLabel("选择一个会话")
        self.title.setStyleSheet("font-weight:600;font-size:15px;padding:6px;")
        right.addWidget(self.title)
        self.scroll = QScrollArea()
        self.scroll.setWidgetResizable(True)
        self.msgs_host = QWidget()
        self.msgs_lay = QVBoxLayout(self.msgs_host)
        self.msgs_lay.setAlignment(Qt.AlignTop)
        self.msgs_lay.setSpacing(8)
        self.scroll.setWidget(self.msgs_host)
        right.addWidget(self.scroll, 1)
        bar = QHBoxLayout()
        att = QPushButton("📎 文件")
        att.clicked.connect(self.attach)
        bar.addWidget(att)
        self.input = QLineEdit()
        self.input.setPlaceholderText("输入消息…（# 开头 = Markdown）")
        self.input.returnPressed.connect(self.send)
        bar.addWidget(self.input, 1)
        sb = QPushButton("发送")
        sb.clicked.connect(self.send)
        bar.addWidget(sb)
        right.addLayout(bar)
        lay.addLayout(right, 1)

        QTimer.singleShot(100, self.load_me)
        self.t1 = QTimer(self)
        self.t1.timeout.connect(self.poll_msgs)
        self.t1.start(1200)
        self.t2 = QTimer(self)
        self.t2.timeout.connect(self.poll_lists)
        self.t2.start(2000)
        self.poll_lists()

    def load_me(self):
        me = get_json("/api/me")
        self.setWindowTitle(f"hippo-webTran — {me['name']}")
        self.me_label.setText(f"<b>{me['name']}</b><br>{me.get('uid', me['ip'])}<br>"
                              f"<span style='font-size:10px;color:#9ca3af'>局域网环境 {me.get('net_id','')}</span>")

    def poll_lists(self):
        try:
            devs = get_json("/api/devices")
            self.groups = get_json("/api/groups")
        except Exception:
            return
        self.list.clear()
        self.list.addItem("— 群聊 —")
        it = self.list.item(0)
        it.setFlags(Qt.NoItemFlags)
        for g in self.groups:
            self.list.addItem(f"👥 {g['name']}（{len(g['members'])}人）  g:{g['gid']}")
        self.list.addItem("— 局域网设备 —")
        it = self.list.item(self.list.count() - 1)
        it.setFlags(Qt.NoItemFlags)
        for d in devs:
            self.list.addItem(f"🖥 {d['name']}  {d['ip']}")

    def on_item(self, item):
        text = item.text()
        if text.startswith("g:") or "  g:" in text:
            self.open_chat("g:" + text.split("g:")[-1],
                           "群 · " + text.split("  g:")[0].replace("👥 ", ""))
        elif text.startswith("🖥 "):
            parts = text.rsplit("  ", 1)
            self.open_chat(parts[1], "与 " + parts[0].replace("🖥 ", "") + " 私聊")

    def open_chat(self, peer, title):
        self.cur = peer
        self.last_id = 0
        self.title.setText(title)
        self.clear_msgs()
        self.poll_msgs()

    def clear_msgs(self):
        while self.msgs_lay.count():
            it = self.msgs_lay.takeAt(0)
            if it.widget():
                it.widget().deleteLater()

    def poll_msgs(self):
        if not self.cur:
            return
        try:
            # 全量拉取：ACK 状态变化 / 重试 / 删除都要反映到 UI
            rows = get_json(f"/api/messages?peer={urllib.parse.quote(self.cur)}")
        except Exception:
            return
        sig = [(r["id"], r.get("status"), r.get("ack_count")) for r in rows]
        if sig != self.msg_sig:
            self.msg_sig = sig
            at_bottom = self.scroll.verticalScrollBar().value() >= \
                self.scroll.verticalScrollBar().maximum() - 40
            self.clear_msgs()
            for r in rows:
                self.msgs_lay.addWidget(Bubble(r, self))
                self.last_id = max(self.last_id, r["id"])
            if at_bottom:
                sb = self.scroll.verticalScrollBar()
                sb.setValue(sb.maximum())

    def send(self):
        t = self.input.text().strip()
        if not t or not self.cur:
            return
        self.input.setText("")
        if t.startswith("#"):
            post_json("/api/send", {"peer": self.cur, "type": "md", "text": t[1:]})
        else:
            post_json("/api/send", {"peer": self.cur, "type": "text", "text": t})
        self.poll_msgs()

    def attach(self):
        if not self.cur:
            return
        fn, _ = QFileDialog.getOpenFileName(self, "选择文件")
        if not fn:
            return
        ext = fn.rsplit(".", 1)[-1].lower() if "." in fn else ""
        if ext in MD_EXT:
            post_json("/api/send", {"peer": self.cur, "type": "md",
                                    "text": Path(fn).read_text(encoding="utf-8", errors="replace")})
        else:
            typ = "image" if ext in IMG_EXT else "video" if ext in VID_EXT else "file"
            post_raw(f"/api/send_file?peer={urllib.parse.quote(self.cur)}&type={typ}"
                     f"&filename={urllib.parse.quote(Path(fn).name)}"
                     f"&src={urllib.parse.quote(str(Path(fn).resolve()))}", Path(fn).read_bytes())
        self.poll_msgs()

    def new_group(self):
        try:
            devs = get_json("/api/devices")
        except Exception:
            devs = []
        if not devs:
            QMessageBox.warning(self, "webTran", "局域网内未发现其他设备")
            return
        dlg = GroupDialog(devs, self)
        if dlg.exec() != QDialog.Accepted:
            return
        name = dlg.name.text().strip()
        members = dlg.result_members()
        if not name or not members:
            return
        r = post_json("/api/groups", {"name": name, "members": members})
        self.poll_lists()
        self.open_chat("g:" + r["gid"], "群 · " + name)


def main():
    app = QApplication(sys.argv)
    w = ChatWindow()
    w.show()
    sys.exit(app.exec())


if __name__ == "__main__":
    main()
