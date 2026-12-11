// Arctic's OpenAL for Android: the OpenAL 1.1 API (what LWJGL's AL/ALC bindings and Minecraft
// use) on AAudio, written from the OpenAL 1.1 specification. Our own code; no OpenAL Soft.
//
// One device, one context. Sources play PCM buffers (8/16-bit, mono/stereo, any rate) with
// pitch, gain, looping and buffer queues; mono sources are positioned with the inverse distance
// model (clamped by default, as in OpenAL) and panned in stereo. The mixer runs in AAudio's
// callback at 48 kHz. Without an audio device (tests, or AAudio refusing) a timer thread runs
// the same mixer silently, so sources still play out and stop on time.
#define _GNU_SOURCE
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <math.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#define API __attribute__((visibility("default")))
#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "ArcticAL", __VA_ARGS__)

typedef char ALboolean, ALCboolean, ALchar, ALCchar;
typedef int ALint, ALsizei, ALenum, ALCint, ALCsizei, ALCenum;
typedef unsigned int ALuint;
typedef float ALfloat;
typedef double ALdouble;
typedef void ALvoid, ALCvoid;

// ---- Enums (OpenAL 1.1 specification values) ----------------------------------------------
#define AL_NONE 0
#define AL_FALSE 0
#define AL_TRUE 1
#define AL_SOURCE_RELATIVE 0x202
#define AL_CONE_INNER_ANGLE 0x1001
#define AL_CONE_OUTER_ANGLE 0x1002
#define AL_PITCH 0x1003
#define AL_POSITION 0x1004
#define AL_DIRECTION 0x1005
#define AL_VELOCITY 0x1006
#define AL_LOOPING 0x1007
#define AL_BUFFER 0x1009
#define AL_GAIN 0x100A
#define AL_MIN_GAIN 0x100D
#define AL_MAX_GAIN 0x100E
#define AL_ORIENTATION 0x100F
#define AL_SOURCE_STATE 0x1010
#define AL_INITIAL 0x1011
#define AL_PLAYING 0x1012
#define AL_PAUSED 0x1013
#define AL_STOPPED 0x1014
#define AL_BUFFERS_QUEUED 0x1015
#define AL_BUFFERS_PROCESSED 0x1016
#define AL_SEC_OFFSET 0x1024
#define AL_SAMPLE_OFFSET 0x1025
#define AL_BYTE_OFFSET 0x1026
#define AL_SOURCE_TYPE 0x1027
#define AL_STATIC 0x1028
#define AL_STREAMING 0x1029
#define AL_UNDETERMINED 0x1030
#define AL_REFERENCE_DISTANCE 0x1020
#define AL_ROLLOFF_FACTOR 0x1021
#define AL_CONE_OUTER_GAIN 0x1022
#define AL_MAX_DISTANCE 0x1023
#define AL_FORMAT_MONO8 0x1100
#define AL_FORMAT_MONO16 0x1101
#define AL_FORMAT_STEREO8 0x1102
#define AL_FORMAT_STEREO16 0x1103
#define AL_FREQUENCY 0x2001
#define AL_BITS 0x2002
#define AL_CHANNELS 0x2003
#define AL_SIZE 0x2004
#define AL_NO_ERROR 0
#define AL_INVALID_NAME 0xA001
#define AL_INVALID_ENUM 0xA002
#define AL_INVALID_VALUE 0xA003
#define AL_INVALID_OPERATION 0xA004
#define AL_OUT_OF_MEMORY 0xA005
#define AL_VENDOR 0xB001
#define AL_VERSION 0xB002
#define AL_RENDERER 0xB003
#define AL_EXTENSIONS 0xB004
#define AL_DOPPLER_FACTOR 0xC000
#define AL_DOPPLER_VELOCITY 0xC001
#define AL_SPEED_OF_SOUND 0xC003
#define AL_DISTANCE_MODEL 0xD000
#define AL_INVERSE_DISTANCE 0xD001
#define AL_INVERSE_DISTANCE_CLAMPED 0xD002
#define AL_LINEAR_DISTANCE 0xD003
#define AL_LINEAR_DISTANCE_CLAMPED 0xD004
#define AL_EXPONENT_DISTANCE 0xD005
#define AL_EXPONENT_DISTANCE_CLAMPED 0xD006

#define ALC_FALSE 0
#define ALC_TRUE 1
#define ALC_FREQUENCY 0x1007
#define ALC_REFRESH 0x1008
#define ALC_SYNC 0x1009
#define ALC_MONO_SOURCES 0x1010
#define ALC_STEREO_SOURCES 0x1011
#define ALC_NO_ERROR 0
#define ALC_INVALID_DEVICE 0xA001
#define ALC_INVALID_CONTEXT 0xA002
#define ALC_INVALID_ENUM 0xA003
#define ALC_INVALID_VALUE 0xA004
#define ALC_OUT_OF_MEMORY 0xA005
#define ALC_MAJOR_VERSION 0x1000
#define ALC_MINOR_VERSION 0x1001
#define ALC_ATTRIBUTES_SIZE 0x1002
#define ALC_ALL_ATTRIBUTES 0x1003
#define ALC_DEFAULT_DEVICE_SPECIFIER 0x1004
#define ALC_DEVICE_SPECIFIER 0x1005
#define ALC_EXTENSIONS 0x1006
#define ALC_CAPTURE_DEVICE_SPECIFIER 0x310
#define ALC_CAPTURE_DEFAULT_DEVICE_SPECIFIER 0x311
#define ALC_CAPTURE_SAMPLES 0x312
#define ALC_DEFAULT_ALL_DEVICES_SPECIFIER 0x1012
#define ALC_ALL_DEVICES_SPECIFIER 0x1013
#define ALC_CONNECTED 0x313

#define OUT_RATE 48000
#define MAX_SOURCES 256
#define MONO_SOURCES 247
#define STEREO_SOURCES 8
#define MAX_QUEUE 64

static const char DEVICE_NAME[] = "Android audio (Arctic)";
static const char DEVICE_LIST[] = "Android audio (Arctic)\0";

// ---- Objects --------------------------------------------------------------------------------
typedef struct {
    int used;
    int channels;
    int bits;
    int freq;
    int frames;
    float *data;  // interleaved, -1..1
} Buffer;

typedef struct {
    int used;
    int state;
    int looping, relative, type;
    float pitch, gain, min_gain, max_gain;
    float pos[3], vel[3], dir[3];
    float ref_dist, rolloff, max_dist;
    float cone_inner, cone_outer, cone_outer_gain;
    int distance_model;  // its own model, used while AL_SOURCE_DISTANCE_MODEL is enabled
    ALuint queue[MAX_QUEUE];
    int queued, processed;  // processed: entries at the front already played
    double cursor;          // frame position in queue[processed]
} Source;

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static Buffer *buffers;  // index = name - 1
static int n_buffers;
static Source sources[MAX_SOURCES];  // name = index + 1
static float listener_gain = 1, listener_pos[3], listener_vel[3];
static float listener_at[3] = {0, 0, -1}, listener_up[3] = {0, 1, 0};
static int distance_model = AL_INVERSE_DISTANCE_CLAMPED;
// AL_EXT_source_distance_model: Minecraft (1.14 and newer) refuses to start its sound engine
// without it, and sets a model per source (linear for most sounds, none for music and UI).
#define AL_SOURCE_DISTANCE_MODEL 0x200
static int source_distance_model;
static float doppler_factor = 1, doppler_velocity = 1, speed_of_sound = 343.3f;
static ALenum al_error;
static ALCenum alc_error;
static int device_open, context_alive, context_current;
static int device_token, context_token;

static AAudioStream *stream;
static pthread_t null_thread;
static volatile int null_running;

static void set_error(ALenum e) { if (!al_error) al_error = e; }
static void set_alc_error(ALCenum e) { if (!alc_error) alc_error = e; }

static Source *source(ALuint name) {
    if (name < 1 || name > MAX_SOURCES || !sources[name - 1].used) return NULL;
    return &sources[name - 1];
}
static Buffer *buffer(ALuint name) {
    if (name < 1 || (int)name > n_buffers || !buffers[name - 1].used) return NULL;
    return &buffers[name - 1];
}

// ---- Mixer ----------------------------------------------------------------------------------
static float dot(const float *a, const float *b) { return a[0] * b[0] + a[1] * b[1] + a[2] * b[2]; }

static float distance_gain(Source *s, float d) {
    float ref = s->ref_dist, roll = s->rolloff, maxd = s->max_dist;
    switch (source_distance_model ? s->distance_model : distance_model) {
    case AL_NONE: return 1;
    case AL_INVERSE_DISTANCE_CLAMPED: d = fmaxf(d, ref); d = fminf(d, maxd); /* fallthrough */
    case AL_INVERSE_DISTANCE: return ref + roll * (d - ref) > 0 ? ref / (ref + roll * (d - ref)) : 1;
    case AL_LINEAR_DISTANCE_CLAMPED: d = fmaxf(d, ref); d = fminf(d, maxd); /* fallthrough */
    case AL_LINEAR_DISTANCE: return maxd > ref ? fmaxf(0, 1 - roll * (d - ref) / (maxd - ref)) : 1;
    case AL_EXPONENT_DISTANCE_CLAMPED: d = fmaxf(d, ref); d = fminf(d, maxd); /* fallthrough */
    case AL_EXPONENT_DISTANCE: return ref > 0 && d > 0 ? powf(d / ref, -roll) : 1;
    default: return 1;
    }
}

// Left/right gains for a source: mono sources are placed around the listener.
static void source_gains(Source *s, int channels, float *gl, float *gr) {
    float g = s->gain * listener_gain;
    if (channels == 1) {
        float rel[3];
        for (int i = 0; i < 3; i++) rel[i] = s->relative ? s->pos[i] : s->pos[i] - listener_pos[i];
        float d = sqrtf(dot(rel, rel));
        g *= distance_gain(s, d);
        // listener's right = at x up
        float right[3] = {listener_at[1] * listener_up[2] - listener_at[2] * listener_up[1],
                          listener_at[2] * listener_up[0] - listener_at[0] * listener_up[2],
                          listener_at[0] * listener_up[1] - listener_at[1] * listener_up[0]};
        float rl = sqrtf(dot(right, right));
        float pan = (d > 1e-4f && rl > 1e-6f) ? dot(rel, right) / (d * rl) : 0;  // -1..1
        float angle = (pan + 1) * (float)M_PI / 4;  // constant-power pan
        g = fminf(fmaxf(g, s->min_gain), s->max_gain);
        *gl = g * cosf(angle) * (float)M_SQRT2;
        *gr = g * sinf(angle) * (float)M_SQRT2;
    } else {
        g = fminf(fmaxf(g, s->min_gain), s->max_gain);
        *gl = *gr = g;
    }
}

static void mix_source(Source *s, float *out, int frames) {
    int i = 0;
    while (i < frames && s->state == AL_PLAYING) {
        if (s->processed >= s->queued) { s->state = AL_STOPPED; break; }
        Buffer *b = buffer(s->queue[s->processed]);
        if (!b || b->frames == 0) {
            s->processed++;
            s->cursor = 0;
            continue;
        }
        float gl, gr;
        source_gains(s, b->channels, &gl, &gr);
        double step = (double)b->freq * fmax(s->pitch, 0.01) / OUT_RATE;
        while (i < frames) {
            int f = (int)s->cursor;
            if (f >= b->frames) break;
            double t = s->cursor - f;
            int f2 = f + 1 < b->frames ? f + 1 : f;
            if (out) {
                if (b->channels == 1) {
                    float v = (float)(b->data[f] * (1 - t) + b->data[f2] * t);
                    out[2 * i] += v * gl;
                    out[2 * i + 1] += v * gr;
                } else {
                    out[2 * i] += (float)(b->data[2 * f] * (1 - t) + b->data[2 * f2] * t) * gl;
                    out[2 * i + 1] += (float)(b->data[2 * f + 1] * (1 - t) + b->data[2 * f2 + 1] * t) * gr;
                }
            }
            s->cursor += step;
            i++;
        }
        if ((int)s->cursor >= b->frames) {
            s->cursor -= b->frames;
            if (s->looping && s->queued == 1) {
                // a looping static source repeats its buffer
            } else if (s->looping && s->processed + 1 >= s->queued) {
                s->processed = 0;  // a looping queue starts over
            } else {
                s->processed++;
                s->cursor = 0;
            }
        }
    }
}

static void mix(float *out, int frames) {
    if (out) memset(out, 0, sizeof(float) * 2 * (size_t)frames);
    pthread_mutex_lock(&lock);
    if (context_alive) {
        for (int i = 0; i < MAX_SOURCES; i++) {
            if (sources[i].used && sources[i].state == AL_PLAYING) mix_source(&sources[i], out, frames);
        }
    }
    pthread_mutex_unlock(&lock);
    if (out) {
        for (int i = 0; i < 2 * frames; i++) out[i] = fminf(1, fmaxf(-1, out[i]));
    }
}

static aaudio_data_callback_result_t on_audio(AAudioStream *s, void *user, void *data, int32_t frames) {
    (void)s; (void)user;
    mix((float *)data, frames);
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static void *null_mixer(void *arg) {
    (void)arg;
    const int block = OUT_RATE / 100;
    while (null_running) {
        struct timespec ts = {0, 10 * 1000 * 1000};
        nanosleep(&ts, NULL);
        mix(NULL, block);
    }
    return NULL;
}

// AAudio is opened on its own thread: opening talks to the audio server, which can take long
// (or, without one, never answer), and alcCreateContext runs on the game's render thread.
// Until the stream runs, the silent mixer keeps sources moving.
static int output_generation;  // bumped by each start/stop, under `lock`
static pthread_mutex_t null_lock = PTHREAD_MUTEX_INITIALIZER;  // starts/stops the silent mixer

static void stop_null_mixer(void) {
    pthread_mutex_lock(&null_lock);
    if (null_running) {
        null_running = 0;
        pthread_join(null_thread, NULL);
    }
    pthread_mutex_unlock(&null_lock);
}

static void *open_aaudio(void *arg) {
    int generation = (int)(intptr_t)arg;
    AAudioStreamBuilder *b;
    AAudioStream *s = NULL;
    aaudio_result_t r = AAudio_createStreamBuilder(&b);
    if (r == AAUDIO_OK) {
        AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_FLOAT);
        AAudioStreamBuilder_setChannelCount(b, 2);
        AAudioStreamBuilder_setSampleRate(b, OUT_RATE);
        AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
        AAudioStreamBuilder_setUsage(b, AAUDIO_USAGE_GAME);
        AAudioStreamBuilder_setContentType(b, AAUDIO_CONTENT_TYPE_SONIFICATION);
        AAudioStreamBuilder_setDataCallback(b, on_audio, NULL);
        r = AAudioStreamBuilder_openStream(b, &s);
        AAudioStreamBuilder_delete(b);
    }
    if (r != AAUDIO_OK || !s || AAudioStream_getSampleRate(s) != OUT_RATE) {
        LOG("AAudio unavailable (%s); sound stays silent", AAudio_convertResultToText(r));
        if (s) AAudioStream_close(s);
        return NULL;
    }
    pthread_mutex_lock(&lock);
    int current = generation == output_generation;
    pthread_mutex_unlock(&lock);
    if (!current) {  // the context went away meanwhile
        AAudioStream_close(s);
        return NULL;
    }
    // Hand over from the silent mixer to the stream.
    stop_null_mixer();
    pthread_mutex_lock(&lock);
    current = generation == output_generation;
    if (current) stream = s;
    pthread_mutex_unlock(&lock);
    if (!current || AAudioStream_requestStart(s) != AAUDIO_OK) {
        pthread_mutex_lock(&lock);
        if (stream == s) stream = NULL;
        pthread_mutex_unlock(&lock);
        AAudioStream_close(s);
        LOG("AAudio stream didn't start; sound stays silent");
        return NULL;
    }
    LOG("AAudio output at %d Hz", OUT_RATE);
    return NULL;
}

static void start_output(void) {
    pthread_mutex_lock(&lock);
    int generation = ++output_generation;
    pthread_mutex_unlock(&lock);
    pthread_mutex_lock(&null_lock);
    null_running = 1;
    pthread_create(&null_thread, NULL, null_mixer, NULL);
    pthread_mutex_unlock(&null_lock);
    if (getenv("ARCTIC_AL_SILENT")) return;  // tests without an audio server
    pthread_t opener;
    if (pthread_create(&opener, NULL, open_aaudio, (void *)(intptr_t)generation) == 0) pthread_detach(opener);
}

static void stop_output(void) {
    pthread_mutex_lock(&lock);
    output_generation++;
    AAudioStream *s = stream;
    stream = NULL;
    pthread_mutex_unlock(&lock);
    if (s) { AAudioStream_requestStop(s); AAudioStream_close(s); }
    stop_null_mixer();
}

// ---- ALC ------------------------------------------------------------------------------------
API void *alcOpenDevice(const ALCchar *name) {
    (void)name;
    if (device_open) { set_alc_error(ALC_INVALID_VALUE); return NULL; }
    device_open = 1;
    return &device_token;
}
API ALCboolean alcCloseDevice(void *d) {
    if (d != &device_token || !device_open) { set_alc_error(ALC_INVALID_DEVICE); return ALC_FALSE; }
    if (context_alive) { set_alc_error(ALC_INVALID_CONTEXT); return ALC_FALSE; }
    device_open = 0;
    return ALC_TRUE;
}
API void *alcCreateContext(void *d, const ALCint *attrs) {
    (void)attrs;
    if (d != &device_token) { set_alc_error(ALC_INVALID_DEVICE); return NULL; }
    if (context_alive) { set_alc_error(ALC_INVALID_VALUE); return NULL; }
    pthread_mutex_lock(&lock);
    memset(sources, 0, sizeof sources);
    context_alive = 1;
    pthread_mutex_unlock(&lock);
    start_output();
    return &context_token;
}
API void alcDestroyContext(void *c) {
    if (c != &context_token || !context_alive) { set_alc_error(ALC_INVALID_CONTEXT); return; }
    stop_output();
    pthread_mutex_lock(&lock);
    context_alive = 0;
    context_current = 0;
    pthread_mutex_unlock(&lock);
}
API ALCboolean alcMakeContextCurrent(void *c) {
    if (c && c != &context_token) { set_alc_error(ALC_INVALID_CONTEXT); return ALC_FALSE; }
    context_current = c != NULL;
    return ALC_TRUE;
}
API void alcProcessContext(void *c) { (void)c; }
API void alcSuspendContext(void *c) { (void)c; }
API void *alcGetCurrentContext(void) { return context_current ? &context_token : NULL; }
API void *alcGetContextsDevice(void *c) { return c == &context_token ? &device_token : NULL; }
API ALCenum alcGetError(void *d) { (void)d; ALCenum e = alc_error; alc_error = 0; return e; }
API ALCboolean alcIsExtensionPresent(void *d, const ALCchar *ext) {
    (void)d;
    return ext && (!strcasecmp(ext, "ALC_ENUMERATION_EXT") || !strcasecmp(ext, "ALC_ENUMERATE_ALL_EXT") ||
                   !strcasecmp(ext, "ALC_EXT_disconnect"));
}
API ALCenum alcGetEnumValue(void *d, const ALCchar *name);
API void *alcGetProcAddress(void *d, const ALCchar *name);
API const ALCchar *alcGetString(void *d, ALCenum p) {
    switch (p) {
    case ALC_NO_ERROR: return "No Error";
    case ALC_INVALID_DEVICE: return "Invalid Device";
    case ALC_INVALID_CONTEXT: return "Invalid Context";
    case ALC_INVALID_ENUM: return "Invalid Enum";
    case ALC_INVALID_VALUE: return "Invalid Value";
    case ALC_OUT_OF_MEMORY: return "Out of Memory";
    case ALC_DEFAULT_DEVICE_SPECIFIER: case ALC_DEFAULT_ALL_DEVICES_SPECIFIER: return DEVICE_NAME;
    case ALC_DEVICE_SPECIFIER: case ALC_ALL_DEVICES_SPECIFIER: return d ? DEVICE_NAME : DEVICE_LIST;
    case ALC_CAPTURE_DEVICE_SPECIFIER: case ALC_CAPTURE_DEFAULT_DEVICE_SPECIFIER: return "\0";
    case ALC_EXTENSIONS: return "ALC_ENUMERATION_EXT ALC_ENUMERATE_ALL_EXT ALC_EXT_disconnect";
    default: LOG("alcGetString: unknown 0x%x", p); set_alc_error(ALC_INVALID_ENUM); return NULL;
    }
}
API void alcGetIntegerv(void *d, ALCenum p, ALCsizei size, ALCint *v) {
    (void)d;
    if (!v || size <= 0) { set_alc_error(ALC_INVALID_VALUE); return; }
    const ALCint attrs[] = {ALC_FREQUENCY, OUT_RATE, ALC_REFRESH, 100, ALC_SYNC, ALC_FALSE,
                            ALC_MONO_SOURCES, MONO_SOURCES, ALC_STEREO_SOURCES, STEREO_SOURCES, 0};
    switch (p) {
    case ALC_MAJOR_VERSION: v[0] = 1; break;
    case ALC_MINOR_VERSION: v[0] = 1; break;
    case ALC_FREQUENCY: v[0] = OUT_RATE; break;
    case ALC_REFRESH: v[0] = 100; break;
    case ALC_SYNC: v[0] = ALC_FALSE; break;
    case ALC_MONO_SOURCES: v[0] = MONO_SOURCES; break;
    case ALC_STEREO_SOURCES: v[0] = STEREO_SOURCES; break;
    case ALC_CONNECTED: v[0] = ALC_TRUE; break;
    case ALC_CAPTURE_SAMPLES: v[0] = 0; break;
    // ALC_SOFT_HRTF's queries: Minecraft 26 asks for the number of HRTFs without checking for
    // the extension, and takes the error an unknown query leaves behind for a failed
    // alcCreateContext ("Unable to create OpenAL context", no sound at all). There are none.
    case 0x1992: /* ALC_HRTF_SOFT */ case 0x1993: /* ALC_HRTF_STATUS_SOFT */
    case 0x1994: /* ALC_NUM_HRTF_SPECIFIERS_SOFT */ v[0] = 0; break;
    case ALC_ATTRIBUTES_SIZE: v[0] = (ALCint)(sizeof attrs / sizeof attrs[0]); break;
    case ALC_ALL_ATTRIBUTES: {
        int n = (int)(sizeof attrs / sizeof attrs[0]);
        if (size < n) { set_alc_error(ALC_INVALID_VALUE); return; }
        memcpy(v, attrs, sizeof attrs);
        break;
    }
    default: LOG("alcGetIntegerv: unknown 0x%x", p); set_alc_error(ALC_INVALID_ENUM);
    }
}
// No microphone capture yet (voice chat is later work).
API void *alcCaptureOpenDevice(const ALCchar *n, ALuint f, ALCenum fmt, ALCsizei s) {
    (void)n; (void)f; (void)fmt; (void)s;
    set_alc_error(ALC_INVALID_VALUE);
    return NULL;
}
API ALCboolean alcCaptureCloseDevice(void *d) { (void)d; return ALC_FALSE; }
API void alcCaptureStart(void *d) { (void)d; }
API void alcCaptureStop(void *d) { (void)d; }
API void alcCaptureSamples(void *d, void *b, ALCsizei n) { (void)d; (void)b; (void)n; }

// ---- AL state -------------------------------------------------------------------------------
API void alEnable(ALenum c) {
    if (c == AL_SOURCE_DISTANCE_MODEL) source_distance_model = 1;
    else set_error(AL_INVALID_ENUM);
}
API void alDisable(ALenum c) {
    if (c == AL_SOURCE_DISTANCE_MODEL) source_distance_model = 0;
    else set_error(AL_INVALID_ENUM);
}
API ALboolean alIsEnabled(ALenum c) {
    if (c == AL_SOURCE_DISTANCE_MODEL) return source_distance_model ? AL_TRUE : AL_FALSE;
    set_error(AL_INVALID_ENUM);
    return AL_FALSE;
}
API const ALchar *alGetString(ALenum p) {
    switch (p) {
    case AL_VENDOR: return "Arctic Launcher";
    case AL_VERSION: return "1.1 Arctic Android";
    case AL_RENDERER: return "Arctic AAudio mixer";
    case AL_EXTENSIONS: return "AL_EXT_LINEAR_DISTANCE AL_EXT_EXPONENT_DISTANCE AL_EXT_source_distance_model";
    case AL_NO_ERROR: return "No Error";
    case AL_INVALID_NAME: return "Invalid Name";
    case AL_INVALID_ENUM: return "Invalid Enum";
    case AL_INVALID_VALUE: return "Invalid Value";
    case AL_INVALID_OPERATION: return "Invalid Operation";
    case AL_OUT_OF_MEMORY: return "Out of Memory";
    default: set_error(AL_INVALID_ENUM); return NULL;
    }
}
static int state_value(ALenum p, double *v) {
    switch (p) {
    case AL_DOPPLER_FACTOR: *v = doppler_factor; return 1;
    case AL_DOPPLER_VELOCITY: *v = doppler_velocity; return 1;
    case AL_SPEED_OF_SOUND: *v = speed_of_sound; return 1;
    case AL_DISTANCE_MODEL: *v = distance_model; return 1;
    default: set_error(AL_INVALID_ENUM); return 0;
    }
}
API ALint alGetInteger(ALenum p) { double v = 0; state_value(p, &v); return (ALint)v; }
API ALfloat alGetFloat(ALenum p) { double v = 0; state_value(p, &v); return (ALfloat)v; }
API ALdouble alGetDouble(ALenum p) { double v = 0; state_value(p, &v); return v; }
API ALboolean alGetBoolean(ALenum p) { double v = 0; state_value(p, &v); return v != 0; }
API void alGetIntegerv(ALenum p, ALint *v) { if (v) *v = alGetInteger(p); }
API void alGetFloatv(ALenum p, ALfloat *v) { if (v) *v = alGetFloat(p); }
API void alGetDoublev(ALenum p, ALdouble *v) { if (v) *v = alGetDouble(p); }
API void alGetBooleanv(ALenum p, ALboolean *v) { if (v) *v = alGetBoolean(p); }
API ALenum alGetError(void) { ALenum e = al_error; al_error = 0; return e; }
API ALboolean alIsExtensionPresent(const ALchar *e) {
    return e && (!strcasecmp(e, "AL_EXT_LINEAR_DISTANCE") || !strcasecmp(e, "AL_EXT_EXPONENT_DISTANCE") ||
                 !strcasecmp(e, "AL_EXT_source_distance_model"));
}
API ALenum alGetEnumValue(const ALchar *name);
API void *alGetProcAddress(const ALchar *name);
API void alDopplerFactor(ALfloat v) { if (v < 0) set_error(AL_INVALID_VALUE); else doppler_factor = v; }
API void alDopplerVelocity(ALfloat v) { if (v <= 0) set_error(AL_INVALID_VALUE); else doppler_velocity = v; }
API void alSpeedOfSound(ALfloat v) { if (v <= 0) set_error(AL_INVALID_VALUE); else speed_of_sound = v; }
API void alDistanceModel(ALenum m) {
    if (m == AL_NONE || (m >= AL_INVERSE_DISTANCE && m <= AL_EXPONENT_DISTANCE_CLAMPED)) distance_model = m;
    else set_error(AL_INVALID_VALUE);
}

// ---- Listener -------------------------------------------------------------------------------
API void alListenerfv(ALenum p, const ALfloat *v) {
    if (!v) { set_error(AL_INVALID_VALUE); return; }
    pthread_mutex_lock(&lock);
    switch (p) {
    case AL_GAIN: listener_gain = v[0]; break;
    case AL_POSITION: memcpy(listener_pos, v, sizeof listener_pos); break;
    case AL_VELOCITY: memcpy(listener_vel, v, sizeof listener_vel); break;
    case AL_ORIENTATION: memcpy(listener_at, v, sizeof listener_at); memcpy(listener_up, v + 3, sizeof listener_up); break;
    default: set_error(AL_INVALID_ENUM);
    }
    pthread_mutex_unlock(&lock);
}
API void alListenerf(ALenum p, ALfloat v) { alListenerfv(p, &v); }
API void alListener3f(ALenum p, ALfloat a, ALfloat b, ALfloat c) { ALfloat v[3] = {a, b, c}; alListenerfv(p, v); }
API void alListeneri(ALenum p, ALint v) { ALfloat f = (ALfloat)v; alListenerfv(p, &f); }
API void alListener3i(ALenum p, ALint a, ALint b, ALint c) { alListener3f(p, (ALfloat)a, (ALfloat)b, (ALfloat)c); }
API void alListeneriv(ALenum p, const ALint *v) {
    if (!v) { set_error(AL_INVALID_VALUE); return; }
    ALfloat f[6];
    int n = p == AL_ORIENTATION ? 6 : p == AL_GAIN ? 1 : 3;
    for (int i = 0; i < n; i++) f[i] = (ALfloat)v[i];
    alListenerfv(p, f);
}
API void alGetListenerfv(ALenum p, ALfloat *v) {
    if (!v) { set_error(AL_INVALID_VALUE); return; }
    pthread_mutex_lock(&lock);
    switch (p) {
    case AL_GAIN: v[0] = listener_gain; break;
    case AL_POSITION: memcpy(v, listener_pos, sizeof listener_pos); break;
    case AL_VELOCITY: memcpy(v, listener_vel, sizeof listener_vel); break;
    case AL_ORIENTATION: memcpy(v, listener_at, sizeof listener_at); memcpy(v + 3, listener_up, sizeof listener_up); break;
    default: set_error(AL_INVALID_ENUM);
    }
    pthread_mutex_unlock(&lock);
}
API void alGetListenerf(ALenum p, ALfloat *v) { alGetListenerfv(p, v); }
API void alGetListener3f(ALenum p, ALfloat *a, ALfloat *b, ALfloat *c) {
    ALfloat v[3] = {0};
    alGetListenerfv(p, v);
    if (a) *a = v[0];
    if (b) *b = v[1];
    if (c) *c = v[2];
}
API void alGetListeneri(ALenum p, ALint *v) { ALfloat f = 0; alGetListenerfv(p, &f); if (v) *v = (ALint)f; }
API void alGetListener3i(ALenum p, ALint *a, ALint *b, ALint *c) {
    ALfloat x, y, z;
    alGetListener3f(p, &x, &y, &z);
    if (a) *a = (ALint)x;
    if (b) *b = (ALint)y;
    if (c) *c = (ALint)z;
}
API void alGetListeneriv(ALenum p, ALint *v) {
    ALfloat f[6] = {0};
    alGetListenerfv(p, f);
    int n = p == AL_ORIENTATION ? 6 : p == AL_GAIN ? 1 : 3;
    for (int i = 0; v && i < n; i++) v[i] = (ALint)f[i];
}

// ---- Buffers --------------------------------------------------------------------------------
API void alGenBuffers(ALsizei n, ALuint *out) {
    if (n < 0 || (n && !out)) { set_error(AL_INVALID_VALUE); return; }
    pthread_mutex_lock(&lock);
    for (int k = 0; k < n; k++) {
        int slot = -1;
        for (int i = 0; i < n_buffers; i++) if (!buffers[i].used) { slot = i; break; }
        if (slot < 0) {
            Buffer *nb = realloc(buffers, sizeof(Buffer) * (size_t)(n_buffers + 64));
            if (!nb) { set_error(AL_OUT_OF_MEMORY); break; }
            buffers = nb;
            memset(buffers + n_buffers, 0, sizeof(Buffer) * 64);
            slot = n_buffers;
            n_buffers += 64;
        }
        buffers[slot] = (Buffer){.used = 1, .channels = 1, .bits = 16, .freq = 44100};
        out[k] = (ALuint)slot + 1;
    }
    pthread_mutex_unlock(&lock);
}
static int buffer_in_use(ALuint name) {
    for (int i = 0; i < MAX_SOURCES; i++) {
        Source *s = &sources[i];
        if (!s->used) continue;
        for (int q = 0; q < s->queued; q++) if (s->queue[q] == name) return 1;
    }
    return 0;
}
API void alDeleteBuffers(ALsizei n, const ALuint *names) {
    if (n < 0) { set_error(AL_INVALID_VALUE); return; }
    pthread_mutex_lock(&lock);
    for (int k = 0; k < n; k++) {
        if (!names[k]) continue;
        Buffer *b = buffer(names[k]);
        if (!b) { set_error(AL_INVALID_NAME); continue; }
        if (buffer_in_use(names[k])) { set_error(AL_INVALID_OPERATION); continue; }
        free(b->data);
        memset(b, 0, sizeof *b);
    }
    pthread_mutex_unlock(&lock);
}
API ALboolean alIsBuffer(ALuint name) { return name == 0 || buffer(name) != NULL; }
API void alBufferData(ALuint name, ALenum format, const ALvoid *data, ALsizei size, ALsizei freq) {
    int channels, bits;
    switch (format) {
    case AL_FORMAT_MONO8: channels = 1; bits = 8; break;
    case AL_FORMAT_MONO16: channels = 1; bits = 16; break;
    case AL_FORMAT_STEREO8: channels = 2; bits = 8; break;
    case AL_FORMAT_STEREO16: channels = 2; bits = 16; break;
    default: set_error(AL_INVALID_ENUM); return;
    }
    if (size < 0 || freq <= 0 || (size && !data)) { set_error(AL_INVALID_VALUE); return; }
    int frames = size / (channels * bits / 8);
    float *pcm = malloc(sizeof(float) * (size_t)(frames * channels + 1));
    if (!pcm) { set_error(AL_OUT_OF_MEMORY); return; }
    for (int i = 0; i < frames * channels; i++) {
        pcm[i] = bits == 16 ? ((const int16_t *)data)[i] / 32768.0f : (((const uint8_t *)data)[i] - 128) / 128.0f;
    }
    pthread_mutex_lock(&lock);
    Buffer *b = buffer(name);
    if (!b) set_error(AL_INVALID_NAME);
    else if (buffer_in_use(name)) set_error(AL_INVALID_OPERATION);
    else {
        free(b->data);
        b->data = pcm;
        pcm = NULL;
        b->channels = channels;
        b->bits = bits;
        b->freq = freq;
        b->frames = frames;
    }
    pthread_mutex_unlock(&lock);
    free(pcm);
}
API void alGetBufferi(ALuint name, ALenum p, ALint *v) {
    pthread_mutex_lock(&lock);
    Buffer *b = buffer(name);
    if (!b || !v) set_error(b ? AL_INVALID_VALUE : AL_INVALID_NAME);
    else switch (p) {
    case AL_FREQUENCY: *v = b->freq; break;
    case AL_BITS: *v = b->bits; break;
    case AL_CHANNELS: *v = b->channels; break;
    case AL_SIZE: *v = b->frames * b->channels * b->bits / 8; break;
    default: set_error(AL_INVALID_ENUM);
    }
    pthread_mutex_unlock(&lock);
}
API void alGetBufferiv(ALuint name, ALenum p, ALint *v) { alGetBufferi(name, p, v); }
API void alGetBufferf(ALuint name, ALenum p, ALfloat *v) { (void)name; (void)p; (void)v; set_error(AL_INVALID_ENUM); }
API void alGetBufferfv(ALuint name, ALenum p, ALfloat *v) { alGetBufferf(name, p, v); }
API void alGetBuffer3f(ALuint n, ALenum p, ALfloat *a, ALfloat *b, ALfloat *c) { (void)n; (void)p; (void)a; (void)b; (void)c; set_error(AL_INVALID_ENUM); }
API void alGetBuffer3i(ALuint n, ALenum p, ALint *a, ALint *b, ALint *c) { (void)n; (void)p; (void)a; (void)b; (void)c; set_error(AL_INVALID_ENUM); }
API void alBufferf(ALuint n, ALenum p, ALfloat v) { (void)n; (void)p; (void)v; set_error(AL_INVALID_ENUM); }
API void alBuffer3f(ALuint n, ALenum p, ALfloat a, ALfloat b, ALfloat c) { (void)n; (void)p; (void)a; (void)b; (void)c; set_error(AL_INVALID_ENUM); }
API void alBufferfv(ALuint n, ALenum p, const ALfloat *v) { (void)n; (void)p; (void)v; set_error(AL_INVALID_ENUM); }
API void alBufferi(ALuint n, ALenum p, ALint v) { (void)n; (void)p; (void)v; set_error(AL_INVALID_ENUM); }
API void alBuffer3i(ALuint n, ALenum p, ALint a, ALint b, ALint c) { (void)n; (void)p; (void)a; (void)b; (void)c; set_error(AL_INVALID_ENUM); }
API void alBufferiv(ALuint n, ALenum p, const ALint *v) { (void)n; (void)p; (void)v; set_error(AL_INVALID_ENUM); }

// ---- Sources --------------------------------------------------------------------------------
static void reset_source(Source *s) {
    *s = (Source){.used = 1, .state = AL_INITIAL, .type = AL_UNDETERMINED, .pitch = 1, .gain = 1,
                  .min_gain = 0, .max_gain = 1, .ref_dist = 1, .rolloff = 1, .max_dist = 3.4e38f,
                  .cone_inner = 360, .cone_outer = 360, .cone_outer_gain = 0,
                  .distance_model = AL_INVERSE_DISTANCE_CLAMPED};
}
API void alGenSources(ALsizei n, ALuint *out) {
    if (n < 0 || (n && !out)) { set_error(AL_INVALID_VALUE); return; }
    pthread_mutex_lock(&lock);
    int got = 0;
    for (int i = 0; i < MAX_SOURCES && got < n; i++) {
        if (!sources[i].used) { reset_source(&sources[i]); out[got++] = (ALuint)i + 1; }
    }
    if (got < n) {  // all or nothing
        for (int k = 0; k < got; k++) sources[out[k] - 1].used = 0;
        set_error(AL_OUT_OF_MEMORY);
    }
    pthread_mutex_unlock(&lock);
}
API void alDeleteSources(ALsizei n, const ALuint *names) {
    pthread_mutex_lock(&lock);
    for (int k = 0; k < n; k++) {
        Source *s = source(names[k]);
        if (!s) set_error(AL_INVALID_NAME);
        else s->used = 0;
    }
    pthread_mutex_unlock(&lock);
}
API ALboolean alIsSource(ALuint name) { return source(name) != NULL; }

static void set_buffer(Source *s, ALuint b) {
    if (s->state == AL_PLAYING || s->state == AL_PAUSED) { set_error(AL_INVALID_OPERATION); return; }
    if (b && !buffer(b)) { set_error(AL_INVALID_VALUE); return; }
    s->queued = b ? 1 : 0;
    s->queue[0] = b;
    s->processed = 0;
    s->cursor = 0;
    s->type = b ? AL_STATIC : AL_UNDETERMINED;
}

API void alSourcefv(ALuint name, ALenum p, const ALfloat *v) {
    if (!v) { set_error(AL_INVALID_VALUE); return; }
    pthread_mutex_lock(&lock);
    Source *s = source(name);
    if (!s) { set_error(AL_INVALID_NAME); pthread_mutex_unlock(&lock); return; }
    switch (p) {
    case AL_PITCH: s->pitch = v[0]; break;
    case AL_GAIN: s->gain = v[0]; break;
    case AL_MIN_GAIN: s->min_gain = v[0]; break;
    case AL_MAX_GAIN: s->max_gain = v[0]; break;
    case AL_REFERENCE_DISTANCE: s->ref_dist = v[0]; break;
    case AL_ROLLOFF_FACTOR: s->rolloff = v[0]; break;
    case AL_MAX_DISTANCE: s->max_dist = v[0]; break;
    case AL_CONE_INNER_ANGLE: s->cone_inner = v[0]; break;
    case AL_CONE_OUTER_ANGLE: s->cone_outer = v[0]; break;
    case AL_CONE_OUTER_GAIN: s->cone_outer_gain = v[0]; break;
    case AL_POSITION: memcpy(s->pos, v, sizeof s->pos); break;
    case AL_VELOCITY: memcpy(s->vel, v, sizeof s->vel); break;
    case AL_DIRECTION: memcpy(s->dir, v, sizeof s->dir); break;
    case AL_SEC_OFFSET: s->cursor = v[0] * (s->queued ? (buffer(s->queue[0]) ? buffer(s->queue[0])->freq : 0) : 0); break;
    case AL_SAMPLE_OFFSET: s->cursor = v[0]; break;
    case AL_LOOPING: s->looping = v[0] != 0; break;
    case AL_SOURCE_RELATIVE: s->relative = v[0] != 0; break;
    case AL_BUFFER: set_buffer(s, (ALuint)v[0]); break;
    default: set_error(AL_INVALID_ENUM);
    }
    pthread_mutex_unlock(&lock);
}
API void alSourcef(ALuint n, ALenum p, ALfloat v) { alSourcefv(n, p, &v); }
API void alSource3f(ALuint n, ALenum p, ALfloat a, ALfloat b, ALfloat c) { ALfloat v[3] = {a, b, c}; alSourcefv(n, p, v); }
API void alSourcei(ALuint name, ALenum p, ALint v) {
    if (p == AL_BUFFER) {
        pthread_mutex_lock(&lock);
        Source *s = source(name);
        if (!s) set_error(AL_INVALID_NAME);
        else set_buffer(s, (ALuint)v);
        pthread_mutex_unlock(&lock);
        return;
    }
    if (p == AL_DISTANCE_MODEL) {
        pthread_mutex_lock(&lock);
        Source *s = source(name);
        if (!s) set_error(AL_INVALID_NAME);
        else if (v == AL_NONE || (v >= AL_INVERSE_DISTANCE && v <= AL_EXPONENT_DISTANCE_CLAMPED)) s->distance_model = v;
        else set_error(AL_INVALID_VALUE);
        pthread_mutex_unlock(&lock);
        return;
    }
    ALfloat f = (ALfloat)v;
    alSourcefv(name, p, &f);
}
API void alSource3i(ALuint n, ALenum p, ALint a, ALint b, ALint c) { alSource3f(n, p, (ALfloat)a, (ALfloat)b, (ALfloat)c); }
API void alSourceiv(ALuint n, ALenum p, const ALint *v) {
    if (!v) { set_error(AL_INVALID_VALUE); return; }
    if (p == AL_POSITION || p == AL_VELOCITY || p == AL_DIRECTION) alSource3i(n, p, v[0], v[1], v[2]);
    else alSourcei(n, p, v[0]);
}

API void alGetSourcefv(ALuint name, ALenum p, ALfloat *v) {
    if (!v) { set_error(AL_INVALID_VALUE); return; }
    pthread_mutex_lock(&lock);
    Source *s = source(name);
    if (!s) { set_error(AL_INVALID_NAME); pthread_mutex_unlock(&lock); return; }
    Buffer *cur = s->processed < s->queued ? buffer(s->queue[s->processed]) : NULL;
    switch (p) {
    case AL_PITCH: v[0] = s->pitch; break;
    case AL_GAIN: v[0] = s->gain; break;
    case AL_MIN_GAIN: v[0] = s->min_gain; break;
    case AL_MAX_GAIN: v[0] = s->max_gain; break;
    case AL_REFERENCE_DISTANCE: v[0] = s->ref_dist; break;
    case AL_ROLLOFF_FACTOR: v[0] = s->rolloff; break;
    case AL_MAX_DISTANCE: v[0] = s->max_dist; break;
    case AL_CONE_INNER_ANGLE: v[0] = s->cone_inner; break;
    case AL_CONE_OUTER_ANGLE: v[0] = s->cone_outer; break;
    case AL_CONE_OUTER_GAIN: v[0] = s->cone_outer_gain; break;
    case AL_POSITION: memcpy(v, s->pos, sizeof s->pos); break;
    case AL_VELOCITY: memcpy(v, s->vel, sizeof s->vel); break;
    case AL_DIRECTION: memcpy(v, s->dir, sizeof s->dir); break;
    case AL_SEC_OFFSET: v[0] = cur && cur->freq ? (float)(s->cursor / cur->freq) : 0; break;
    case AL_SAMPLE_OFFSET: v[0] = (float)s->cursor; break;
    case AL_BYTE_OFFSET: v[0] = cur ? (float)((int)s->cursor * cur->channels * cur->bits / 8) : 0; break;
    case AL_LOOPING: v[0] = (float)s->looping; break;
    case AL_SOURCE_RELATIVE: v[0] = (float)s->relative; break;
    case AL_SOURCE_STATE: v[0] = (float)s->state; break;
    case AL_SOURCE_TYPE: v[0] = (float)s->type; break;
    case AL_BUFFERS_QUEUED: v[0] = (float)s->queued; break;
    case AL_BUFFERS_PROCESSED: v[0] = (float)(s->state == AL_STOPPED ? s->queued : s->processed); break;
    case AL_BUFFER: v[0] = s->queued ? (float)s->queue[s->type == AL_STATIC ? 0 : (s->processed < s->queued ? s->processed : s->queued - 1)] : 0; break;
    default: set_error(AL_INVALID_ENUM);
    }
    pthread_mutex_unlock(&lock);
}
API void alGetSourcef(ALuint n, ALenum p, ALfloat *v) { alGetSourcefv(n, p, v); }
API void alGetSource3f(ALuint n, ALenum p, ALfloat *a, ALfloat *b, ALfloat *c) {
    ALfloat v[3] = {0};
    alGetSourcefv(n, p, v);
    if (a) *a = v[0];
    if (b) *b = v[1];
    if (c) *c = v[2];
}
API void alGetSourcei(ALuint n, ALenum p, ALint *v) {
    if (!v) { set_error(AL_INVALID_VALUE); return; }
    if (p == AL_BUFFER) {  // buffer names don't fit a float exactly in general
        pthread_mutex_lock(&lock);
        Source *s = source(n);
        if (!s) set_error(AL_INVALID_NAME);
        else *v = s->queued ? (ALint)s->queue[s->type == AL_STATIC ? 0 : (s->processed < s->queued ? s->processed : s->queued - 1)] : 0;
        pthread_mutex_unlock(&lock);
        return;
    }
    if (p == AL_DISTANCE_MODEL) {
        pthread_mutex_lock(&lock);
        Source *s = source(n);
        if (!s) set_error(AL_INVALID_NAME);
        else *v = s->distance_model;
        pthread_mutex_unlock(&lock);
        return;
    }
    ALfloat f[3] = {0};
    alGetSourcefv(n, p, f);
    *v = (ALint)f[0];
}
API void alGetSource3i(ALuint n, ALenum p, ALint *a, ALint *b, ALint *c) {
    ALfloat x, y, z;
    alGetSource3f(n, p, &x, &y, &z);
    if (a) *a = (ALint)x;
    if (b) *b = (ALint)y;
    if (c) *c = (ALint)z;
}
API void alGetSourceiv(ALuint n, ALenum p, ALint *v) {
    if (!v) { set_error(AL_INVALID_VALUE); return; }
    if (p == AL_POSITION || p == AL_VELOCITY || p == AL_DIRECTION) alGetSource3i(n, p, v, v + 1, v + 2);
    else alGetSourcei(n, p, v);
}

static void play_locked(Source *s) {
    if (s->state != AL_PAUSED) {
        s->processed = 0;
        s->cursor = 0;
    }
    s->state = s->queued ? AL_PLAYING : AL_STOPPED;
}
#define FOR_SOURCES(n, names, body)                               \
    do {                                                          \
        pthread_mutex_lock(&lock);                                \
        for (int k_ = 0; k_ < (n); k_++) {                        \
            Source *s = source((names)[k_]);                      \
            if (!s) { set_error(AL_INVALID_NAME); continue; }     \
            body;                                                 \
        }                                                         \
        pthread_mutex_unlock(&lock);                              \
    } while (0)
API void alSourcePlayv(ALsizei n, const ALuint *names) { FOR_SOURCES(n, names, play_locked(s)); }
API void alSourceStopv(ALsizei n, const ALuint *names) {
    FOR_SOURCES(n, names, if (s->state != AL_INITIAL) { s->state = AL_STOPPED; s->processed = s->queued; });
}
API void alSourceRewindv(ALsizei n, const ALuint *names) {
    FOR_SOURCES(n, names, { s->state = AL_INITIAL; s->processed = 0; s->cursor = 0; });
}
API void alSourcePausev(ALsizei n, const ALuint *names) {
    FOR_SOURCES(n, names, if (s->state == AL_PLAYING) s->state = AL_PAUSED);
}
API void alSourcePlay(ALuint n) { alSourcePlayv(1, &n); }
API void alSourceStop(ALuint n) { alSourceStopv(1, &n); }
API void alSourceRewind(ALuint n) { alSourceRewindv(1, &n); }
API void alSourcePause(ALuint n) { alSourcePausev(1, &n); }

API void alSourceQueueBuffers(ALuint name, ALsizei n, const ALuint *names) {
    pthread_mutex_lock(&lock);
    Source *s = source(name);
    if (!s) set_error(AL_INVALID_NAME);
    else if (s->type == AL_STATIC) set_error(AL_INVALID_OPERATION);
    else if (n < 0 || s->queued + n > MAX_QUEUE) set_error(AL_INVALID_VALUE);
    else {
        for (int k = 0; k < n; k++) {
            if (names[k] && !buffer(names[k])) { set_error(AL_INVALID_NAME); pthread_mutex_unlock(&lock); return; }
        }
        // A stopped streaming source that gets new buffers keeps its played ones as processed.
        for (int k = 0; k < n; k++) s->queue[s->queued++] = names[k];
        s->type = AL_STREAMING;
    }
    pthread_mutex_unlock(&lock);
}
API void alSourceUnqueueBuffers(ALuint name, ALsizei n, ALuint *out) {
    pthread_mutex_lock(&lock);
    Source *s = source(name);
    if (!s) { set_error(AL_INVALID_NAME); pthread_mutex_unlock(&lock); return; }
    int done = s->state == AL_STOPPED ? s->queued : s->processed;
    if (n < 0 || n > done || s->type != AL_STREAMING) { set_error(AL_INVALID_VALUE); pthread_mutex_unlock(&lock); return; }
    for (int k = 0; k < n; k++) out[k] = s->queue[k];
    memmove(s->queue, s->queue + n, sizeof(ALuint) * (size_t)(s->queued - n));
    s->queued -= n;
    s->processed = s->processed > n ? s->processed - n : 0;
    if (s->state == AL_STOPPED) s->processed = s->queued;
    pthread_mutex_unlock(&lock);
}

// ---- Name lookups (alGetProcAddress, alcGetProcAddress, enum values) ----------------------
#define FN(x) {#x, (void *)x}
static const struct { const char *name; void *fn; } functions[] = {
    FN(alcOpenDevice), FN(alcCloseDevice), FN(alcCreateContext), FN(alcDestroyContext),
    FN(alcMakeContextCurrent), FN(alcProcessContext), FN(alcSuspendContext), FN(alcGetCurrentContext),
    FN(alcGetContextsDevice), FN(alcGetError), FN(alcIsExtensionPresent), FN(alcGetProcAddress),
    FN(alcGetEnumValue), FN(alcGetString), FN(alcGetIntegerv), FN(alcCaptureOpenDevice),
    FN(alcCaptureCloseDevice), FN(alcCaptureStart), FN(alcCaptureStop), FN(alcCaptureSamples),
    FN(alEnable), FN(alDisable), FN(alIsEnabled), FN(alGetString), FN(alGetBooleanv), FN(alGetIntegerv),
    FN(alGetFloatv), FN(alGetDoublev), FN(alGetBoolean), FN(alGetInteger), FN(alGetFloat), FN(alGetDouble),
    FN(alGetError), FN(alIsExtensionPresent), FN(alGetProcAddress), FN(alGetEnumValue),
    FN(alListenerf), FN(alListener3f), FN(alListenerfv), FN(alListeneri), FN(alListener3i), FN(alListeneriv),
    FN(alGetListenerf), FN(alGetListener3f), FN(alGetListenerfv), FN(alGetListeneri), FN(alGetListener3i),
    FN(alGetListeneriv), FN(alGenSources), FN(alDeleteSources), FN(alIsSource), FN(alSourcef), FN(alSource3f),
    FN(alSourcefv), FN(alSourcei), FN(alSource3i), FN(alSourceiv), FN(alGetSourcef), FN(alGetSource3f),
    FN(alGetSourcefv), FN(alGetSourcei), FN(alGetSource3i), FN(alGetSourceiv), FN(alSourcePlayv),
    FN(alSourceStopv), FN(alSourceRewindv), FN(alSourcePausev), FN(alSourcePlay), FN(alSourceStop),
    FN(alSourceRewind), FN(alSourcePause), FN(alSourceQueueBuffers), FN(alSourceUnqueueBuffers),
    FN(alGenBuffers), FN(alDeleteBuffers), FN(alIsBuffer), FN(alBufferData), FN(alBufferf), FN(alBuffer3f),
    FN(alBufferfv), FN(alBufferi), FN(alBuffer3i), FN(alBufferiv), FN(alGetBufferf), FN(alGetBuffer3f),
    FN(alGetBufferfv), FN(alGetBufferi), FN(alGetBuffer3i), FN(alGetBufferiv), FN(alDopplerFactor),
    FN(alDopplerVelocity), FN(alSpeedOfSound), FN(alDistanceModel),
};
static void *lookup(const char *name) {
    if (!name) return NULL;
    for (size_t i = 0; i < sizeof functions / sizeof functions[0]; i++) {
        if (!strcmp(functions[i].name, name)) return functions[i].fn;
    }
    return NULL;
}
API void *alGetProcAddress(const ALchar *name) { return lookup(name); }
API void *alcGetProcAddress(void *d, const ALCchar *name) { (void)d; return lookup(name); }

#define EN(x) {#x, x}
static const struct { const char *name; int value; } enums[] = {
    EN(AL_NONE), EN(AL_FALSE), EN(AL_TRUE), EN(AL_SOURCE_RELATIVE), EN(AL_CONE_INNER_ANGLE),
    EN(AL_CONE_OUTER_ANGLE), EN(AL_PITCH), EN(AL_POSITION), EN(AL_DIRECTION), EN(AL_VELOCITY),
    EN(AL_LOOPING), EN(AL_BUFFER), EN(AL_GAIN), EN(AL_MIN_GAIN), EN(AL_MAX_GAIN), EN(AL_ORIENTATION),
    EN(AL_SOURCE_STATE), EN(AL_INITIAL), EN(AL_PLAYING), EN(AL_PAUSED), EN(AL_STOPPED),
    EN(AL_BUFFERS_QUEUED), EN(AL_BUFFERS_PROCESSED), EN(AL_SEC_OFFSET), EN(AL_SAMPLE_OFFSET),
    EN(AL_BYTE_OFFSET), EN(AL_SOURCE_TYPE), EN(AL_STATIC), EN(AL_STREAMING), EN(AL_UNDETERMINED),
    EN(AL_REFERENCE_DISTANCE), EN(AL_ROLLOFF_FACTOR), EN(AL_CONE_OUTER_GAIN), EN(AL_MAX_DISTANCE),
    EN(AL_FORMAT_MONO8), EN(AL_FORMAT_MONO16), EN(AL_FORMAT_STEREO8), EN(AL_FORMAT_STEREO16),
    EN(AL_FREQUENCY), EN(AL_BITS), EN(AL_CHANNELS), EN(AL_SIZE), EN(AL_NO_ERROR), EN(AL_INVALID_NAME),
    EN(AL_INVALID_ENUM), EN(AL_INVALID_VALUE), EN(AL_INVALID_OPERATION), EN(AL_OUT_OF_MEMORY),
    EN(AL_VENDOR), EN(AL_VERSION), EN(AL_RENDERER), EN(AL_EXTENSIONS), EN(AL_DOPPLER_FACTOR),
    EN(AL_DOPPLER_VELOCITY), EN(AL_SPEED_OF_SOUND), EN(AL_DISTANCE_MODEL), EN(AL_INVERSE_DISTANCE),
    EN(AL_INVERSE_DISTANCE_CLAMPED), EN(AL_LINEAR_DISTANCE), EN(AL_LINEAR_DISTANCE_CLAMPED),
    EN(AL_EXPONENT_DISTANCE), EN(AL_EXPONENT_DISTANCE_CLAMPED),
    EN(ALC_FREQUENCY), EN(ALC_REFRESH), EN(ALC_SYNC), EN(ALC_MONO_SOURCES), EN(ALC_STEREO_SOURCES),
    EN(ALC_MAJOR_VERSION), EN(ALC_MINOR_VERSION), EN(ALC_ATTRIBUTES_SIZE), EN(ALC_ALL_ATTRIBUTES),
    EN(ALC_DEFAULT_DEVICE_SPECIFIER), EN(ALC_DEVICE_SPECIFIER), EN(ALC_EXTENSIONS),
    EN(ALC_DEFAULT_ALL_DEVICES_SPECIFIER), EN(ALC_ALL_DEVICES_SPECIFIER), EN(ALC_CONNECTED),
};
static int enum_value(const char *name) {
    if (!name) return 0;
    for (size_t i = 0; i < sizeof enums / sizeof enums[0]; i++) {
        if (!strcmp(enums[i].name, name)) return enums[i].value;
    }
    return 0;
}
API ALenum alGetEnumValue(const ALchar *name) { return enum_value(name); }
API ALCenum alcGetEnumValue(void *d, const ALCchar *name) { (void)d; return enum_value(name); }
