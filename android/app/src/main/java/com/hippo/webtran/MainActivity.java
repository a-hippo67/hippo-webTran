package com.hippo.webtran;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.ArrayAdapter;
import android.widget.ListView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * 设备发现页：NsdManager（mDNS）浏览 _hippowebtran._tcp，
 * 同时注册自己（uid = 局域网 IP），并启动内置 HTTP 接收端。
 * 点设备 → 私聊；点群 → 群聊；点「＋ 新建群聊」→ 多成员群（协议同 Windows 版 /api/groups）。
 */
public class MainActivity extends Activity {

    public static final String MDNS_TYPE = "_hippowebtran._tcp.";

    private final List<String> shown = new ArrayList<>();
    private final List<String> ips = new ArrayList<>();
    private ArrayAdapter<String> adapter;
    private NsdManager nsd;
    private NsdManager.DiscoveryListener disco;
    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // 黑匣子：任何未捕获异常把栈写进外部私有目录 + 公开 Downloads（无需 adb）
        final java.io.File log = new java.io.File(getExternalFilesDir(null), "crash.txt");
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new CrashLog(this, log, prev));

        ListView list = new ListView(this);
        adapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, shown);
        list.setAdapter(adapter);
        setContentView(list);

        Net.init(this);          // 拿局域网 IP / 本机昵称（系统用户名+IP末位）
        ReceiverServer.start(this); // 内置 HTTP：/api/recv /api/file
        NsdRegister.register(this); // 注册 _hippowebtran._tcp

        list.setOnItemClickListener((p, v, pos, id) -> {
            if (pos >= ips.size()) return;
            if ("+".equals(ips.get(pos))) { newGroup(); return; }
            Intent it = new Intent(this, ChatActivity.class);
            it.putExtra("peer", ips.get(pos));
            it.putExtra("name", shown.get(pos));
            startActivity(it);
        });

        nsd = (NsdManager) getSystemService(NSD_SERVICE);
        disco = new DiscoListener(this);
    }

    /** 黑匣子实现：追加写 crash.txt，再通过 MediaStore 复制一份到公开 Download */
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
            // Android 10+ 免权限写公开 Download，用户在文件管理器直接可见
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                try {
                    android.content.ContentValues cv = new android.content.ContentValues();
                    String fn = "webtran_crash_" + System.currentTimeMillis() + ".txt";
                    cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, fn);
                    cv.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                    cv.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                            android.os.Environment.DIRECTORY_DOWNLOADS);
                    android.net.Uri uri = ctx.getContentResolver().insert(
                            android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (uri != null) {
                        try (java.io.OutputStream os =
                                     ctx.getContentResolver().openOutputStream(uri)) {
                            if (os != null) os.write(trace.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        }
                    }
                } catch (Exception ignored) { }
            }
            if (prev != null) prev.uncaughtException(t, e);
        }
    }

    private void uiAccept() {
        ui.postDelayed(this::refresh, 800);
    }

    private void refresh() {
        shown.clear();
        ips.clear();
        shown.add("本机：" + Net.myName + "  (uid=" + Net.myIp + ")");
        ips.add(""); // 本机占位
        shown.add("＋ 新建群聊");
        ips.add("+");
        for (Store.Group g : Store.get(this).groups()) {
            int n = 0;
            try { n = new org.json.JSONArray(g.members).length(); } catch (Exception ignored) { }
            shown.add("👥 群 · " + g.name + "  (" + n + "人)");
            ips.add("g:" + g.gid);
        }
        for (NsdRegister.Device d : NsdRegister.devices.values()) {
            if (d.ip.equals(Net.myIp)) continue;
            shown.add("🖥 " + d.name + "  " + d.ip);
            ips.add(d.ip);
        }
        adapter.notifyDataSetChanged();
    }

    /** 建群：输入群名 → 多选成员 → POST 本机 /api/groups（邀请由接收端转发） */
    private void newGroup() {
        final java.util.List<NsdRegister.Device> cand = new java.util.ArrayList<>();
        for (NsdRegister.Device d : NsdRegister.devices.values()) {
            if (!d.ip.equals(Net.myIp)) cand.add(d);
        }
        if (cand.isEmpty()) {
            Toast.makeText(this, "暂无其他在线设备", Toast.LENGTH_SHORT).show();
            return;
        }
        final android.widget.EditText name = new android.widget.EditText(this);
        name.setHint("群名称");
        new AlertDialog.Builder(this).setTitle("新建群聊").setView(name)
                .setPositiveButton("下一步", new GroupNameClick(this, name, cand)).show();
    }

    void pickMembers(final String groupName, final java.util.List<NsdRegister.Device> cand) {
        String[] labels = new String[cand.size()];
        for (int i = 0; i < cand.size(); i++) labels[i] = cand.get(i).name + "  " + cand.get(i).ip;
        final boolean[] checked = new boolean[cand.size()];
        new AlertDialog.Builder(this).setTitle("选择成员")
                .setMultiChoiceItems(labels, checked, new GroupMultiClick(checked))
                .setPositiveButton("创建", new GroupCreateClick(this, groupName, cand, checked))
                .show();
    }

    void createGroup(String groupName, java.util.List<String> members) {
        final String fn = groupName;
        new Thread(() -> {
            try {
                org.json.JSONObject j = new org.json.JSONObject();
                j.put("name", fn);
                j.put("members", new org.json.JSONArray(members));
                Net.httpPostJson("http://127.0.0.1:" + ReceiverServer.PORT + "/api/groups", j);
                ui.post(() -> {
                    Toast.makeText(this, "群已创建，邀请已发出", Toast.LENGTH_SHORT).show();
                    refresh();
                });
            } catch (Exception e) {
                ui.post(() -> Toast.makeText(this, "建群失败：" + e.getMessage(),
                        Toast.LENGTH_SHORT).show());
            }
        }, "webtran-newgroup").start();
    }

    /** 以下均为静态命名类：R8 8.2 对匿名/非静态内部类有 NPE bug */
    private static class GroupNameClick implements DialogInterface.OnClickListener {
        private final MainActivity host;
        private final android.widget.EditText input;
        private final java.util.List<NsdRegister.Device> cand;
        GroupNameClick(MainActivity h, android.widget.EditText e, java.util.List<NsdRegister.Device> c) {
            host = h; input = e; cand = c;
        }
        @Override public void onClick(DialogInterface d, int which) {
            String n = input.getText().toString().trim();
            host.pickMembers(n.isEmpty() ? "群聊" : n, cand);
        }
    }

    private static class GroupMultiClick implements DialogInterface.OnMultiChoiceClickListener {
        private final boolean[] checked;
        GroupMultiClick(boolean[] c) { checked = c; }
        @Override public void onClick(DialogInterface d, int which, boolean isChecked) {
            checked[which] = isChecked;
        }
    }

    private static class GroupCreateClick implements DialogInterface.OnClickListener {
        private final MainActivity host;
        private final String name;
        private final java.util.List<NsdRegister.Device> cand;
        private final boolean[] checked;
        GroupCreateClick(MainActivity h, String n, java.util.List<NsdRegister.Device> c, boolean[] b) {
            host = h; name = n; cand = c; checked = b;
        }
        @Override public void onClick(DialogInterface d, int which) {
            java.util.List<String> members = new java.util.ArrayList<>();
            for (int i = 0; i < checked.length; i++) if (checked[i]) members.add(cand.get(i).ip);
            if (members.isEmpty()) {
                Toast.makeText(host, "至少选一个成员", Toast.LENGTH_SHORT).show();
                return;
            }
            host.createGroup(name, members);
        }
    }

    /** 命名内部类：R8 8.2 对匿名类有 NPE bug */
    private static class DiscoListener implements NsdManager.DiscoveryListener {
        private final MainActivity host;
        DiscoListener(MainActivity h) { host = h; }
        @Override public void onStartDiscoveryFailed(String t, int c) { host.uiAccept(); }
        @Override public void onStopDiscoveryFailed(String t, int c) { }
        @Override public void onDiscoveryStarted(String t) { }
        @Override public void onDiscoveryStopped(String t) { }
        @Override public void onServiceLost(NsdServiceInfo si) { }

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
            if (h == null) { host.uiAccept(); return; }
            String ip = h.getHostAddress();
            byte[] nm = s.getAttributes() != null ? s.getAttributes().get("name") : null;
            String name = nm != null ? new String(nm) : s.getServiceName();
            NsdRegister.devices.put(ip, new NsdRegister.Device(name, ip, s.getPort()));
            host.uiAccept();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        nsd.discoverServices(MDNS_TYPE, NsdManager.PROTOCOL_DNS_SD, disco);
        refresh();
    }

    @Override
    protected void onPause() {
        try { nsd.stopServiceDiscovery(disco); } catch (Exception ignored) { }
        super.onPause();
    }

    @Override
    public void onBackPressed() {
        Toast.makeText(this, "webTran 保持在线", Toast.LENGTH_SHORT).show();
    }
}
