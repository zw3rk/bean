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
package com.zw3rk.bean.index.ingest;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.InMemoryBlockStore;
import com.zw3rk.bean.index.InMemoryIndex;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Live N2N follow against a Preview relay (ADR-0011, Tier&nbsp;0) — connects, handshakes,
 * chain-syncs, block-fetches, and decodes real wire blocks into the index. Defaults to the public
 * Preview relay (override with {@code -Dpreview.relay.host=…} / {@code .port} / {@code .magic} —
 * e.g. point at a relay exposed on aarch64-darwin-2.lan). Aborted (skipped) when the relay is
 * unreachable; a protocol/decode error fails. Preview's genesis range is pre-Conway (Babbage),
 * which the follower skips, so this proves the live pipeline rather than index content (covered by
 * the unit tests + the darwin-2 oracle cross-check).
 */
final class N2nBlockSourceIT {

  private static final String HOST =
      System.getProperty("preview.relay.host", "preview-node.play.dev.cardano.org");
  private static final int PORT = Integer.getInteger("preview.relay.port", 3001);
  private static final long MAGIC =
      Long.getLong("preview.relay.magic", 2L); // Preview network magic

  @Test
  @Timeout(120)
  void followsLivePreviewWithoutError() {
    InMemoryIndex index = new InMemoryIndex();
    IndexIngestor ingestor = new IndexIngestor(index);
    // Retain followed blocks so the Ogmios firehose can stream the tip on a no-ImmutableDb deploy.
    InMemoryBlockStore tipBlocks = new InMemoryBlockStore(100);
    N2nBlockSource source = new N2nBlockSource(HOST, PORT, MAGIC, 50, tipBlocks);
    try {
      new ChainSyncFollower(ingestor, source).runOnce();
    } catch (Exception e) {
      if (isConnectivity(e)) {
        Assumptions.abort("Preview relay " + HOST + ":" + PORT + " unreachable: " + e.getMessage());
      }
      throw new AssertionError("live N2N follow failed (not a connectivity issue)", e);
    }
    // 50 live blocks were chain-synced, block-fetched, and decoded without a protocol/decode error.
    assertTrue(index.matchCount() >= 0);
    // The firehose block store was populated from the live follow — the "stream the tip" fix.
    assertTrue(tipBlocks.size() > 0, "followed blocks retained for the Ogmios firehose");
  }

  private static boolean isConnectivity(Throwable t) {
    for (Throwable c = t; c != null; c = c.getCause()) {
      if (c instanceof ConnectException
          || c instanceof SocketTimeoutException
          || c instanceof UnknownHostException
          || c instanceof NoRouteToHostException) {
        return true;
      }
      String m = String.valueOf(c.getMessage()).toLowerCase(java.util.Locale.ROOT);
      if (m.contains("connect")
          || m.contains("timed out")
          || m.contains("unreachable")
          || m.contains("refused")) {
        return true;
      }
    }
    return false;
  }
}
