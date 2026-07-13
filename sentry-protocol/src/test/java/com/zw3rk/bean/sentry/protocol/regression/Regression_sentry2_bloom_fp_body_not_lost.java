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
package com.zw3rk.bean.sentry.protocol.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.sentry.event.BloomFilter;
import com.zw3rk.bean.sentry.protocol.CapturePolicy;
import com.zw3rk.bean.sentry.protocol.KnownSet;
import com.zw3rk.bean.sentry.protocol.SeenCache;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * SENTRY-2 (2026-07-13 deep review §E): a bloom false positive must not silently drop a unique body
 * fleet-wide forever. GLOBAL_DEDUP gated the fetch on {@code !known.mightContain(...)}, so an FP
 * meant the body was never fetched → never claimed → never uploaded; and since the fleet shares one
 * per-network bloom generation, the FP was fleet-wide.
 *
 * <p>The fix keeps the bloom as a pre-filter but lets a small, deterministic, generation-rotated
 * fraction of bloom <em>hits</em> still proceed to claim (the claim RPC is authoritative — a true
 * positive costs one extra claim, a false positive recovers the body). This test drives a corpus of
 * ids that are all definite bloom hits and asserts (1) a nonzero-but-small fraction still fetch, and
 * (2) the bypass set rotates across bloom generations, so a stuck FP eventually gets a fresh chance.
 */
final class Regression_sentry2_bloom_fp_body_not_lost {

  private static byte[] id(int seed) {
    // A 32-byte id whose first 16 bytes (the bloom's two base hashes) vary with seed.
    ByteBuffer buf = ByteBuffer.allocate(32);
    buf.putLong(0x1234_5678_9abc_def0L ^ seed);
    buf.putLong(0x0fed_cba9_8765_4321L ^ (seed * 2654435761L));
    return buf.array();
  }

  @Test
  void aDeterministicFractionOfBloomHitsStillFetch() {
    BloomFilter.Builder builder = BloomFilter.builder(1 << 16, 7, 1L);
    List<byte[]> ids = new ArrayList<>();
    for (int i = 0; i < 4096; i++) {
      byte[] id = id(i);
      ids.add(id);
      builder.add(id); // every id is now a definite (true) bloom hit
    }
    KnownSet known = new KnownSet();
    known.update("preview", builder.build(1L));
    CapturePolicy policy = CapturePolicy.globalDedup();

    int bypass = 0;
    for (byte[] id : ids) {
      // A fresh seen-cache so markIfNew reports "new to this sensor" — isolating the bloom gate.
      if (policy.fetchBody("preview", id, new SeenCache(1024), known)) {
        bypass++;
      }
    }

    // Before the fix this is 0 (every hit is dropped). After: a small nonzero fraction still claim.
    assertTrue(bypass > 0, "some bloom-hits must still proceed to claim (else an FP loses a body)");
    assertTrue(bypass < ids.size() / 4, "but the bloom still saves the large majority of fetches");

    // Deterministic per id + generation: the same inputs always decide the same way.
    byte[] probe = ids.get(0);
    boolean first = policy.fetchBody("preview", probe, new SeenCache(1024), known);
    boolean again = policy.fetchBody("preview", probe, new SeenCache(1024), known);
    assertEquals(first, again, "the bypass decision is deterministic for a fixed id + generation");

    // Generation-rotated: pick a hit id that is NOT bypassed at gen 1; it must be bypassed at some
    // later generation, so a persistent false positive is self-healing across bloom refreshes.
    byte[] stuck = null;
    for (byte[] id : ids) {
      if (!policy.fetchBody("preview", id, new SeenCache(1024), known)) {
        stuck = id;
        break;
      }
    }
    assertTrue(stuck != null, "expected at least one non-bypassed hit at gen 1");
    boolean recoveredLater = false;
    for (long gen = 2; gen <= 64; gen++) {
      known.update("preview", builder.build(gen));
      if (policy.fetchBody("preview", stuck, new SeenCache(1024), known)) {
        recoveredLater = true;
        break;
      }
    }
    assertTrue(recoveredLater, "a stuck false positive must get a fresh chance as generations roll");
  }
}
