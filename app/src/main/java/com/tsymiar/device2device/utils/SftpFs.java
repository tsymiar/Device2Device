package com.tsymiar.device2device.utils;

import android.text.TextUtils;
import android.util.Log;

import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.sftp.FileAttributes;
import net.schmizz.sshj.sftp.RemoteFile;
import net.schmizz.sshj.sftp.RemoteResourceInfo;
import net.schmizz.sshj.sftp.SFTPClient;
import net.schmizz.sshj.transport.verification.PromiscuousVerifier;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Provider;
import java.security.Security;
import java.util.ArrayList;
import java.util.List;

import javax.crypto.KeyAgreement;

import org.bouncycastle.jce.provider.BouncyCastleProvider;

/**
 * SFTP 目录浏览（sshj 0.35.0）。
 *
 * 不用 Apache MINA SSHD 的原因：本应用 SSH 服务端会全局禁用 BouncyCastle / EdDSA，
 * 且 Android 上没有 sshd 的 SecurityProviderRegistrar ServiceLoader 资源，
 * 导致 sshd 作为 SFTP 客户端时缺少加密与密钥交换算法而无法连接。
 * sshj 显式注册各算法，且与服务端组件互不干扰。
 */
final class SftpFs implements RemoteFs {

    private static final int TIMEOUT_MS = 20000;

    private final StorageStore.Entry mEntry;
    private SSHClient mSsh;
    private SFTPClient mSftp;

    SftpFs(StorageStore.Entry entry) {
        mEntry = entry;
    }

    /**
     * Android 系统内置一个精简版名为「BC」的 JCE provider，不含 ECDSA KeyFactory；
     * sshj 检测到 BC 已存在便不会注册应用打包的完整 BouncyCastle，握手时会报
     * "no such algorithm: ECDSA for provider BC"。这里校验并替换成完整 BC。
     */
    private static synchronized void ensureBouncyCastle() {
        try {
            Provider bc = Security.getProvider("BC");
            boolean usable = bc != null;
            if (usable) {
                try {
                    KeyFactory.getInstance("ECDSA", bc);
                    KeyFactory.getInstance("EC", bc);
                    MessageDigest.getInstance("MD5", bc);
                    KeyAgreement.getInstance("DH", bc);
                } catch (GeneralSecurityException e) {
                    usable = false;
                }
            }
            if (!usable) {
                if (bc != null) Security.removeProvider("BC");
                Security.insertProviderAt(new BouncyCastleProvider(), 1);
            }
        } catch (Throwable t) {
            Log.w("SftpFs", "Failed to register BouncyCastle provider: " + t.getMessage());
        }
    }

    private synchronized SFTPClient client() throws IOException {
        if (mSftp != null) return mSftp;
        ensureBouncyCastle();
        SSHClient ssh = new SSHClient();
        ssh.setTimeout(TIMEOUT_MS);
        // 个人文件浏览器首次连接信任主机密钥，不做严格 known_hosts 校验
        ssh.addHostKeyVerifier(new PromiscuousVerifier());
        try {
            int port = mEntry.port > 0 ? mEntry.port : 22;
            ssh.connect(mEntry.host, port);
            String user = TextUtils.isEmpty(mEntry.username) ? "anonymous" : mEntry.username;
            if (!TextUtils.isEmpty(mEntry.password)) {
                ssh.authPassword(user, mEntry.password);
            } else {
                ssh.auth(user);
            }
            mSsh = ssh;
            mSftp = ssh.newSFTPClient();
            return mSftp;
        } catch (IOException | RuntimeException e) {
            try {
                ssh.disconnect();
            } catch (Throwable ignored) {
            }
            throw e;
        }
    }

    @Override
    public List<RemoteItem> list(String path) throws Exception {
        SFTPClient sftp = client();
        String dir = TextUtils.isEmpty(path) ? "/" : path;
        List<RemoteItem> result = new ArrayList<>();
        for (RemoteResourceInfo info : sftp.ls(dir)) {
            String name = info.getName();
            if (TextUtils.isEmpty(name) || ".".equals(name) || "..".equals(name)) continue;
            FileAttributes attrs = info.getAttributes();
            long size = attrs != null ? attrs.getSize() : 0L;
            // SFTP 协议的 mtime 单位是秒
            long modified = attrs != null ? attrs.getMtime() * 1000L : 0L;
            result.add(new RemoteItem(RemoteFs.joinPath(dir, name), name,
                    info.isDirectory(), size, modified));
        }
        return result;
    }

    @Override
    public InputStream open(String path) throws Exception {
        final RemoteFile file = client().open(path);
        try {
            return new FilterInputStream(file.new RemoteFileInputStream()) {
                @Override
                public void close() throws IOException {
                    try {
                        super.close();
                    } finally {
                        file.close();
                    }
                }
            };
        } catch (RuntimeException e) {
            try {
                file.close();
            } catch (Throwable ignored) {
            }
            throw e;
        }
    }

    @Override
    public synchronized void close() {
        if (mSftp != null) {
            try {
                mSftp.close();
            } catch (Throwable ignored) {
            }
            mSftp = null;
        }
        if (mSsh != null) {
            try {
                mSsh.disconnect();
            } catch (Throwable ignored) {
            }
            mSsh = null;
        }
    }
}
