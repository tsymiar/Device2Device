#ifndef DEVICE2DEVICE_JNIMETHODS_H
#define DEVICE2DEVICE_JNIMETHODS_H

#define Callback_WRAPPER(func) Java_com_tsymiar_device2device_wrapper_CallbackWrapper_##func
#define CPP_FUNC_CALL(func) JNICALL Callback_WRAPPER(func)

#define View_WRAPPER(func) Java_com_tsymiar_device2device_wrapper_ViewWrapper_##func
#define CPP_FUNC_VIEW(func) JNICALL View_WRAPPER(func)

#define Time_WRAPPER(func) Java_com_tsymiar_device2device_wrapper_TimeWrapper_##func
#define CPP_FUNC_TIME(func) JNICALL Time_WRAPPER(func)

#define File_WRAPPER(func) Java_com_tsymiar_device2device_wrapper_MediaWrapper_##func
#define CPP_FUNC_FILE(func) JNICALL File_WRAPPER(func)

#define Network_WRAPPER(func) Java_com_tsymiar_device2device_wrapper_NetworkWrapper_##func
#define CPP_FUNC_NETWORK(func) JNICALL Network_WRAPPER(func)

#include <jni.h>

#ifdef __cplusplus
extern "C" {
#endif

JNIEXPORT void CPP_FUNC_CALL(initJvmEnv)(JNIEnv *env, jclass clazz, jstring class_name);
JNIEXPORT jstring CPP_FUNC_CALL(stringGetJNI)(JNIEnv *env, jobject clazz);
JNIEXPORT jobject CPP_FUNC_CALL(getMessage)(JNIEnv *env, jobject , jobject clazz);
JNIEXPORT jlong CPP_FUNC_CALL(timeSetJNI)(JNIEnv *env, jobject clazz, jbyteArray time, jint len);
JNIEXPORT jint CPP_FUNC_CALL(StartSubscribe)(JNIEnv *env, jclass clazz, jstring addr, jint port, jstring topic, jstring viewId, jint id);
JNIEXPORT void CPP_FUNC_CALL(Publish)(JNIEnv *env, jclass clazz, jstring topic, jstring message, jstring addr, jint port, jstring target);
JNIEXPORT void CPP_FUNC_CALL(QuitSubscribe)(JNIEnv *, jclass clazz);

JNIEXPORT void
CPP_FUNC_CALL(callJavaMethod)(JNIEnv *env, jclass clazz, jstring method, jint action,
                              jstring content, jboolean statics = JNI_TRUE);

JNIEXPORT void JNICALL
CPP_FUNC_VIEW(setupSurfaceView)(JNIEnv *env, jclass, jobject texture);
JNIEXPORT void JNICALL
CPP_FUNC_VIEW(unloadSurfaceView)(JNIEnv *env, jclass);
JNIEXPORT void JNICALL
CPP_FUNC_VIEW(setRenderSize)(JNIEnv *env, jclass, jint height, jint width);
JNIEXPORT void JNICALL
CPP_FUNC_VIEW(setLocalFile)(JNIEnv *env, jclass, jstring);
JNIEXPORT jint JNICALL
CPP_FUNC_VIEW(updateEglTexture)(JNIEnv *env, jclass, jobject);
JNIEXPORT jint JNICALL
CPP_FUNC_VIEW(updateEglSurface)(JNIEnv *env, jclass, jobject );
JNIEXPORT jint JNICALL
CPP_FUNC_VIEW(updateCpuTexture)(JNIEnv *env, jclass, jobject , jint);
JNIEXPORT jint JNICALL
CPP_FUNC_VIEW(updateCpuSurface)(JNIEnv *env, jclass, jobject texture);
JNIEXPORT void JNICALL
CPP_FUNC_VIEW(nativeRender)(JNIEnv* env, jobject thiz, jobject surface, jobject texture, jstring filePath);

JNIEXPORT jlong JNICALL CPP_FUNC_TIME(getAbsoluteTimestamp)(JNIEnv *, jclass);
JNIEXPORT jlong JNICALL CPP_FUNC_TIME(getBootTimestamp)(JNIEnv *, jclass);

JNIEXPORT jint JNICALL CPP_FUNC_FILE(convertAudioFiles)(JNIEnv *, jclass, jstring, jstring, jint, jint);

JNIEXPORT jboolean JNICALL CPP_FUNC_FILE(processPcm)(JNIEnv *, jclass, jstring,
                                                      jint, jint, jboolean, jfloat,
                                                      jboolean, jfloat, jint, jint,
                                                      jboolean, jfloat,
                                                      jboolean, jfloat,
                                                      jboolean, jfloat, jobject);

JNIEXPORT jint JNICALL CPP_FUNC_NETWORK(startTcpServer)(JNIEnv* , jclass, jint);
JNIEXPORT jint JNICALL CPP_FUNC_NETWORK(stopTcpServer)(JNIEnv* , jclass);

JNIEXPORT jint JNICALL CPP_FUNC_NETWORK(startUdpServer)(JNIEnv *, jclass, jint);
JNIEXPORT jint JNICALL CPP_FUNC_NETWORK(sendUdpData)(JNIEnv *, jclass, jstring text, jint len);

JNIEXPORT jint JNICALL CPP_FUNC_NETWORK(startKcpServer)(JNIEnv* , jclass, jint);
JNIEXPORT jint JNICALL CPP_FUNC_NETWORK(stopKcpServer)(JNIEnv* , jclass);
JNIEXPORT jint JNICALL CPP_FUNC_NETWORK(startKcpClient)(JNIEnv* , jclass, jstring, jint);
JNIEXPORT jint JNICALL CPP_FUNC_NETWORK(stopKcpClient)(JNIEnv* , jclass);
JNIEXPORT jint JNICALL CPP_FUNC_NETWORK(sendKcpData)(JNIEnv* , jclass, jstring, jint);
// 文件传输 JNI 方法
JNIEXPORT jint JNICALL CPP_FUNC_NETWORK(startFileMsgServer)(JNIEnv*, jclass, jint port);
JNIEXPORT jint JNICALL CPP_FUNC_NETWORK(connectFileMsgServer)(JNIEnv*, jclass, jstring ip, jint port);
JNIEXPORT void JNICALL CPP_FUNC_NETWORK(disconnectFileMsg)(JNIEnv*, jclass);
JNIEXPORT jint JNICALL CPP_FUNC_NETWORK(postLocalFile)(JNIEnv*, jclass, jstring filePath);
JNIEXPORT jint JNICALL CPP_FUNC_NETWORK(requestFile)(JNIEnv*, jclass, jstring ip, jint port, jstring fileName);
JNIEXPORT void JNICALL CPP_FUNC_NETWORK(cancelFileTransfer)(JNIEnv*, jclass);
JNIEXPORT jint JNICALL CPP_FUNC_NETWORK(deletePartialFile)(JNIEnv*, jclass, jstring fileName);
JNIEXPORT void JNICALL CPP_FUNC_NETWORK(setFileBackoffEnabled)(JNIEnv*, jclass, jboolean enabled);
JNIEXPORT void JNICALL CPP_FUNC_NETWORK(setFileSavePath)(JNIEnv*, jclass, jstring path);
JNIEXPORT void JNICALL CPP_FUNC_NETWORK(stopFileMsgServer)(JNIEnv*, jclass);
JNIEXPORT jboolean JNICALL CPP_FUNC_NETWORK(isFileMsgConnected)(JNIEnv*, jclass);
JNIEXPORT jboolean JNICALL CPP_FUNC_NETWORK(isFileMsgServerRunning)(JNIEnv*, jclass);
JNIEXPORT jint JNICALL CPP_FUNC_NETWORK(getFileMsgClientCount)(JNIEnv*, jclass);
// 文件传输的 LAN 自动发现（UDP 8801 信标）：广播开关 + 对端监听
JNIEXPORT void JNICALL CPP_FUNC_NETWORK(setFileDiscoveryEnabled)(JNIEnv*, jclass, jboolean enabled);
JNIEXPORT jboolean JNICALL CPP_FUNC_NETWORK(isFileDiscoveryEnabled)(JNIEnv*, jclass);
JNIEXPORT jboolean JNICALL CPP_FUNC_NETWORK(isFileBroadcasting)(JNIEnv*, jclass);
JNIEXPORT void JNICALL CPP_FUNC_NETWORK(startFileDiscovery)(JNIEnv*, jclass);
JNIEXPORT void JNICALL CPP_FUNC_NETWORK(stopFileDiscovery)(JNIEnv*, jclass);
// 当前发现快照 "ip:port;ip:port"（"NONE" = 一台都没有），供不订阅消息的界面轮询
// 当前传输进度 "current|total"（字节），通知栏/浮窗轮询用
JNIEXPORT jboolean JNICALL CPP_FUNC_NETWORK(isFileDiscoveryRunning)(JNIEnv*, jclass);
JNIEXPORT jstring JNICALL CPP_FUNC_NETWORK(getFileDiscoverPeers)(JNIEnv*, jclass);
JNIEXPORT jstring JNICALL CPP_FUNC_NETWORK(getFileTransferProgress)(JNIEnv*, jclass);
// 局域网文本消息（C++ 实现：UDP 广播做设备发现，KCP over UDP 做收发，一个 socket 同时是客户端与服务端）
JNIEXPORT jint JNICALL CPP_FUNC_NETWORK(startLanMessenger)(JNIEnv*, jclass, jstring name, jstring selfIp, jint port);
JNIEXPORT void JNICALL CPP_FUNC_NETWORK(stopLanMessenger)(JNIEnv*, jclass);
JNIEXPORT jint JNICALL CPP_FUNC_NETWORK(sendLanMessage)(JNIEnv*, jclass, jstring ip, jint port, jstring text);
JNIEXPORT jint JNICALL CPP_FUNC_NETWORK(sendLanImage)(JNIEnv*, jclass, jstring ip, jint port, jstring base64);
JNIEXPORT jint JNICALL CPP_FUNC_NETWORK(sendLanAudio)(JNIEnv*, jclass, jstring ip, jint port, jstring base64);
JNIEXPORT void JNICALL CPP_FUNC_NETWORK(refreshLanPeers)(JNIEnv*, jclass);
JNIEXPORT void JNICALL CPP_FUNC_NETWORK(setLanDiscoveryPort)(JNIEnv*, jclass, jint port);
JNIEXPORT void JNICALL CPP_FUNC_NETWORK(setLanDiscoveryAddress)(JNIEnv*, jclass, jstring address);
#ifdef __cplusplus
}
#endif

#endif //DEVICE2DEVICE_JNIMETHODS_H
