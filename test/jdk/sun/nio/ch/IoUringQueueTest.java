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

/*
 * @test
 * @summary Tests per-carrier io_uring queues, backpressure, and completion mapping
 * @requires os.family == "linux"
 * @modules java.base/sun.nio.ch
 * @library /test/lib
 * @build jtreg.SkippedException jdk.test.lib.util.ForceGC
 * @compile --add-reads java.base=ALL-UNNAMED --patch-module java.base=${test.src} IoUringQueueTest.java
 * @run main/othervm/timeout=60 --add-reads java.base=ALL-UNNAMED --patch-module java.base=${test.class.path} sun.nio.ch.IoUringQueueTest
 */

package sun.nio.ch;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import jdk.test.lib.util.ForceGC;
import jtreg.SkippedException;

public class IoUringQueueTest {
    private static final int RING_SIZE = 2;
    private static final int OPERATION_COUNT = 16;
    private static final int OFFSET_STRIDE = 128;

    public static void main(String[] args) throws Exception {
        IoUringQueue queue;
        try {
            queue = new IoUringQueue(RING_SIZE);
        } catch (IOException ioe) {
            String message = ioe.getMessage();
            if (message != null && (message.contains("Operation not permitted")
                    || message.contains("Function not implemented"))) {
                throw new SkippedException("io_uring is unavailable", ioe);
            }
            throw ioe;
        }

        Path path = Files.createTempFile("io-uring-queue-test", ".dat");
        try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "rw")) {
            try {
                testBackpressureAndCompletionMapping(queue, file, path);
                testPendingOperationLifetime(queue, file);
            } finally {
                queue.close();
            }
        } finally {
            Files.deleteIfExists(path);
        }
        testPerCarrierQueues();
    }

    private static void testBackpressureAndCompletionMapping(IoUringQueue queue,
                                                              RandomAccessFile file,
                                                              Path path)
        throws Exception
    {
        int fd = IOUtil.fdVal(file.getFD());
        byte[][] expected = new byte[OPERATION_COUNT][];
        long[] opIds = new long[OPERATION_COUNT];
        Set<Long> uniqueIds = new HashSet<>();

        for (int i = 0; i < OPERATION_COUNT; i++) {
            expected[i] = data(i + 1, i);
            ByteBuffer buffer = ByteBuffer.allocateDirect(expected[i].length);
            buffer.put(expected[i]).flip();
            opIds[i] = submit(queue, fd, IoUring.OP_WRITE, buffer,
                              expected[i].length, (long)i * OFFSET_STRIDE);
            assertTrue(uniqueIds.add(opIds[i]), "unique operation ID");
        }
        for (int i = OPERATION_COUNT - 1; i >= 0; i--) {
            assertEquals(queue.awaitCompletion(opIds[i]), expected[i].length,
                         "write completion mapped to operation " + opIds[i]);
        }

        byte[] fileData = Files.readAllBytes(path);
        for (int i = 0; i < OPERATION_COUNT; i++) {
            int offset = i * OFFSET_STRIDE;
            assertTrue(Arrays.equals(expected[i],
                Arrays.copyOfRange(fileData, offset, offset + expected[i].length)),
                "write data at offset " + offset);
        }

        ByteBuffer[] readBuffers = new ByteBuffer[OPERATION_COUNT];
        for (int i = 0; i < OPERATION_COUNT; i++) {
            readBuffers[i] = ByteBuffer.allocateDirect(expected[i].length);
            opIds[i] = submit(queue, fd, IoUring.OP_READ, readBuffers[i],
                              expected[i].length, (long)i * OFFSET_STRIDE);
            assertTrue(uniqueIds.add(opIds[i]), "operation IDs not reused");
        }
        for (int i = OPERATION_COUNT - 1; i >= 0; i--) {
            assertEquals(queue.awaitCompletion(opIds[i]), expected[i].length,
                         "read completion mapped to operation " + opIds[i]);
            byte[] actual = new byte[expected[i].length];
            readBuffers[i].get(actual);
            assertTrue(Arrays.equals(actual, expected[i]),
                       "read data for operation " + opIds[i]);
        }
    }

    private static long submit(IoUringQueue queue, int fd, int opcode,
                               ByteBuffer buffer, int length, long offset)
        throws IOException
    {
        long address = ((DirectBuffer)buffer).address();
        long opId = queue.submit(fd, opcode, buffer, address, length, offset);
        if (opId < 0) {
            throw new IOException("io_uring submission failed with errno " + -opId);
        }
        return opId;
    }

    private static void testPendingOperationLifetime(IoUringQueue queue,
                                                      RandomAccessFile file)
        throws Exception
    {
        PendingReferences refs = submitOnNewThread(queue, IOUtil.fdVal(file.getFD()));
        ForceGC.waitFor(() -> refs.thread().get() == null, 500);
        assertTrue(refs.thread().get() != null,
                   "pending operation retains its submitting thread");
        ForceGC.waitFor(() -> refs.buffer().get() == null, 500);
        assertTrue(refs.buffer().get() != null,
                   "pending operation retains its direct buffer");
        assertEquals(queue.awaitCompletion(refs.opId()), 32,
                     "lifetime test write completion");
    }

    private static PendingReferences submitOnNewThread(IoUringQueue queue, int fd)
        throws Exception
    {
        AtomicReference<Long> opId = new AtomicReference<>();
        AtomicReference<WeakReference<ByteBuffer>> bufferRef = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                ByteBuffer buffer = ByteBuffer.allocateDirect(32);
                buffer.put(data(32, 23)).flip();
                opId.set(submit(queue, fd, IoUring.OP_WRITE, buffer, 32, 4096));
                bufferRef.set(new WeakReference<>(buffer));
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        thread.start();
        thread.join();
        if (failure.get() != null) {
            throw new AssertionError("Pending operation lifetime test failed",
                                     failure.get());
        }
        return new PendingReferences(opId.get(), new WeakReference<>(thread),
                                     bufferRef.get());
    }

    record PendingReferences(long opId, WeakReference<Thread> thread,
                             WeakReference<ByteBuffer> buffer) { }

    private static void testPerCarrierQueues() throws Exception {
        IoUringQueue first = queueOnNewThread();
        IoUringQueue second = queueOnNewThread();
        assertTrue(first != second, "different carrier threads use different rings");
    }

    private static IoUringQueue queueOnNewThread() throws Exception {
        AtomicReference<IoUringQueue> queue = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                IoUringQueue value = IoUringQueue.current();
                assertTrue(value == IoUringQueue.current(),
                           "same carrier thread reuses its ring");
                queue.set(value);
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        thread.start();
        thread.join();
        if (failure.get() != null) {
            throw new AssertionError("Per-carrier queue test failed", failure.get());
        }
        return queue.get();
    }

    private static byte[] data(int size, int seed) {
        byte[] data = new byte[size];
        for (int i = 0; i < size; i++) {
            data[i] = (byte)(i * 31 + seed);
        }
        return data;
    }

    private static void assertEquals(long actual, long expected, String message) {
        if (actual != expected) {
            throw new AssertionError(message + ": expected " + expected + ", got " + actual);
        }
    }

    private static void assertTrue(boolean value, String message) {
        if (!value) {
            throw new AssertionError(message);
        }
    }
}
