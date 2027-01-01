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

/*
 * @test
 * @summary Tests the native io_uring submission and completion queues
 * @requires os.family == "linux"
 * @modules java.base/sun.nio.ch
 * @library /test/lib
 * @build jtreg.SkippedException
 * @compile --add-reads java.base=ALL-UNNAMED --patch-module java.base=${test.src} IoUringTest.java
 * @run main/othervm/timeout=60 --add-reads java.base=ALL-UNNAMED --patch-module java.base=${test.class.path} sun.nio.ch.IoUringTest
 */

package sun.nio.ch;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import jtreg.SkippedException;

public class IoUringTest {
    private static final long WRITE_ID = 0x123456789abcdef0L;
    private static final long READ_ID = 0x0fedcba987654321L;
    private static final long TIMEOUT_NANOS = 10_000_000_000L;
    private static final long LARGE_FILE_OFFSET = (long)Integer.MAX_VALUE + 37;

    record Completion(long userData, int result) { }

    public static void main(String[] args) throws Exception {
        assertTrue(!Thread.currentThread().isVirtual(),
                   "CQ polling uses a platform thread");
        long ring;
        try {
            ring = IoUring.setup(8, 0);
        } catch (IOException ioe) {
            String message = ioe.getMessage();
            if (message != null && (message.contains("Operation not permitted")
                    || message.contains("Function not implemented"))) {
                throw new SkippedException("io_uring is unavailable", ioe);
            }
            throw ioe;
        }

        Path path = Files.createTempFile("io-uring-test", ".dat");
        try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "rw")) {
            EventFD eventFd = new EventFD();
            try {
                testReadWrite(ring, file, eventFd);
                testLargeFile(ring, file, eventFd);
            } finally {
                IoUring.close(ring);
                eventFd.close();
            }
        } finally {
            Files.deleteIfExists(path);
        }
    }

    private static void testReadWrite(long ring, RandomAccessFile file,
                                      EventFD eventFd) throws Exception {
        byte[] expected = "io_uring submission and completion".getBytes();
        ByteBuffer writeBuffer = ByteBuffer.allocateDirect(expected.length);
        writeBuffer.put(expected).flip();
        ByteBuffer readBuffer = ByteBuffer.allocateDirect(expected.length + 64);
        int fd = IOUtil.fdVal(file.getFD());

        file.seek(37);
        IoUring.registerEventFd(ring, eventFd.efd());
        submit(ring, fd, IoUring.OP_WRITE, writeBuffer, expected.length,
               0, WRITE_ID);
        Completion write = awaitCompletion(ring);
        assertEquals(write.userData(), WRITE_ID, "write user_data");
        assertEquals(write.result(), expected.length, "write result");
        eventFd.reset();
        assertEquals(file.getFilePointer(), 37L, "positional write offset");

        submit(ring, fd, IoUring.OP_READ, readBuffer, readBuffer.capacity(),
               0, READ_ID);
        Completion read = awaitCompletion(ring);
        assertEquals(read.userData(), READ_ID, "read user_data");
        assertEquals(read.result(), expected.length, "short read result");
        eventFd.reset();
        assertEquals(file.getFilePointer(), 37L, "positional read offset");

        readBuffer.limit(expected.length);
        byte[] actual = new byte[expected.length];
        readBuffer.get(actual);
        assertTrue(Arrays.equals(actual, expected), "read data");
    }

    private static void testLargeFile(long ring, RandomAccessFile file,
                                      EventFD eventFd) throws Exception {
        byte[] expected = new byte[4096];
        for (int i = 0; i < expected.length; i++) {
            expected[i] = (byte)(i * 31 + 11);
        }
        ByteBuffer writeBuffer = ByteBuffer.allocateDirect(expected.length);
        writeBuffer.put(expected).flip();
        int fd = IOUtil.fdVal(file.getFD());
        long initialPosition = file.getFilePointer();

        submit(ring, fd, IoUring.OP_WRITE, writeBuffer, expected.length,
               LARGE_FILE_OFFSET, WRITE_ID);
        Completion write = awaitCompletion(ring);
        assertEquals(write.userData(), WRITE_ID, "large-file write user_data");
        assertEquals(write.result(), expected.length, "large-file write result");
        eventFd.reset();
        assertEquals(file.getFilePointer(), initialPosition,
                     "large-file positional write offset");
        assertEquals(file.length(), LARGE_FILE_OFFSET + expected.length,
                     "large-file size");

        ByteBuffer readBuffer = ByteBuffer.allocateDirect(expected.length);
        submit(ring, fd, IoUring.OP_READ, readBuffer, expected.length,
               LARGE_FILE_OFFSET, READ_ID);
        Completion read = awaitCompletion(ring);
        assertEquals(read.userData(), READ_ID, "large-file read user_data");
        assertEquals(read.result(), expected.length, "large-file read result");
        eventFd.reset();
        assertEquals(file.getFilePointer(), initialPosition,
                     "large-file positional read offset");

        byte[] actual = new byte[expected.length];
        readBuffer.get(actual);
        assertTrue(Arrays.equals(actual, expected), "large-file read data");
    }

    private static void submit(long ring, int fd, int opcode, ByteBuffer buffer,
                               int length, long offset, long userData) {
        long address = ((DirectBuffer)buffer).address();
        int result = IoUring.submit(ring, fd, opcode, 0, address, length,
                                    offset, userData);
        if (result < 0) {
            throw new RuntimeException("io_uring_enter failed with errno " + -result);
        }
    }

    private static Completion awaitCompletion(long ring) throws Exception {
        long[] userData = new long[2];
        int[] results = new int[2];
        long deadline = System.nanoTime() + TIMEOUT_NANOS;
        while (System.nanoTime() < deadline) {
            int count = IoUring.peekCqe(ring, userData, results);
            if (count != 0) {
                assertEquals(count, 1, "completion count");
                return new Completion(userData[0], results[0]);
            }
            Thread.sleep(1);
        }
        throw new RuntimeException("Timed out waiting for io_uring completion");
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
