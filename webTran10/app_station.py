# PyInstaller --windowed（无控制台）下 sys.stdout/stderr 可能为 None，
# station.py 的 print 会抛 AttributeError 直接把进程带崩 → 先兜到 devnull。
import os, sys

if sys.stdout is None:
    sys.stdout = open(os.devnull, "w")
if sys.stderr is None:
    sys.stderr = open(os.devnull, "w")

import station
station.main()
