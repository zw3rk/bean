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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxBearer;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * AD76: {@code openHeaderOn} closes a refused/broken bearer with {@code closeQuietly}, so a close
 * failure cannot escape the peer walk ({@link FromGenesisSync#firstOpened} has no try/catch).
 */
final class Regression_ad76_header_open_close_is_quiet {

  private static MuxBearer throwingBearer(AtomicInteger closes) {
    return new MuxBearer() {
      @Override
      public void readFully(byte[] dst, int off, int len) {
        throw new IllegalStateException("broken");
      }

      @Override
      public void writeFully(byte[] src, int off, int len) {
        throw new IllegalStateException("broken");
      }

      @Override
      public void close() {
        closes.incrementAndGet();
        throw new IllegalStateException("close on a broken bearer");
      }
    };
  }

  /** (-) closing a broken bearer through the helper openHeaderOn now uses never throws. */
  @Test
  void ad76_closeQuietlyAbsorbsAThrowingBearer() {
    AtomicInteger closes = new AtomicInteger();
    Mux m = new Mux(throwingBearer(closes));
    assertDoesNotThrow(() -> FromGenesisSync.closeQuietly(m));
    assertEquals(1, closes.get(), "the bearer was still closed");
  }

  /** (+) a null mux and a normal mux are fine; the walk moves on past a null result. */
  @Test
  void ad76_nullMuxAndWalkContinue() {
    assertDoesNotThrow(() -> FromGenesisSync.closeQuietly(null));
    String got =
        FromGenesisSync.firstOpened(List.of(1, 2), 5, () -> false, p -> p == 2 ? "two" : null);
    assertEquals("two", got);
  }
}
