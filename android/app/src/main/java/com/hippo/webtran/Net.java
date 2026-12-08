package com.hippo.webtran;

import android.content.Context;
import android.os.Build;
import android.os.Environment;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

/** 本机身份：uid = 局域网 IP；昵称 = 设备名 + IP 末位。 */
public class Net {
    public static final java.util.Set<String> IMG_EXT = new java.util.HashSet<>(
            java.util.Arrays.asList("png", "jpg", "jpeg", "gif", "webp", "bmp"));
    public static final java.util.Set<String> VID_EXT = new java.util.HashSet<>(
            java.util.Arrays.asList("mp4", "webm", "mkv", "avi", "mov"));

    public static String myIp = "127.0.0.1";
    public static String myName = "android";
    public static String netId = "local";

    public static void init(Context ctx) {
        myIp = lanIp();
        myName = Build.MODEL + myIp.substring(myIp.lastIndexOf('.') + 1);
        netId = cachedNetId(ctx);
        // 公网出口 IP 只能后台查：主线程做网络会抛 NetworkOnMainThreadException
        new Thread(() -> { computeNetId(ctx); }, "webtran-netid").start();
    }

    /** 立即可用的 net_id（缓存优先，回退子网）；后台线程会再查公网 IP 刷新 */
    private static String cachedNetId(Context ctx) {
        android.content.SharedPreferences sp = ctx.getSharedPreferences("webtran", Context.MODE_PRIVATE);
        String cached = sp.getString("net_id", "");
        if (!cached.isEmpty()) return cached;
        return myIp.substring(0, Math.max(0, myIp.lastIndexOf('.')))
                .replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /** 后台线程：查公网出口 IP 区分不同局域网环境；失败回退子网并缓存 */
    private static void computeNetId(Context ctx) {
        android.content.SharedPreferences sp = ctx.getSharedPreferences("webtran", Context.MODE_PRIVATE);
        String pub = "";
        try {
            HttpURLConnection c = (HttpURLConnection) new URL("https://api.ipify.org").openConnection();
            c.setConnectTimeout(2500);
            c.setReadTimeout(2500);
            pub = new String(readAll(c.getInputStream()), StandardCharsets.UTF_8).trim();
            c.disconnect();
        } catch (Exception ignored) { }
        String subnet = myIp.substring(0, Math.max(0, myIp.lastIndexOf('.')));
        String id = (pub.isEmpty() ? subnet : pub).replaceAll("[^A-Za-z0-9._-]", "_");
        sp.edit().putString("net_id", id).apply();
        netId = id;
    }

    static String lanIp() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (!a.isLoopbackAddress() && a.getAddress().length == 4) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) { }
        return "127.0.0.1";
    }

    /** 收到消息后用 HTTP POST 回确认（ensure） */
    public static void ensure(Context ctx, String toIp, int toPort, String msgId) {
        try {
            JSONObject j = new JSONObject();
            j.put("msg_id", msgId);
            j.put("from_ip", myIp);
            httpPostJson("http://" + toIp + ":" + toPort + "/api/ensure", j);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** GET 拉取字节（不走系统代理） */
    public static byte[] httpGet(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        try (InputStream in = c.getInputStream()) {
            return readAll(in);
        } finally {
            c.disconnect();
        }
    }

    /** POST JSON（消息 / 邀请） */
    public static void httpPostJson(String url, JSONObject obj) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setFixedLengthStreamingMode(obj.toString().getBytes("UTF-8").length);
        c.getOutputStream().write(obj.toString().getBytes("UTF-8"));
        c.getInputStream().close();
        c.disconnect();
    }

    /** POST 裸字节（send_file） */
    public static void httpPostBytes(String url, byte[] data) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode(data.length);
        c.getOutputStream().write(data);
        c.getInputStream().close();
        c.disconnect();
    }

    public static byte[] readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int n;
        while ((n = in.read(b)) > 0) buf.write(b, 0, n);
        return buf.toByteArray();
    }

    /** file 类型消息 → 存到 Download/webTran；图片视频 → 缓存目录供预览 */
    public static File storeBlob(Context ctx, String filename, byte[] data, boolean toDownloads) {
        File dir = toDownloads
                ? Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                : new File(ctx.getCacheDir(), "webtran_files");
        if (toDownloads) dir = new File(dir, "webTran");
        dir.mkdirs();
        File f = new File(dir, filename == null || filename.isEmpty() ? "file" : filename);
        int i = 1;
        String stem = f.getName(), ext = "";
        int dot = f.getName().lastIndexOf('.');
        if (dot > 0) { stem = f.getName().substring(0, dot); ext = f.getName().substring(dot); }
        while (f.exists()) f = new File(dir, stem + "(" + i++ + ")" + ext);
        try (FileOutputStream fo = new FileOutputStream(f)) {
            fo.write(data);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return f;
    }
}
