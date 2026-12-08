package com.hippo.webtran;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import org.json.JSONObject;

import java.io.File;
import java.util.List;
import java.util.UUID;

/** 私聊页：HTTP POST 推送（不拉文件）、ensure 确认、超时 ! → 忽略/重试/删除。 */
public class ChatActivity extends Activity {

    private String peer, peerIp, peerName;
    private LinearLayout list;
    private ScrollView scroll;
    private Store store;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean polling;
    private String sig = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        peerName = getIntent().getStringExtra("name");
        peer = getIntent().getStringExtra("peer");
        if (peer == null || peer.isEmpty()) peer = getIntent().getStringExtra("ip");
        peerIp = peer != null && peer.startsWith("g:") ? "" : peer;
        setTitle(peerName == null ? "会话" : peerName);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        scroll = new ScrollView(this);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(16, 16, 16, 16);
        scroll.addView(list);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        Button attach = new Button(this);
        attach.setText("📎");
        attach.setOnClickListener(this::sendFile);
        bar.addView(attach);
        final EditText input = new EditText(this);
        input.setHint("消息（# 开头 = Markdown）");
        bar.addView(input, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Button send = new Button(this);
        send.setText("发送");
        send.setOnClickListener(v -> {
            String t = input.getText().toString().trim();
            if (t.isEmpty()) return;
            input.setText("");
            sendText(t.startsWith("#") ? t.substring(1) : t, t.startsWith("#") ? "md" : "text", "", "");
        });
        bar.addView(send);
        root.addView(bar);
        setContentView(root);
        store = Store.get(this);
        render();
    }

    /** 群聊 = 全体在线成员（剔除自己），私聊 = 单个设备 */
    private java.util.List<NsdRegister.Device> targets() {
        java.util.List<NsdRegister.Device> out = new java.util.ArrayList<>();
        if (peer != null && peer.startsWith("g:")) {
            for (String ip : store.groupMembers(peer.substring(2))) {
                if (ip.equals(Net.myIp)) continue;
                NsdRegister.Device d = NsdRegister.devices.get(ip);
                if (d != null) out.add(d);
            }
        } else {
            NsdRegister.Device d = NsdRegister.devices.get(peerIp);
            if (d != null) out.add(d);
        }
        return out;
    }

    /** 消息元数据（群聊带 gid，与 Windows 协议一致） */
    private JSONObject meta(String msgId, String type, String text,
                            String filename, long filesize, long ts) throws Exception {
        JSONObject j = new JSONObject();
        j.put("msg_id", msgId); j.put("from_ip", Net.myIp);
        j.put("from_name", Net.myName); j.put("from_port", ReceiverServer.PORT);
        j.put("net_id", Net.netId); j.put("type", type); j.put("text", text);
        j.put("filename", filename); j.put("filesize", filesize); j.put("ts", ts / 1000.0);
        if (peer != null && peer.startsWith("g:")) j.put("gid", peer.substring(2));
        return j;
    }

    /** 发送：本地只记元数据，HTTP POST 推给每个目标 */
    private void sendText(String text, String type, String filename, String src) {
        final String msgId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        final long ts = System.currentTimeMillis();
        final java.util.List<NsdRegister.Device> dst = targets();
        if (dst.isEmpty()) {
            Toast.makeText(this, "无在线成员", Toast.LENGTH_SHORT).show();
            return;
        }
        store.insert(peer, "out", Net.myIp, Net.myName, type, text, filename, "",
                0, src, msgId, "pending", dst.size(), ts);
        final JSONObject j;
        try { j = meta(msgId, type, text, filename, 0, ts); }
        catch (Exception e) { Toast.makeText(this, "构造消息失败", Toast.LENGTH_SHORT).show(); return; }
        new Thread(() -> {
            for (NsdRegister.Device d : dst) {
                try { Net.httpPostJson("http://" + d.ip + ":" + d.port + "/api/push", j); }
                catch (Exception e) { ui.post(() -> Toast.makeText(this,
                        "推送 " + d.ip + " 失败：" + e.getMessage(), Toast.LENGTH_SHORT).show()); }
            }
        }, "webtran-send").start();
        render();
    }

    /** 发送文件：裸字节 POST /api/push_file，原文件只在 src 留路径，不复制 */
    private void sendFile(View v) {
        android.content.Intent it = new android.content.Intent(android.content.Intent.ACTION_GET_CONTENT);
        it.setType("*/*");
        startActivityForResult(android.content.Intent.createChooser(it, "选择文件"), 1);
    }

    @Override
    protected void onActivityResult(int req, int res, android.content.Intent data) {
        super.onActivityResult(req, res, data);
        if (req != 1 || res != RESULT_OK || data == null || data.getData() == null) return;
        final java.util.List<NsdRegister.Device> dst = targets();
        if (dst.isEmpty()) {
            Toast.makeText(this, "无在线成员", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            android.database.Cursor c = getContentResolver().query(data.getData(), null, null, null, null);
            String name = "file";
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) name = c.getString(idx);
                c.close();
            }
            final String fn = name;
            byte[] bytes = Net.readAll(getContentResolver().openInputStream(data.getData()));
            String ext = fn.contains(".") ? fn.substring(fn.lastIndexOf('.') + 1).toLowerCase() : "";
            final String type = Net.IMG_EXT.contains(ext) ? "image"
                    : Net.VID_EXT.contains(ext) ? "video" : "file";
            final String msgId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            final long ts = System.currentTimeMillis();
            store.insert(peer, "out", Net.myIp, Net.myName, type, "", fn, "",
                    bytes.length, "", msgId, "pending", dst.size(), ts);
            final String q;
            try {
                JSONObject j = meta(msgId, type, "", fn, bytes.length, ts);
                StringBuilder sb = new StringBuilder("?");
                java.util.Iterator<String> keys = j.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    sb.append(java.net.URLEncoder.encode(k, "UTF-8")).append('=')
                            .append(java.net.URLEncoder.encode(String.valueOf(j.get(k)), "UTF-8")).append('&');
                }
                q = sb.toString();
            } catch (Exception e) {
                Toast.makeText(this, "构造消息失败", Toast.LENGTH_SHORT).show();
                return;
            }
            new Thread(() -> {
                for (NsdRegister.Device d : dst) {
                    try { Net.httpPostBytes("http://" + d.ip + ":" + d.port + "/api/push_file" + q, bytes); }
                    catch (Exception e) { ui.post(() -> Toast.makeText(this,
                            "推送 " + d.ip + " 失败：" + e.getMessage(), Toast.LENGTH_SHORT).show()); }
                }
            }, "webtran-sendfile").start();
            render();
        } catch (Exception e) {
            Toast.makeText(this, "读取文件失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void render() {
        List<Store.Msg> msgs = store.messages(peer);
        StringBuilder s = new StringBuilder();
        for (Store.Msg m : msgs) s.append(m.id).append(':').append(m.status).append('|');
        if (s.toString().equals(sig)) return;   // 无变化不碰列表（否则 1.2s 轮询会清空且不重建）
        sig = s.toString();
        list.removeAllViews();
        for (Store.Msg m : msgs) list.addView(bubble(m));
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    private View bubble(final Store.Msg m) {
        LinearLayout w = new LinearLayout(this);
        w.setOrientation(LinearLayout.VERTICAL);
        w.setPadding(12, 10, 12, 10);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = 12;
        lp.gravity = "out".equals(m.dir) ? Gravity.END : Gravity.START;
        w.setLayoutParams(lp);
        w.setBackgroundResource("out".equals(m.dir)
                ? android.R.drawable.dialog_frame : android.R.drawable.editbox_background);
        if ("in".equals(m.dir)) {
            TextView who = new TextView(this);
            who.setText(m.fromName + " · " + m.fromIp);
            who.setTextSize(10);
            w.addView(who);
        }
        switch (m.type) {
            case "image": {
                ImageView iv = new ImageView(this);
                byte[] data = Store.BLOBS.get(m.fileId);
                if (data != null) {
                    iv.setImageBitmap(BitmapFactory.decodeByteArray(data, 0, data.length));
                } else {
                    iv.setImageResource(android.R.drawable.ic_menu_gallery);
                }
                w.addView(iv);
                break;
            }
            case "video": {
                Button play = new Button(this);
                play.setText("▶ " + m.filename);
                play.setOnClickListener(v -> {
                    byte[] data = Store.BLOBS.get(m.fileId);
                    if (data == null) {
                        Toast.makeText(this, "视频数据未缓存", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    File f = new File(getCacheDir(), "video_" + m.fileId + ".mp4");
                    try {
                        java.io.FileOutputStream fo = new java.io.FileOutputStream(f);
                        fo.write(data); fo.close();
                    } catch (Exception ignored) { }
                    VideoView vv = new VideoView(this);
                    vv.setVideoURI(Uri.fromFile(f));
                    android.app.Dialog d = new android.app.Dialog(this);
                    d.setContentView(vv);
                    vv.start();
                    d.show();
                });
                w.addView(play);
                break;
            }
            case "system": {
                TextView t = new TextView(this);
                t.setText(m.text);
                w.addView(t);
                break;
            }
            default: {
                TextView t = new TextView(this);
                t.setText(m.type.equals("text") ? m.text :
                        "📄 " + m.filename + "\n" + metaText(m));
                t.setTextSize(15);
                w.addView(t);
            }
        }
        if ("out".equals(m.dir) && ("failed".equals(m.status) || "pending".equals(m.status))) {
            Button bang = new Button(this);
            bang.setText("!".equals(m.status) ? "!" : "…");
            bang.setTextSize(12);
            bang.setOnClickListener(v -> actionDialog(m));
            w.addView(bang);
        }
        return w;
    }

    private String metaText(Store.Msg m) {
        long n = m.filesize;
        String size = n > 1048576 ? String.format("%.1fMB", n / 1048576.0)
                : n > 1024 ? (n / 1024) + "KB" : n + "B";
        return m.type + " · " + size + " · "
                + new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
                .format(new java.util.Date(m.ts));
    }

    /** ! → 忽略 / 重试 / 删除 */
    private void actionDialog(final Store.Msg m) {
        final String[] items = {"忽略", "重试", "删除"};
        new AlertDialog.Builder(this).setTitle("未收到接收确认")
                .setItems(items, new ActionClick(this, m)).show();
    }

    /** 静态内部类：R8 8.2 对匿名/非静态内部类有 NPE bug */
    private static class ActionClick implements DialogInterface.OnClickListener {
        private final ChatActivity host;
        private final Store.Msg msg;
        ActionClick(ChatActivity h, Store.Msg m) { host = h; msg = m; }
        @Override public void onClick(DialogInterface d, int which) {
            if (which == 0) host.store.setStatus(msg.id, "ignored");
            else if (which == 1) host.retry(msg);
            else host.store.delete(msg.id);
            host.sig = "";
            host.render();
        }
    }

    private void retry(final Store.Msg m) {
        final java.util.List<NsdRegister.Device> dst = targets();
        if (dst.isEmpty()) {
            Toast.makeText(this, "设备未在线", Toast.LENGTH_SHORT).show();
            return;
        }
        byte[] blob = null;
        if (m.src != null && !m.src.isEmpty()) {
            File f = new File(m.src);
            if (f.exists()) {
                try { blob = Net.readAll(new java.io.FileInputStream(f)); } catch (Exception ignored) { }
            }
        }
        if (blob == null) blob = Store.BLOBS.get(m.fileId);
        final byte[] data = blob;
        final long now = System.currentTimeMillis();
        store.touch(m.id, now);
        final JSONObject j;
        try { j = meta(m.msgId, m.type, m.text, m.filename, m.filesize, now); }
        catch (Exception e) { Toast.makeText(this, "重试失败", Toast.LENGTH_SHORT).show(); return; }
        new Thread(() -> {
            for (NsdRegister.Device d : dst) {
                try {
                    if (data == null) {
                        Net.httpPostJson("http://" + d.ip + ":" + d.port + "/api/push", j);
                    } else {
                        StringBuilder q = new StringBuilder("?");
                        java.util.Iterator<String> keys = j.keys();
                        while (keys.hasNext()) {
                            String k = keys.next();
                            q.append(java.net.URLEncoder.encode(k, "UTF-8")).append('=')
                                    .append(java.net.URLEncoder.encode(String.valueOf(j.get(k)), "UTF-8")).append('&');
                        }
                        Net.httpPostBytes("http://" + d.ip + ":" + d.port + "/api/push_file" + q, data);
                    }
                } catch (Exception e) {
                    ui.post(() -> Toast.makeText(this, "重试 " + d.ip + " 失败：" + e.getMessage(),
                            Toast.LENGTH_SHORT).show());
                }
            }
        }, "webtran-retry").start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        polling = true;
        ui.postDelayed(new Poll(this), 1200);
    }

    @Override
    protected void onPause() {
        polling = false;
        super.onPause();
    }

    /** 静态内部类：R8 8.2 对非静态内部类有 NPE bug */
    private static class Poll implements Runnable {
        private final ChatActivity host;
        Poll(ChatActivity h) { host = h; }
        @Override public void run() {
            if (!host.polling) return;
            host.store.expire(System.currentTimeMillis() - 6000);
            host.render();
            host.ui.postDelayed(new Poll(host), 1200);
        }
    }
}
