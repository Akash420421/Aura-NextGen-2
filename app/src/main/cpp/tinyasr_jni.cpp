#include <jni.h>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "tinyasr.h"

namespace {

std::mutex g_error_mutex;
std::string g_last_error;

void set_last_error(const std::string& msg) {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    g_last_error = msg;
}

std::string get_last_error() {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    return g_last_error;
}

std::string jstring_to_utf8(JNIEnv* env, jstring value) {
    if (value == nullptr) return "";
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return "";
    std::string out(chars);
    env->ReleaseStringUTFChars(value, chars);
    return out;
}

jstring utf8_to_jstring(JNIEnv* env, const char* utf8) {
    if (utf8 == nullptr) {
        return env->NewStringUTF("[]");
    }
    return env->NewStringUTF(utf8);
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_example_gemini_data_asr_tinyasr_TinyAsrNative_nativeVersion(JNIEnv* /*env*/, jobject /*thiz*/) {
    try {
        return static_cast<jint>(tinyasr_version());
    } catch (...) {
        set_last_error("tinyasr_version threw an unexpected C++ exception");
        return 0;
    }
}

JNIEXPORT jlong JNICALL
Java_com_example_gemini_data_asr_tinyasr_TinyAsrNative_nativeLoad(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring asrPath,
    jstring vadPath,
    jint threads
) {
    try {
        const std::string asr = jstring_to_utf8(env, asrPath);
        const std::string vad = jstring_to_utf8(env, vadPath);
        if (asr.empty() || vad.empty()) {
            set_last_error("ASR or VAD model path is empty");
            return 0L;
        }
        char err[512];
        std::memset(err, 0, sizeof(err));
        tinyasr_models* models = tinyasr_load_file(asr.c_str(), vad.c_str(), err, sizeof(err));
        if (models == nullptr) {
            set_last_error(err[0] != '\0' ? std::string(err) : "tinyasr_load_file returned null");
            return 0L;
        }
        if (threads > 1) {
            tinyasr_set_threads(models, static_cast<uint32_t>(threads));
        }
        set_last_error("");
        return static_cast<jlong>(reinterpret_cast<intptr_t>(models));
    } catch (const std::exception& e) {
        set_last_error(std::string("nativeLoad exception: ") + e.what());
        return 0L;
    } catch (...) {
        set_last_error("nativeLoad unknown exception");
        return 0L;
    }
}

JNIEXPORT void JNICALL
Java_com_example_gemini_data_asr_tinyasr_TinyAsrNative_nativeFree(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    try {
        if (handle == 0L) return;
        auto* models = reinterpret_cast<tinyasr_models*>(static_cast<intptr_t>(handle));
        tinyasr_free(models);
    } catch (const std::exception& e) {
        set_last_error(std::string("nativeFree exception: ") + e.what());
    } catch (...) {
        set_last_error("nativeFree unknown exception");
    }
}

JNIEXPORT jstring JNICALL
Java_com_example_gemini_data_asr_tinyasr_TinyAsrNative_nativeLastError(JNIEnv* env, jobject /*thiz*/) {
    try {
        const std::string err = get_last_error();
        return env->NewStringUTF(err.c_str());
    } catch (...) {
        return env->NewStringUTF("nativeLastError failed");
    }
}

JNIEXPORT jlong JNICALL
Java_com_example_gemini_data_asr_tinyasr_TinyAsrNative_nativeSessionNew(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jstring lang
) {
    try {
        if (handle == 0L) {
            set_last_error("Model handle is null");
            return 0L;
        }
        const std::string langUtf8 = jstring_to_utf8(env, lang);
        if (langUtf8.empty()) {
            set_last_error("Language code is empty");
            return 0L;
        }
        auto* models = reinterpret_cast<tinyasr_models*>(static_cast<intptr_t>(handle));
        char err[512];
        std::memset(err, 0, sizeof(err));
        tinyasr_session* session = tinyasr_session_new(
            models,
            langUtf8.c_str(),
            nullptr,
            0u,  // default beam width (4)
            0,   // standard CPU mode
            err,
            sizeof(err)
        );
        if (session == nullptr) {
            set_last_error(err[0] != '\0' ? std::string(err) : "tinyasr_session_new returned null");
            return 0L;
        }
        set_last_error("");
        return static_cast<jlong>(reinterpret_cast<intptr_t>(session));
    } catch (const std::exception& e) {
        set_last_error(std::string("nativeSessionNew exception: ") + e.what());
        return 0L;
    } catch (...) {
        set_last_error("nativeSessionNew unknown exception");
        return 0L;
    }
}

JNIEXPORT jstring JNICALL
Java_com_example_gemini_data_asr_tinyasr_TinyAsrNative_nativeSessionPush(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong sessionHandle,
    jfloatArray samples,
    jint count
) {
    try {
        if (sessionHandle == 0L || samples == nullptr || count <= 0) {
            return env->NewStringUTF("[]");
        }
        const jsize arrayLen = env->GetArrayLength(samples);
        const jsize safeCount = (count < arrayLen) ? count : arrayLen;
        if (safeCount <= 0) {
            return env->NewStringUTF("[]");
        }
        std::vector<jfloat> buf(static_cast<size_t>(safeCount));
        env->GetFloatArrayRegion(samples, 0, safeCount, buf.data());
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            set_last_error("GetFloatArrayRegion failed");
            return env->NewStringUTF("[]");
        }
        auto* session = reinterpret_cast<tinyasr_session*>(static_cast<intptr_t>(sessionHandle));
        const char* eventsJson = tinyasr_session_push(
            session,
            buf.data(),
            static_cast<size_t>(safeCount)
        );
        return utf8_to_jstring(env, eventsJson);
    } catch (const std::exception& e) {
        set_last_error(std::string("nativeSessionPush exception: ") + e.what());
        return env->NewStringUTF("[]");
    } catch (...) {
        set_last_error("nativeSessionPush unknown exception");
        return env->NewStringUTF("[]");
    }
}

JNIEXPORT jstring JNICALL
Java_com_example_gemini_data_asr_tinyasr_TinyAsrNative_nativeSessionFinish(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong sessionHandle
) {
    try {
        if (sessionHandle == 0L) {
            return env->NewStringUTF("[]");
        }
        auto* session = reinterpret_cast<tinyasr_session*>(static_cast<intptr_t>(sessionHandle));
        const char* eventsJson = tinyasr_session_finish(session);
        return utf8_to_jstring(env, eventsJson);
    } catch (const std::exception& e) {
        set_last_error(std::string("nativeSessionFinish exception: ") + e.what());
        return env->NewStringUTF("[]");
    } catch (...) {
        set_last_error("nativeSessionFinish unknown exception");
        return env->NewStringUTF("[]");
    }
}

JNIEXPORT void JNICALL
Java_com_example_gemini_data_asr_tinyasr_TinyAsrNative_nativeSessionFree(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong sessionHandle
) {
    try {
        if (sessionHandle == 0L) return;
        auto* session = reinterpret_cast<tinyasr_session*>(static_cast<intptr_t>(sessionHandle));
        tinyasr_session_free(session);
    } catch (const std::exception& e) {
        set_last_error(std::string("nativeSessionFree exception: ") + e.what());
    } catch (...) {
        set_last_error("nativeSessionFree unknown exception");
    }
}

}  // extern "C"
