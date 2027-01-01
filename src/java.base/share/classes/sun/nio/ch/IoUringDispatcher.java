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

package sun.nio.ch;

import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * A dispatcher for single-buffer file I/O using one ring per carrier thread.
 * The buffer-aware overloads retain each buffer until its CQE is consumed.
 */
final class IoUringDispatcher extends NativeDispatcher {
    static final IoUringDispatcher INSTANCE = new IoUringDispatcher();

    private static final int EINTR = 4;
    private static final int EAGAIN = 11;

    private IoUringDispatcher() { }

    @Override
    int read(FileDescriptor fd, long address, int len) throws IOException {
        throw new IOException("Operation Unsupported");
    }

    @Override
    int read(FileDescriptor fd, ByteBuffer buffer, long address, int len)
        throws IOException
    {
        return io(fd, IoUring.OP_READ, buffer, address, len, -1);
    }

    @Override
    int pread(FileDescriptor fd, long address, int len, long position)
        throws IOException
    {
        throw new IOException("Operation Unsupported");
    }

    @Override
    int pread(FileDescriptor fd, ByteBuffer buffer, long address, int len,
              long position) throws IOException
    {
        return io(fd, IoUring.OP_READ, buffer, address, len, position);
    }

    @Override
    int write(FileDescriptor fd, long address, int len) throws IOException {
        throw new IOException("Operation Unsupported");
    }

    @Override
    int write(FileDescriptor fd, ByteBuffer buffer, long address, int len)
        throws IOException
    {
        return io(fd, IoUring.OP_WRITE, buffer, address, len, -1);
    }

    @Override
    int pwrite(FileDescriptor fd, long address, int len, long position)
        throws IOException
    {
        throw new IOException("Operation Unsupported");
    }

    @Override
    int pwrite(FileDescriptor fd, ByteBuffer buffer, long address, int len,
               long position) throws IOException
    {
        return io(fd, IoUring.OP_WRITE, buffer, address, len, position);
    }

    private static int io(FileDescriptor fd, int opcode, ByteBuffer buffer,
                          long address, int len, long position) throws IOException
    {
        IoUringQueue queue = IoUringQueue.current();
        boolean reading = opcode == IoUring.OP_READ;
        int total = 0;
        while (total < len) {
            long offset = position == -1 ? -1 : position + total;
            long opId = queue.submit(IOUtil.fdVal(fd), opcode, buffer,
                                     address + total, len - total, offset);
            if (opId < 0) {
                return failure((int)-opId, total, reading);
            }

            int n = queue.awaitCompletion(opId);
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
