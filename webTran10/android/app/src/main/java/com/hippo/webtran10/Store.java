package com.hippo.webtran10;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 本地历史：只存元数据；文件本体 image/video 内存缓存、file 落 Download/webTran。 */
public class Store extends SQLiteOpenHelper {

    public static class Msg {
        public long id, filesize, ts;
        public String peer, dir, fromIp, fromName, type, text, filename, fileId, src, msgId, status;
    }

    /** 收到的图片/视频字节（预览用），内存缓存 */
    public static final Map<String, byte[]> BLOBS = new ConcurrentHashMap<>();

    private Store(Context c) {
        super(c, "webtran10.db", null, 1);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE messages(id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "peer TEXT, dir TEXT, from_ip TEXT, from_name TEXT, type TEXT,"
                + "text TEXT, filename TEXT, file_id TEXT, filesize INTEGER DEFAULT 0,"
                + "src TEXT DEFAULT '', msg_id TEXT DEFAULT '', status TEXT DEFAULT 'done',"
                + "ts INTEGER)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int o, int n) {
        db.execSQL("DROP TABLE IF EXISTS messages");
        onCreate(db);
    }

    private static Store instance;

    public static synchronized Store get(Context c) {
        if (instance == null) instance = new Store(c.getApplicationContext());
        return instance;
    }

    /** 收件去重：同 msg_id 的入站消息只存一次 */
    public boolean hasInbox(String msgId) {
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT 1 FROM messages WHERE msg_id=? AND dir='in' LIMIT 1", new String[]{msgId});
        boolean has = c.moveToNext();
        c.close();
        return has;
    }

    public long insert(String peer, String dir, String fromIp, String fromName,
                       String type, String text, String filename, String fileId,
                       long filesize, String src, String msgId, String status, long ts) {
        ContentValues v = new ContentValues();
        v.put("peer", peer); v.put("dir", dir); v.put("from_ip", fromIp);
        v.put("from_name", fromName); v.put("type", type); v.put("text", text);
        v.put("filename", filename); v.put("file_id", fileId); v.put("filesize", filesize);
        v.put("src", src); v.put("msg_id", msgId); v.put("status", status); v.put("ts", ts);
        return getWritableDatabase().insert("messages", null, v);
    }

    private Msg fromCursor(Cursor c) {
        Msg m = new Msg();
        m.id = c.getLong(0); m.peer = c.getString(1); m.dir = c.getString(2);
        m.fromIp = c.getString(3); m.fromName = c.getString(4); m.type = c.getString(5);
        m.text = c.getString(6); m.filename = c.getString(7); m.fileId = c.getString(8);
        m.filesize = c.getLong(9); m.src = c.getString(10); m.msgId = c.getString(11);
        m.status = c.getString(12); m.ts = c.getLong(13);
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

    /** 重试前刷新时间戳，否则下一轮 expire 立刻再判失败 */
    public void touch(long id, long ts) {
        ContentValues v = new ContentValues();
        v.put("status", "pending"); v.put("ts", ts);
        getWritableDatabase().update("messages", v, "id=?", new String[]{String.valueOf(id)});
    }

    public void exec(String sql, Object[] args) {
        getWritableDatabase().execSQL(sql, args);
    }

    public void delete(long id) {
        getWritableDatabase().delete("messages", "id=?", new String[]{String.valueOf(id)});
    }

    /** 超过 6s 仍 pending 的上行 → failed（与桌面 client.py 一致） */
    public void expire(long beforeMs) {
        ContentValues v = new ContentValues();
        v.put("status", "failed");
        getWritableDatabase().update("messages", v,
                "dir='out' AND status='pending' AND ts<?", new String[]{String.valueOf(beforeMs)});
    }
}
