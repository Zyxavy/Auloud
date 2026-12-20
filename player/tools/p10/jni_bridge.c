// SPDX-License-Identifier: Apache-2.0
//
// P10 (#75) Android test-only JNI bridge for `segmenter.rs`.
// Target Kotlin class: app.auloud.player.ingest.RustSegmenterBridge

#include <jni.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>

_Static_assert(sizeof(jchar) == sizeof(uint16_t), "jchar must be 16-bit");
_Static_assert(sizeof(jint) == sizeof(uint32_t), "jint must be 32-bit");

#define P10_STACK_CAP 256

extern uint32_t p10_abi_version(void);
extern int32_t p10_segment_utf16(
    const uint16_t *units,
    size_t len,
    uint32_t *out_offsets,
    size_t out_cap
);

JNIEXPORT jint JNICALL
Java_app_auloud_player_ingest_RustSegmenterBridge_abiVersion(
    JNIEnv *env,
    jobject self
) {
    (void)env;
    (void)self;
    return (jint)p10_abi_version();
}

JNIEXPORT jintArray JNICALL
Java_app_auloud_player_ingest_RustSegmenterBridge_segmentUtf16(
    JNIEnv *env,
    jobject self,
    jstring text
) {
    (void)self;
    if (text == NULL) {
        return NULL;
    }

    jsize len = (*env)->GetStringLength(env, text);
    if (len <= 0) {
        return (*env)->NewIntArray(env, 0);
    }

    const jchar *chars = (*env)->GetStringChars(env, text, NULL);
    if (chars == NULL) {
        return NULL;
    }

    uint32_t stack[P10_STACK_CAP];
    int32_t count = p10_segment_utf16(
        (const uint16_t *)chars,
        (size_t)len,
        stack,
        P10_STACK_CAP
    );

    if (count < 0) {
        (*env)->ReleaseStringChars(env, text, chars);
        return NULL;
    }

    if (count == 0) {
        (*env)->ReleaseStringChars(env, text, chars);
        return (*env)->NewIntArray(env, 0);
    }

    if (count <= P10_STACK_CAP) {
        (*env)->ReleaseStringChars(env, text, chars);
        jintArray out = (*env)->NewIntArray(env, count);
        if (out != NULL) {
            (*env)->SetIntArrayRegion(env, out, 0, count, (const jint *)stack);
        }
        return out;
    }

    uint32_t *heap = (uint32_t *)malloc((size_t)count * sizeof(uint32_t));
    if (heap == NULL) {
        (*env)->ReleaseStringChars(env, text, chars);
        return NULL;
    }

    int32_t retry = p10_segment_utf16(
        (const uint16_t *)chars,
        (size_t)len,
        heap,
        (size_t)count
    );
    (*env)->ReleaseStringChars(env, text, chars);

    if (retry != count) {
        free(heap);
        return NULL;
    }

    jintArray out = (*env)->NewIntArray(env, count);
    if (out != NULL) {
        (*env)->SetIntArrayRegion(env, out, 0, count, (const jint *)heap);
    }
    free(heap);
    return out;
}
