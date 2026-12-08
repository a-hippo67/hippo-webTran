# hippo-webTran v1.0（基站架构）

局域网即时通信。**一台电脑当基站（服务器）**，持续 mDNS 广播；其他设备全部是客户端，不监听端口、不当服务器。uid = 设备的局域网 IP。此版本与 v0.x（P2P 版，`../webTran/`）**相互独立**。

## 组件

| 文件 | 说明 |
|---|---|
| `station.py` | 基站：mDNS 广播 `_hippowebtran10._tcp`（端口 1246）+ HTTP 中心 API + 全量历史 + 文件保管 |
| `client.py` | 客户端逻辑层：发现基站、join、收发、1.2s 轮询、本地历史（元数据） |
| `gui.py` | Windows 客户端 GUI（PySide6）。`--station` 时本机兼当基站 |
| `web.html` | **网页版客户端**：给 MacOS / Linux / iOS 等没有专用客户端的系统。浏览器打开 `http://<基站IP>:1246/` 即用 |
| `tests/t_e2e.py` | 端到端测试（基站 + 双客户端真实互发） |
| `dist/hippo-webTran-station.exe` | 基站单文件 exe（已验证启动） |
| `dist/hippo-webTran.exe` | Windows 客户端 GUI exe（`--station` 参数可兼当基站） |

## 使用

1. **找一台电脑当基站**：运行 `hippo-webTran-station.exe`（或 `python station.py`）。它会持续 mDNS 广播，管理页在 `http://<基站IP>:1246/admin`（3 秒自动刷新，显示所有连接者的局域网 IP / 名称 / 最后在线）。
2. **Windows 设备**：`hippo-webTran.exe` 自动发现基站加入；同一台电脑想兼当基站就加 `--station`。
3. **手机 / Mac / Linux**：浏览器打开 `http://<基站IP>:1246/`。uid 自动取你的局域网 IP，昵称存本地。

消息类型：text / md（# 开头，网页和客户端都渲染）/ file（收方自动落下载文件夹）/ image / video（内存缓存预览，不落盘）。发送后 6 秒未确认 → `!` → 忽略/重试/删除。

## 群聊

协议与数据结构已就位（`/api/groups`、群系统消息、群消息路由），按需求**暂未启用 UI**，后续放开。

## 测试

```
python tests/t_e2e.py
```
13 项全绿：基站启动 / join 得到正确 uid / 私聊文本+md 收发 / ACK 状态流转 / file 落下载文件夹 / image 仅内存缓存 / 6 秒超时 failed / 重试后 done / 基站文件保管 / mDNS 注册+发现 / 网页端 API（`/`、`/api/history`、`/admin`）。

## v1.0 与 v0.x 的协议差异

| | v0.x（P2P） | v1.0（基站） |
|---|---|---|
| 拓扑 | 每设备互为服务器（每台监听 1246） | 仅基站监听 1246，客户端不监听 |
| 送达 | 发送方直接 POST 对端 | 客户端 POST 基站，接收方轮询拉取 |
| ACK | 对端回 ensure | 接收方拉到后 POST /api/ack |
| net_id 隔离 | 每台自己算 | 基站算，join 时下发；连不同基站=不同环境 |
| 历史 | 各设备本地 | 基站全量 + 客户端本地缓存 |

## 打包

```
python -m PyInstaller --onefile --name hippo-webTran-station --add-data "web.html;." app_station.py
python -m PyInstaller --onefile --windowed --name hippo-webTran --add-data "web.html;." app_gui.py
```

坑（重打包必读）：exe 必须绑 `0.0.0.0`（绑 SELF_IP 会让本机 localhost 访问网页失败）；onefile 下必须 `--add-data web.html`，否则网页 404；历史数据落 exe 旁 `data/`（onefile 的 `__file__` 是临时目录）。
