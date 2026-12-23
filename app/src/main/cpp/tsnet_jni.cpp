// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0
//
// Thin JNI bridge between Kotlin (TailscaleNative) and libblizko_tsnet.so (Go tsnet).

#include <jni.h>
#include <android/log.h>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#include "tsnet/libblizko_tsnet.h"

#define TS_LOG_TAG "BlizkoTailscale"
#define TS_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TS_LOG_TAG, __VA_ARGS__)

namespace {

std::string toStdString(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* chars = env->GetStringUTFChars(s, nullptr);
    if (!chars) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(s, chars);
    return out;
}

jstring fromGoCString(JNIEnv* env, char* s) {
    if (!s) return nullptr;
    jstring result = env->NewStringUTF(s);
    tsnet_free_string(s);
    return result;
}

void throwIOException(JNIEnv* env, const char* className, char* goErr, const char* fallback) {
    std::string msg = fallback;
    if (goErr) {
        msg = goErr;
        tsnet_free_string(goErr);
    }
    jclass cls = env->FindClass(className);
    if (cls) {
        env->ThrowNew(cls, msg.c_str());
        env->DeleteLocalRef(cls);
    }
}

} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_app_bystarlight_blizko_tailscale_TailscaleNative_nativeSetInterfaces(
    JNIEnv* env, jclass, jstring jIfacesJson, jstring jDefaultIface
) {
    std::string ifaces = toStdString(env, jIfacesJson);
    std::string def = toStdString(env, jDefaultIface);
    tsnet_set_interfaces(const_cast<char*>(ifaces.c_str()), const_cast<char*>(def.c_str()));
}

JNIEXPORT jstring JNICALL
Java_app_bystarlight_blizko_tailscale_TailscaleNative_nativeStart(
    JNIEnv* env, jclass,
    jstring jStateDir, jstring jHostname, jstring jAuthKey, jstring jControlUrl, jboolean jResetState
) {
    std::string stateDir = toStdString(env, jStateDir);
    std::string hostname = toStdString(env, jHostname);
    std::string authKey = toStdString(env, jAuthKey);
    std::string controlUrl = toStdString(env, jControlUrl);
    char* err = nullptr;
    int rc = tsnet_start(
        const_cast<char*>(stateDir.c_str()),
        const_cast<char*>(hostname.c_str()),
        const_cast<char*>(authKey.c_str()),
        const_cast<char*>(controlUrl.c_str()),
        jResetState ? 1 : 0,
        &err
    );
    if (rc != 0) {
        if (err) return fromGoCString(env, err);
        return env->NewStringUTF("Failed to start Tailscale");
    }
    if (err) tsnet_free_string(err);
    return nullptr;
}

JNIEXPORT void JNICALL
Java_app_bystarlight_blizko_tailscale_TailscaleNative_nativeStop(JNIEnv*, jclass) {
    tsnet_stop();
}

JNIEXPORT void JNICALL
Java_app_bystarlight_blizko_tailscale_TailscaleNative_nativeLogout(JNIEnv* env, jclass, jstring jStateDir) {
    std::string stateDir = toStdString(env, jStateDir);
    tsnet_logout(const_cast<char*>(stateDir.c_str()));
}

JNIEXPORT jstring JNICALL
Java_app_bystarlight_blizko_tailscale_TailscaleNative_nativeGetStatusJson(JNIEnv* env, jclass) {
    return fromGoCString(env, tsnet_get_status_json());
}

JNIEXPORT jstring JNICALL
Java_app_bystarlight_blizko_tailscale_TailscaleNative_nativeGetLogs(JNIEnv* env, jclass) {
    return fromGoCString(env, tsnet_get_logs());
}

JNIEXPORT jlong JNICALL
Java_app_bystarlight_blizko_tailscale_TailscaleNative_nativeTcpDial(
    JNIEnv* env, jclass, jstring jHost, jint port, jint timeoutMs, jobjectArray jResolvedIpOut
) {
    std::string host = toStdString(env, jHost);
    char resolvedIp[128] = {0};
    char* err = nullptr;
    int64_t handle = tsnet_tcp_dial(
        const_cast<char*>(host.c_str()),
        static_cast<int>(port),
        static_cast<int>(timeoutMs),
        resolvedIp,
        static_cast<int>(sizeof(resolvedIp)),
        &err
    );
    if (handle <= 0) {
        throwIOException(env, "java/io/IOException", err, "Tailscale TCP dial failed");
        return -1;
    }
    if (err) tsnet_free_string(err);
    if (jResolvedIpOut && env->GetArrayLength(jResolvedIpOut) > 0 && resolvedIp[0] != '\0') {
        jstring ipStr = env->NewStringUTF(resolvedIp);
        env->SetObjectArrayElement(jResolvedIpOut, 0, ipStr);
        env->DeleteLocalRef(ipStr);
    }
    return static_cast<jlong>(handle);
}

JNIEXPORT jint JNICALL
Java_app_bystarlight_blizko_tailscale_TailscaleNative_nativeTcpRead(
    JNIEnv* env, jclass, jlong handle, jbyteArray jBuf, jint offset, jint length, jint timeoutMs
) {
    if (!jBuf || length <= 0) return 0;
    const jsize arrLen = env->GetArrayLength(jBuf);
    if (offset < 0 || offset + length > arrLen) {
        throwIOException(env, "java/lang/IndexOutOfBoundsException", nullptr, "Invalid read buffer bounds");
        return -1;
    }
    const int chunk = length > 65536 ? 65536 : static_cast<int>(length);
    std::vector<uint8_t> tmp(static_cast<size_t>(chunk));
    char* err = nullptr;
    int n = tsnet_tcp_read(static_cast<int64_t>(handle), tmp.data(), chunk, static_cast<int>(timeoutMs), &err);
    if (n > 0) {
        env->SetByteArrayRegion(jBuf, offset, n, reinterpret_cast<const jbyte*>(tmp.data()));
        if (err) tsnet_free_string(err);
        return n;
    }
    if (n == 0) {
        if (err) tsnet_free_string(err);
        return -1; // EOF for Java InputStream
    }
    if (n == -2) {
        throwIOException(env, "java/net/SocketTimeoutException", err, "Tailscale TCP read timed out");
        return -1;
    }
    throwIOException(env, "java/net/SocketException", err, "Tailscale TCP read failed");
    return -1;
}

JNIEXPORT void JNICALL
Java_app_bystarlight_blizko_tailscale_TailscaleNative_nativeTcpWrite(
    JNIEnv* env, jclass, jlong handle, jbyteArray jBuf, jint offset, jint length
) {
    if (!jBuf || length <= 0) return;
    const jsize arrLen = env->GetArrayLength(jBuf);
    if (offset < 0 || offset + length > arrLen) {
        throwIOException(env, "java/lang/IndexOutOfBoundsException", nullptr, "Invalid write buffer bounds");
        return;
    }
    std::vector<uint8_t> tmp(static_cast<size_t>(length));
    env->GetByteArrayRegion(jBuf, offset, length, reinterpret_cast<jbyte*>(tmp.data()));
    char* err = nullptr;
    int written = tsnet_tcp_write(static_cast<int64_t>(handle), tmp.data(), static_cast<int>(length), &err);
    if (written < 0) {
        throwIOException(env, "java/net/SocketException", err, "Tailscale TCP write failed");
        return;
    }
    if (err) tsnet_free_string(err);
}

JNIEXPORT void JNICALL
Java_app_bystarlight_blizko_tailscale_TailscaleNative_nativeTcpClose(JNIEnv*, jclass, jlong handle) {
    tsnet_tcp_close(static_cast<int64_t>(handle));
}

JNIEXPORT jlong JNICALL
Java_app_bystarlight_blizko_tailscale_TailscaleNative_nativeUdpOpen(
    JNIEnv* env, jclass, jstring jRemoteIp, jint port
) {
    std::string remoteIp = toStdString(env, jRemoteIp);
    char* err = nullptr;
    int64_t handle = tsnet_udp_open(const_cast<char*>(remoteIp.c_str()), static_cast<int>(port), &err);
    if (handle <= 0) {
        throwIOException(env, "java/io/IOException", err, "Tailscale UDP open failed");
        return -1;
    }
    if (err) tsnet_free_string(err);
    return static_cast<jlong>(handle);
}

JNIEXPORT jint JNICALL
Java_app_bystarlight_blizko_tailscale_TailscaleNative_nativeUdpRecv(
    JNIEnv* env, jclass, jlong handle, jbyteArray jBuf
) {
    if (!jBuf) return -1;
    const jsize cap = env->GetArrayLength(jBuf);
    if (cap <= 0) return -1;
    const int bufSize = cap > 65536 ? 65536 : static_cast<int>(cap);
    // Thread-local receive buffer avoids heap allocation on every SRTP datagram.
    thread_local uint8_t rxBuf[65536];
    char* err = nullptr;
    int n = tsnet_udp_recv(static_cast<int64_t>(handle), rxBuf, bufSize, &err);
    if (n < 0) {
        throwIOException(env, "java/io/IOException", err, "Tailscale UDP receive failed");
        return -1;
    }
    if (err) tsnet_free_string(err);
    if (n > 0) {
        env->SetByteArrayRegion(jBuf, 0, n, reinterpret_cast<const jbyte*>(rxBuf));
    }
    return n;
}

JNIEXPORT void JNICALL
Java_app_bystarlight_blizko_tailscale_TailscaleNative_nativeUdpSend(
    JNIEnv* env, jclass, jlong handle, jbyteArray jBuf, jint length
) {
    if (!jBuf || length <= 0) return;
    const jsize arrLen = env->GetArrayLength(jBuf);
    const int toSend = length > arrLen ? static_cast<int>(arrLen) : static_cast<int>(length);
    if (toSend <= 0 || toSend > 65536) return;
    thread_local uint8_t txBuf[65536];
    env->GetByteArrayRegion(jBuf, 0, toSend, reinterpret_cast<jbyte*>(txBuf));
    char* err = nullptr;
    int sent = tsnet_udp_send(static_cast<int64_t>(handle), txBuf, toSend, &err);
    if (sent < 0) {
        throwIOException(env, "java/io/IOException", err, "Tailscale UDP send failed");
        return;
    }
    if (err) tsnet_free_string(err);
}

JNIEXPORT void JNICALL
Java_app_bystarlight_blizko_tailscale_TailscaleNative_nativeUdpClose(JNIEnv*, jclass, jlong handle) {
    tsnet_udp_close(static_cast<int64_t>(handle));
}

} // extern "C"
