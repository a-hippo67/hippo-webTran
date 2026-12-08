# PyInstaller --windowed（无控制台）下 stdout/stderr 可能为 None，先兜到 devnull
import os, sys

if sys.stdout is None:
    sys.stdout = open(os.devnull, "w")
if sys.stderr is None:
    sys.stderr = open(os.devnull, "w")

import gui
if __name__ == "__main__":
    gui.main()
