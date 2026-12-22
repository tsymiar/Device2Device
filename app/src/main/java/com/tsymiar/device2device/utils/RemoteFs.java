package com.tsymiar.device2device.utils;

import android.text.TextUtils;

import java.io.InputStream;
import java.util.List;

/**
 * 服务器与本地快捷目录（Android/data、Android/obb、FTP / SFTP / SMB）的统一浏览接口。
 * 所有方法都在后台线程调用：path 为以 '/' 开头的路径，具体含义由各实现解释。
 */
public interface RemoteFs {

    final class RemoteItem {
        public final String path;
        public final String name;
        public final boolean directory;
        public final long size;
        public final long modified;

        public RemoteItem(String path, String name, boolean directory,
                          long size, long modified) {
            this.path = path;
            this.name = name;
            this.directory = directory;
            this.size = size;
            this.modified = modified;
        }
    }

    List<RemoteItem> list(String path) throws Exception;

    InputStream open(String path) throws Exception;

    void close();

    static RemoteFs create(StorageStore.Entry entry) {
        switch (entry.type) {
            case StorageStore.TYPE_ANDROID_DATA:
            case StorageStore.TYPE_ANDROID_OBB:
                return new LocalFs(entry);
            case StorageStore.TYPE_FTP:
                return new FtpFs(entry);
            case StorageStore.TYPE_SFTP:
                return new SftpFs(entry);
            case StorageStore.TYPE_SMB:
                return new SmbFs(entry);
            default:
                throw new IllegalArgumentException("Unsupported remote storage type: "
                        + entry.type);
        }
    }

    static String joinPath(String base, String name) {
        String b = base == null ? "/" : base;
        if (!b.startsWith("/")) b = "/" + b;
        if (!b.endsWith("/")) b += "/";
        return b + name;
    }

    static String rootPath(StorageStore.Entry entry) {
        if (entry.isAndroidShortcut()) return LocalFs.rootPath(entry);
        String path = entry.path;
        if (TextUtils.isEmpty(path)) return "/";
        return path.startsWith("/") ? path : "/" + path;
    }
}
