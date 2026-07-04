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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * A {@link MuxBearer} over a plain {@link InputStream}/{@link OutputStream} pair. Serves both a
 * real TCP socket ({@code socket.getInputStream()/getOutputStream()}) and in-memory piped streams
 * in tests. Blocking reads are intended to run on virtual threads.
 */
public final class StreamBearer implements MuxBearer {

  private static final int MAX_ZERO_READS = 16;

  private final InputStream in;
  private final OutputStream out;

  public StreamBearer(InputStream in, OutputStream out) {
    this.in = in;
    this.out = out;
  }

  @Override
  public void readFully(byte[] dst, int off, int len) {
    int read = 0;
    int zeroReads = 0;
    try {
      while (read < len) {
        int n = in.read(dst, off + read, len - read);
        if (n < 0) {
          // Clean peer close (FIN): EOF mid-read. `read`/`len` show whether it landed on a frame
          // boundary (read==0, an idle close) or mid-frame (a truncated SDU — abnormal).
          throw new MuxException(
              "bearer reached end of stream (peer closed) after " + read + "/" + len + " bytes");
        }
        if (n == 0) {
          zeroReads++;
          if (zeroReads > MAX_ZERO_READS) {
            throw new MuxException(
                "bearer read made no progress after " + zeroReads + " zero-byte reads");
          }
          Thread.onSpinWait();
          continue;
        }
        zeroReads = 0;
        read += n;
      }
    } catch (IOException e) {
      // Surface the concrete cause inline (not just in the stack): "Connection reset by peer",
      // "Broken pipe", "Socket closed", a read timeout, etc. — the signal that distinguishes a
      // peer-initiated reset / rate-limit drop from a local close, plus how far into the frame we
      // got. The original exception is kept as the cause for a full trace.
      throw new MuxException(
          "bearer read failed after "
              + read
              + "/"
              + len
              + " bytes: "
              + e.getClass().getSimpleName()
              + (e.getMessage() != null ? ": " + e.getMessage() : ""),
          e);
    }
  }

  @Override
  public void writeFully(byte[] src, int off, int len) {
    try {
      out.write(src, off, len);
      out.flush();
    } catch (IOException e) {
      throw new MuxException("bearer write failed", e);
    }
  }

  @Override
  public void close() {
    try {
      in.close();
    } catch (IOException ignored) {
      // best-effort
    }
    try {
      out.close();
    } catch (IOException ignored) {
      // best-effort
    }
  }
}
