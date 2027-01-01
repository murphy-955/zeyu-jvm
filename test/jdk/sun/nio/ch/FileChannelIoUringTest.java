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
 * @summary Tests FileChannel read and write through io_uring on virtual threads
 * @requires os.family == "linux"
 * @modules java.base/sun.nio.ch
 * @library /test/lib
 * @build jtreg.SkippedException
 * @compile --add-reads java.base=ALL-UNNAMED --patch-module java.base=${test.src} FileChannelIoUringTest.java
 * @run main/othervm/timeout=60 --add-reads java.base=ALL-UNNAMED --patch-module java.base=${test.class.path} sun.nio.ch.FileChannelIoUringTest
 * @run main/othervm/timeout=60 -Djdk.nio.file.ioUring=false --add-reads java.base=ALL-UNNAMED --patch-module java.base=${test.class.path} sun.nio.ch.FileChannelIoUringTest disabled
 */

package sun.nio.ch;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import jtreg.SkippedException;

public class FileChannelIoUringTest {
    private static final int INITIAL_SIZE = 8192;
    private static final long LARGE_FILE_OFFSET = (long)Integer.MAX_VALUE + 37;

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("disabled")) {
            assertTrue(!IoUring.isSupported(), "io_uring disabled by property");
            testDisabledFallback();
            return;
        }
        if (!IoUring.isSupported()) {
            throw new SkippedException("io_uring is unavailable");
        }

        Path path = Files.createTempFile("file-channel-io-uring", ".dat");
        byte[] initial = data(INITIAL_SIZE, 0);
        Files.write(path, initial);
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ,
                                                    StandardOpenOption.WRITE)) {
            testPositionalReads(channel, initial);
            testSequentialRead(channel, initial);
            testShortRead(channel, initial);
            testConcurrentReads(channel, initial);
            testPlatformThreadRead(channel, initial);
            testPositionalWrite(channel, path);
            testSequentialWrite(channel, path);
            testLargeReadWrite(channel);
            testLargeFileOffset(channel);
        } finally {
            Files.deleteIfExists(path);
        }
    }

    private static void testPositionalReads(FileChannel channel, byte[] expected)
        throws Exception
    {
        channel.position(11);
        ByteBuffer direct = ByteBuffer.allocateDirect(256);
        int n = virtual(() -> channel.read(direct, 123));
        assertEquals(n, 256, "positional direct read");
        assertEquals(channel.position(), 11, "positional read channel position");
        direct.flip();
        byte[] actual = new byte[n];
        direct.get(actual);
        assertBytes(actual, expected, 123, "positional direct read data");

        ByteBuffer heap = ByteBuffer.allocate(333);
        n = virtual(() -> channel.read(heap, 321));
        assertEquals(n, heap.capacity(), "positional heap read");
        assertEquals(channel.position(), 11, "heap positional read channel position");
        assertBytes(heap.array(), expected, 321, "positional heap read data");
    }

    private static void testSequentialRead(FileChannel channel, byte[] expected)
        throws Exception
    {
        channel.position(1000);
        ByteBuffer buffer = ByteBuffer.allocate(512);
        int n = virtual(() -> channel.read(buffer));
        assertEquals(n, 512, "sequential read");
        assertEquals(channel.position(), 1512, "sequential read position");
        assertBytes(buffer.array(), expected, 1000, "sequential read data");
    }

    private static void testShortRead(FileChannel channel, byte[] expected)
        throws Exception
    {
        channel.position(INITIAL_SIZE - 17);
        ByteBuffer buffer = ByteBuffer.allocateDirect(128);
        int n = virtual(() -> channel.read(buffer));
        assertEquals(n, 17, "short read at EOF");
        assertEquals(channel.position(), INITIAL_SIZE, "short read position");
        buffer.flip();
        byte[] actual = new byte[n];
        buffer.get(actual);
        assertBytes(actual, expected, INITIAL_SIZE - 17, "short read data");
        buffer.clear();
        assertEquals(virtual(() -> channel.read(buffer)), -1, "read at EOF");
    }

    private static void testPositionalWrite(FileChannel channel, Path path)
        throws Exception
    {
        byte[] expected = data(513, 7);
        ByteBuffer buffer = ByteBuffer.allocateDirect(expected.length);
        buffer.put(expected).flip();
        channel.position(77);
        int n = virtual(() -> channel.write(buffer, 2048));
        assertEquals(n, expected.length, "positional direct write");
        assertEquals(channel.position(), 77, "positional write channel position");
        assertFileBytes(path, expected, 2048, "positional write data");
    }

    private static void testSequentialWrite(FileChannel channel, Path path)
        throws Exception
    {
        byte[] expected = data(600, 19);
        channel.position(333);
        int n = virtual(() -> channel.write(ByteBuffer.wrap(expected)));
        assertEquals(n, expected.length, "sequential heap write");
        assertEquals(channel.position(), 933, "sequential write position");
        assertFileBytes(path, expected, 333, "sequential write data");
    }

    private static void testLargeReadWrite(FileChannel channel) throws Exception {
        byte[] expected = data(1_000_000, 29);
        int n = virtual(() -> channel.write(ByteBuffer.wrap(expected), 10_000));
        assertEquals(n, expected.length, "large positional write");

        ByteBuffer buffer = ByteBuffer.allocateDirect(expected.length);
        n = virtual(() -> channel.read(buffer, 10_000));
        assertEquals(n, expected.length, "large positional read");
        buffer.flip();
        byte[] actual = new byte[n];
        buffer.get(actual);
        assertTrue(Arrays.equals(actual, expected), "large read data");
    }

    private static void testLargeFileOffset(FileChannel channel) throws Exception {
        byte[] expected = data(4096, 37);
        channel.position(19);
        int n = virtual(() -> channel.write(ByteBuffer.wrap(expected),
                                            LARGE_FILE_OFFSET));
        assertEquals(n, expected.length, "large-file positional write");
        assertEquals(channel.position(), 19, "large-file write channel position");
        assertEquals(channel.size(), LARGE_FILE_OFFSET + expected.length,
                     "large-file size");

        ByteBuffer buffer = ByteBuffer.allocateDirect(expected.length);
        n = virtual(() -> channel.read(buffer, LARGE_FILE_OFFSET));
        assertEquals(n, expected.length, "large-file positional read");
        assertEquals(channel.position(), 19, "large-file read channel position");
        buffer.flip();
        byte[] actual = new byte[n];
        buffer.get(actual);
        assertTrue(Arrays.equals(actual, expected), "large-file read data");
    }

    private static void testConcurrentReads(FileChannel channel, byte[] expected)
        throws Exception
    {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<Boolean>> tasks = new ArrayList<>();
            for (int i = 0; i < 64; i++) {
                int position = i * 128;
                tasks.add(() -> {
                    ByteBuffer buffer = ByteBuffer.allocate(128);
                    int n = channel.read(buffer, position);
                    return n == 128 && Arrays.equals(buffer.array(),
                        Arrays.copyOfRange(expected, position, position + n));
                });
            }
            for (var result : executor.invokeAll(tasks)) {
                assertTrue(result.get(), "concurrent positional read");
            }
        }
    }

    private static void testPlatformThreadRead(FileChannel channel, byte[] expected)
        throws Exception
    {
        channel.position(9);
        ByteBuffer buffer = ByteBuffer.allocate(64);
        int n = channel.read(buffer, 700);
        assertEquals(n, 64, "platform thread positional read");
        assertEquals(channel.position(), 9, "platform thread channel position");
        assertBytes(buffer.array(), expected, 700, "platform thread read data");
    }

    private static void testDisabledFallback() throws Exception {
        Path path = Files.createTempFile("file-channel-io-uring-disabled", ".dat");
        byte[] expected = data(128, 43);
        Files.write(path, expected);
        try (FileChannel channel = FileChannel.open(path)) {
            ByteBuffer buffer = ByteBuffer.allocate(expected.length);
            int n = virtual(() -> channel.read(buffer));
            assertEquals(n, expected.length, "fallback read");
            assertBytes(buffer.array(), expected, 0, "fallback read data");
        } finally {
            Files.deleteIfExists(path);
        }
    }

    private static <T> T virtual(Callable<T> task) throws Exception {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            return executor.submit(task).get();
        }
    }

    private static byte[] data(int size, int seed) {
        byte[] data = new byte[size];
        for (int i = 0; i < size; i++) {
            data[i] = (byte)(i * 31 + seed);
        }
        return data;
    }

    private static void assertBytes(byte[] actual, byte[] expected, int offset,
                                    String message) {
        assertTrue(Arrays.equals(actual,
            Arrays.copyOfRange(expected, offset, offset + actual.length)), message);
    }

    private static void assertFileBytes(Path path, byte[] expected, int offset,
                                        String message) throws Exception {
        byte[] actual = Arrays.copyOfRange(Files.readAllBytes(path), offset,
                                           offset + expected.length);
        assertTrue(Arrays.equals(actual, expected), message);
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
