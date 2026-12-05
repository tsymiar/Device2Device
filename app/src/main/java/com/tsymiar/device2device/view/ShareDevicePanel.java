package com.tsymiar.device2device.view;

import android.animation.ObjectAnimator;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.LinearInterpolator;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import com.tsymiar.device2device.R;
import com.tsymiar.device2device.utils.ShareDiscovery;
import com.tsymiar.device2device.wrapper.NetworkWrapper;

import java.util.LinkedHashMap;
import java.util.Map;

/** 浮窗与选择框共用的设备面板：标题 + 状态 + 列表，自己轮询发现快照 */
public final class ShareDevicePanel {
    public interface Listener {
        void onDeviceSelected(String ip, String port);

        void onCancel();
    }

    private final Context context;
    private final Listener listener;
    private final int fileCount;
    private final ViewGroup root;
    private final ViewGroup peersBox;
    private final View statusDot;
    private final View emptyView;
    private final View refreshButton;
    private final ImageView refreshIcon;
    private final TextView status;
    private final Map<String, String[]> peers = new LinkedHashMap<>();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean refreshing;
    private ObjectAnimator refreshSpin;
    private final Runnable refreshReset = this::resetRefresh;

    private final Runnable poller = new Runnable() {
        @Override
        public void run() {
            refresh(NetworkWrapper.getFileDiscoverPeers());
            handler.postDelayed(this, 350);
        }
    };

    public ShareDevicePanel(Context context, int fileCount, Listener listener) {
        this.context = new ContextThemeWrapper(context, R.style.AppTheme);
        this.fileCount = fileCount;
        this.listener = listener;

        root = (ViewGroup) LayoutInflater.from(context).inflate(R.layout.dialog_share_picker, null);
        root.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        status = root.findViewById(R.id.share_status);
        statusDot = root.findViewById(R.id.share_dot);
        emptyView = root.findViewById(R.id.share_empty);
        peersBox = root.findViewById(R.id.share_peer_list);
        refreshButton = root.findViewById(R.id.share_refresh);
        refreshIcon = root.findViewById(R.id.share_refresh_icon);
        ((ImageView) root.findViewById(R.id.share_close))
                .setOnClickListener(v -> listener.onCancel());
        root.findViewById(R.id.share_cancel).setOnClickListener(v -> listener.onCancel());
        refreshButton.setOnClickListener(v -> requestRefresh());
        updateStatus();
    }

    public ViewGroup getView() {
        return root;
    }

    public void start() {
        handler.post(poller);
    }

    public void stop() {
        handler.removeCallbacks(poller);
        handler.removeCallbacks(refreshReset);
        if (refreshing) resetRefresh();
    }

    /** 发现快照 "ip:port;ip:port"，"NONE" 表示一台都没有 */
    private void refresh(String snapshot) {
        Map<String, String[]> next = new LinkedHashMap<>();
        if (snapshot != null && !"NONE".equals(snapshot)) {
            for (String item : snapshot.split(";")) {
                String entry = item.trim();
                if (entry.isEmpty()) continue;
                int idx = entry.lastIndexOf(':');
                if (idx <= 0 || idx == entry.length() - 1) continue;
                next.put(entry, new String[]{entry.substring(0, idx), entry.substring(idx + 1)});
            }
        }
        boolean changed = !next.keySet().equals(peers.keySet());
        peers.clear();
        peers.putAll(next);
        updateStatus();
        if (changed) {
            render();
        }
    }

    private void updateStatus() {
        boolean hasPeer = !peers.isEmpty();
        if (refreshing) {
            status.setText(fileCount > 0
                    ? context.getString(R.string.file_msg_share_refreshing_files, fileCount)
                    : context.getString(R.string.file_msg_share_refreshing));
        } else if (fileCount > 0) {
            status.setText(hasPeer
                    ? context.getString(R.string.file_msg_share_tap_files, fileCount)
                    : context.getString(R.string.file_msg_share_waiting_files, fileCount));
        } else {
            status.setText(hasPeer
                    ? R.string.file_msg_share_tap : R.string.file_msg_share_waiting);
        }
        status.setTextColor(ContextCompat.getColor(context,
                hasPeer || refreshing ? R.color.ui_accent : R.color.ui_text_dim));
        statusDot.setActivated(hasPeer);
        emptyView.setVisibility(hasPeer ? View.GONE : View.VISIBLE);
    }

    private void requestRefresh() {
        if (refreshing) return;
        refreshing = true;
        refreshButton.setEnabled(false);
        refreshButton.setActivated(true);
        if (refreshSpin == null) {
            refreshSpin = ObjectAnimator.ofFloat(refreshIcon, View.ROTATION, 0f, 360f);
            refreshSpin.setDuration(800);
            refreshSpin.setInterpolator(new LinearInterpolator());
            refreshSpin.setRepeatCount(ObjectAnimator.INFINITE);
        }
        refreshSpin.start();
        updateStatus();
        ShareDiscovery.stop();
        ShareDiscovery.start();
        handler.removeCallbacks(refreshReset);
        handler.postDelayed(refreshReset, 1500);
    }

    private void resetRefresh() {
        refreshing = false;
        if (refreshSpin != null) {
            refreshSpin.cancel();
            refreshSpin = null;
            refreshIcon.setRotation(0f);
        }
        refreshButton.setActivated(false);
        refreshButton.setEnabled(true);
        updateStatus();
    }

    private void render() {
        peersBox.removeAllViews();
        LayoutInflater inflater = LayoutInflater.from(context);
        for (Map.Entry<String, String[]> entry : peers.entrySet()) {
            final String ip = entry.getValue()[0];
            final String port = entry.getValue()[1];
            View row = inflater.inflate(R.layout.item_share_peer, peersBox, false);
            ((TextView) row.findViewById(R.id.share_peer_ip)).setText(ip);
            ((TextView) row.findViewById(R.id.share_peer_port))
                    .setText(context.getString(R.string.file_msg_peer_port_label, port));
            row.findViewById(R.id.share_peer_dot).setActivated(true);
            row.setOnClickListener(v -> listener.onDeviceSelected(ip, port));
            peersBox.addView(row);
        }
    }
}
