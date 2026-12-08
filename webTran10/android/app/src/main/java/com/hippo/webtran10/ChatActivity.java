package com.hippo.webtran10;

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

import java.io.File;
import java.util.List;

/** 私聊页：消息走基站 /api/send、/api/send_file；状态靠轮询（done/failed），! 可重试。 */
public class ChatActivity extends Activity {

    private String peer, peerName;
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
        setTitle(peerName == null ? "会话" : peerName.replaceAll("^🖥\\s*", ""));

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
        attach.setOnClickListener(this::pickFile);
        bar.addView(attach);
        mdOn = false;
        mdBtn = new Button(this);
        mdBtn.setText("MD");
        mdBtn.setTextSize(12);
        mdBtn.setOnClickListener(v -> {
            mdOn = !mdOn;
            mdBtn.setText(mdOn ? "MD✓" : "MD");
            input.setHint(mdOn ? "Markdown 消息（Enter 换行）"
                    : "消息（勾 MD 按 Markdown 发送）");
        });
        bar.addView(mdBtn);
        input = new EditText(this);
        input.setHint("消息（勾 MD 按 Markdown 发送）");
        bar.addView(input, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Button send = new Button(this);
        send.setText("发送");
        send.setOnClickListener(v -> {
            String t = input.getText().toString().trim();
            if (t.isEmpty()) return;
            input.setText("");
            String typ;
            if (mdOn) typ = "md";
            else if (t.startsWith("#")) { typ = "md"; t = t.substring(1); }
            else typ = "text";
            App.sendText(getApplicationContext(), peer, typ, t, "", 0);
            sig = "";
            render();
        });
        bar.addView(send);
        root.addView(bar);
        setContentView(root);
        store = Store.get(this);
        render();
    }

    private boolean mdOn;
    private Button mdBtn;
    private EditText input;

    private void pickFile(View v) {
        android.content.Intent it = new android.content.Intent(android.content.Intent.ACTION_GET_CONTENT);
        it.setType("*/*");
        startActivityForResult(android.content.Intent.createChooser(it, "选择文件"), 1);
    }

    @Override
    protected void onActivityResult(int req, int res, android.content.Intent data) {
        super.onActivityResult(req, res, data);
        if (req != 1 || res != RESULT_OK || data == null || data.getData() == null) return;
        try {
            android.database.Cursor c = getContentResolver().query(data.getData(), null, null, null, null);
            String name = "file";
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) name = c.getString(idx);
                c.close();
            }
            byte[] bytes = Net.readAll(getContentResolver().openInputStream(data.getData()));
            String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toLowerCase() : "";
            String type = Net.IMG_EXT.contains(ext) ? "image"
                    : Net.VID_EXT.contains(ext) ? "video" : "file";
            App.sendFile(getApplicationContext(), peer, type, name, bytes);
            sig = "";
            render();
        } catch (Exception e) {
            Toast.makeText(this, "读取文件失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void render() {
        if (!App.connected()) {
            list.removeAllViews();
            TextView t = new TextView(this);
            t.setText("基站未连接，回到主页重连");
            list.addView(t);
            return;
        }
        List<Store.Msg> msgs = store.messages(peer);
        StringBuilder s = new StringBuilder();
        for (Store.Msg m : msgs) s.append(m.id).append(':').append(m.status).append('|');
        if (s.toString().equals(sig)) return;   // 无变化不碰列表（防 1.2s 刷新闪烁清空）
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
                final ImageView iv = new ImageView(this);
                iv.setAdjustViewBounds(true);
                iv.setMaxHeight(900);
                byte[] data = Store.BLOBS.get(m.fileId);
                if (data != null) {
                    iv.setImageBitmap(decodeScaled(data));
                    iv.setOnClickListener(v -> saveImg(m));
                } else {
                    iv.setImageResource(android.R.drawable.ic_menu_gallery);
                    // 首次拉取失败（如代理拦截）→ 点击重新从基站拉取
                    iv.setOnClickListener(v -> refetch(m));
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
            case "file": {
                TextView t = new TextView(this);
                t.setText("📄 " + m.filename + "\n已自动下载到 Download/webTran\n" + metaText(m));
                t.setTextSize(15);
                w.addView(t);
                break;
            }
            default: {
                TextView t = new TextView(this);
                t.setTextSize(15);
                if ("md".equals(m.type)) {
                    t.setText(MdText.render(m.text));
                } else {
                    t.setText(m.text);
                }
                w.addView(t);
            }
        }
        if ("out".equals(m.dir) && "failed".equals(m.status)) {
            Button bang = new Button(this);
            bang.setText("!");
            bang.setTextSize(12);
            bang.setOnClickListener(v -> actionDialog(m));
            w.addView(bang);
        }
        return w;
    }

    /** 大图降采样解码，防 OOM；宽限 1080 */
    private android.graphics.Bitmap decodeScaled(byte[] data) {
        android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, o);
        int sample = 1;
        while (o.outWidth / sample > 1080) sample *= 2;
        android.graphics.BitmapFactory.Options o2 = new android.graphics.BitmapFactory.Options();
        o2.inSampleSize = sample;
        return BitmapFactory.decodeByteArray(data, 0, data.length, o2);
    }

    /** 点图片 → 保存到 Download/webTran */
    private void saveImg(Store.Msg m) {
        byte[] data = Store.BLOBS.get(m.fileId);
        if (data == null) { refetch(m); return; }
        String p = Net.saveDownload(this, m.filename == null || m.filename.isEmpty()
                ? "img_" + m.fileId + ".png" : m.filename, data);
        Toast.makeText(this, p == null ? "保存失败" : "已保存到 " + p, Toast.LENGTH_LONG).show();
    }

    /** 图片/视频首次拉取失败 → 线程重拉，回主线程刷新 */
    private void refetch(Store.Msg m) {
        if (m.fileId == null || m.fileId.isEmpty() || !App.connected()) return;
        Toast.makeText(this, "重新拉取中…", Toast.LENGTH_SHORT).show();
        final String fid = m.fileId;
        new Thread(new FetchTask(this, fid), "webtran-refetch").start();
    }

    private static class FetchTask implements Runnable {
        private final ChatActivity host;
        private final String fid;
        FetchTask(ChatActivity h, String f) { host = h; fid = f; }
        @Override public void run() {
            try {
                byte[] data = Net.httpGet(App.base + "/api/file/" + fid, 60000);
                if (data != null && data.length > 0) Store.BLOBS.put(fid, data);
            } catch (Exception ignored) { }
            host.ui.post(() -> { host.sig = ""; host.render(); });
        }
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
        new AlertDialog.Builder(this).setTitle("接收方 6 秒内未确认")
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

    /** 重试：同 msg_id 重推（基站 INSERT OR REPLACE 覆盖） */
    private void retry(final Store.Msg m) {
        if (!App.connected()) {
            Toast.makeText(this, "基站未连接", Toast.LENGTH_SHORT).show();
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
        store.touch(m.id, System.currentTimeMillis());
        new Thread(new RetryTask(this, m, data), "webtran-retry").start();
    }

    private static class RetryTask implements Runnable {
        private final ChatActivity host;
        private final Store.Msg m;
        private final byte[] data;
        RetryTask(ChatActivity h, Store.Msg msg, byte[] d) { host = h; m = msg; data = d; }
        @Override public void run() {
            android.content.Context ctx = host.getApplicationContext();
            if (data == null) {
                App.sendText(ctx, m.peer, m.type, m.text, m.filename, m.filesize);
            } else {
                App.sendFile(ctx, m.peer, m.type, m.filename, data);
            }
        }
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

    private static class Poll implements Runnable {
        private final ChatActivity host;
        Poll(ChatActivity h) { host = h; }
        @Override public void run() {
            if (!host.polling) return;
            host.render();
            host.ui.postDelayed(new Poll(host), 1200);
        }
    }
}
