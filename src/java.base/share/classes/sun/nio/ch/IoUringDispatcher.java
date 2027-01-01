/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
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

import java.io.FileDescriptor;
import java.io.IOException;
import java.io.UncheckedIOException;

import jdk.internal.misc.TerminatingThreadLocal;

/**
 * A dispatcher for single-buffer file I/O using one ring per carrier thread.
 */
final class IoUringDispatcher extends NativeDispatcher {
    static final IoUringDispatcher INSTANCE = new IoUringDispatcher();

    private static final int RING_SIZE = 2;
    private static final int EINTR = 4;
    private static final int EAGAIN = 11;

    private static final TerminatingThreadLocal<Ring> RINGS =
        new TerminatingThreadLocal<>() {
            @Override
            protected Ring initialValue() {
                try {
                    return new Ring();
                } catch (IOException ioe) {
                    throw new UncheckedIOException(ioe);
                }
            }

            @Override
            protected void threadTerminated(Ring ring) {
                if (ring != null) {
                    try {
                        IoUring.close(ring.handle);
                    } catch (IOException ignore) {
                    }
                }
            }
        };

    private IoUringDispatcher() { }

    @Override
    int read(FileDescriptor fd, long address, int len) throws IOException {
        return io(fd, IoUring.OP_READ, address, len, -1);
    }

    @Override
    int pread(FileDescriptor fd, long address, int len, long position)
        throws IOException
    {
        return io(fd, IoUring.OP_READ, address, len, position);
    }

    @Override
    int write(FileDescriptor fd, long address, int len) throws IOException {
        return io(fd, IoUring.OP_WRITE, address, len, -1);
    }

    @Override
    int pwrite(FileDescriptor fd, long address, int len, long position)
        throws IOException
    {
        return io(fd, IoUring.OP_WRITE, address, len, position);
    }

    private static int io(FileDescriptor fd, int opcode, long address, int len,
                          long position) throws IOException
    {
        try {
            return RINGS.get().io(IOUtil.fdVal(fd), opcode, address, len, position);
        } catch (UncheckedIOException uioe) {
            throw uioe.getCause();
        }
    }

    @Override
    long readv(FileDescriptor fd, long address, int len) throws IOException {
        throw new IOException("Operation Unsupported");
    }

    @Override
    long writev(FileDescriptor fd, long address, int len) throws IOException {
        throw new IOException("Operation Unsupported");
    }

    @Override
    void close(FileDescriptor fd) throws IOException {
        throw new IOException("Operation Unsupported");
    }

    private static final class Ring {
        private static final long USER_DATA = 1L;

        final long handle;
        private final long[] userData = new long[1];
        private final int[] results = new int[1];

        Ring() throws IOException {
            handle = IoUring.setup(RING_SIZE, 0);
        }

        int io(int fd, int opcode, long address, int len, long position)
            throws IOException
        {
            boolean reading = opcode == IoUring.OP_READ;
            int total = 0;
            while (total < len) {
                long offset = position == -1 ? -1 : position + total;
                int submitted = IoUring.submit(handle, fd, opcode, 0,
                                               address + total, len - total,
                                               offset, USER_DATA);
                if (submitted < 0) {
                    return failure(-submitted, total, reading);
                }
                if (submitted == 0) {
                    throw new IOException("io_uring did not submit the operation");
                }

                int n = awaitCompletion();
                if (n > 0) {
                    total += n;
                } else if (n == 0) {
                    if (reading && total == 0) {
                        return IOStatus.EOF;
                    }
                    return total;
                } else {
                    return failure(-n, total, reading);
                }
            }
            return total;
        }

        private int awaitCompletion() throws IOException {
            int count;
            while ((count = IoUring.peekCqe(handle, userData, results)) == 0) {
                Thread.onSpinWait();
            }
            assert count == 1;
            if (userData[0] != USER_DATA) {
                throw new IOException("Unexpected io_uring completion");
            }
            return results[0];
        }

        private static int failure(int error, int total, boolean reading)
            throws IOException
        {
            if (total > 0) {
                return total;
            }
            if (error == EINTR) {
                return IOStatus.INTERRUPTED;
            }
            if (error == EAGAIN) {
                return IOStatus.UNAVAILABLE;
            }
            String operation = reading ? "Read" : "Write";
            throw new IOException(operation + " failed with errno " + error);
        }
    }
}
