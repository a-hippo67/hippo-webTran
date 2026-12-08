package com.hippo.webtran10;

import android.content.Context;
import android.os.Build;

import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.util.Collections;

/** HTTP 工具 + 本机身份。v1.0 不当服务器：只有上行 POST / 下行 GET。 */
public class Net {
    public static final java.util.Set<String> IMG_EXT = new java.util.HashSet<>(
            java.util.Arrays.asList("png", "jpg", "jpeg", "gif", "webp", "bmp"));
    public static final java.util.Set<String> VID_EXT = new java.util.HashSet<>(
            java.util.Arrays.asList("mp4", "webm", "mkv", "avi", "mov"));

    public static String lanIp() {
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

    public static String deviceName(String ip) {
        return Build.MODEL + ip.substring(ip.lastIndexOf('.') + 1);
    }

    /** GET 字节（局域网直连：强制 NO_PROXY，否则系统代理会拦局域网请求） */
    public static byte[] httpGet(String url, int timeoutMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection(java.net.Proxy.NO_PROXY);
        c.setConnectTimeout(timeoutMs);
        c.setReadTimeout(timeoutMs);
        try (InputStream in = c.getInputStream()) {
            return readAll(in);
        } finally {
            c.disconnect();
        }
    }

    /** POST JSON，返回响应字节 */
    public static byte[] httpPostJson(String url, JSONObject obj, int timeoutMs) throws Exception {
        byte[] body = obj.toString().getBytes("UTF-8");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection(java.net.Proxy.NO_PROXY);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setConnectTimeout(timeoutMs);
        c.setReadTimeout(timeoutMs);
        c.setFixedLengthStreamingMode(body.length);
        c.getOutputStream().write(body);
        byte[] resp;
        try (InputStream in = c.getInputStream()) {
            resp = readAll(in);
        } finally {
            c.disconnect();
        }
        return resp;
    }

    /** POST 裸字节（send_file），query 已拼进 url */
    public static byte[] httpPostBytes(String url, byte[] data, int timeoutMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection(java.net.Proxy.NO_PROXY);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(timeoutMs);
        c.setReadTimeout(timeoutMs);
        c.setFixedLengthStreamingMode(data.length);
        c.getOutputStream().write(data);
        byte[] resp;
        try (InputStream in = c.getInputStream()) {
            resp = readAll(in);
        } finally {
            c.disconnect();
        }
        return resp;
    }

    public static byte[] readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int n;
        while ((n = in.read(b)) > 0) buf.write(b, 0, n);
        return buf.toByteArray();
    }

    /** 收到的 file 类型 → 存进系统 Download/webTran（API29+ 免权限）；低版本落应用外部目录 */
    public static String saveDownload(Context ctx, String filename, byte[] data) {
        if (filename == null || filename.isEmpty()) filename = "webtran_file";
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                android.content.ContentValues cv = new android.content.ContentValues();
                cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, filename);
                cv.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                        android.os.Environment.DIRECTORY_DOWNLOADS + "/webTran");
                android.net.Uri uri = ctx.getContentResolver().insert(
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri != null) {
                    try (java.io.OutputStream os = ctx.getContentResolver().openOutputStream(uri)) {
                        if (os != null) os.write(data);
                    }
                    return "Download/webTran/" + filename;
                }
            } catch (Exception ignored) { }
            return null;
        }
        try {
            java.io.File dir = new java.io.File(ctx.getExternalFilesDir(null), "webTran");
            dir.mkdirs();
            java.io.File f = new java.io.File(dir, filename);
            int i = 1;
            String stem = filename, ext = "";
            int dot = filename.lastIndexOf('.');
            if (dot > 0) { stem = filename.substring(0, dot); ext = filename.substring(dot); }
            while (f.exists()) f = new java.io.File(dir, stem + "(" + i++ + ")" + ext);
            try (java.io.FileOutputStream fo = new java.io.FileOutputStream(f)) {
                fo.write(data);
            }
            return f.getAbsolutePath();
        } catch (Exception e) {
            return null;
        }
    }
}
