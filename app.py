# -*- coding: utf-8 -*-
"""hippo-webTran 一体化入口：同进程起服务端 + 桌面客户端（PyInstaller 打包用）。"""
import threading

import main as server
import gui

gui.API = f"http://127.0.0.1:{server.SELF_PORT}"

t = threading.Thread(target=server.main, daemon=True)
t.start()

if __name__ == "__main__":
    gui.main()
