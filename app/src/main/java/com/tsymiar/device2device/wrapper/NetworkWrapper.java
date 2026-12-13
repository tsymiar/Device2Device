package com.tsymiar.device2device.wrapper;

public class NetworkWrapper {
    static {
        System.loadLibrary("jniComm");
    }

    // TCP
    public static native int startTcpServer(int port);
    public static native int stopTcpServer();

    // UDP
    public static native int startUdpServer(int port);
    public static native int sendUdpData(String text, int len);

    // KCP
    public static native int startKcpServer(int port);
    public static native int stopKcpServer();
    public static native int startKcpClient(String addr, int port);
    public static native int stopKcpClient();
    /** 客户端发一条数据（服务端收到的内容会回传到页面底部 hint 区） */
    public static native int sendKcpData(String text, int len);

    // 文件传输服务器
    public static native int startFileMsgServer(int port);

    // 文件传输客户端
    public static native int connectFileMsgServer(String ip, int port);

    // 断开连接
    public static native void disconnectFileMsg();

    // 发送文件
    public static native int postLocalFile(String filePath);

    /** 拉取对端文件（自带连接流程，不必先 Connect）；-5 表示对端没有该文件 */
    public static native int requestFile(String ip, int port, String fileName);

    /** 请求取消当前发送/拉取，在下一个分片边界生效 */
    public static native void cancelFileTransfer();

    /** 请对端删除上次取消残留的半截文件（按原始文件名匹配） */
    public static native int deletePartialFile(String fileName);

    /** ENOTCONN 是否走指数退避（默认关闭） */
    public static native void setFileBackoffEnabled(boolean enabled);

    public static native void setFileSavePath(String path);

    // 停止服务器
    public static native void stopFileMsgServer();

    // 查询状态
    public static native boolean isFileMsgConnected();

    public static native boolean isFileMsgServerRunning();

    public static native int getFileMsgClientCount();

    // 文件传输的 LAN 自动发现（UDP 8801 信标）：服务端广播本机，客户端监听对端
    /** 服务端是否对外广播信标（默认开，运行中拨动即时生效） */
    public static native void setFileDiscoveryEnabled(boolean enabled);

    public static native boolean isFileDiscoveryEnabled();

    /** 服务端此刻是否真的在广播（需服务端已启动且开关打开） */
    public static native boolean isFileBroadcasting();

    /** 开始监听对端信标；发现结果通过 Receiver.FILE_PEER 回传（"ip:port;ip:port"） */
    public static native void startFileDiscovery();

    public static native void stopFileDiscovery();

    public static native boolean isFileDiscoveryRunning();

    /** 当前发现快照 "ip:port;ip:port"（"NONE" = 一台都没有），给不订阅消息的界面轮询用 */
    public static native String getFileDiscoverPeers();

    /** 当前传输进度 "current|total"（字节），通知栏轮询用 */
    public static native String getFileTransferProgress();

    // 局域网文本消息：收发走 KCP over UDP（一个绑本端口的 socket，按对端地址取 ikcp 会话直接发，
    // 大消息自动分片），设备发现走 UDP 广播，
    // 发现结果与收发内容通过 Receiver.LAN_PEER / LAN_MESSAGE 回传
    public static native int startLanMessenger(String name, String selfIp, int port);

    public static native void stopLanMessenger();

    public static native int sendLanMessage(String ip, int port, String text);

    /** 图片走同一条链路，body 是 JPEG 转出来的 base64；返回 -4 表示超出上限，需要再压小一点 */
    public static native int sendLanImage(String ip, int port, String base64);

    /** 语音消息走同一条链路，body 是 AAC 转出来的 base64；返回 -4 表示超出 256KB 上限 */
    public static native int sendLanAudio(String ip, int port, String base64);

    public static native void refreshLanPeers();

    /** 设置发现用的广播端口（与收发的 KCP 端口分开，默认 39001） */
    public static native void setLanDiscoveryPort(int port);

    /** 设置发现广播目标地址：空 = 广播 255.255.255.255，默认 239.255.88.2（组播），可填组播或单播地址 */
    public static native void setLanDiscoveryAddress(String address);
}
