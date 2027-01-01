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

import java.io.IOException;

import jdk.internal.util.OperatingSystem;

/**
 * Provides access to the Linux io_uring facility.
 *
 * A ring supports one submitting thread and one completion thread. The ring
 * must be closed after all submitted operations have completed.
 */
final class IoUring {
    private IoUring() { }

    // io_uring_setup flags
    static final int SETUP_IOPOLL  = 1 << 0;
    static final int SETUP_SQPOLL  = 1 << 1;

    // io_uring opcodes
    static final int OP_READ  = 22;
    static final int OP_WRITE = 23;

    static {
        IOUtil.load();
    }

    static boolean isSupported() {
        return SupportedHolder.SUPPORTED;
    }

    private static final class SupportedHolder {
        private static final boolean SUPPORTED = probe();

        private static boolean probe() {
            if (!OperatingSystem.isLinux() ||
                !Boolean.parseBoolean(System.getProperty("jdk.nio.file.ioUring", "true"))) {
                return false;
            }

            long ring = 0;
            try {
                ring = setup(2, 0);
                return true;
            } catch (IOException | UnsatisfiedLinkError e) {
                return false;
            } finally {
                if (ring != 0) {
                    try {
                        close(ring);
                    } catch (IOException ignore) {
                    }
                }
            }
        }
    }

    /**
     * Allocates a ring and maps its submission and completion queues.
     *
     * @return the native ring handle
     */
    static native long setup(int entries, int flags) throws IOException;

    /**
     * Queues one submission queue entry and enters the kernel to submit it.
     * The buffer address may refer to a buffer or an iovec array, depending on
     * the opcode.
     *
     * @return the non-negative io_uring_enter result, or a negative errno value
     */
    static native int submit(long ring, int fd, int opcode, int sqeFlags,
                             long bufferAddress, int length, long offset,
                             long userData);

    /**
     * Submits any SQEs left in the submission queue.
     *
     * @return the non-negative io_uring_enter result, or a negative errno value
     */
    static native int flush(long ring);

    /**
     * Copies up to userData.length completions from the completion queue
     * without entering the kernel. Negative completion results are negative
     * errno values.
     *
     * @return the number of completions copied to the arrays
     */
    static native int peekCqe(long ring, long[] userData, int[] results);

    /**
     * Registers an eventfd that is signalled when completions are posted.
     */
    static native void registerEventFd(long ring, int eventFd) throws IOException;

    /**
     * Unmaps the queues and closes the ring file descriptor.
     */
    static native void close(long ring) throws IOException;
}
