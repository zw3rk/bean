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

  /**
   * AR4-04: absolute wall-clock ceiling on a single {@link #readFully} call. SO_TIMEOUT is a
   * PER-READ window and resets on any byte, so a peer dribbling one byte per window stretches a
   * single SDU indefinitely — never completing it, holding a global + per-IP slot at ~zero
   * bandwidth (the post-handshake dribble DoS; the RelayServer:750 comment documents the trap).
   * One SDU payload is ≤ 65 535 bytes, so no honest peer — even on a dial-up-slow link — needs
   * anywhere near a minute to deliver one; this ceiling closes the never-completed-SDU hold while
   * being unreachable by any conforming peer. Always on (inbound and outbound alike): an outbound
   * dial to a legitimately slow relay still completes each SDU in well under the budget.
   *
   * <p>N-SDU: this check runs only between reads, so it cannot interrupt a read that is blocked.
   * The binding bound is the mux's one SDU deadline ({@link Mux#DEFAULT_SDU_READ_TIMEOUT_MILLIS}),
   * which closes the bearer to interrupt it; this ceiling stays as a backstop for other callers.
   */
  static final long READ_DEADLINE_NANOS = 60_000_000_000L; // 60 s per readFully

  private final InputStream in;
  private final OutputStream out;
  private final long readDeadlineNanos;

  public StreamBearer(InputStream in, OutputStream out) {
    this(in, out, READ_DEADLINE_NANOS);
  }

  /** As above with an explicit per-readFully deadline (nanos; ≤ 0 disables it) — for tests. */
  StreamBearer(InputStream in, OutputStream out, long readDeadlineNanos) {
    this.in = in;
    this.out = out;
    this.readDeadlineNanos = readDeadlineNanos;
  }

  @Override
  public void readFully(byte[] dst, int off, int len) {
    int read = 0;
    int zeroReads = 0;
    long startNanos = System.nanoTime();
    try {
      while (read < len) {
        // AR4-04: bound the TOTAL time this SDU read may take, independent of per-read SO_TIMEOUT
        // resets — a dribbler that keeps a read returning 1 byte/window would otherwise never
        // complete this frame yet never time out.
        if (readDeadlineNanos > 0 && System.nanoTime() - startNanos > readDeadlineNanos) {
          throw new MuxException(
              "bearer read exceeded the "
                  + (readDeadlineNanos / 1_000_000_000L)
                  + "s per-SDU deadline after "
                  + read
                  + "/"
                  + len
                  + " bytes (post-handshake dribble)");
        }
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
      throw readFailed(read, len, e);
    }
  }

  /** One {@code in.read} that makes progress: the wait for an SDU's first bytes (N-SDU). */
  @Override
  public int readSome(byte[] dst, int off, int len) {
    int zeroReads = 0;
    try {
      while (true) {
        int n = in.read(dst, off, len);
        if (n > 0) {
          return n;
        }
        if (n < 0) {
          throw new MuxException(
              "bearer reached end of stream (peer closed) after 0/" + len + " bytes");
        }
        if (++zeroReads > MAX_ZERO_READS) {
          throw new MuxException(
              "bearer read made no progress after " + zeroReads + " zero-byte reads");
        }
        Thread.onSpinWait();
      }
    } catch (IOException e) {
      throw readFailed(0, len, e);
    }
  }

  /**
   * Surface the concrete cause inline (not just in the stack): "Connection reset by peer", "Broken
   * pipe", "Socket closed", a read timeout, etc. — the signal that distinguishes a peer-initiated
   * reset / rate-limit drop from a local close, plus how far into the frame we got. The original
   * exception is kept as the cause for a full trace.
   */
  private static MuxException readFailed(int read, int len, IOException e) {
    return new MuxException(
        "bearer read failed after "
            + read
            + "/"
            + len
            + " bytes: "
            + e.getClass().getSimpleName()
            + (e.getMessage() != null ? ": " + e.getMessage() : ""),
        e);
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
