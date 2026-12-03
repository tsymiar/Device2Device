/*
 * Copyright (C) 2015 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.tsymiar.device2device.utils;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.preference.PreferenceManager;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.util.Log;

import androidx.annotation.StringRes;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Kitchen sink for small utility functions
 */
public class Utils {
    private static final String TAG = "Utils";
    public static double median(ArrayList<Double> arrList) {
        ArrayList<Double> lst = new ArrayList<>(arrList);
        Collections.sort(lst);
        int len = lst.size();
        if (len == 0) {
            return Double.NaN;
        }

        if (len % 2 == 1) {
            return lst.get(len / 2);
        } else {
            return 0.5 * (lst.get(len / 2) + lst.get(len / 2 - 1));
        }
    }

    public static double mean(double[] x) {
        double s = 0;
        for (double v: x) s += v;
        return s / x.length;
    }

    /**
     * Linear interpolation styled after numpy.interp()
     * returns values at points x interpolated using xp, yp data points
     * Both x and xp must be monotonically increasing.
     */
    public static double[] interp(double[] x, double[] xp, double[] yp) {
        // assuming that x and xp are already sorted.
        // go over x and xp as if we are merging them
        double[] y = new double[x.length];
        int i = 0;
        int ip = 0;

        // skip x points that are outside the data
        while (i < x.length && x[i] < xp[0]) i++;

        while (ip < xp.length && i < x.length) {
            // skip until we see an xp >= current x
            while (ip < xp.length && xp[ip] < x[i]) ip++;
            if (ip >= xp.length) break;
            if (xp[ip] == x[i]) {
                y[i] = yp[ip];
            } else {
                double dy = yp[ip] - yp[ip-1];
                double dx = xp[ip] - xp[ip-1];
                y[i] = yp[ip-1] + dy/dx * (x[i] - xp[ip-1]);
            }
            i++;
        }
        return y;
    }

    public static double stdev(double[] a) {
        double m = mean(a);
        double sumsq = 0;
        for (double v : a) sumsq += (v-m)*(v-m);
        return Math.sqrt(sumsq / a.length);
    }

    /**
     * Similar to numpy.extract()
     * returns a shorter array with values taken from x at indices where indicator == value
     */
    public static double[] extract(int[] indicator, int value, double[] arr) {
        if (arr.length != indicator.length) {
            throw new IllegalArgumentException("Length of arr and indicator must be the same.");
        }
        int newLen = 0;
        for (int v: indicator) if (v == value) newLen++;
        double[] newx = new double[newLen];

        int j = 0;
        for (int i=0; i<arr.length; i++) {
            if (indicator[i] == value) {
                newx[j] = arr[i];
                j++;
            }
        }
        return newx;
    }

    public static String array2string(double[] a, String format) {
        StringBuilder sb = new StringBuilder();
        sb.append("array([");
        for (double x: a) {
            sb.append(String.format(format, x));
            sb.append(", ");
        }
        sb.append("])");
        return sb.toString();
    }

    public static int argmax(double[] a) {
        int imax = 0;
        for (int i=1; i<a.length; i++) if (a[i] > a[imax]) imax = i;
        return imax;
    }

    public static int argmin(double[] a) {
        int imin = 0;
        for (int i=1; i<a.length; i++) if (a[i] < a[imin]) imin = i;
        return imin;
    }

    private static double getShiftError(double[] laserT, double[] touchT, double[] touchY, double shift) {
        double[] T = new double[laserT.length];
        for (int j=0; j<T.length; j++) {
            T[j] = laserT[j] + shift;
        }
        double [] laserY = Utils.interp(T, touchT, touchY);
        // TODO: Think about throwing away a percentile of most distanced points for noise reduction
        return Utils.stdev(laserY);
    }

    /**
     * Simplified Java re-implementation or py/qslog/minimization.py.
     * This is very specific to the drag latency algorithm.
     *
     * tl;dr: Shift laser events by some time delta and see how well they fit on a horizontal line.
     * Delta that results in the best looking straight line is the latency.
     */
    public static double findBestShift(double[] laserT, double[] touchT, double[] touchY) {
        int steps = 1500;
        double[] shiftSteps = new double[]{0.1, 0.01};  // milliseconds
        double[] stddevs = new double[steps];
        double bestShift = shiftSteps[0]*steps/2;
        for (final double shiftStep : shiftSteps) {
            for (int i = 0; i < steps; i++) {
                stddevs[i] = getShiftError(laserT, touchT, touchY, bestShift + shiftStep * i - shiftStep * steps / 2);
            }
            bestShift = argmin(stddevs) * shiftStep + bestShift - shiftStep * steps / 2;
        }
        return bestShift;
    }

    static byte[] char2byte(char c) {
        return new byte[]{(byte) c};
    }

    static int getIntPreference(Context context, @StringRes int keyId, int defaultValue) {
        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(context);
        return preferences.getInt(context.getString(keyId), defaultValue);
    }

    static boolean getBooleanPreference(Context context, @StringRes int keyId, boolean defaultValue) {
        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(context);
        return preferences.getBoolean(context.getString(keyId), defaultValue);
    }

    static String getStringPreference(Context context, @StringRes int keyId, String defaultValue) {
        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(context);
        return preferences.getString(context.getString(keyId), defaultValue);
    }

    public static class Time {
        public int x;
        public short y;
        public char z;
        public long t;

        public static int length = 16;

        public byte[] toByte() {
            byte[] b = new byte[16];
            int v = x;
            for (int i = 0; i < 4; i++) {
                b[i] = Integer.valueOf(v & 0xff).byteValue();
                v = v >> 8;
            }
            v = y;
            for (int i = b.length - 14; i > -1; i--) {
                b[i] = Integer.valueOf(v & 0xff).byteValue();
                v = v >> 8;
            }
            b[6] = (byte) (z >>> 8);
            b[7] = (byte) z;
            b[8] = (byte) (t);
            b[9] = (byte) (t >>> 8);
            b[10] = (byte) (t >>> 16);
            b[11] = (byte) (t >>> 24);
            b[12] = (byte) (t >>> 32);
            b[13] = (byte) (t >>> 40);
            b[14] = (byte) (t >>> 48);
            b[15] = (byte) (t >>> 56);
            return b;
        }
    }

    public static String MD5(String plainText)
    {
        byte[] secretBytes;
        try {
            secretBytes = MessageDigest.getInstance("md5").digest(
                    plainText.getBytes());
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("no such md5!");
        }
        StringBuilder md5code = new StringBuilder(new BigInteger(1, secretBytes).toString(16));
        for (int i = 0; i < 32 - md5code.length(); i++) {
            md5code.insert(0, "0");
        }
        return md5code.toString();
    }

    /**
     * 获取本机 WiFi IPv4 地址
     */
    public static String getLocalWifiIp(Context context) {
        // 优先从 WiFi 获取
        try {
            WifiManager wifiManager = (WifiManager) context.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wifiManager != null) {
                WifiInfo wifiInfo = wifiManager.getConnectionInfo();
                int ip = wifiInfo.getIpAddress();
                if (ip != 0) {
                    return Formatter.formatIpAddress(ip);
                }
            }
        } catch (Exception e) {
            Log.d(TAG, "WifiManager IP lookup failed, try network interfaces", e);
        }

        // 备选：遍历网络接口。
        // 注意别挑到 VPN(tun*) / 拨号(ppp*) / 蜂窝(rmnet*、ccmni*) 这类网卡 ——
        // 它们的地址对端根本连不上，而本端自测走 127.0.0.1 完全发现不了这个问题。
        try {
            InetAddress fallback = null;
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface iface = interfaces.nextElement();
                if (iface.isLoopback() || !iface.isUp()) continue;
                String name = iface.getName() == null
                        ? "" : iface.getName().toLowerCase(java.util.Locale.US);
                if (name.startsWith("tun") || name.startsWith("ppp")
                        || name.startsWith("rmnet") || name.startsWith("ccmni")
                        || name.startsWith("clat")) {
                    continue;
                }
                Enumeration<InetAddress> addresses = iface.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress addr = addresses.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        // Wi-Fi / 以太网优先；其它类型只作兜底
                        if (name.startsWith("wlan") || name.startsWith("eth")
                                || name.startsWith("ap") || name.startsWith("wlp")
                                || name.startsWith("en")) {
                            return addr.getHostAddress();
                        }
                        if (fallback == null) fallback = addr;
                    }
                }
            }
            if (fallback != null) return fallback.getHostAddress();
        } catch (Exception e) {
            Log.w(TAG, "enumerate network interfaces failed", e);
        }

        return "127.0.0.1";
    }

    /** 分享大文件（相册视频等）时用大缓冲，显著减少 read/write 系统调用次数 */
    private static final int SHARE_COPY_BUFFER = 256 * 1024;

    /** 把分享进来的 content URI 复制到应用缓存，返回本地路径（失败返回 null） */
    public static String copyUriToCache(Context context, Uri uri) {
        if (context == null || uri == null) return null;
        try {
            ContentResolver resolver = context.getContentResolver();
            String name = null;
            try (Cursor cursor = resolver.query(uri, new String[]{"_display_name"},
                    null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    name = cursor.getString(0);
                }
            }
            if (TextUtils.isEmpty(name)) {
                name = "share_" + System.currentTimeMillis();
            }
            File dest = new File(context.getCacheDir(), name);
            try (InputStream in = resolver.openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(dest)) {
                if (in == null) return null;
                byte[] buf = new byte[SHARE_COPY_BUFFER];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
            }
            return dest.getAbsolutePath();
        } catch (Exception e) {
            return null;
        }
    }

    /** 多文件分享：并行复制，结果顺序与传入 URI 一致；失败项返回 null */
    public static List<String> copyUriToCacheParallel(Context context, List<Uri> uris) {
        List<String> result = new ArrayList<>();
        if (context == null || uris == null) return result;
        if (uris.size() == 1) {
            result.add(copyUriToCache(context, uris.get(0)));
            return result;
        }
        int threads = Math.min(4, uris.size());
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<String>> futures = new ArrayList<>(uris.size());
        for (Uri uri : uris) {
            futures.add(pool.submit(new Callable<String>() {
                @Override public String call() {
                    return copyUriToCache(context, uri);
                }
            }));
        }
        try {
            for (Future<String> f : futures) {
                try {
                    result.add(f.get());
                } catch (Exception e) {
                    result.add(null);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return result;
    }
}
