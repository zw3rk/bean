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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.relay.WindowedChainReader;
import com.zw3rk.bean.storage.ChainDb;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression for the light relay (#58): {@code WindowedChainReader.close()} must release a peer
 * parked at the tip in {@link WindowedChainReader#awaitNextHeader} <b>promptly</b>.
 *
 * <p><b>The bug.</b> {@code close()} set {@code closed} and {@code notifyAll()}, which woke the
 * inner {@code awaitTipChange} — but {@code awaitNextHeader}'s outer loop did not check {@code
 * closed}: it re-checked {@code nextHeader} (still empty at the tip), re-entered {@code
 * awaitTipChange} (which returned immediately because {@code closed} is set), and busy-spun that
 * way until the caller's full timeout elapsed. A peer with a long ChainSync await would therefore
 * hang for up to its whole timeout after the relay closed.
 *
 * <p><b>The fix.</b> {@code awaitNextHeader} checks {@code isClosed()} after {@code awaitTipChange}
 * and returns empty at once. This test parks an awaiter with a deliberately long (30 s) timeout and
 * asserts it returns within ~2 s of {@code close()} — the buggy version would not complete until
 * the 30 s deadline.
 */
final class Regression_58_relay_close_releases_awaiters {

  private static byte[] hash(int i) {
    byte[] h = new byte[32];
    h[0] = (byte) i;
    return h;
  }

  private static ChainDb.Block block(int i) {
    byte[] prev = i == 0 ? new byte[0] : hash(i - 1);
    return new ChainDb.Block(
        i, 100L * i, hash(i), prev, ("h" + i).getBytes(), ("b" + i).getBytes());
  }

  @Test
  @Timeout(10)
  void closeReleasesAPeerParkedAtTheTipWithoutBusySpinningToItsTimeout() throws Exception {
    WindowedChainReader reader = new WindowedChainReader(10, 10);
    for (int i = 0; i <= 2; i++) {
      reader.addBlock(block(i));
    }
    Point tip = Point.at(200L, hash(2));

    // A long await window — the buggy code would not return until this elapses.
    CompletableFuture<Optional<ServedHeader>> parked =
        CompletableFuture.supplyAsync(() -> reader.awaitNextHeader(tip, Duration.ofSeconds(30)));
    Thread.sleep(100); // let it park at the tip
    reader.close();

    assertTrue(
        parked.get(2, TimeUnit.SECONDS).isEmpty(),
        "close() must release the parked awaiter promptly, not busy-spin to its timeout");
  }
}
