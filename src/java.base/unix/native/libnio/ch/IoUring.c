/*
 * Copyright (c) 2026, 2027, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */

#if defined(__linux__)

#include <errno.h>
#include <fcntl.h>
#include <linux/io_uring.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <unistd.h>

#include "jni.h"
#include "jni_util.h"
#include "jlong.h"

#include "sun_nio_ch_IoUring.h"

#ifndef IORING_SETUP_SQE128
#define IORING_SETUP_SQE128             (1U << 10)
#endif
#ifndef IORING_SETUP_CQE32
#define IORING_SETUP_CQE32              (1U << 11)
#endif
#ifndef IORING_SETUP_NO_MMAP
#define IORING_SETUP_NO_MMAP            (1U << 14)
#endif
#ifndef IORING_SETUP_REGISTERED_FD_ONLY
#define IORING_SETUP_REGISTERED_FD_ONLY (1U << 15)
#endif
#ifndef IORING_SETUP_NO_SQARRAY
#define IORING_SETUP_NO_SQARRAY         (1U << 16)
#endif

struct io_uring {
    int fd;
    size_t sqe_size;
    size_t cqe_size;
    size_t sq_ring_size;
    size_t cq_ring_size;
    size_t sqes_size;
    void *sq_ring;
    void *cq_ring;
    struct io_uring_sqe *sqes;
    struct io_uring_cqe *cqes;
    __u32 *sq_head;
    __u32 *sq_tail;
    __u32 *sq_ring_mask;
    __u32 *sq_ring_entries;
    __u32 *sq_flags;
    __u32 *sq_array;
    __u32 *cq_head;
    __u32 *cq_tail;
    __u32 *cq_ring_mask;
};

static void throw_errno(JNIEnv *env, const char *message, int error)
{
    errno = error;
    JNU_ThrowIOExceptionWithLastError(env, message);
}

static struct io_uring *ring_from_handle(JNIEnv *env, jlong handle)
{
    if (handle == 0) {
        JNU_ThrowIllegalArgumentException(env, "Invalid io_uring handle");
        return NULL;
    }
    return jlong_to_ptr(handle);
}

static void release_mappings(struct io_uring *ring)
{
    if (ring->sqes != NULL) {
        munmap(ring->sqes, ring->sqes_size);
    }
    if (ring->sq_ring != NULL) {
        munmap(ring->sq_ring, ring->sq_ring_size);
    }
    if (ring->cq_ring != NULL && ring->cq_ring != ring->sq_ring) {
        munmap(ring->cq_ring, ring->cq_ring_size);
    }
}

static void destroy_ring(struct io_uring *ring)
{
    release_mappings(ring);
    close(ring->fd);
    free(ring);
}

JNIEXPORT jlong JNICALL
Java_sun_nio_ch_IoUring_setup(JNIEnv *env, jclass clazz, jint entries, jint flags)
{
    const __u32 unsupported_flags = IORING_SETUP_NO_MMAP |
        IORING_SETUP_REGISTERED_FD_ONLY | IORING_SETUP_NO_SQARRAY;
    struct io_uring_params params;
    struct io_uring *ring;
    int error;

    if (entries <= 0) {
        JNU_ThrowIllegalArgumentException(env, "entries must be positive");
        return 0;
    }
    if (((__u32)flags & unsupported_flags) != 0) {
        JNU_ThrowIllegalArgumentException(env, "Unsupported io_uring setup flags");
        return 0;
    }

    ring = calloc(1, sizeof(*ring));
    if (ring == NULL) {
        JNU_ThrowOutOfMemoryError(env, "io_uring context");
        return 0;
    }
    ring->fd = -1;

    memset(&params, 0, sizeof(params));
    params.flags = (__u32)flags;
    ring->fd = (int)syscall(__NR_io_uring_setup, entries, &params);
    if (ring->fd < 0) {
        error = errno;
        free(ring);
        throw_errno(env, "io_uring_setup failed", error);
        return 0;
    }

    if (fcntl(ring->fd, F_SETFD, FD_CLOEXEC) < 0) {
        error = errno;
        destroy_ring(ring);
        throw_errno(env, "Setting io_uring FD_CLOEXEC failed", error);
        return 0;
    }

    ring->sqe_size = sizeof(struct io_uring_sqe);
    if ((params.flags & IORING_SETUP_SQE128) != 0) {
        ring->sqe_size *= 2;
    }
    ring->cqe_size = sizeof(struct io_uring_cqe);
    if ((params.flags & IORING_SETUP_CQE32) != 0) {
        ring->cqe_size *= 2;
    }

    ring->sq_ring_size = (size_t)params.sq_off.array +
        (size_t)params.sq_entries * sizeof(__u32);
    ring->cq_ring_size = (size_t)params.cq_off.cqes +
        (size_t)params.cq_entries * ring->cqe_size;
    ring->sqes_size = (size_t)params.sq_entries * ring->sqe_size;

    if ((params.features & IORING_FEAT_SINGLE_MMAP) != 0) {
        size_t size = ring->sq_ring_size;
        if (ring->cq_ring_size > size) {
            size = ring->cq_ring_size;
        }
        ring->sq_ring_size = size;
        ring->cq_ring_size = size;
        ring->sq_ring = mmap(NULL, size, PROT_READ | PROT_WRITE,
                             MAP_SHARED, ring->fd, IORING_OFF_SQ_RING);
        if (ring->sq_ring != MAP_FAILED) {
            ring->cq_ring = ring->sq_ring;
        }
    } else {
        ring->sq_ring = mmap(NULL, ring->sq_ring_size, PROT_READ | PROT_WRITE,
                             MAP_SHARED, ring->fd, IORING_OFF_SQ_RING);
        if (ring->sq_ring != MAP_FAILED) {
            ring->cq_ring = mmap(NULL, ring->cq_ring_size,
                                 PROT_READ | PROT_WRITE, MAP_SHARED, ring->fd,
                                 IORING_OFF_CQ_RING);
        }
    }
    if (ring->sq_ring == MAP_FAILED || ring->cq_ring == MAP_FAILED) {
        error = errno;
        if (ring->sq_ring == MAP_FAILED) {
            ring->sq_ring = NULL;
        }
        if (ring->cq_ring == MAP_FAILED) {
            ring->cq_ring = NULL;
        }
        destroy_ring(ring);
        throw_errno(env, "Mapping io_uring queues failed", error);
        return 0;
    }

    ring->sqes = mmap(NULL, ring->sqes_size, PROT_READ | PROT_WRITE,
                      MAP_SHARED, ring->fd, IORING_OFF_SQES);
    if (ring->sqes == MAP_FAILED) {
        error = errno;
        ring->sqes = NULL;
        destroy_ring(ring);
        throw_errno(env, "Mapping io_uring SQEs failed", error);
        return 0;
    }

    ring->sq_head = (__u32 *)((char *)ring->sq_ring + params.sq_off.head);
    ring->sq_tail = (__u32 *)((char *)ring->sq_ring + params.sq_off.tail);
    ring->sq_ring_mask = (__u32 *)((char *)ring->sq_ring + params.sq_off.ring_mask);
    ring->sq_ring_entries = (__u32 *)((char *)ring->sq_ring + params.sq_off.ring_entries);
    ring->sq_flags = (__u32 *)((char *)ring->sq_ring + params.sq_off.flags);
    ring->sq_array = (__u32 *)((char *)ring->sq_ring + params.sq_off.array);
    ring->cq_head = (__u32 *)((char *)ring->cq_ring + params.cq_off.head);
    ring->cq_tail = (__u32 *)((char *)ring->cq_ring + params.cq_off.tail);
    ring->cq_ring_mask = (__u32 *)((char *)ring->cq_ring + params.cq_off.ring_mask);
    ring->cqes = (struct io_uring_cqe *)((char *)ring->cq_ring + params.cq_off.cqes);

    return ptr_to_jlong(ring);
}

JNIEXPORT jint JNICALL
Java_sun_nio_ch_IoUring_submit(JNIEnv *env, jclass clazz, jlong handle,
                               jint fd, jint opcode, jint sqeFlags,
                               jlong bufferAddress, jint length, jlong offset,
                               jlong userData)
{
    struct io_uring *ring = ring_from_handle(env, handle);
    struct io_uring_sqe *sqe;
    __u32 head;
    __u32 tail;
    __u32 index;
    __u32 pending;
    unsigned int enter_flags = 0;
    int result;

    if (ring == NULL) {
        return 0;
    }
    if (length < 0) {
        JNU_ThrowIllegalArgumentException(env, "length must be non-negative");
        return 0;
    }
    if (opcode < 0 || opcode > UINT8_MAX || sqeFlags < 0 || sqeFlags > UINT8_MAX) {
        JNU_ThrowIllegalArgumentException(env, "Invalid SQE opcode or flags");
        return 0;
    }

    head = __atomic_load_n(ring->sq_head, __ATOMIC_ACQUIRE);
    tail = *ring->sq_tail;
    if (tail - head >= *ring->sq_ring_entries) {
        return -EBUSY;
    }

    index = tail & *ring->sq_ring_mask;
    sqe = (struct io_uring_sqe *)((char *)ring->sqes + index * ring->sqe_size);
    memset(sqe, 0, ring->sqe_size);
    sqe->opcode = (__u8)opcode;
    sqe->flags = (__u8)sqeFlags;
    sqe->fd = fd;
    sqe->off = (__u64)offset;
    sqe->addr = (__u64)bufferAddress;
    sqe->len = (__u32)length;
    sqe->user_data = (__u64)userData;
    ring->sq_array[index] = index;
    __atomic_store_n(ring->sq_tail, tail + 1, __ATOMIC_RELEASE);

    if ((__atomic_load_n(ring->sq_flags, __ATOMIC_ACQUIRE) &
         IORING_SQ_NEED_WAKEUP) != 0) {
        enter_flags |= IORING_ENTER_SQ_WAKEUP;
    }
    pending = tail + 1 - head;
    result = (int)syscall(__NR_io_uring_enter, ring->fd, pending, 0,
                          enter_flags, NULL, 0);
    return (result < 0) ? -errno : result;
}

JNIEXPORT jint JNICALL
Java_sun_nio_ch_IoUring_flush(JNIEnv *env, jclass clazz, jlong handle)
{
    struct io_uring *ring = ring_from_handle(env, handle);
    __u32 head;
    __u32 tail;
    __u32 pending;
    unsigned int enter_flags = 0;
    int result;

    if (ring == NULL) {
        return 0;
    }
    head = __atomic_load_n(ring->sq_head, __ATOMIC_ACQUIRE);
    tail = *ring->sq_tail;
    pending = tail - head;
    if ((__atomic_load_n(ring->sq_flags, __ATOMIC_ACQUIRE) &
         IORING_SQ_NEED_WAKEUP) != 0) {
        enter_flags |= IORING_ENTER_SQ_WAKEUP;
    }
    result = (int)syscall(__NR_io_uring_enter, ring->fd, pending, 0,
                          enter_flags, NULL, 0);
    return (result < 0) ? -errno : result;
}

JNIEXPORT jint JNICALL
Java_sun_nio_ch_IoUring_peekCqe(JNIEnv *env, jclass clazz, jlong handle,
                                jlongArray userData, jintArray results)
{
    struct io_uring *ring = ring_from_handle(env, handle);
    jlong *user_data_elements;
    jint *result_elements;
    jsize capacity;
    jsize result_capacity;
    __u32 head;
    __u32 tail;
    __u32 count;
    __u32 i;

    if (ring == NULL) {
        return 0;
    }
    if (userData == NULL || results == NULL) {
        JNU_ThrowNullPointerException(env, "Completion arrays");
        return 0;
    }
    capacity = (*env)->GetArrayLength(env, userData);
    result_capacity = (*env)->GetArrayLength(env, results);
    if (capacity != result_capacity) {
        JNU_ThrowIllegalArgumentException(env, "Completion array sizes not equal");
        return 0;
    }
    if (capacity == 0) {
        return 0;
    }

    user_data_elements = (*env)->GetLongArrayElements(env, userData, NULL);
    if (user_data_elements == NULL) {
        return 0;
    }
    result_elements = (*env)->GetIntArrayElements(env, results, NULL);
    if (result_elements == NULL) {
        (*env)->ReleaseLongArrayElements(env, userData, user_data_elements, JNI_ABORT);
        return 0;
    }

    head = *ring->cq_head;
    tail = __atomic_load_n(ring->cq_tail, __ATOMIC_ACQUIRE);
    count = tail - head;
    if (count > (__u32)capacity) {
        count = (__u32)capacity;
    }
    for (i = 0; i < count; i++) {
        __u32 index = (head + i) & *ring->cq_ring_mask;
        struct io_uring_cqe *cqe = (struct io_uring_cqe *)
            ((char *)ring->cqes + index * ring->cqe_size);
        user_data_elements[i] = (jlong)cqe->user_data;
        result_elements[i] = (jint)cqe->res;
    }
    __atomic_store_n(ring->cq_head, head + count, __ATOMIC_RELEASE);

    (*env)->ReleaseLongArrayElements(env, userData, user_data_elements, 0);
    (*env)->ReleaseIntArrayElements(env, results, result_elements, 0);
    return (jint)count;
}

JNIEXPORT void JNICALL
Java_sun_nio_ch_IoUring_registerEventFd(JNIEnv *env, jclass clazz, jlong handle,
                                        jint eventFd)
{
    struct io_uring *ring = ring_from_handle(env, handle);
    int result;

    if (ring == NULL) {
        return;
    }
    result = (int)syscall(__NR_io_uring_register, ring->fd,
                          IORING_REGISTER_EVENTFD, &eventFd, 1);
    if (result < 0) {
        throw_errno(env, "io_uring_register(EVENTFD) failed", errno);
    }
}

JNIEXPORT void JNICALL
Java_sun_nio_ch_IoUring_close(JNIEnv *env, jclass clazz, jlong handle)
{
    struct io_uring *ring = ring_from_handle(env, handle);
    int result;
    int error;

    if (ring == NULL) {
        return;
    }
    release_mappings(ring);
    result = close(ring->fd);
    error = errno;
    free(ring);
    if (result < 0) {
        throw_errno(env, "Closing io_uring failed", error);
    }
}

#endif
