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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * T134: the four channel loops in {@link RollbackUtxoStoreSupport} span a durable write plus a
 * restore with no transfer-count check — a 0-returning channel would spin them forever. The guarded
 * {@link RollbackUtxoStoreSupport#writeFully} / {@link RollbackUtxoStoreSupport#readFully} refuse
 * zero-or-negative progress loudly while preserving the exact EOF/truncated failures, and legal
 * short (partial-progress) transfers still complete.
 */
final class Regression_t134_channel_loops_refuse_zero_byte_progress {

  /** A scripted channel: each read/write answers the next queued transfer count, then EOF. */
  private static final class ScriptedChannel implements SeekableByteChannel {
    private final List<Integer> script = new ArrayList<>();
    private final ByteBuffer sink = ByteBuffer.allocate(1 << 16);
    private final ByteBuffer source;
    private boolean open = true;

    ScriptedChannel(byte[] sourceBytes, int... transfers) {
      this.source = ByteBuffer.wrap(sourceBytes);
      for (int t : transfers) {
        script.add(t);
      }
    }

    private int next() {
      return script.isEmpty() ? -1 : script.remove(0);
    }

    @Override
    public int read(ByteBuffer dst) {
      int n = next();
      if (n < 0) {
        return -1;
      }
      int take = Math.min(n, Math.min(dst.remaining(), source.remaining()));
      for (int i = 0; i < take; i++) {
        dst.put(source.get());
      }
      return n == 0 ? 0 : take;
    }

    @Override
    public int write(ByteBuffer src) {
      int n = next();
      if (n < 0) {
        return -1;
      }
      int take = Math.min(n, src.remaining());
      for (int i = 0; i < take; i++) {
        sink.put(src.get());
      }
      return n == 0 ? 0 : take;
    }

    byte[] written() {
      byte[] out = new byte[sink.position()];
      sink.flip();
      sink.get(out);
      return out;
    }

    @Override
    public boolean isOpen() {
      return open;
    }

    @Override
    public void close() {
      open = false;
    }

    @Override
    public long position() {
      throw new UnsupportedOperationException();
    }

    @Override
    public SeekableByteChannel position(long newPosition) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long size() {
      throw new UnsupportedOperationException();
    }

    @Override
    public SeekableByteChannel truncate(long size) {
      throw new UnsupportedOperationException();
    }
  }

  @Test
  void writeFullyRefusesAZeroWriteWithBytesOutstanding() {
    ScriptedChannel channel = new ScriptedChannel(new byte[0], 0);
    IOException thrown =
        assertThrows(
            IOException.class,
            () ->
                RollbackUtxoStoreSupport.writeFully(
                    channel, ByteBuffer.wrap(new byte[] {1, 2, 3}), "to X temporary file"));
    assertTrue(thrown.getMessage().contains("short write"), thrown.getMessage());
  }

  @Test
  void writeFullyRefusesAClosedWrite() {
    ScriptedChannel channel = new ScriptedChannel(new byte[0]); // immediate -1
    assertThrows(
        IOException.class,
        () ->
            RollbackUtxoStoreSupport.writeFully(
                channel, ByteBuffer.wrap(new byte[] {1}), "to X temporary file"));
  }

  @Test
  void writeFullyCompletesAcrossLegalShortWrites() throws Exception {
    byte[] payload = "durable".getBytes(StandardCharsets.UTF_8);
    ScriptedChannel channel = new ScriptedChannel(new byte[0], 1, 2, 4);
    RollbackUtxoStoreSupport.writeFully(channel, ByteBuffer.wrap(payload), "to X temporary file");
    assertArrayEquals(payload, channel.written());
  }

  @Test
  void readFullyRefusesAZeroReadWithBytesOutstanding() {
    ScriptedChannel channel = new ScriptedChannel(new byte[] {9}, 0);
    IOException thrown =
        assertThrows(
            IOException.class,
            () ->
                RollbackUtxoStoreSupport.readFully(
                    channel, ByteBuffer.allocate(4), () -> new EOFException("truncated")));
    assertTrue(thrown.getMessage().contains("stalled"), thrown.getMessage());
  }

  @Test
  void readFullyKeepsEachSitesTruncationFailure() {
    // SecureDirectory.readRegular: EOF stays a CorruptStoreException (unchecked, unwrapped).
    ScriptedChannel eof = new ScriptedChannel(new byte[0]);
    assertThrows(
        RollbackUtxoStore.CorruptStoreException.class,
        () ->
            RollbackUtxoStoreSupport.readFully(
                eof,
                ByteBuffer.allocate(4),
                () -> new RollbackUtxoStore.CorruptStoreException("label was truncated")));
    // DurabilityModel.readAllUntracked: EOF stays an EOFException.
    ScriptedChannel eof2 = new ScriptedChannel(new byte[0]);
    assertThrows(
        EOFException.class,
        () ->
            RollbackUtxoStoreSupport.readFully(
                eof2, ByteBuffer.allocate(4), () -> new EOFException("truncated")));
  }

  @Test
  void readFullyCompletesAcrossLegalShortReads() throws Exception {
    byte[] payload = {1, 2, 3, 4, 5};
    ScriptedChannel channel = new ScriptedChannel(payload, 2, 1, 2);
    ByteBuffer dst = ByteBuffer.allocate(5);
    RollbackUtxoStoreSupport.readFully(channel, dst, () -> new EOFException("truncated"));
    assertEquals(0, dst.remaining());
    dst.flip();
    byte[] got = new byte[5];
    dst.get(got);
    assertArrayEquals(payload, got);
  }
}
