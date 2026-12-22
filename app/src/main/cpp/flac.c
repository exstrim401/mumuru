#include <FLAC/stream_decoder.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

// Media3 provides STREAMINFO once, then one compressed frame per input buffer.
typedef struct {
    FLAC__StreamDecoder *decoder;
    const uint8_t *input;
    size_t remaining;
    uint8_t *output;
    size_t capacity, written;
    unsigned bits, channels, rate;
    int error;
} Stream;

static FLAC__StreamDecoderReadStatus read_bytes(const FLAC__StreamDecoder *decoder,
        FLAC__byte *dst, size_t *count, void *data) {
    (void)decoder;
    Stream *s = data;
    if (*count > s->remaining) *count = s->remaining;
    if (!*count) return FLAC__STREAM_DECODER_READ_STATUS_END_OF_STREAM;
    memcpy(dst, s->input, *count);
    s->input += *count;
    s->remaining -= *count;
    return FLAC__STREAM_DECODER_READ_STATUS_CONTINUE;
}

static FLAC__StreamDecoderWriteStatus write_frame(const FLAC__StreamDecoder *decoder,
        const FLAC__Frame *frame, const FLAC__int32 *const channels[], void *data) {
    (void)decoder;
    Stream *s = data;
    const FLAC__FrameHeader *h = &frame->header;
    const unsigned width = s->bits / 8;
    if (!s->output || s->written || h->channels != s->channels ||
        h->bits_per_sample != s->bits || h->sample_rate != s->rate ||
        h->blocksize > s->capacity / (width * s->channels))
        return FLAC__STREAM_DECODER_WRITE_STATUS_ABORT;
    for (unsigned i = 0; i < h->blocksize; ++i) {
        for (unsigned c = 0; c < s->channels; ++c) {
            const uint32_t value = (uint32_t)channels[c][i];
            for (unsigned b = 0; b < width; ++b)
                s->output[s->written++] = (uint8_t)(value >> (8 * b));
        }
    }
    return FLAC__STREAM_DECODER_WRITE_STATUS_CONTINUE;
}

static void decode_error(const FLAC__StreamDecoder *decoder,
        FLAC__StreamDecoderErrorStatus status, void *data) {
    (void)decoder;
    (void)status;
    ((Stream *)data)->error = 1;
}

#define JNI_METHOD(name) Java_io_github_exstrim401_mumuru_NativeFlac_##name

JNIEXPORT jlong JNICALL JNI_METHOD(create)(JNIEnv *env, jobject self,
        jbyteArray info, jint bits, jint channels, jint rate) {
    (void)self;
    uint8_t header[42];
    if (!info || (*env)->GetArrayLength(env, info) < 42 ||
        (bits != 16 && bits != 24 && bits != 32) || channels < 1 || channels > 8 || rate <= 0)
        return 0;
    (*env)->GetByteArrayRegion(env, info, 0, 42, (jbyte *)header);
    if ((*env)->ExceptionCheck(env) || memcmp(header, "fLaC", 4) ||
        (header[4] & 127) || header[5] || header[6] || header[7] != 34) return 0;
    header[4] = 0x80;
    Stream *s = calloc(1, sizeof(*s));
    if (!s) return 0;
    s->bits = bits;
    s->channels = channels;
    s->rate = rate;
    s->input = header;
    s->remaining = sizeof(header);
    s->decoder = FLAC__stream_decoder_new();
    if (!s->decoder || FLAC__stream_decoder_init_stream(s->decoder, read_bytes,
            NULL, NULL, NULL, NULL, write_frame, NULL, decode_error, s)
            != FLAC__STREAM_DECODER_INIT_STATUS_OK ||
        !FLAC__stream_decoder_process_until_end_of_metadata(s->decoder) || s->error) {
        if (s->decoder) FLAC__stream_decoder_delete(s->decoder);
        free(s);
        return 0;
    }
    s->input = NULL;
    s->remaining = 0;
    return (jlong)(intptr_t)s;
}

JNIEXPORT jint JNICALL JNI_METHOD(decode)(JNIEnv *env, jobject self, jlong handle,
        jobject input, jint offset, jint length, jobject output, jboolean reset) {
    (void)self;
    Stream *s = (Stream *)(intptr_t)handle;
    if (!s || offset < 0 || length <= 0 || (jlong)offset + length >
        (*env)->GetDirectBufferCapacity(env, input)) return -1;
    const uint8_t *src = (*env)->GetDirectBufferAddress(env, input);
    uint8_t *dst = (*env)->GetDirectBufferAddress(env, output);
    const jlong capacity = (*env)->GetDirectBufferCapacity(env, output);
    if (!src || !dst || capacity <= 0 || capacity > INT32_MAX) return -1;
    if (reset && !FLAC__stream_decoder_flush(s->decoder)) return -1;
    s->input = src + offset;
    s->remaining = length;
    s->output = dst;
    s->capacity = capacity;
    s->written = 0;
    s->error = 0;
    const int ok = FLAC__stream_decoder_process_single(s->decoder);
    s->input = NULL;
    s->output = NULL;
    s->remaining = 0;
    return ok && !s->error && s->written ? (jint)s->written : -1;
}

JNIEXPORT void JNICALL JNI_METHOD(destroy)(JNIEnv *env, jobject self, jlong handle) {
    (void)env;
    (void)self;
    Stream *s = (Stream *)(intptr_t)handle;
    if (s) {
        FLAC__stream_decoder_delete(s->decoder);
        free(s);
    }
}
