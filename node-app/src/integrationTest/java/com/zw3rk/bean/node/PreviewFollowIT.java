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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.storage.VolatileDb;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * The M1 deliverable, end to end: against a live Preview relay, handshake +
 * keep-alive + chain-sync + block-fetch + persistence, all over one connection.
 * Skipped when the relay is unreachable.
 *
 * <p>Live-network test. Opt-in: set {@code BEAN_IT_LIVE=1} (or {@code -Dcardano.bean.it.live=true},
 * or run {@code make integration-check-live}); otherwise it is skipped. With live mode on it is
 * skipped only if the endpoint is unreachable.
 */
@ExtendWith(LiveNetwork.class)
final class PreviewFollowIT {

  private static final String HOST =
      System.getProperty("preview.relay.host", "preview-node.play.dev.cardano.org");
  private static final int PORT = Integer.getInteger("preview.relay.port", 3001);
  private static final long PREVIEW_MAGIC = 2L;

  @Test
  @Timeout(120)
  void followsPreviewEndToEnd(@TempDir Path dir) {
    try (VolatileDb db = new VolatileDb(dir.resolve("volatile.dat"))) {
      NodeFollower.Summary summary;
      try {
        summary = NodeFollower.followOnce(HOST, PORT, PREVIEW_MAGIC, db, 2);
      } catch (MuxException unreachable) {
        Assumptions.abort("Preview relay unreachable: " + unreachable.getMessage());
        return;
      }

      System.out.println("[PreviewFollowIT] " + summary);
      assertTrue(summary.negotiatedVersion() >= 7, "should negotiate a sane version");
      assertEquals(0x1234, summary.keepAliveCookie(), "keep-alive cookie must echo");
      assertTrue(summary.tip().blockNo() > 0, "should learn a real tip");
      assertEquals(summary.tip().blockNo(), summary.persistedBlockNo(), "tip block must be persisted");
      assertTrue(summary.headersFollowed() >= 1, "should follow at least one header");
      assertTrue(
          summary.lastFollowedBlockNo() > summary.tip().blockNo(), "followed block number must advance");
      assertTrue(db.get(summary.tip().blockNo()).isPresent(), "persisted block must be readable");
    }
  }
}
