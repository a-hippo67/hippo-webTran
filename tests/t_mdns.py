# -*- coding: utf-8 -*-
"""mDNS 冒烟：启动一个真实实例（mDNS 开启），验证服务注册且能被浏览到。"""
import os, subprocess, sys, time, tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PY = sys.executable
TMP = Path(tempfile.mkdtemp(prefix="webtran_mdns_"))
env = dict(os.environ, WEBTRAN_DL_DIR=str(TMP), PYTHONIOENCODING="utf-8")

p = subprocess.Popen([PY, str(ROOT / "main.py"), "--ip=127.0.0.1", "--port=8603",
                      "--name=MDNStest"], cwd=str(ROOT), env=env,
                     stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
time.sleep(1.5)

from zeroconf import Zeroconf, ServiceBrowser

found = []


class L:
    def add_service(self, zc, t, name):
        si = zc.get_service_info(t, name, 1500)
        if si:
            found.append(name)

    def update_service(self, *a):
        pass

    def remove_service(self, *a):
        pass


z = Zeroconf()
ServiceBrowser(z, "_hippowebtran._tcp.local.", L())
time.sleep(4)
z.close()
p.terminate()
try:
    p.wait(timeout=5)
except Exception:
    p.kill()
print(f"FOUND {len(found)}")
sys.exit(0 if found else 1)
