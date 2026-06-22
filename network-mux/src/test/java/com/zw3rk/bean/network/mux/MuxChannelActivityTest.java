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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The per-channel diagnostic counters that name which mini-protocols were live in a drop log:
 * {@link MuxChannel#send} / {@link MuxChannel#deliver} bump the sent/received counts, and {@link
 * MuxChannel#describe} renders them as {@code <proto>.<dir> r<recv>/s<sent>@<age>ms}.
 */
final class MuxChannelActivityTest {

  @Test
  void describeNamesProtocolDirectionAndCounts() {
    MuxBearer noop =
        new MuxBearer() {
          @Override
          public void readFully(byte[] dst, int off, int len) {
            throw new MuxException("no reads in this test");
          }

          @Override
          public void writeFully(byte[] src, int off, int len) {
            // swallow — we only care that send() bumps its counter
          }

          @Override
          public void close() {}
        };
    Mux mux = new Mux(noop);
    MuxChannel cs = mux.channel(MiniProtocolId.CHAIN_SYNC); // initiator (client) side

    cs.send(new byte[] {1, 2, 3});
    cs.deliver(new byte[] {9}, 0, 1);
    cs.deliver(new byte[] {9}, 0, 1);

    String d = cs.describe(System.nanoTime());
    assertTrue(d.startsWith("cs.i"), d); // chain-sync, initiator
    assertTrue(d.contains("r2/s1"), d); // 2 received, 1 sent
    assertTrue(d.contains("ms"), d); // age suffix
    assertFalse(d.contains("AWAIT"), d); // received >= sent — nothing outstanding
  }

  @Test
  void describeFlagsAwaitWhenWeSentMoreThanWeReceived() {
    Mux mux = new Mux(noopBearer());
    MuxChannel bf = mux.channel(MiniProtocolId.BLOCK_FETCH); // initiator

    bf.send(new byte[] {1}); // asked for a range, heard nothing back
    String awaiting = bf.describe(System.nanoTime());
    assertTrue(awaiting.contains("r0/s1"), awaiting);
    assertTrue(awaiting.endsWith(",AWAIT"), awaiting); // an unanswered request was outstanding

    bf.deliver(new byte[] {9}, 0, 1); // the reply arrives → no longer awaiting
    assertFalse(bf.describe(System.nanoTime()).contains("AWAIT"));
  }

  private static MuxBearer noopBearer() {
    return new MuxBearer() {
      @Override
      public void readFully(byte[] dst, int off, int len) {
        throw new MuxException("no reads in this test");
      }

      @Override
      public void writeFully(byte[] src, int off, int len) {
        // swallow — we only care that send() bumps its counter
      }

      @Override
      public void close() {}
    };
  }
}
