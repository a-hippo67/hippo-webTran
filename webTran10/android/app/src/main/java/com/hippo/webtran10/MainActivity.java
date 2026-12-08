package com.hippo.webtran10;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * v1.0 主页：mDNS 浏览基站 _hippowebtran10._tcp（也可手动输 IP）→ join → 轮询。
 * 设备列表来自基站 /api/poll 的 devices（不上 mDNS，不做服务器）。
 */
public class MainActivity extends Activity {

    public static final String MDNS_TYPE = "_hippowebtran10._tcp.";

    private ArrayAdapter<String> adapter;
    private final List<String> shown = new ArrayList<>();
    private final List<String> ips = new ArrayList<>();
    private TextView status;
    private NsdManager nsd;
    private NsdManager.DiscoveryListener disco;
    private boolean discovering;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean ticking;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        final java.io.File log = new java.io.File(getExternalFilesDir(null), "crash.txt");
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new CrashLog(this, log, prev));

        android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        status = new TextView(this);
        status.setPadding(32, 24, 32, 8);
        status.setTextSize(14);
        root.addView(status);
        ListView list = new ListView(this);
        adapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, shown);
        list.setAdapter(adapter);
        root.addView(list, new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        list.setOnItemClickListener((p, v, pos, id) -> {
            if (pos >= ips.size()) return;
            String tag = ips.get(pos);
            if ("+manual".equals(tag)) { manualConnect(); return; }
            if ("+rescan".equals(tag)) { startDiscovery(); return; }
            if (tag.isEmpty()) return;
            Intent it = new Intent(this, ChatActivity.class);
            it.putExtra("peer", tag);
            it.putExtra("name", shown.get(pos));
            startActivity(it);
        });

        // 记住上次基站，直接重连；mDNS 并行搜
        String last = getSharedPreferences("webtran", MODE_PRIVATE).getString("station", "");
        if (!last.isEmpty()) {
            String host = last.substring(0, last.lastIndexOf(':'));
            int port = Integer.parseInt(last.substring(last.lastIndexOf(':') + 1));
            App.connect(getApplicationContext(), host, port);
        }
        nsd = (NsdManager) getSystemService(NSD_SERVICE);
        disco = new StationDisco(this);
    }

    /** 黑匣子：未捕获异常写 crash.txt + 公开 Download（无需 adb） */
    private static class CrashLog implements Thread.UncaughtExceptionHandler {
        private final android.content.Context ctx;
        private final java.io.File log;
        private final Thread.UncaughtExceptionHandler prev;
        CrashLog(android.content.Context c, java.io.File f, Thread.UncaughtExceptionHandler p) {
            ctx = c; log = f; prev = p;
        }
        @Override public void uncaughtException(Thread t, Throwable e) {
            String trace = new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
                    .format(new java.util.Date()) + " thread=" + t.getName()
                    + " ver=" + android.os.Build.VERSION.SDK_INT + "\n"
                    + android.util.Log.getStackTraceString(e) + "\n\n";
            try (java.io.FileWriter w = new java.io.FileWriter(log, true)) {
                w.write(trace);
            } catch (Exception ignored) { }
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                try {
                    android.content.ContentValues cv = new android.content.ContentValues();
                    cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
                            "webtran_crash_" + System.currentTimeMillis() + ".txt");
                    cv.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                    cv.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                            android.os.Environment.DIRECTORY_DOWNLOADS);
                    android.net.Uri uri = ctx.getContentResolver().insert(
                            android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (uri != null) {
                        try (java.io.OutputStream os = ctx.getContentResolver().openOutputStream(uri)) {
                            if (os != null) os.write(trace.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        }
                    }
                } catch (Exception ignored) { }
            }
            if (prev != null) prev.uncaughtException(t, e);
        }
    }

    private void manualConnect() {
        final EditText input = new EditText(this);
        input.setHint("基站 IP:端口（如 192.168.1.10:1246）");
        new AlertDialog.Builder(this).setTitle("连接基站").setView(input)
                .setPositiveButton("连接", new ManualClick(this, input)).show();
    }

    /** 静态命名类（R8 规避） */
    private static class ManualClick implements DialogInterface.OnClickListener {
        private final MainActivity host;
        private final EditText input;
        ManualClick(MainActivity h, EditText i) { host = h; input = i; }
        @Override public void onClick(DialogInterface d, int w) {
            String s = input.getText().toString().trim();
            if (!s.matches("^[0-9.]+:[0-9]+$")) {
                Toast.makeText(host, "格式应为 IP:端口", Toast.LENGTH_SHORT).show();
                return;
            }
            int c = s.lastIndexOf(':');
            App.connect(host.getApplicationContext(), s.substring(0, c),
                    Integer.parseInt(s.substring(c + 1)));
            host.refresh();
        }
    }

    private void startDiscovery() {
        if (discovering) {
            try { nsd.stopServiceDiscovery(disco); } catch (Exception ignored) { }
            discovering = false;
        }
        discovering = true;
        try {
            nsd.discoverServices(MDNS_TYPE, NsdManager.PROTOCOL_DNS_SD, disco);
        } catch (Exception e) {
            discovering = false;
        }
        Toast.makeText(this, "正在搜索基站…", Toast.LENGTH_SHORT).show();
    }

    private void refresh() {
        shown.clear();
        ips.clear();
        shown.add("📡 基站：" + (App.connected()
                ? App.stationName + "  " + App.base.replace("http://", "") : "未连接 · 点「＋ 搜基站」"));
        ips.add("");
        shown.add("＋ 搜基站（mDNS）");
        ips.add("+rescan");
        shown.add("＋ 手动输基站 IP");
        ips.add("+manual");
        for (App.Device d : App.devices) {
            shown.add("🖥 " + (d.name.isEmpty() ? d.ip : d.name) + "  " + d.ip);
            ips.add(d.ip);
        }
        adapter.notifyDataSetChanged();
    }

    private void tick() {
        status.setText(App.connected()
                ? "我：" + App.myName + "（" + App.myIp + "）"
                : App.status);
        refresh();
    }

    private static class StationDisco implements NsdManager.DiscoveryListener {
        private final MainActivity host;
        StationDisco(MainActivity h) { host = h; }
        @Override public void onStartDiscoveryFailed(String t, int c) { host.discovering = false; }
        @Override public void onStopDiscoveryFailed(String t, int c) { }
        @Override public void onDiscoveryStarted(String t) { }
        @Override public void onDiscoveryStopped(String t) { }
        @Override public void onServiceLost(NsdServiceInfo s) { }

        @Override
        public void onServiceFound(NsdServiceInfo si) {
            if (!si.getServiceType().startsWith(MDNS_TYPE)) return;
            host.nsd.resolveService(si, new ResolveCb(host));
        }
    }

    private static class ResolveCb implements NsdManager.ResolveListener {
        private final MainActivity host;
        ResolveCb(MainActivity h) { host = h; }
        @Override public void onResolveFailed(NsdServiceInfo s, int c) { }
        @Override
        public void onServiceResolved(NsdServiceInfo s) {
            java.net.InetAddress h = s.getHost();
            if (h == null) return;
            // 手动/上次基站优先，mDNS 结果不覆盖已选连接
            if (!host.getSharedPreferences("webtran", android.content.Context.MODE_PRIVATE)
                    .getString("station", "").isEmpty() && App.connected()) return;
            App.connect(host.getApplicationContext(), h.getHostAddress(), s.getPort());
            host.ui.post(host::refresh);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        ticking = true;
        ui.postDelayed(new UiTick(this), 500);
        startDiscovery();
    }

    @Override
    protected void onPause() {
        ticking = false;
        if (discovering) {
            try { nsd.stopServiceDiscovery(disco); } catch (Exception ignored) { }
            discovering = false;
        }
        super.onPause();
    }

    private static class UiTick implements Runnable {
        private final MainActivity host;
        UiTick(MainActivity h) { host = h; }
        @Override public void run() {
            if (!host.ticking) return;
            host.tick();
            host.ui.postDelayed(new UiTick(host), 1200);
        }
    }
}
