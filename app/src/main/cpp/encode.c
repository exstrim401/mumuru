#include <FLAC/stream_encoder.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <unistd.h>
#include <errno.h>

#define JNI_METHOD(name) Java_io_github_exstrim401_mumuru_NativeFlac_##name

typedef struct {
    FLAC__StreamEncoder *encoder;
    int fd; // Borrowed from the MediaStore descriptor until finishEncoder returns.
    unsigned width, channels;
    FLAC__int32 samples[16384];
} Writer;

static FLAC__StreamEncoderWriteStatus write_bytes(const FLAC__StreamEncoder *encoder,
        const FLAC__byte *data, size_t bytes, unsigned samples, unsigned frame, void *client) {
    (void)encoder;
    (void)samples;
    (void)frame;
    while (bytes) {
        ssize_t n = write(((Writer *)client)->fd, data, bytes);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return FLAC__STREAM_ENCODER_WRITE_STATUS_FATAL_ERROR;
        data += n;
        bytes -= n;
    }
    return FLAC__STREAM_ENCODER_WRITE_STATUS_OK;
}

static FLAC__StreamEncoderSeekStatus seek_to(const FLAC__StreamEncoder *encoder,
        FLAC__uint64 offset, void *client) {
    (void)encoder;
    return lseek64(((Writer *)client)->fd, offset, SEEK_SET) < 0 ?
        FLAC__STREAM_ENCODER_SEEK_STATUS_ERROR : FLAC__STREAM_ENCODER_SEEK_STATUS_OK;
}

static FLAC__StreamEncoderTellStatus tell(const FLAC__StreamEncoder *encoder,
        FLAC__uint64 *offset, void *client) {
    (void)encoder;
    off64_t pos = lseek64(((Writer *)client)->fd, 0, SEEK_CUR);
    if (pos < 0) return FLAC__STREAM_ENCODER_TELL_STATUS_ERROR;
    *offset = pos;
    return FLAC__STREAM_ENCODER_TELL_STATUS_OK;
}

JNIEXPORT jlong JNICALL JNI_METHOD(startEncoder)(JNIEnv *env, jobject self, jint fd,
        jint bits, jint channels, jint rate, jlong frames) {
    (void)env;
    (void)self;
    if (fd < 0 || (bits != 16 && bits != 24 && bits != 32) ||
        channels < 1 || channels > 2 || rate <= 0 || frames <= 0) return 0;
    Writer *w = calloc(1, sizeof(*w));
    if (!w) return 0;
    w->fd = fd;
    w->width = bits / 8;
    w->channels = channels;
    FLAC__StreamEncoder *e = w->encoder = FLAC__stream_encoder_new();
    if (!e || !FLAC__stream_encoder_set_channels(e, channels) ||
        !FLAC__stream_encoder_set_bits_per_sample(e, bits) ||
        !FLAC__stream_encoder_set_sample_rate(e, rate) ||
        !FLAC__stream_encoder_set_total_samples_estimate(e, frames) ||
        !FLAC__stream_encoder_set_verify(e, true) ||
        FLAC__stream_encoder_init_stream(e, write_bytes, seek_to, tell, NULL, w)
            != FLAC__STREAM_ENCODER_INIT_STATUS_OK) {
        if (e) FLAC__stream_encoder_delete(e);
        free(w);
        return 0;
    }
    return (jlong)(intptr_t)w;
}

JNIEXPORT jboolean JNICALL JNI_METHOD(encode)(JNIEnv *env, jobject self, jlong handle,
        jobject buffer, jint bytes) {
    (void)self;
    Writer *w = (Writer *)(intptr_t)handle;
    if (!w || bytes <= 0 || bytes > (*env)->GetDirectBufferCapacity(env, buffer) ||
        bytes % (w->width * w->channels)) return JNI_FALSE;
    const uint8_t *src = (*env)->GetDirectBufferAddress(env, buffer);
    unsigned count = bytes / w->width;
    if (!src || count > sizeof(w->samples) / sizeof(*w->samples)) return JNI_FALSE;
    for (unsigned i = 0; i < count; ++i, src += w->width) {
        // Sign-extend the most significant byte, then append the lower bytes.
        int32_t value = (int8_t)src[w->width - 1];
        for (int b = (int)w->width - 2; b >= 0; --b) value = value * 256 + src[b];
        w->samples[i] = value;
    }
    return FLAC__stream_encoder_process_interleaved(w->encoder, w->samples, count / w->channels);
}

JNIEXPORT jboolean JNICALL JNI_METHOD(finishEncoder)(JNIEnv *env, jobject self, jlong handle) {
    (void)env;
    (void)self;
    Writer *w = (Writer *)(intptr_t)handle;
    if (!w) return JNI_FALSE;
    int ok = FLAC__stream_encoder_finish(w->encoder);
    FLAC__stream_encoder_delete(w->encoder);
    free(w);
    return ok;
}
