package com.tsymiar.device2device.utils;

import android.net.Uri;
import android.text.TextUtils;

import jcifs.CIFSContext;
import jcifs.config.PropertyConfiguration;
import jcifs.context.BaseContext;
import jcifs.smb.NtlmPasswordAuthenticator;
import jcifs.smb.SmbFile;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/** SMB / CIFS 目录浏览（jcifs-ng 2.1.10） */
final class SmbFs implements RemoteFs {

    private final StorageStore.Entry mEntry;
    private CIFSContext mBaseContext;
    private CIFSContext mContext;

    SmbFs(StorageStore.Entry entry) {
        mEntry = entry;
    }

    private synchronized CIFSContext context() throws Exception {
        if (mContext != null) return mContext;
        Properties props = new Properties();
        props.setProperty("jcifs.smb.client.responseTimeout", "20000");
        props.setProperty("jcifs.smb.client.connTimeout", "15000");
        CIFSContext base = new BaseContext(new PropertyConfiguration(props));
        mBaseContext = base;
        CIFSContext ctx = TextUtils.isEmpty(mEntry.username)
                ? base.withCredentials(new NtlmPasswordAuthenticator())
                : base.withCredentials(new NtlmPasswordAuthenticator(
                        mEntry.domain == null ? "" : mEntry.domain,
                        mEntry.username,
                        mEntry.password == null ? "" : mEntry.password));
        mContext = ctx;
        return ctx;
    }

    private String url(String path) {
        int port = mEntry.port > 0 ? mEntry.port : 445;
        String p = TextUtils.isEmpty(path) ? "/" : path;
        if (!p.startsWith("/")) p = "/" + p;
        return "smb://" + mEntry.host + ":" + port + p;
    }

    /** 把 SmbFile 的完整 URL 转成相对于 smb://host:port 的路径 */
    private String relativePath(SmbFile file) {
        String raw = file.getPath();
        int scheme = raw.indexOf("://");
        if (scheme < 0) return "/";
        int slash = raw.indexOf('/', scheme + 3);
        return slash < 0 ? "/" : Uri.decode(raw.substring(slash));
    }

    @Override
    public List<RemoteItem> list(String path) throws Exception {
        CIFSContext ctx = context();
        SmbFile dir = new SmbFile(url(path), ctx);
        SmbFile[] files = dir.listFiles();
        if (files == null) throw new Exception("Cannot list SMB path: " + path);
        List<RemoteItem> result = new ArrayList<>();
        for (SmbFile file : files) {
            String name = Uri.decode(file.getName());
            if (TextUtils.isEmpty(name)) continue;
            result.add(new RemoteItem(relativePath(file), name,
                    file.isDirectory(), file.length(), file.lastModified()));
        }
        return result;
    }

    @Override
    public InputStream open(String path) throws Exception {
        return new SmbFile(url(path), context()).getInputStream();
    }

    @Override
    public synchronized void close() {
        mContext = null;
        if (mBaseContext != null) {
            try {
                mBaseContext.close();
            } catch (Exception ignored) {
            }
            mBaseContext = null;
        }
    }
}
