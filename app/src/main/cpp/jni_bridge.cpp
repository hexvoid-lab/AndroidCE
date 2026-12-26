#include <jni.h>
#include <string>
#include "Commands.h"

// Единственная точка входа: com.smith.ce.NativeBridge.exec(String): String
// Вызывается ТОЛЬКО в root-процессе (RootServer), см. README.
extern "C" JNIEXPORT jstring JNICALL
Java_com_smith_ce_NativeBridge_exec(JNIEnv* env, jobject, jstring cmd) {
    const char* c = env->GetStringUTFChars(cmd, nullptr);
    std::string line(c ? c : "");
    if (c) env->ReleaseStringUTFChars(cmd, c);

    std::string r = Dispatch(line);
    for (char& ch : r) if (static_cast<unsigned char>(ch) >= 0x80) ch = '?';   // только ASCII (modified-UTF8 safe)
    return env->NewStringUTF(r.c_str());
}
