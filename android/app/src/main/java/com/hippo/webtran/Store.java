package com.hippo.webtran;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 每台设备、每个局域网环境独立历史：DB 名含 net_id；历史只记元数据，不存文件本体。 */
public class Store extends SQLiteOpenHelper {

    public static class Msg {
        public long id;
        public String peer, dir, fromIp, fromName, type, text, filename, fileId, src, msgId, status;
        public long filesize, ts;
        public int ackCount, ackExpected;
    }

    public static class Group {
        public String gid, name, members, creator;
    }

    /** 收到的字节只在内存缓存（预览用），历史/磁盘不保存文件本体 */
    public static final Map<String, byte[]> BLOBS = new ConcurrentHashMap<>();

    private Store(Context c) {
        super(c, "chat_" + Net.netId.replaceAll("[^A-Za-z0-9_]", "_") + ".db", null, 2);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE messages(id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "peer TEXT, dir TEXT, from_ip TEXT, from_name TEXT, type TEXT,"
                + "text TEXT, filename TEXT, file_id TEXT, filesize INTEGER DEFAULT 0,"
                + "src TEXT DEFAULT '', msg_id TEXT DEFAULT '', status TEXT DEFAULT 'done',"
                + "ack_count INTEGER DEFAULT 0, ack_expected INTEGER DEFAULT 1, ts INTEGER)");
        db.execSQL("CREATE TABLE groups(gid TEXT PRIMARY KEY, name TEXT, members TEXT, creator TEXT)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int old, int now) {
        db.execSQL("DROP TABLE IF EXISTS messages");
        db.execSQL("DROP TABLE IF EXISTS groups");
        onCreate(db);
    }

    /** 每 net_id 一个实例：SQLiteOpenHelper 重复 new 会反复开库 */
    private static Store instance;

    public static synchronized Store get(Context c) {
        if (instance == null) instance = new Store(c.getApplicationContext());
        return instance;
    }

    public long insert(String peer, String dir, String fromIp, String fromName,
                       String type, String text, String filename, String fileId,
                       long filesize, String src, String msgId, String status,
                       int ackExpected, long ts) {
        ContentValues v = new ContentValues();
        v.put("peer", peer); v.put("dir", dir); v.put("from_ip", fromIp);
        v.put("from_name", fromName); v.put("type", type); v.put("text", text);
        v.put("filename", filename); v.put("file_id", fileId); v.put("filesize", filesize);
        v.put("src", src); v.put("msg_id", msgId); v.put("status", status);
        v.put("ack_count", 0); v.put("ack_expected", ackExpected); v.put("ts", ts);
        return getWritableDatabase().insert("messages", null, v);
    }

    private Msg fromCursor(Cursor c) {
        Msg m = new Msg();
        m.id = c.getLong(0); m.peer = c.getString(1); m.dir = c.getString(2);
        m.fromIp = c.getString(3); m.fromName = c.getString(4); m.type = c.getString(5);
        m.text = c.getString(6); m.filename = c.getString(7); m.fileId = c.getString(8);
        m.filesize = c.getLong(9); m.src = c.getString(10); m.msgId = c.getString(11);
        m.status = c.getString(12); m.ackCount = c.getInt(13);
        m.ackExpected = c.getInt(14); m.ts = c.getLong(15);
        return m;
    }

    public List<Msg> messages(String peer) {
        List<Msg> out = new ArrayList<>();
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT * FROM messages WHERE peer=? ORDER BY id LIMIT 500", new String[]{peer});
        while (c.moveToNext()) out.add(fromCursor(c));
        c.close();
        return out;
    }

    public List<Group> groups() {
        List<Group> out = new ArrayList<>();
        Cursor c = getReadableDatabase().rawQuery("SELECT gid,name,members,creator FROM groups", null);
        while (c.moveToNext()) {
            Group g = new Group();
            g.gid = c.getString(0); g.name = c.getString(1);
            g.members = c.getString(2); g.creator = c.getString(3);
            out.add(g);
        }
        c.close();
        return out;
    }

    public void saveGroup(String gid, String name, String members, String creator) {
        ContentValues v = new ContentValues();
        v.put("gid", gid); v.put("name", name);
        v.put("members", members); v.put("creator", creator);
        getWritableDatabase().insertWithOnConflict("groups", null, v,
                SQLiteDatabase.CONFLICT_REPLACE);
    }

    /** 群成员 IP（含自己，发送端自行剔除） */
    public List<String> groupMembers(String gid) {
        List<String> out = new ArrayList<>();
        for (Group g : groups()) {
            if (!gid.equals(g.gid)) continue;
            try {
                JSONArray a = new JSONArray(g.members);
                for (int i = 0; i < a.length(); i++) out.add(a.getString(i));
            } catch (Exception ignored) { }
            break;
        }
        return out;
    }

    /** 收到群邀请：存群 + 系统提示 */
    public void recvGroupInvite(JSONObject j) {
        String gid = j.optString("gid", "");
        if (gid.isEmpty()) return;
        JSONArray ma = j.optJSONArray("members");
        if (ma == null) ma = new JSONArray();
        saveGroup(gid, j.optString("name", ""), ma.toString(), j.optString("creator", ""));
        insert("g:" + gid, "in", j.optString("creator", ""),
                j.optString("creator_name", ""), "system",
                "你被邀请加入群「" + j.optString("name", "") + "」",
                "", "", 0, "", "", "done", 1, System.currentTimeMillis());
    }

    public Msg find(long id) {
        Cursor c = getReadableDatabase().rawQuery("SELECT * FROM messages WHERE id=?",
                new String[]{String.valueOf(id)});
        Msg m = null;
        if (c.moveToNext()) m = fromCursor(c);
        c.close();
        return m;
    }

    public void setStatus(long id, String status) {
        ContentValues v = new ContentValues();
        v.put("status", status);
        getWritableDatabase().update("messages", v, "id=?", new String[]{String.valueOf(id)});
    }

    /** 重试：刷新时间戳，否则下一轮 expire 会立刻再判失败 */
    public void touch(long id, long ts) {
        ContentValues v = new ContentValues();
        v.put("status", "pending"); v.put("ts", ts);
        getWritableDatabase().update("messages", v, "id=?", new String[]{String.valueOf(id)});
    }

    public void ensure(String msgId) {
        SQLiteDatabase db = getWritableDatabase();
        Cursor c = db.rawQuery("SELECT ack_count,ack_expected FROM messages WHERE msg_id=?",
                new String[]{msgId});
        if (c.moveToNext()) {
            int n = c.getInt(0) + 1, need = c.getInt(1);
            ContentValues v = new ContentValues();
            v.put("ack_count", n);
            v.put("status", n >= need ? "done" : "pending");
            db.update("messages", v, "msg_id=?", new String[]{msgId});
        }
        c.close();
    }

    public void delete(long id) {
        getWritableDatabase().delete("messages", "id=?", new String[]{String.valueOf(id)});
    }

    public void expire(long beforeMs) {
        ContentValues v = new ContentValues();
        v.put("status", "failed");
        getWritableDatabase().update("messages", v,
                "dir='out' AND status='pending' AND ts<?", new String[]{String.valueOf(beforeMs)});
    }

    /** 收到推送：只记元数据；file 落 Download/webTran；其他类型内存缓存供预览；回 ensure */
    public static void recvPush(Context ctx, JSONObject j, byte[] blob) {
        Store s = Store.get(ctx);
        try {
            if (!Net.netId.equals(j.optString("net_id"))) {
                throw new IllegalArgumentException("different LAN environment");
            }
            String fromIp = j.getString("from_ip");
            String peer = j.has("gid") ? "g:" + j.getString("gid") : fromIp;
            String fid = Long.toHexString(System.currentTimeMillis())
                    + Integer.toHexString((int) (Math.random() * 65536));
            if (blob != null) {
                BLOBS.put(fid, blob);
                if ("file".equals(j.optString("type"))) {
                    Net.storeBlob(ctx, j.optString("filename", "file"), blob, true);
                }
            }
            s.insert(peer, "in", fromIp, j.optString("from_name", ""),
                    j.optString("type", "text"), j.optString("text", ""),
                    j.optString("filename", ""), fid, j.optLong("filesize", 0), "",
                    j.optString("msg_id", ""), "done", 1,
                    (long) (j.optDouble("ts", System.currentTimeMillis() / 1000.0) * 1000));
            Net.ensure(ctx, j.getString("from_ip"), j.optInt("from_port", 1246),
                    j.optString("msg_id", ""));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
