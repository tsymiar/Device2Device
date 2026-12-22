package com.tsymiar.device2device.utils;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** Android/data、Android/obb 本地目录浏览（需 MANAGE_EXTERNAL_STORAGE 授权） */
final class LocalFs implements RemoteFs {

    private final StorageStore.Entry mEntry;

    LocalFs(StorageStore.Entry entry) {
        mEntry = entry;
    }

    @Override
    public List<RemoteItem> list(String path) throws Exception {
        File dir = new File(path);
        File[] files = dir.listFiles();
        if (files == null) {
            throw new IOException("无法读取目录：" + path);
        }
        List<RemoteItem> result = new ArrayList<>();
        for (File file : files) {
            result.add(new RemoteItem(file.getAbsolutePath(), file.getName(),
                    file.isDirectory(), file.isDirectory() ? 0L : file.length(),
                    file.lastModified()));
        }
        return result;
    }

    @Override
    public InputStream open(String path) throws Exception {
        return new FileInputStream(path);
    }

    @Override
    public void close() {
    }

    static String rootPath(StorageStore.Entry entry) {
        return entry.localRoot().getAbsolutePath();
    }
}
