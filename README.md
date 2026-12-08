# hippo-webTran

> **v1.0（当前主线）在 [`webTran10/`](webTran10/)：** 一台电脑当基站（服务器 + 持续 mDNS 广播），其余设备只连基站、不自己起服务。基站开网页客户端给 MacOS / Linux / iOS，管理页 `/admin` 查连接者局域网 IP。Windows 用 PySide6 GUI，Android 用原生客户端。协议：`join → POST send/send_file → GET poll → POST ack`，6s 未确认显示 `!`。详见 [webTran10/README.md](webTran10/README.md)。
>
> 下方内容为 **v2 / v0.x P2P 版本**（已归档，仍可用）。

---

# hippo-webTran v2（P2P 归档）

局域网即时通信，默认端口 **1246**。设备身份 = **局域网环境 + 内网 IP**：
`uid = <net_id>/<IP>`，net_id = 公网出口 IP（拿不到则回退内网子网前缀，缓存于 `data/netid.txt`）。
不同局域网环境（不同公网出口）的账号和历史完全隔离，同名同 IP 也不冲突。昵称 = 系统名 + IP 末位。

## v2 协议（Windows / Android 一致）

1. **发送方用 HTTP POST 推送，不拉文件**：`POST /api/push`（文本/md 的 JSON 元数据）、
   `POST /api/push_file`（裸字节 + query 元数据）。原文件**不复制**到 app 数据目录，
   只在历史里记 `src` 路径（用于重试）。
2. **接收方处理后用 HTTP POST 回确认**：`POST /api/ensure`。
3. **历史只记元数据**：文件名、类型、大小、时间、状态；不保存文件本体。
   收到 file 类型按原约定落 `~/Downloads`；图片/视频只在内存缓存供预览（重启后元数据仍在）。
4. **没收到 ensure → UI 显示 `!`**，点击给「忽略 / 重试 / 删除」三选一。
   超时 6 秒（`ACK_TIMEOUT`）。重试从 `src` 读原文件重新 POST。
5. 跨环境推送直接 403（`net_id` 不匹配）。

## Windows 版（Python + PySide6）

```
python main.py            # 服务端：mDNS + HTTP + SQLite（端口 1246）
python gui.py             # 桌面客户端（--server=http://127.0.0.1:1246）
python app.py             # 一体化入口（同进程起服务端 + GUI）
```

- `#` 开头 = Markdown；📎 附件按扩展名分 image/video/md/file。
- 历史：`data/<net_id>/chat.db`。exe 版数据落在 exe 同目录的 `data/` 下（onefile 临时目录不丢数据）。
- 下载文件夹：`~/Downloads`（`WEBTRAN_DL_DIR` 可覆盖）。
- 参数：`--ip= --port= --no-mdns --peer=ip:port --datadir= --name= --netid=`。

## Android 版（Java）

`android/` 是 gradle 工程骨架；构建走 `bash android/build_apk.sh`：
`aapt2 → javac(-target 11) → d8 → 拼包 → apktool 解包/回编 → zipalign → apksigner`。
apktool 负责装包（解 dex→smali、回编），Java 编译靠 javac + d8，两边都不可少。

| 文件 | 职责 |
|---|---|
| `MainActivity.java` | NsdManager 浏览设备、群列表、「＋ 新建群聊」（群名 + 多选成员） |
| `NsdRegister.java` | 注册 `_hippowebtran._tcp`（端口 1246）+ 设备缓存 |
| `ReceiverServer.java` | 内置 HTTP：/api/push、/api/push_file、/api/ensure、/api/file、/api/groups（GET/POST）、/api/group_invite |
| `Store.java` | 每环境独立 DB（`chat_<net_id>.db`），元数据历史 + ACK 状态 + `groups` 表读写 |
| `ChatActivity.java` | 私聊/群聊共用：多目标推送（带 gid）、按成员数计 ACK、ensure、超时 `!` → 忽略/重试/删除、图片/视频预览 |

**群聊流程（两端一致）**：建群方 POST `/api/groups {name, members}` → 服务端生成 `gid`、存群、向每个成员 POST `/api/group_invite`；成员端存群并插入「你被邀请加入群」系统消息；群消息 peer = `g:<gid>`，元数据带 `gid`，ACK 期望值 = 在线成员数−1。

## 打包

```
python -m PyInstaller --onefile --windowed --name hippo-webTran app.py
bash android/build_apk.sh
```

产物 `dist/hippo-webTran.exe`、`dist/hippo-webTran.apk`，均已重打并验证。

## 测试

```
python tests/t_e2e.py   # 27 项全绿：推送/ACK/元数据/落盘/失败三选一/跨环境 403/群聊/Android 邀请互通/GUI/mDNS
```

**硬坑**：R8 8.2 对匿名/非静态内部类 NPE → Android 代码只用 lambda 或静态内部类；
JDK 27 javac 必须 `-target 11`；d8 在中文路径下报错 → 构建固定在 `%TEMP%\webtran_build`。
