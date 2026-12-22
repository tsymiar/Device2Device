package com.tsymiar.device2device.utils;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.os.Environment;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.text.TextUtils;

import androidx.documentfile.provider.DocumentFile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 文件浏览器「添加存储空间」的持久化，参考 MaterialFiles 的 AddStorageDialogFragment：
 * 支持 Android/data、Android/obb 快捷入口、SAF 目录树（外部存储空间），以及
 * FTP / SFTP / SMB 网络存储，全部保存到 SharedPreferences（JSON），重启后仍可浏览。
 */
public final class StorageStore {

    public static final int TYPE_DOCUMENT_TREE = 0;
    public static final int TYPE_ANDROID_DATA = 1;
    public static final int TYPE_ANDROID_OBB = 2;
    public static final int TYPE_FTP = 3;
    public static final int TYPE_SFTP = 4;
    public static final int TYPE_SMB = 5;

    private static final String EXTERNAL_STORAGE_AUTHORITY =
            "com.android.externalstorage.documents";
    private static final String PRIMARY_ANDROID_DATA = "primary:Android/data";
    private static final String PRIMARY_ANDROID_OBB = "primary:Android/obb";

    public static final class Entry {
        public final long id;
        public final String name;
        public final int type;
        public final String uri;
        public final String host;
        public final int port;
        public final String username;
        public final String password;
        public final String domain;
        public final String path;
        public final boolean anonymous;
        public final String treeUri; // 兼容旧字段

        Entry(long id, String name, int type, String uri, String host, int port,
              String username, String password, String domain, String path,
              boolean anonymous) {
            this.id = id;
            this.name = name;
            this.type = type;
            this.uri = uri;
            this.host = host;
            this.port = port;
            this.username = username;
            this.password = password;
            this.domain = domain;
            this.path = path;
            this.anonymous = anonymous;
            this.treeUri = uri;
        }

        public Uri uri() {
            return Uri.parse(uri);
        }

        public boolean isDocumentStorage() {
            return type == TYPE_DOCUMENT_TREE;
        }

        /** Android/data 或 Android/obb 快捷入口（需 MANAGE_EXTERNAL_STORAGE） */
        public boolean isAndroidShortcut() {
            return type == TYPE_ANDROID_DATA || type == TYPE_ANDROID_OBB;
        }

        /** 快捷入口对应的本地目录 */
        public File localRoot() {
            String sub = type == TYPE_ANDROID_OBB ? "Android/obb" : "Android/data";
            return new File(Environment.getExternalStorageDirectory(), sub);
        }

        /** SAF 目录树 URI */
        public Uri treeUri() {
            return uri();
        }

        /** SAF 起始 documentId */
        public String documentId() {
            return DocumentsContract.getTreeDocumentId(uri());
        }

        /** 列表副标题：展示连接地址或目录路径 */
        public String subtitle() {
            switch (type) {
                case TYPE_ANDROID_DATA:
                    return "Android/data";
                case TYPE_ANDROID_OBB:
                    return "Android/obb";
                case TYPE_FTP:
                case TYPE_SFTP:
                case TYPE_SMB:
                    String base = host + ":" + port;
                    return TextUtils.isEmpty(path) ? base : base + "  " + path;
                default:
                    String last = uri().getLastPathSegment();
                    return TextUtils.isEmpty(last) ? uri : Uri.decode(last);
            }
        }

        public static String typeName(int type) {
            switch (type) {
                case TYPE_ANDROID_DATA:
                    return "Android/data";
                case TYPE_ANDROID_OBB:
                    return "Android/obb";
                case TYPE_FTP:
                    return "FTP";
                case TYPE_SFTP:
                    return "SFTP";
                case TYPE_SMB:
                    return "SMB";
                default:
                    return "SAF";
            }
        }
    }

    private static final String PREF_NAME = "file_browser_storages";
    private static final String KEY_ENTRIES = "entries";
    private static final String KEY_NEXT_ID = "next_id";

    private StorageStore() {
    }

    /** 读取已添加的存储空间列表 */
    public static List<Entry> load(Context context) {
        List<Entry> entries = new ArrayList<>();
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String json = prefs.getString(KEY_ENTRIES, null);
        if (TextUtils.isEmpty(json)) return entries;
        try {
            JSONArray array = new JSONArray(json);
            for (int i = 0; i < array.length(); i++) {
                JSONObject obj = array.getJSONObject(i);
                long id = obj.optLong("id", -1L);
                String uri = obj.optString("uri", obj.optString("treeUri", ""));
                String name = obj.optString("name", "");
                if (id < 0 || uri.isEmpty()) continue;
                int type = obj.optInt("type", TYPE_DOCUMENT_TREE);
                if (type != TYPE_DOCUMENT_TREE && type != TYPE_ANDROID_DATA
                        && type != TYPE_ANDROID_OBB && type != TYPE_FTP
                        && type != TYPE_SFTP && type != TYPE_SMB) continue;
                String host = obj.optString("host", "");
                int port = obj.optInt("port", 0);
                String username = obj.optString("username", "");
                String password = obj.optString("password", "");
                String domain = obj.optString("domain", "");
                String path = obj.optString("path", "");
                boolean anonymous = obj.optBoolean("anonymous", false);
                entries.add(new Entry(id, name, type, uri, host, port,
                        username, password, domain, path, anonymous));
            }
        } catch (JSONException ignored) {
        }
        return entries;
    }

    /** Android/data 或 Android/obb 的 document URI（仅作标识，实际通过本地 File API 浏览） */
    public static String androidShortcutUri(int type) {
        String docId = type == TYPE_ANDROID_OBB ? PRIMARY_ANDROID_OBB : PRIMARY_ANDROID_DATA;
        Uri treeUri = DocumentsContract.buildTreeDocumentUri(EXTERNAL_STORAGE_AUTHORITY, "primary");
        return DocumentsContract.buildDocumentUriUsingTree(treeUri, docId).toString();
    }

    /** 添加一个 Android/data / Android/obb 快捷存储空间 */
    public static Entry addAndroidShortcut(Context context, int type, String name) {
        String uri = androidShortcutUri(type);
        List<Entry> entries = load(context);
        for (Entry entry : entries) {
            if (uri.equals(entry.uri)) return entry;
        }
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        long id = prefs.getLong(KEY_NEXT_ID, 1L);
        Entry entry = new Entry(id, name, type, uri, "", 0, "", "", "", "", false);
        entries.add(entry);
        save(context, entries, id + 1);
        return entry;
    }

    /**
     * 添加一个目录树存储空间：申请持久化权限、按 URI 去重、保存显示名称。
     * 返回 null 表示 URI 无效或权限申请失败。
     */
    public static Entry addDocumentTree(Context context, Uri treeUri) {
        if (treeUri == null) return null;
        String rootId;
        try {
            rootId = DocumentsContract.getTreeDocumentId(treeUri);
        } catch (IllegalArgumentException e) {
            return null;
        }
        ContentResolver resolver = context.getContentResolver();
        int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        try {
            resolver.takePersistableUriPermission(treeUri, flags);
        } catch (SecurityException | IllegalArgumentException | UnsupportedOperationException e) {
            // 选择器返回的 URI 可能没有可持久化授权，这里会抛 IllegalArgumentException
            return null;
        } catch (Throwable t) {
            return null;
        }
        String normalizedUri = treeUri.toString();
        List<Entry> entries = load(context);
        for (Entry entry : entries) {
            if (normalizedUri.equals(entry.uri)) return entry;
        }
        String name;
        try {
            name = resolveDisplayName(context, treeUri, rootId);
        } catch (Throwable t) {
            name = "";
        }
        if (TextUtils.isEmpty(name)) {
            name = Uri.decode(rootId);
            int colon = name.lastIndexOf(':');
            if (colon >= 0 && colon < name.length() - 1) name = name.substring(colon + 1);
        }
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        long id = prefs.getLong(KEY_NEXT_ID, 1L);
        Entry entry = new Entry(id, name, TYPE_DOCUMENT_TREE, normalizedUri,
                "", 0, "", "", "", "", false);
        entries.add(entry);
        save(context, entries, id + 1);
        return entry;
    }

    /** 构造网络存储的标准 URI，作为去重与显示依据 */
    public static String normalizeNetworkUri(int type, String host, int port, String path) {
        String safeHost = TextUtils.isEmpty(host) ? "" : host.trim();
        String safePath = TextUtils.isEmpty(path) ? "" : path.trim();
        if (!safePath.isEmpty() && !safePath.startsWith("/")) safePath = "/" + safePath;
        switch (type) {
            case TYPE_FTP:
                return "ftp://" + safeHost + ":" + port + safePath;
            case TYPE_SFTP:
                return "sftp://" + safeHost + ":" + port + safePath;
            case TYPE_SMB:
                return "smb://" + safeHost + ":" + port + safePath;
            default:
                return "";
        }
    }

    /** 添加 FTP / SFTP / SMB 存储空间 */
    public static Entry addNetwork(Context context, int type, String name, String host, int port,
                                   String username, String password, String domain, String path,
                                   boolean anonymous) {
        String uri = normalizeNetworkUri(type, host, port, path);
        if (TextUtils.isEmpty(uri)) return null;
        List<Entry> entries = load(context);
        for (Entry entry : entries) {
            if (entry.type == type && uri.equals(entry.uri)
                    && TextUtils.equals(username, entry.username)) return entry;
        }
        if (TextUtils.isEmpty(name)) {
            name = TextUtils.isEmpty(host) ? Entry.typeName(type)
                    : Entry.typeName(type) + " · " + host;
        }
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        long id = prefs.getLong(KEY_NEXT_ID, 1L);
        Entry entry = new Entry(id, name, type, uri, host, port, username, password,
                domain, path, anonymous);
        entries.add(entry);
        save(context, entries, id + 1);
        return entry;
    }

    /** 移除存储空间，同时释放 SAF 已授予的持久化 URI 权限 */
    public static void remove(Context context, Entry target) {
        List<Entry> entries = load(context);
        boolean removed = false;
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).id == target.id) {
                entries.remove(i);
                removed = true;
                break;
            }
        }
        if (!removed) return;
        if (target.type == TYPE_DOCUMENT_TREE) {
            try {
                context.getContentResolver().releasePersistableUriPermission(target.uri(),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (SecurityException ignored) {
            }
        }
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        save(context, entries, prefs.getLong(KEY_NEXT_ID, 1L));
    }

    /** 重命名存储空间（所有类型均可），返回更新后的条目；找不到目标返回 null */
    public static Entry rename(Context context, Entry target, String name) {
        if (TextUtils.isEmpty(name)) return null;
        List<Entry> entries = load(context);
        Entry updated = null;
        for (int i = 0; i < entries.size(); i++) {
            Entry cur = entries.get(i);
            if (cur.id != target.id) continue;
            updated = new Entry(cur.id, name, cur.type, cur.uri, cur.host, cur.port,
                    cur.username, cur.password, cur.domain, cur.path, cur.anonymous);
            entries.set(i, updated);
            break;
        }
        if (updated == null) return null;
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        save(context, entries, prefs.getLong(KEY_NEXT_ID, 1L));
        return updated;
    }

    /** 编辑网络存储的连接信息（主机/端口/账号密码等），返回更新后的条目；找不到目标返回 null */
    public static Entry updateNetwork(Context context, Entry target, String host, int port,
                                      String username, String password, String domain,
                                      String path, boolean anonymous) {
        String uri = normalizeNetworkUri(target.type, host, port, path);
        if (TextUtils.isEmpty(uri)) return null;
        List<Entry> entries = load(context);
        Entry updated = null;
        for (int i = 0; i < entries.size(); i++) {
            Entry cur = entries.get(i);
            if (cur.id != target.id) continue;
            String name = Entry.typeName(target.type) + " · " + host;
            updated = new Entry(cur.id, name, cur.type, uri, host, port,
                    username, password, domain, path, anonymous);
            entries.set(i, updated);
            break;
        }
        if (updated == null) return null;
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        save(context, entries, prefs.getLong(KEY_NEXT_ID, 1L));
        return updated;
    }

    private static void save(Context context, List<Entry> entries, long nextId) {
        JSONArray array = new JSONArray();
        for (Entry entry : entries) {
            JSONObject obj = new JSONObject();
            try {
                obj.put("id", entry.id);
                obj.put("name", entry.name);
                obj.put("type", entry.type);
                obj.put("uri", entry.uri);
                obj.put("host", entry.host);
                obj.put("port", entry.port);
                obj.put("username", entry.username);
                obj.put("password", entry.password);
                obj.put("domain", entry.domain);
                obj.put("path", entry.path);
                obj.put("anonymous", entry.anonymous);
                array.put(obj);
            } catch (JSONException ignored) {
            }
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ENTRIES, array.toString())
                .putLong(KEY_NEXT_ID, nextId)
                .apply();
    }

    /** 存储空间的显示名称：优先取文档名，其次取目录树 ID 的末段 */
    private static String resolveDisplayName(Context context, Uri treeUri, String rootId) {
        Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId);
        try (Cursor cursor = context.getContentResolver().query(docUri,
                new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                if (index >= 0) {
                    String name = cursor.getString(index);
                    if (!TextUtils.isEmpty(name)) return name;
                }
            }
        } catch (Exception ignored) {
        }
        DocumentFile root = DocumentFile.fromTreeUri(context, treeUri);
        if (root != null && !TextUtils.isEmpty(root.getName())) return root.getName();
        String decoded = Uri.decode(rootId);
        int colon = decoded.lastIndexOf(':');
        if (colon >= 0 && colon < decoded.length() - 1) return decoded.substring(colon + 1);
        return decoded;
    }
}
