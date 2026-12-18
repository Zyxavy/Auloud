// SPDX-License-Identifier: Apache-2.0
#include <jni.h>
#include <stdint.h>

extern float player_sentence(const uint8_t *, size_t, float *, size_t, double, double);

JNIEXPORT jfloat JNICALL
Java_app_auloud_player_render_NativeSentence_run(JNIEnv *env, jobject self,
        jbyteArray pcm, jint count, jdouble gain, jdouble cap, jfloatArray output) {
    (void)self;
    jsize bytes = (*env)->GetArrayLength(env, pcm);
    if (count <= 0 || (output && (*env)->GetArrayLength(env, output) != count)) {
        return -1;
    }
    jbyte *input = (*env)->GetByteArrayElements(env, pcm, NULL);
    if (!input) return -1;
    jfloat *dest = output ? (*env)->GetFloatArrayElements(env, output, NULL) : NULL;
    float peak = -1;
    if (!output || dest) {
        peak = player_sentence((const uint8_t *)input, bytes, dest, count, gain, cap);
    }
    if (dest) (*env)->ReleaseFloatArrayElements(env, output, dest, peak < 0 ? JNI_ABORT : 0);
    (*env)->ReleaseByteArrayElements(env, pcm, input, JNI_ABORT);
    return peak;
}
