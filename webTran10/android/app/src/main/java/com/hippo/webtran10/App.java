package com.hippo.webtran10;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Iterator;

/**
 * 全局状态 + 轮询线程（对应桌面 client.py 的 Client._poll_loop）：
 * join → 每 1.2s GET /api/poll → 收 inbox（拉文件/存元数据/ack）、刷 outbox 状态、刷设备列表。
 */
public class App {
    public static final int ACK_TIMEOUT_MS = 6000;
    public static final int POLL_MS = 1200;

    public static volatile String base = "";       // http://ip:port
    public static volatile String myIp = "";
    public static volatile String myName = "android";
    public static volatile String netId = "";
    public static volatile String stationName = "";
    public static volatile String status = "未连接基站";
    public static long after = 0;

    public static class Device {
        public String ip, name;
        Device(String i, String n) { ip = i; name = n; }
    }

    public static final java.util.List<Device> devices =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    private static volatile boolean running = false;
    private static Thread poller;

    public static synchronized void connect(Context ctx, String host, int port) {
        base = "http://" + host + ":" + port;
        SharedPreferences sp = ctx.getSharedPreferences("webtran", Context.MODE_PRIVATE);
        sp.edit().putString("station", host + ":" + port).apply();
        after = 0;
        startPoller(ctx.getApplicationContext());
    }

    public static synchronized void startPoller(final Context app) {
        stopPoller();
        running = true;
        poller = new Thread(new PollLoop(app), "webtran-poll");
        poller.start();
    }

    public static synchronized void stopPoller() {
        running = false;
        if (poller != null) poller.interrupt();
        poller = null;
    }

    public static boolean connected() {
        return running && !base.isEmpty() && !myIp.isEmpty();
    }

    /** 静态命名类：R8 8.2 对匿名/非静态内部类有 NPE bug */
    private static class PollLoop implements Runnable {
        private final Context ctx;
        PollLoop(Context c) { ctx = c; }

        @Override public void run() {
            boolean joined = false;
            while (running) {
                try {
                    if (!joined) {
                        joinOnce();
                        joined = true;
                        status = "已连接";
                    }
                    pollOnce();
                    sleep(POLL_MS);
                } catch (Exception e) {
                    joined = false;
                    myIp = "";
                    status = "基站连接失败，重试中…";
                    sleep(3000);
                }
            }
        }

        private void joinOnce() throws Exception {
            String ip = Net.lanIp();
            myName = Net.deviceName(ip);
            JSONObject j = new JSONObject();
            j.put("name", myName);
            j.put("hinted_ip", ip);
            byte[] resp = Net.httpPostJson(base + "/api/join", j, 8000);
            JSONObject r = new JSONObject(new String(resp, "UTF-8"));
            myIp = r.getString("ip");
            netId = r.optString("net_id", "");
            stationName = r.optString("station", "");
        }

        private void pollOnce() throws Exception {
            byte[] resp = Net.httpGet(base + "/api/poll?ip="
                    + java.net.URLEncoder.encode(myIp, "UTF-8") + "&after=" + after, 10000);
            JSONObject r = new JSONObject(new String(resp, "UTF-8"));
            Store store = Store.get(ctx);
            JSONArray inbox = r.getJSONArray("inbox");
            for (int i = 0; i < inbox.length(); i++) recvInbox(store, inbox.getJSONObject(i));
            JSONArray outbox = r.getJSONArray("outbox");
            for (int i = 0; i < outbox.length(); i++) {
                JSONObject o = outbox.getJSONObject(i);
                store.exec("UPDATE messages SET status=? WHERE msg_id=? AND dir='out' AND peer=?",
                        new Object[]{o.getString("status"), o.getString("msg_id"), o.getString("peer")});
            }
            // 设备列表（剔除自己）
            java.util.List<Device> next = new java.util.ArrayList<>();
            JSONArray devs = r.getJSONArray("devices");
            for (int i = 0; i < devs.length(); i++) {
                JSONObject d = devs.getJSONObject(i);
                String ip = d.getString("ip");
                if (ip.equals(myIp)) continue;
                next.add(new Device(ip, d.optString("name", "")));
            }
            devices.clear();
            devices.addAll(next);
            store.exec("UPDATE messages SET status='failed' WHERE dir='out' AND status='pending' AND ts<?",
                    new Object[]{System.currentTimeMillis() - ACK_TIMEOUT_MS});
            SharedPreferences sp = ctx.getSharedPreferences("webtran", Context.MODE_PRIVATE);
            sp.edit().putLong("after", after).apply();
        }

        private void recvInbox(Store store, JSONObject m) throws Exception {
            String msgId = m.optString("msg_id", "");
            if (!msgId.isEmpty() && store.hasInbox(msgId)) {
                after = Math.max(after, m.optLong("id", 0));
                return;
            }
            String fromIp = m.optString("from_ip", "");
            String peer = m.optString("peer", "");
            peer = peer.startsWith("g:") ? peer : fromIp;
            String type = m.optString("type", "text");
            String fid = m.optString("file_id", "");
            if (!fid.isEmpty()) {
                byte[] data = Net.httpGet(base + "/api/file/" + fid, 120000);
                if ("file".equals(type)) {
                    Net.saveDownload(ctx, m.optString("filename", "file"), data);
                } else {
                    Store.BLOBS.put(fid, data);
                }
            }
            store.insert(peer, "in", fromIp, m.optString("from_name", ""), type,
                    m.optString("text", ""), m.optString("filename", ""), fid,
                    m.optLong("filesize", 0), "", msgId, "done",
                    (long) (m.optDouble("ts", 0) * 1000));
            after = Math.max(after, m.optLong("id", 0));
            // ack：基站把该行 status 置 done，发送方下轮 poll 看到 ✓
            try {
                JSONObject a = new JSONObject();
                a.put("msg_id", msgId);
                a.put("peer", m.optString("peer", ""));
                Net.httpPostJson(base + "/api/ack", a, 8000);
            } catch (Exception ignored) { }
        }

        private void sleep(long ms) {
            try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    /** 发文本：先记本地 pending，POST 基站；失败自动重试一次，再失败标 failed */
    public static void sendText(Context ctx, String to, String type, String text,
                                String filename, long filesize) {
        Store store = Store.get(ctx);
        String msgId = uuid();
        long ts = System.currentTimeMillis();
        store.insert(to, "out", myIp, myName, type, text, filename, "", filesize, "",
                msgId, "pending", ts);
        JSONObject j = new JSONObject();
        try {
            j.put("to", to); j.put("type", type); j.put("text", text);
            j.put("filename", filename == null ? "" : filename);
            j.put("filesize", filesize); j.put("msg_id", msgId);
            j.put("from_name", myName); j.put("hinted_ip", Net.lanIp());
            j.put("ts", ts / 1000.0);
        } catch (Exception e) { /* 不可能：全部合法 key */ }
        new Thread(new PostTask(store, msgId, "/api/send", j, null), "webtran-send").start();
    }

    /** 发文件：POST /api/send_file?meta + 裸字节；失败自动重试一次 */
    public static String sendFile(Context ctx, String to, String type, String filename,
                                  byte[] data) {
        Store store = Store.get(ctx);
        String msgId = uuid();
        long ts = System.currentTimeMillis();
        store.insert(to, "out", myIp, myName, type, "", filename, "", data.length, "",
                msgId, "pending", ts);
        StringBuilder q = new StringBuilder("?");
        try {
            q.append("to=").append(enc(to)).append('&')
             .append("type=").append(enc(type)).append('&')
             .append("filename=").append(enc(filename)).append('&')
             .append("filesize=").append(data.length).append('&')
             .append("msg_id=").append(enc(msgId)).append('&')
             .append("from_name=").append(enc(myName)).append('&')
             .append("hinted_ip=").append(enc(Net.lanIp())).append('&')
             .append("ts=").append(ts / 1000.0);
        } catch (RuntimeException ignored) { }
        new Thread(new PostTask(store, msgId, "/api/send_file" + q, null, data),
                "webtran-sendfile").start();
        return msgId;
    }

    /** 上行任务：POST 一次，失败隔 1s 重试一次，再失败才标 failed */
    private static class PostTask implements Runnable {
        private final Store store;
        private final String msgId;
        private final String path;
        private final JSONObject json;
        private final byte[] raw;
        PostTask(Store s, String id, String p, JSONObject j, byte[] r) {
            store = s; msgId = id; path = p; json = j; raw = r;
        }
        @Override public void run() {
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    if (raw != null) {
                        Net.httpPostBytes(base + path, raw, 60000);
                    } else {
                        Net.httpPostJson(base + path, json, 15000);
                    }
                    return;   // 成功：状态留 pending，等 outbox 轮询更新 done
                } catch (Exception e) {
                    if (attempt == 0) {
                        try { Thread.sleep(1000); } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            }
            store.exec("UPDATE messages SET status='failed' WHERE msg_id=? AND dir='out'",
                    new Object[]{msgId});
        }
    }

    private static String uuid() {
        return java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private static String enc(String s) throws RuntimeException {
        try { return java.net.URLEncoder.encode(s, "UTF-8"); }
        catch (Exception e) { throw new RuntimeException(e); }
    }
}
