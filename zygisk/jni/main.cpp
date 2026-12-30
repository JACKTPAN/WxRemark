#include <jni.h>
#include <fcntl.h>
#include <unistd.h>
#include <sys/stat.h>
#include <cstring>
#include <string>
#include <vector>
#include "zygisk.hpp"
#include <android/log.h>
#define ZLOG(...) __android_log_print(ANDROID_LOG_INFO, "WxRemarkZygisk", __VA_ARGS__)

using zygisk::Api;
using zygisk::AppSpecializeArgs;
using zygisk::Option;

class WxRemarkModule : public zygisk::ModuleBase {
public:
    void onLoad(Api *api, JNIEnv *env) override {
        this->api = api;
        this->env = env;
    }

    void preAppSpecialize(AppSpecializeArgs *args) override {
        const char *name = env->GetStringUTFChars(args->nice_name, nullptr);
        processName = name ? name : "";
        if (name) env->ReleaseStringUTFChars(args->nice_name, name);
        ZLOG("preAppSpecialize process=%s uid=%d", processName.c_str(), args->uid);
        if (processName.rfind("com.tencent.mm", 0) != 0) {
            api->setOption(Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }
        // 读取模块目录里的 config.txt + classes.dex (此时仍有 root 权限)
        int dirFd = api->getModuleDir();
        // 空间选择: config.txt 里 users=0,999,998 (WebUI 写入), 缺省全注入
        if (dirFd >= 0) {
            int cfd = openat(dirFd, "config.txt", O_RDONLY);
            if (cfd >= 0) {
                char buf[256] = {0};
                ssize_t r = read(cfd, buf, sizeof(buf) - 1);
                close(cfd);
                if (r > 0) {
                    std::string cfg(buf, r);
                    int userId = args->uid / 100000;
                    std::string key = "users=";
                    size_t pos = cfg.find(key);
                    if (pos != std::string::npos) {
                        std::string list = cfg.substr(pos + key.size());
                        std::string token = "," + std::to_string(userId) + ",";
                        std::string wrapped = "," + list + ",";
                        // 去掉换行等空白
                        std::string clean;
                        for (char c : wrapped) {
                            if (c >= '0' && c <= '9' || c == ',') clean += c;
                        }
                        if (clean.find(token) == std::string::npos) {
                            close(dirFd);
                            api->setOption(Option::DLCLOSE_MODULE_LIBRARY);
                            return;
                        }
                    }
                }
            }
        }
        if (dirFd >= 0) {
            int fd = openat(dirFd, "classes.dex", O_RDONLY);
            if (fd >= 0) {
                struct stat st{};
                if (fstat(fd, &st) == 0 && st.st_size > 0) {
                    dex.resize(st.st_size);
                    size_t off = 0;
                    while (off < dex.size()) {
                        ssize_t r = read(fd, dex.data() + off, dex.size() - off);
                        if (r <= 0) break;
                        off += r;
                    }
                    dex.resize(off);
                }
                close(fd);
            }
            close(dirFd);
        }
        if (dex.empty()) {
            api->setOption(Option::DLCLOSE_MODULE_LIBRARY);
        }
    }

    void postAppSpecialize(const AppSpecializeArgs *args) override {
        ZLOG("postAppSpecialize process=%s dexSize=%zu", processName.c_str(), dex.size());
        if (dex.empty()) return;
        // InMemoryDexClassLoader 加载 dex, 调用 ZygiskEntry.init(processName)
        jclass byteBufferCls = env->FindClass("java/nio/ByteBuffer");
        jmethodID wrap = env->GetStaticMethodID(byteBufferCls, "wrap",
                "([B)Ljava/nio/ByteBuffer;");
        jbyteArray arr = env->NewByteArray((jsize) dex.size());
        env->SetByteArrayRegion(arr, 0, (jsize) dex.size(),
                reinterpret_cast<const jbyte *>(dex.data()));
        jobject buffer = env->CallStaticObjectMethod(byteBufferCls, wrap, arr);

        jclass classLoaderCls = env->FindClass("java/lang/ClassLoader");
        jmethodID getSystem = env->GetStaticMethodID(classLoaderCls,
                "getSystemClassLoader", "()Ljava/lang/ClassLoader;");
        jobject parent = env->CallStaticObjectMethod(classLoaderCls, getSystem);

        jclass dexLoaderCls = env->FindClass("dalvik/system/InMemoryDexClassLoader");
        jmethodID ctor = env->GetMethodID(dexLoaderCls, "<init>",
                "(Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V");
        jobject loader = env->NewObject(dexLoaderCls, ctor, buffer, parent);
        if (env->ExceptionCheck()) { env->ExceptionClear(); return; }

        jmethodID loadClass = env->GetMethodID(classLoaderCls, "loadClass",
                "(Ljava/lang/String;)Ljava/lang/Class;");
        jstring entryName = env->NewStringUTF("com.pan.wxremark.ZygiskEntry");
        auto entryCls = (jclass) env->CallObjectMethod(loader, loadClass, entryName);
        if (env->ExceptionCheck() || entryCls == nullptr) {
            env->ExceptionClear();
            return;
        }
        jmethodID init = env->GetStaticMethodID(entryCls, "init",
                "(Ljava/lang/String;)V");
        jstring proc = env->NewStringUTF(processName.c_str());
        env->CallStaticVoidMethod(entryCls, init, proc);
        if (env->ExceptionCheck()) {
            ZLOG("ZygiskEntry.init exception");
            env->ExceptionDescribe();
            env->ExceptionClear();
        } else {
            ZLOG("ZygiskEntry.init done");
        }
        // 保留 loader/entry 引用, 防止 dex 被 GC
        env->NewGlobalRef(loader);
        env->NewGlobalRef(entryCls);
    }

private:
    Api *api = nullptr;
    JNIEnv *env = nullptr;
    std::string processName;
    std::vector<char> dex;
};

REGISTER_ZYGISK_MODULE(WxRemarkModule)
