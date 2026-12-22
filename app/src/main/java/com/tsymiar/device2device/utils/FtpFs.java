package com.tsymiar.device2device.utils;

import android.text.TextUtils;

import org.apache.commons.net.ftp.FTP;
import org.apache.commons.net.ftp.FTPClient;
import org.apache.commons.net.ftp.FTPFile;
import org.apache.commons.net.ftp.FTPReply;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** FTP 目录浏览（Apache Commons Net，被动模式 + 二进制） */
final class FtpFs implements RemoteFs {

    private final StorageStore.Entry mEntry;
    private FTPClient mClient;

    FtpFs(StorageStore.Entry entry) {
        mEntry = entry;
    }

    private synchronized FTPClient client() throws IOException {
        if (mClient != null && mClient.isConnected()) return mClient;
        FTPClient client = new FTPClient();
        client.setConnectTimeout(15000);
        client.setDefaultTimeout(20000);
        client.setControlEncoding("UTF-8");
        int port = mEntry.port > 0 ? mEntry.port : 21;
        client.connect(mEntry.host, port);
        if (!FTPReply.isPositiveCompletion(client.getReplyCode())) {
            client.disconnect();
            throw new IOException("FTP server refused connection");
        }
        String user = mEntry.anonymous ? "anonymous" : mEntry.username;
        String pass = mEntry.anonymous ? "" : mEntry.password;
        if (!client.login(TextUtils.isEmpty(user) ? "anonymous" : user,
                pass == null ? "" : pass)) {
            client.disconnect();
            throw new IOException("FTP login failed: " + client.getReplyString());
        }
        client.setFileType(FTP.BINARY_FILE_TYPE);
        client.enterLocalPassiveMode();
        mClient = client;
        return client;
    }

    @Override
    public List<RemoteItem> list(String path) throws Exception {
        FTPClient client = client();
        String dir = TextUtils.isEmpty(path) ? "/" : path;
        if (!client.changeWorkingDirectory(dir)) {
            throw new IOException("Cannot open FTP directory: " + dir);
        }
        FTPFile[] files = client.listFiles();
        if (files == null) throw new IOException("Cannot list FTP directory: " + dir);
        List<RemoteItem> result = new ArrayList<>();
        for (FTPFile file : files) {
            String name = file.getName();
            if (TextUtils.isEmpty(name) || ".".equals(name) || "..".equals(name)) continue;
            long modified = file.getTimestamp() != null
                    ? file.getTimestamp().getTimeInMillis() : 0L;
            result.add(new RemoteItem(RemoteFs.joinPath(dir, name), name,
                    file.isDirectory(), file.getSize(), modified));
        }
        return result;
    }

    @Override
    public InputStream open(String path) throws Exception {
        final FTPClient client = client();
        InputStream raw = client.retrieveFileStream(path);
        if (raw == null) throw new IOException("Cannot read FTP file: " + path);
        return new FilterInputStream(raw) {
            @Override
            public void close() throws IOException {
                try {
                    super.close();
                } finally {
                    client.completePendingCommand();
                }
            }
        };
    }

    @Override
    public synchronized void close() {
        if (mClient != null) {
            // 不做 logout：断网时会等到超时，直接断开更快
            try {
                mClient.disconnect();
            } catch (IOException ignored) {
            }
            mClient = null;
        }
    }
}
