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
 * A {@link MuxBearer} over a plain {@link InputStream}/{@link OutputStream} pair.
 * Serves both a real TCP socket ({@code socket.getInputStream()/getOutputStream()})
 * and in-memory piped streams in tests. Blocking reads are intended to run on
 * virtual threads.
 */
public final class StreamBearer implements MuxBearer {

  private final InputStream in;
  private final OutputStream out;

  public StreamBearer(InputStream in, OutputStream out) {
    this.in = in;
    this.out = out;
  }

  @Override
  public void readFully(byte[] dst, int off, int len) {
    int read = 0;
    try {
      while (read < len) {
        int n = in.read(dst, off + read, len - read);
        if (n < 0) {
          throw new MuxException("bearer reached end of stream after " + read + "/" + len + " bytes");
        }
        read += n;
      }
    } catch (IOException e) {
      throw new MuxException("bearer read failed", e);
    }
  }

  @Override
  public void writeFully(byte[] src, int off, int len) {
    try {
      int remaining = len;
      int position = off;
      while (remaining > 0) {
        out.write(src, position, remaining);
        int written = remaining; // OutputStream.write writes all bytes or throws
        if (written <= 0) {
          throw new MuxException("bearer write returned " + written + " (output stream exhausted)");
        }
        position += written;
        remaining -= written;
      }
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
