// SPDX-License-Identifier: GPL-2.0-or-later
/*
 * JNI glue between live.blackwings.rtltcpserver.usb.RtlSdrNative and librtlsdr
 * (rtl-sdr-blog fork, patched with rtlsdr_open_fd / rtlsdr_mark_lost).
 *
 * Handles: a jlong handle refers to a malloc'd struct rtl_handle. It is
 * stored as ((uintptr_t)ptr >> 1): malloc results are at least 8-byte
 * aligned, so no bit is lost, and the value stays positive even with the
 * tagged heap pointers of Android 11+ on arm64 (top byte 0xb4), so the
 * Kotlin side can rely on "> 0 handle, < 0 error, never 0".
 *
 * Threads: commands, cancelAsync and markLost may run on other threads while
 * one thread is blocked in readAsync (as in rtl_tcp). libusb runs transfer
 * callbacks on whichever thread currently handles events, and a synchronous
 * control transfer (any command) handles events while it waits, so a sample
 * callback can fire on a command thread. Such samples are copied into a small
 * queue and handed to the sink on the readAsync thread before the next block,
 * so SampleSink.onSamples is only ever called on the readAsync thread. If
 * that queue is full (bufNum blocks), blocks are dropped and counted
 * (takeDroppedBytes).
 *
 * libusb runs transfer callbacks with its event-waiters lock held, so a
 * command issued from inside onSamples would deadlock; don't.
 *
 * Teardown: the patched rtlsdr_read_async() only returns once no transfer is
 * in flight and no callback runs any more, so the per-read context can be
 * freed afterwards. The exception is LIBUSB_ERROR_TIMEOUT: some transfers did
 * not come back within 2 s and were leaked; then the per-read context is
 * leaked as well (a late callback may still look at it) and the device must
 * be closed.
 *
 * cancelAsync only has an effect while rtlsdr_read_async() is running
 * (rtlsdr_cancel_async returns -2 before that); a caller racing the start of
 * readAsync has to repeat it until readAsync returns.
 */

#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include <android/log.h>

#include <libusb.h>

#include "rtl-sdr.h"

#define TAG "rtltcpserver"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

#define UNUSED __attribute__((unused))

/* Must match RtlSdrNative.UNKNOWN_COMMAND. */
#define UNKNOWN_COMMAND (-1000)

/* ------------------------------------------------- logging, JNI_OnLoad */

/*
 * librtlsdr reports everything with fprintf(stderr), which Android discards.
 * fd 2 of the process is redirected into a pipe whose reader thread forwards
 * it line by line to logcat (tag rtltcpserver). The write end is
 * non-blocking: if the reader ever falls behind, output is dropped instead
 * of blocking a USB thread. libusb itself logs to logcat (tag libusb) at
 * warning level.
 */
static void *stderr_reader(void *arg)
{
	int fd = (int)(intptr_t)arg;
	char buf[1024];
	size_t used = 0, start, i;
	ssize_t n;

	for (;;) {
		n = read(fd, buf + used, sizeof(buf) - 1 - used);
		if (n < 0 && errno == EINTR)
			continue;
		if (n <= 0)
			break;
		used += (size_t)n;

		start = 0;
		for (i = 0; i < used; i++) {
			if (buf[i] != '\n')
				continue;
			buf[i] = '\0';
			if (i > start)
				__android_log_write(ANDROID_LOG_INFO, TAG, buf + start);
			start = i + 1;
		}
		if (start > 0) {
			memmove(buf, buf + start, used - start);
			used -= start;
		} else if (used == sizeof(buf) - 1) {
			/* overlong line: emit what we have */
			buf[used] = '\0';
			__android_log_write(ANDROID_LOG_INFO, TAG, buf);
			used = 0;
		}
	}
	close(fd);
	return NULL;
}

static void redirect_stderr_to_logcat(void)
{
	pthread_attr_t attr;
	pthread_t thread;
	int p[2];

	if (pipe(p) < 0) {
		LOGW("stderr redirect: pipe failed: %d", errno);
		return;
	}
	fcntl(p[0], F_SETFD, FD_CLOEXEC);
	fcntl(p[1], F_SETFD, FD_CLOEXEC);
	fcntl(p[1], F_SETFL, fcntl(p[1], F_GETFL) | O_NONBLOCK);

	pthread_attr_init(&attr);
	pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
	if (pthread_create(&thread, &attr, stderr_reader, (void *)(intptr_t)p[0]) != 0) {
		pthread_attr_destroy(&attr);
		LOGW("stderr redirect: no reader thread");
		close(p[0]);
		close(p[1]);
		return;
	}
	pthread_attr_destroy(&attr);

	setvbuf(stderr, NULL, _IONBF, 0);
	if (dup2(p[1], STDERR_FILENO) < 0)
		LOGW("stderr redirect: dup2 failed: %d", errno);
	close(p[1]);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm UNUSED, void *reserved UNUSED)
{
	redirect_stderr_to_logcat();
	/* default for every libusb context created from now on */
	libusb_set_option(NULL, LIBUSB_OPTION_LOG_LEVEL, LIBUSB_LOG_LEVEL_WARNING);
	return JNI_VERSION_1_6;
}

/* librtlsdr's DEFAULT_BUF_NUMBER, used when bufNum <= 0. */
#define DEFAULT_BUF_NUMBER 15

struct rtl_handle {
	rtlsdr_dev_t *dev;
	atomic_llong dropped_bytes;	/* see takeDroppedBytes */
};

static jlong to_jhandle(struct rtl_handle *h)
{
	return (jlong)((uintptr_t)h >> 1);
}

static struct rtl_handle *handle_of(jlong handle)
{
	if (handle <= 0)
		return NULL;
	return (struct rtl_handle *)((uintptr_t)handle << 1);
}

static rtlsdr_dev_t *dev_of(jlong handle)
{
	struct rtl_handle *h = handle_of(handle);

	return h ? h->dev : NULL;
}

/* ------------------------------------------------------------------ open */

JNIEXPORT jlong JNICALL
Java_live_blackwings_rtltcpserver_usb_RtlSdrNative_open(JNIEnv *env UNUSED, jobject thiz UNUSED,
					    jint fd)
{
	struct rtl_handle *h;
	rtlsdr_dev_t *dev = NULL;
	int r;

	if (fd < 0) {
		LOGE("open: invalid fd %d", fd);
		return -EINVAL;
	}

	h = calloc(1, sizeof(*h));
	if (!h) {
		LOGE("open: out of memory");
		return -ENOMEM;
	}

	r = rtlsdr_open_fd(&dev, fd);
	if (r < 0 || !dev) {
		LOGE("open: rtlsdr_open_fd failed: %d", r);
		free(h);
		return r < 0 ? r : -1;
	}

	h->dev = dev;
	atomic_init(&h->dropped_bytes, 0);
	return to_jhandle(h);
}

JNIEXPORT void JNICALL
Java_live_blackwings_rtltcpserver_usb_RtlSdrNative_close(JNIEnv *env UNUSED, jobject thiz UNUSED,
					     jlong handle)
{
	struct rtl_handle *h = handle_of(handle);
	int r;

	if (!h)
		return;
	if (h->dev) {
		r = rtlsdr_close(h->dev);
		if (r < 0)
			LOGE("close: rtlsdr_close failed: %d", r);
		h->dev = NULL;
	}
	free(h);
}

/* ------------------------------------------------------------- queries */

JNIEXPORT jint JNICALL
Java_live_blackwings_rtltcpserver_usb_RtlSdrNative_tunerType(JNIEnv *env UNUSED, jobject thiz UNUSED,
						 jlong handle)
{
	rtlsdr_dev_t *dev = dev_of(handle);

	if (!dev)
		return RTLSDR_TUNER_UNKNOWN;
	return (jint)rtlsdr_get_tuner_type(dev);
}

JNIEXPORT jintArray JNICALL
Java_live_blackwings_rtltcpserver_usb_RtlSdrNative_tunerGains(JNIEnv *env, jobject thiz UNUSED,
						  jlong handle)
{
	rtlsdr_dev_t *dev = dev_of(handle);
	jintArray result;
	int *gains;
	int count;

	count = dev ? rtlsdr_get_tuner_gains(dev, NULL) : -1;
	if (count <= 0)
		return (*env)->NewIntArray(env, 0);

	gains = calloc((size_t)count, sizeof(int));
	if (!gains) {
		LOGE("tunerGains: out of memory");
		return (*env)->NewIntArray(env, 0);
	}

	count = rtlsdr_get_tuner_gains(dev, gains);
	if (count <= 0) {
		free(gains);
		return (*env)->NewIntArray(env, 0);
	}

	result = (*env)->NewIntArray(env, count);
	if (result)
		(*env)->SetIntArrayRegion(env, result, 0, count, (const jint *)gains);
	free(gains);
	return result;
}

JNIEXPORT jint JNICALL
Java_live_blackwings_rtltcpserver_usb_RtlSdrNative_sampleRate(JNIEnv *env UNUSED, jobject thiz UNUSED,
						  jlong handle)
{
	rtlsdr_dev_t *dev = dev_of(handle);

	return dev ? (jint)rtlsdr_get_sample_rate(dev) : 0;
}

JNIEXPORT jlong JNICALL
Java_live_blackwings_rtltcpserver_usb_RtlSdrNative_centerFreq(JNIEnv *env UNUSED, jobject thiz UNUSED,
						  jlong handle)
{
	rtlsdr_dev_t *dev = dev_of(handle);

	return dev ? (jlong)rtlsdr_get_center_freq(dev) : 0;
}

JNIEXPORT jint JNICALL
Java_live_blackwings_rtltcpserver_usb_RtlSdrNative_tunerGain(JNIEnv *env UNUSED, jobject thiz UNUSED,
						 jlong handle)
{
	rtlsdr_dev_t *dev = dev_of(handle);

	return dev ? (jint)rtlsdr_get_tuner_gain(dev) : 0;
}

JNIEXPORT jint JNICALL
Java_live_blackwings_rtltcpserver_usb_RtlSdrNative_resetBuffer(JNIEnv *env UNUSED, jobject thiz UNUSED,
						   jlong handle)
{
	rtlsdr_dev_t *dev = dev_of(handle);
	int r;

	if (!dev)
		return -1;
	r = rtlsdr_reset_buffer(dev);
	if (r < 0)
		LOGE("resetBuffer failed: %d", r);
	return r;
}

/* ------------------------------------------------------------ commands */

/* Same as set_gain_by_index() in rtl_tcp.c: an out-of-range index is
 * ignored and reported as success. */
static int set_gain_by_index(rtlsdr_dev_t *dev, unsigned int index)
{
	int res = 0;
	int *gains;
	int count = rtlsdr_get_tuner_gains(dev, NULL);

	if (count > 0 && (unsigned int)count > index) {
		gains = malloc(sizeof(int) * (size_t)count);
		if (!gains)
			return -ENOMEM;
		count = rtlsdr_get_tuner_gains(dev, gains);
		if (count > 0 && (unsigned int)count > index)
			res = rtlsdr_set_tuner_gain(dev, gains[index]);
		free(gains);
	}

	return res;
}

/*
 * Mirrors command_worker() of the pinned rtl_tcp.c (rtl-sdr-blog V1.4.1),
 * which knows exactly these commands:
 *   0x01 set center frequency      rtlsdr_set_center_freq(param)
 *   0x02 set sample rate           rtlsdr_set_sample_rate(param)
 *   0x03 set tuner gain mode       rtlsdr_set_tuner_gain_mode(param)
 *   0x04 set tuner gain            rtlsdr_set_tuner_gain(param)
 *   0x05 set frequency correction  rtlsdr_set_freq_correction(param)
 *   0x06 set tuner IF gain         rtlsdr_set_tuner_if_gain(param >> 16,
 *                                                           (short)(param & 0xffff))
 *   0x07 set test mode             rtlsdr_set_testmode(param)
 *   0x08 set RTL AGC mode          rtlsdr_set_agc_mode(param)
 *   0x09 set direct sampling       rtlsdr_set_direct_sampling(param)
 *   0x0a set offset tuning         rtlsdr_set_offset_tuning(param)
 *   0x0b set RTL xtal              rtlsdr_set_xtal_freq(param, 0)
 *   0x0c set tuner xtal            rtlsdr_set_xtal_freq(0, param)
 *   0x0d set tuner gain by index   set_gain_by_index(param)
 *   0x0e set bias tee              rtlsdr_set_bias_tee(param)
 * rtl_tcp.c ignores any other code; here it yields UNKNOWN_COMMAND.
 * param is uint32_t as in rtl_tcp.c; it is converted to int exactly where
 * the librtlsdr function takes an int.
 */
JNIEXPORT jint JNICALL
Java_live_blackwings_rtltcpserver_usb_RtlSdrNative_command(JNIEnv *env UNUSED, jobject thiz UNUSED,
					       jlong handle, jint code, jint value)
{
	rtlsdr_dev_t *dev = dev_of(handle);
	uint32_t param = (uint32_t)value;
	int r;

	if (!dev)
		return -1;

	switch (code) {
	case 0x01:
		r = rtlsdr_set_center_freq(dev, param);
		break;
	case 0x02:
		r = rtlsdr_set_sample_rate(dev, param);
		break;
	case 0x03:
		r = rtlsdr_set_tuner_gain_mode(dev, (int)param);
		break;
	case 0x04:
		r = rtlsdr_set_tuner_gain(dev, (int)param);
		break;
	case 0x05:
		r = rtlsdr_set_freq_correction(dev, (int)param);
		break;
	case 0x06:
		r = rtlsdr_set_tuner_if_gain(dev, (int)(param >> 16),
					     (short)(param & 0xffff));
		break;
	case 0x07:
		r = rtlsdr_set_testmode(dev, (int)param);
		break;
	case 0x08:
		r = rtlsdr_set_agc_mode(dev, (int)param);
		break;
	case 0x09:
		r = rtlsdr_set_direct_sampling(dev, (int)param);
		break;
	case 0x0a:
		r = rtlsdr_set_offset_tuning(dev, (int)param);
		break;
	case 0x0b:
		r = rtlsdr_set_xtal_freq(dev, param, 0);
		break;
	case 0x0c:
		r = rtlsdr_set_xtal_freq(dev, 0, param);
		break;
	case 0x0d:
		r = set_gain_by_index(dev, param);
		break;
	case 0x0e:
		r = rtlsdr_set_bias_tee(dev, (int)param);
		break;
	default:
		return UNKNOWN_COMMAND;
	}

	if (r < 0)
		LOGE("command 0x%02x (%u) failed: %d", (unsigned int)code & 0xff,
		     (unsigned int)param, r);
	return r;
}

/* ---------------------------------------------------------- streaming */

struct pending_buf {
	unsigned char *data;	/* buf_len bytes, allocated on first use */
	uint32_t len;
};

struct read_ctx {
	JNIEnv *env;		/* of the readAsync thread; only used there */
	jobject sink;
	jmethodID on_samples;
	jbyteArray array;	/* one per readAsync call, buf_len bytes */
	uint32_t buf_len;
	pthread_t thread;	/* the readAsync thread */
	rtlsdr_dev_t *dev;
	struct rtl_handle *handle;
	atomic_int failed;	/* Java exception pending or read over */
	int delivering;		/* inside onSamples (catches re-entry) */

	/* blocks that completed on another thread, oldest at head */
	pthread_mutex_t lock;
	struct pending_buf *pending;
	uint32_t cap, head, count;
	unsigned long dropped;
};

/* Calls onSamples with the first len bytes already in ctx->array. */
static void call_sink(struct read_ctx *c, uint32_t len)
{
	JNIEnv *env = c->env;

	c->delivering = 1;
	(*env)->CallVoidMethod(env, c->sink, c->on_samples, c->array, (jint)len);
	c->delivering = 0;

	if ((*env)->ExceptionCheck(env)) {
		atomic_store(&c->failed, 1);
		rtlsdr_cancel_async(c->dev);
	}
}

static void queue_block(struct read_ctx *c, const unsigned char *buf, uint32_t len)
{
	struct pending_buf *p;

	pthread_mutex_lock(&c->lock);
	if (c->count >= c->cap)
		goto drop;
	p = &c->pending[(c->head + c->count) % c->cap];
	if (!p->data) {
		p->data = malloc(c->buf_len);
		if (!p->data)
			goto drop;
	}
	memcpy(p->data, buf, len);
	p->len = len;
	c->count++;
	pthread_mutex_unlock(&c->lock);
	return;
drop:
	c->dropped++;
	pthread_mutex_unlock(&c->lock);
	atomic_fetch_add(&c->handle->dropped_bytes, (long long)len);
}

/* On the readAsync thread: hand queued blocks to the sink, oldest first. */
static void flush_pending(struct read_ctx *c)
{
	JNIEnv *env = c->env;
	struct pending_buf *p;
	uint32_t len;

	while (!atomic_load(&c->failed)) {
		pthread_mutex_lock(&c->lock);
		if (c->count == 0) {
			pthread_mutex_unlock(&c->lock);
			return;
		}
		p = &c->pending[c->head];
		len = p->len;
		(*env)->SetByteArrayRegion(env, c->array, 0, (jsize)len,
					   (const jbyte *)p->data);
		c->head = (c->head + 1) % c->cap;
		c->count--;
		pthread_mutex_unlock(&c->lock);

		call_sink(c, len);
	}
}

static void read_cb(unsigned char *buf, uint32_t len, void *arg)
{
	struct read_ctx *c = arg;

	if (atomic_load(&c->failed))
		return;
	if (len > c->buf_len)
		len = c->buf_len;

	if (!pthread_equal(pthread_self(), c->thread) || c->delivering) {
		/* event handling on a command thread, or a command issued from
		 * inside onSamples: keep the block for the readAsync thread */
		queue_block(c, buf, len);
		return;
	}

	flush_pending(c);
	if (atomic_load(&c->failed))
		return;

	(*c->env)->SetByteArrayRegion(c->env, c->array, 0, (jsize)len,
				      (const jbyte *)buf);
	call_sink(c, len);
}

static void free_read_ctx(JNIEnv *env, struct read_ctx *c)
{
	uint32_t i;

	pthread_mutex_destroy(&c->lock);
	for (i = 0; i < c->cap; i++)
		free(c->pending[i].data);
	free(c->pending);
	if (c->array)
		(*env)->DeleteLocalRef(env, c->array);
	free(c);
}

JNIEXPORT jint JNICALL
Java_live_blackwings_rtltcpserver_usb_RtlSdrNative_readAsync(JNIEnv *env, jobject thiz UNUSED,
						 jlong handle, jobject sink,
						 jint bufNum, jint bufLen)
{
	struct rtl_handle *h = handle_of(handle);
	struct read_ctx *c;
	jclass cls;
	jmethodID on_samples;
	int r;

	if (!h || !h->dev || !sink)
		return -1;
	if (bufLen <= 0 || bufLen % 512 != 0) {
		LOGE("readAsync: bufLen %d is not a positive multiple of 512", bufLen);
		return -1;
	}

	cls = (*env)->GetObjectClass(env, sink);
	on_samples = (*env)->GetMethodID(env, cls, "onSamples", "([BI)V");
	(*env)->DeleteLocalRef(env, cls);
	if (!on_samples)
		return -1;	/* NoSuchMethodError pending */

	/* on the heap: leaked instead of freed if transfers do not come back */
	c = calloc(1, sizeof(*c));
	if (!c) {
		LOGE("readAsync: out of memory");
		return -ENOMEM;
	}
	c->env = env;
	c->sink = sink;
	c->on_samples = on_samples;
	c->buf_len = (uint32_t)bufLen;
	c->thread = pthread_self();
	c->dev = h->dev;
	c->handle = h;
	atomic_init(&c->failed, 0);
	pthread_mutex_init(&c->lock, NULL);

	c->cap = bufNum > 0 ? (uint32_t)bufNum : DEFAULT_BUF_NUMBER;
	c->pending = calloc(c->cap, sizeof(*c->pending));
	if (!c->pending) {
		LOGE("readAsync: out of memory");
		free_read_ctx(env, c);
		return -ENOMEM;
	}

	c->array = (*env)->NewByteArray(env, bufLen);
	if (!c->array) {
		free_read_ctx(env, c);
		return -ENOMEM;	/* OutOfMemoryError pending */
	}

	r = rtlsdr_read_async(h->dev, read_cb, c,
			      bufNum > 0 ? (uint32_t)bufNum : 0, (uint32_t)bufLen);

	/* from here on no callback hands anything to Java */
	atomic_store(&c->failed, 1);

	if (r < 0 && !(*env)->ExceptionCheck(env))
		LOGE("readAsync: rtlsdr_read_async returned %d", r);
	if (c->dropped)
		LOGW("readAsync: dropped %lu blocks that completed on another thread",
		     c->dropped);

	if (r == LIBUSB_ERROR_TIMEOUT) {
		/* librtlsdr leaked transfers that never came back; a late
		 * callback may still reach this context, so leak it too (it
		 * returns at once since failed is set) */
		LOGE("readAsync: USB transfers did not come back, device must be closed");
		(*env)->DeleteLocalRef(env, c->array);
		c->array = NULL;
		return r;
	}

	free_read_ctx(env, c);

	/* a Java exception from onSamples, if any, is still pending and is
	 * thrown when this method returns */
	return r;
}

/* Sample bytes dropped by the hand-over queue since the last call. */
JNIEXPORT jlong JNICALL
Java_live_blackwings_rtltcpserver_usb_RtlSdrNative_takeDroppedBytes(JNIEnv *env UNUSED,
							jobject thiz UNUSED,
							jlong handle)
{
	struct rtl_handle *h = handle_of(handle);

	if (!h)
		return 0;
	return (jlong)atomic_exchange(&h->dropped_bytes, 0);
}

JNIEXPORT jint JNICALL
Java_live_blackwings_rtltcpserver_usb_RtlSdrNative_cancelAsync(JNIEnv *env UNUSED, jobject thiz UNUSED,
						   jlong handle)
{
	rtlsdr_dev_t *dev = dev_of(handle);

	if (!dev)
		return -1;
	return rtlsdr_cancel_async(dev);
}

JNIEXPORT void JNICALL
Java_live_blackwings_rtltcpserver_usb_RtlSdrNative_markLost(JNIEnv *env UNUSED, jobject thiz UNUSED,
						jlong handle)
{
	rtlsdr_dev_t *dev = dev_of(handle);

	if (dev)
		rtlsdr_mark_lost(dev);
}

/* ----------------------------------------------------- recovery, stats */

/* rtlsdr_usb_recover(): step 1 clear halt + reset buffer, 2 SET_INTERFACE
 * first, 3 USB port reset (close and reopen afterwards). Not during a read. */
JNIEXPORT jint JNICALL
Java_live_blackwings_rtltcpserver_usb_RtlSdrNative_recover(JNIEnv *env UNUSED,
							   jobject thiz UNUSED,
							   jlong handle, jint step)
{
	rtlsdr_dev_t *dev = dev_of(handle);
	int r;

	if (!dev)
		return -1;
	r = rtlsdr_usb_recover(dev, step);
	if (r < 0)
		LOGE("recover step %d failed: %d", step, r);
	else
		__android_log_print(ANDROID_LOG_INFO, TAG, "recover step %d ok", step);
	return r;
}

/* [completed, zeroLength, bytes, errors, timedOut, stall, overflow] of the
 * current or last read; all 0 for a bad handle. */
JNIEXPORT jlongArray JNICALL
Java_live_blackwings_rtltcpserver_usb_RtlSdrNative_readStats(JNIEnv *env,
							     jobject thiz UNUSED,
							     jlong handle)
{
	static const int order[] = {
		RTLSDR_ASYNC_STAT_COMPLETED, RTLSDR_ASYNC_STAT_ZERO_LENGTH,
		RTLSDR_ASYNC_STAT_BYTES, RTLSDR_ASYNC_STAT_ERROR,
		RTLSDR_ASYNC_STAT_TIMED_OUT, RTLSDR_ASYNC_STAT_STALL,
		RTLSDR_ASYNC_STAT_OVERFLOW,
	};
	enum { N = sizeof(order) / sizeof(order[0]) };
	rtlsdr_dev_t *dev = dev_of(handle);
	int64_t all[RTLSDR_ASYNC_STAT_COUNT];
	jlong out[N];
	jlongArray result;
	int i;

	memset(all, 0, sizeof(all));
	if (dev)
		rtlsdr_get_async_stats(dev, all, RTLSDR_ASYNC_STAT_COUNT);
	for (i = 0; i < N; i++)
		out[i] = (jlong)all[order[i]];

	result = (*env)->NewLongArray(env, N);
	if (result)
		(*env)->SetLongArrayRegion(env, result, 0, N, out);
	return result;
}
