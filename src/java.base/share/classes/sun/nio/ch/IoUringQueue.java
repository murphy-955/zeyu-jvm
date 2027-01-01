/*
 * Copyright (c) 2027, Oracle and/or its affiliates. All rights reserved.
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

package sun.nio.ch;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Objects;

import jdk.internal.misc.TerminatingThreadLocal;

/**
 * A per-carrier io_uring submission and completion queue.
 *
 * Each operation has a unique positive ID that is carried in user_data. The
 * queue bounds the number of in-flight operations to the SQ size and polls for
 * completions to provide backpressure when that limit or the SQ is reached.
 */
final class IoUringQueue {
    private static final int DEFAULT_RING_SIZE = 32;
    private static final int EBUSY = 16;
    private static final int EINTR = 4;

    private static final TerminatingThreadLocal<IoUringQueue> QUEUES =
        new TerminatingThreadLocal<>() {
            @Override
            protected IoUringQueue initialValue() {
                try {
                    return new IoUringQueue(DEFAULT_RING_SIZE);
                } catch (IOException ioe) {
                    throw new UncheckedIOException(ioe);
                }
            }

            @Override
            protected void threadTerminated(IoUringQueue queue) {
                if (queue != null) {
                    try {
                        queue.close();
                    } catch (IOException ignore) {
                    }
                }
            }
        };

    private final long handle;
    private final int ringSize;
    private final HashMap<Long, PendingOp> pendingOps = new HashMap<>();
    private final long[] completionUserData;
    private final int[] completionResults;
    private long nextOpId = 1;
    private int inFlight;
    private boolean closed;

    static IoUringQueue current() throws IOException {
        try {
            return QUEUES.get();
        } catch (UncheckedIOException uioe) {
            throw uioe.getCause();
        }
    }

    IoUringQueue(int entries) throws IOException {
        if (entries <= 0) {
            throw new IllegalArgumentException("entries must be positive");
        }
        ringSize = entries;
        completionUserData = new long[entries];
        completionResults = new int[entries];
        handle = IoUring.setup(entries, 0);
    }

    /**
     * Submits an operation without waiting for its completion.
     *
     * @return a positive operation ID, or a negative errno value if submission
     *         failed before the operation was queued
     */
    long submit(int fd, int opcode, ByteBuffer buffer, long address, int len,
                long position) throws IOException
    {
        ensureOpen();
        Objects.requireNonNull(buffer, "buffer");
        while (inFlight >= ringSize) {
            if (reapCompletions() == 0) {
                Thread.onSpinWait();
            }
        }

        long opId = allocateOpId();
        pendingOps.put(opId, new PendingOp(Thread.currentThread(), buffer));
        int submitted;
        try {
            submitted = submitToRing(fd, opcode, address, len, position, opId);
        } catch (IOException | RuntimeException | Error e) {
            pendingOps.remove(opId);
            throw e;
        }
        if (submitted <= 0) {
            pendingOps.remove(opId);
            if (submitted < 0) {
                return submitted;
            }
            throw new IOException("io_uring did not submit the operation");
        }
        inFlight++;
        assert inFlight <= ringSize;
        return opId;
    }

    /**
     * Waits for an operation and consumes its result. Completions belonging to
     * other operations remain in the map until their results are consumed.
     */
    int awaitCompletion(long opId) throws IOException {
        ensureOpen();
        PendingOp op = pendingOps.get(opId);
        if (op == null) {
            throw new IOException("Unknown io_uring operation ID " + opId);
        }
        while (!op.completed) {
            if (reapCompletions() == 0) {
                Thread.onSpinWait();
            }
        }
        pendingOps.remove(opId);
        return op.result;
    }

    void close() throws IOException {
        if (closed) {
            return;
        }
        while (inFlight > 0) {
            if (reapCompletions() == 0) {
                Thread.onSpinWait();
            }
        }
        closed = true;
        pendingOps.clear();
        IoUring.close(handle);
    }

    private int submitToRing(int fd, int opcode, long address, int len,
                              long position, long opId) throws IOException
    {
        for (;;) {
            int submitted = IoUring.submit(handle, fd, opcode, 0, address, len,
                                           position, opId);
            if (submitted != -EBUSY) {
                return submitted;
            }

            reapCompletions();
            int flushed;
            do {
                flushed = IoUring.flush(handle);
            } while (flushed == -EINTR);
            if (flushed < 0) {
                return flushed;
            }
            Thread.onSpinWait();
        }
    }

    private int reapCompletions() throws IOException {
        int count = IoUring.peekCqe(handle, completionUserData,
                                    completionResults);
        for (int i = 0; i < count; i++) {
            long opId = completionUserData[i];
            PendingOp op = pendingOps.get(opId);
            if (op == null || op.completed) {
                throw new IOException("Unexpected io_uring completion for operation "
                                      + opId);
            }
            op.result = completionResults[i];
            op.completed = true;
            inFlight--;
        }
        assert inFlight >= 0;
        return count;
    }

    private long allocateOpId() {
        long opId;
        do {
            opId = nextOpId;
            nextOpId = nextOpId == Long.MAX_VALUE ? 1 : nextOpId + 1;
        } while (pendingOps.containsKey(opId));
        return opId;
    }

    private void ensureOpen() throws IOException {
        if (closed) {
            throw new IOException("io_uring queue is closed");
        }
    }

    private static final class PendingOp {
        // Keep both objects strongly reachable until the CQE has been consumed.
        private final Thread thread;
        private final ByteBuffer buffer;
        private int result;
        private boolean completed;

        PendingOp(Thread thread, ByteBuffer buffer) {
            this.thread = thread;
            this.buffer = buffer;
        }
    }
}
