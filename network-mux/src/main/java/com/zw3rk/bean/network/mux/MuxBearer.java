/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.network.mux;

/**
 * A bidirectional byte transport under the mux — a TCP socket in production, an
 * in-memory pipe in tests. Reads/writes are blocking (the mux runs them on
 * virtual threads, so blocking is cheap). Failures surface as {@link
 * MuxException}.
 */
public interface MuxBearer extends AutoCloseable {

  /** Block until exactly {@code len} bytes are read into {@code dst}, or fail at EOF. */
  void readFully(byte[] dst, int off, int len);

  /**
   * Block until at least one byte is available, then read up to {@code len} bytes into {@code dst}
   * and return how many were read (at least 1). The mux uses it to wait for the first byte of an
   * SDU header with no deadline, then starts the SDU deadline (N-SDU). The default reads all {@code
   * len} bytes, so a bearer that does not override it only times the payload.
   */
  default int readSome(byte[] dst, int off, int len) {
    readFully(dst, off, len);
    return len;
  }

  /** Block until {@code len} bytes from {@code src} are written and flushed. */
  void writeFully(byte[] src, int off, int len);

  @Override
  void close();
}
