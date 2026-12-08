package com.hippo.webtran;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 内置 HTTP（端口 1246），对齐 v2 协议：
 *   POST /api/push        JSON 元数据（文本/md）→ 历史只记元数据 + 回 ensure
 *   POST /api/push_file   裸字节 + query 元数据 → 同上
 *   POST /api/ensure      收到对方确认
 *   GET  /api/file/<fid>  内存缓存（仅预览，不落盘）
 *   GET  /api/groups      群列表
 *   POST /api/groups      建群并邀请成员
 *   POST /api/group_invite 收群邀请
 */
public class ReceiverServer {
    public static final int PORT = 1246;
    private static Thread thread;

    public static synchronized void start(Context ctx) {
        if (thread != null) return;
        thread = new Thread(() -> {
            try (ServerSocket ss = new ServerSocket(PORT, 64)) {
                while (true) handle(ss.accept(), ctx);
            } catch (Exception ignored) { }
        }, "webtran-receiver");
        thread.start();
    }

    private static void handle(Socket s, Context ctx) {
        try (Socket sock = s) {
            sock.setSoTimeout(15000);
            InputStream in = sock.getInputStream();
            // 关键：header 必须按字节读到 \r\n\r\n，绝不能用 BufferedReader。
            // BufferedReader 会预读把 body 吞进内部缓冲，导致后面 in.read(body) 读不到 → body 全 0。
            ByteArrayOutputStream hb = new ByteArrayOutputStream();
            int c;
            while ((c = in.read()) != -1) {
                hb.write(c);
                if (hb.size() >= 4) {
                    byte[] a = hb.toByteArray();
                    int L = a.length;
                    if (a[L-4] == '\r' && a[L-3] == '\n' && a[L-2] == '\r' && a[L-1] == '\n') break;
                }
            }
            String head = new String(hb.toByteArray(), StandardCharsets.ISO_8859_1);
            int cl = 0;
            for (String line : head.split("\r\n")) {
                if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                    cl = Integer.parseInt(line.substring("content-length:".length()).trim());
                }
            }
            String[] req = head.split(" ");
            String method = req.length > 0 ? req[0] : "";
            String path = req.length > 1 ? req[1] : "";
            byte[] body = new byte[Math.max(0, cl)];
            int off = 0, n;
            while (off < body.length && (n = in.read(body, off, body.length - off)) > 0) off += n;

            byte[] resp;
            if ("GET".equals(method) && path.equals("/api/groups")) {
                JSONArray arr = new JSONArray();
                for (Store.Group g : Store.get(ctx).groups()) {
                    JSONObject o = new JSONObject();
                    o.put("gid", g.gid); o.put("name", g.name);
                    o.put("creator", g.creator);
                    try { o.put("members", new JSONArray(g.members)); }
                    catch (Exception ignored) { o.put("members", new JSONArray()); }
                    arr.put(o);
                }
                resp = httpResp(200, arr.toString().getBytes(StandardCharsets.UTF_8),
                        "application/json");
            } else if ("POST".equals(method) && path.equals("/api/group_invite")) {
                Store.get(ctx).recvGroupInvite(new JSONObject(new String(body, StandardCharsets.UTF_8)));
                resp = httpResp(200, "{\"ok\":true}".getBytes(StandardCharsets.UTF_8), "application/json");
            } else if ("POST".equals(method) && path.equals("/api/groups")) {
                JSONObject j = new JSONObject(new String(body, StandardCharsets.UTF_8));
                String gid = Net.myIp + "-" + java.util.UUID.randomUUID().toString().substring(0, 6);
                java.util.List<String> members = new java.util.ArrayList<>();
                JSONArray membersArr = j.optJSONArray("members");
                if (membersArr != null) {
                    for (int i = 0; i < membersArr.length(); i++) {
                        String ip = membersArr.optString(i, "");
                        if (!ip.isEmpty() && !ip.equals(Net.myIp) && !members.contains(ip)) members.add(ip);
                    }
                }
                members.add(Net.myIp);
                Store.get(ctx).saveGroup(gid, j.optString("name", "群聊"),
                        new JSONArray(members).toString(), Net.myIp);
                JSONObject inv = new JSONObject();
                inv.put("gid", gid); inv.put("name", j.optString("name", "群聊"));
                inv.put("members", new JSONArray(members)); inv.put("creator", Net.myIp);
                inv.put("creator_name", Net.myName); inv.put("net_id", Net.netId);
                new Thread(() -> {
                    for (String m : members) {
                        if (m.equals(Net.myIp)) continue;
                        NsdRegister.Device d = NsdRegister.devices.get(m);
                        if (d == null) continue;
                        try { Net.httpPostJson("http://" + d.ip + ":" + d.port + "/api/group_invite", inv); }
                        catch (Exception ignored) { }
                    }
                }, "webtran-invite").start();
                resp = httpResp(200, ("{\"gid\":\"" + gid + "\"}").getBytes(StandardCharsets.UTF_8),
                        "application/json");
            } else if ("GET".equals(method) && path.startsWith("/api/file/")) {
                byte[] data = Store.BLOBS.get(path.substring("/api/file/".length()));
                resp = httpResp(data == null ? 404 : 200,
                        data == null ? "{\"err\":\"no file\"}".getBytes(StandardCharsets.UTF_8) : data,
                        data == null ? "application/json" : "application/octet-stream");
            } else if ("POST".equals(method) && path.startsWith("/api/push")) {
                JSONObject j;
                byte[] blob = null;
                if (path.startsWith("/api/push_file")) {
                    j = new JSONObject();
                    String query = path.contains("?") ? path.substring(path.indexOf('?') + 1) : "";
                    for (String pair : query.split("&")) {
                        int eq = pair.indexOf('=');
                        if (eq > 0) {
                            j.put(java.net.URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                                    java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
                        }
                    }
                    blob = body;
                } else {
                    j = new JSONObject(new String(body, StandardCharsets.UTF_8));
                }
                if (!Net.netId.equals(j.optString("net_id"))) {
                    resp = httpResp(403, "{\"err\":\"different LAN environment\"}".getBytes(StandardCharsets.UTF_8),
                            "application/json");
                } else {
                    Store.recvPush(ctx, j, blob);
                    resp = httpResp(200, "{\"ok\":true}".getBytes(StandardCharsets.UTF_8), "application/json");
                }
            } else if ("POST".equals(method) && path.startsWith("/api/ensure")) {
                JSONObject j = new JSONObject(new String(body, StandardCharsets.UTF_8));
                Store.get(ctx).ensure(j.optString("msg_id", ""));
                resp = httpResp(200, "{\"ok\":true}".getBytes(StandardCharsets.UTF_8), "application/json");
            } else {
                resp = httpResp(404, "{\"err\":\"not found\"}".getBytes(StandardCharsets.UTF_8), "application/json");
            }
            OutputStream out = sock.getOutputStream();
            out.write(resp);
            out.flush();
        } catch (Exception ignored) { }
    }

    private static byte[] httpResp(int code, byte[] body, String ctype) {
        String h = "HTTP/1.1 " + code + " " + (code == 200 ? "OK" : code == 403 ? "Forbidden" : "Not Found")
                + "\r\nContent-Type: " + ctype + "\r\nContent-Length: " + body.length
                + "\r\nConnection: close\r\n\r\n";
        byte[] hb = h.getBytes(StandardCharsets.UTF_8);
        byte[] all = new byte[hb.length + body.length];
        System.arraycopy(hb, 0, all, 0, hb.length);
        System.arraycopy(body, 0, all, hb.length, body.length);
        return all;
    }
}
