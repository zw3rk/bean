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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * Regression: a peer vote arriving for an RB bean ALREADY voted and finalized minutes earlier is a
 * re-delivery, not a follow gap. A live-producer audit found 28 of 35 {@code UNKNOWN_RB} rows in a
 * 2.5h session were exactly this shape — bean had cast its vote, the row finalized, and a late peer
 * vote (a different wire, seconds to minutes behind) then spawned a phantom follow-gap row for an
 * RB bean plainly saw and voted.
 */
final class Regression_unknown_rb_phantom_after_voted_row {

  /** The respin params the live magic-164 path uses: window [announce+3, announce+7]. */
  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] hash32(int seed, byte tag) {
    byte[] b = new byte[32];
    b[0] = (byte) seed;
    b[1] = (byte) (seed >>> 8);
    b[2] = (byte) (seed >>> 16);
    b[3] = tag;
    return b;
  }

  @Test
  void lateVoteForAnAlreadyVotedFinalizedRbWritesNoPhantomUnknownRbRow() {
    List<String> rows = new CopyOnWriteArrayList<>();
    LeiosVoteLedger ledger =
        new LeiosVoteLedger(
            PARAMS, rows::add, Clock.fixed(Instant.parse("2026-07-18T00:00:00Z"), ZoneOffset.UTC));
    byte[] rbHash = hash32(99, (byte) 1);
    byte[] ebHash = hash32(99, (byte) 2);
    long s = 100;

    ledger.onSlot(s);
    ledger.onAnnouncement(rbHash, ebHash, s);
    ledger.onSlot(s + 3);
    ledger.closureAcquired(new DemoPoint(s, ebHash), "OFFER");
    ledger.onVoteCast(rbHash, 1);
    ledger.onSlot(s + 8); // window closes ([s+3, s+7]) — the row finalizes VOTED right here

    assertEquals(1, rows.size(), "the voted row finalized: " + rows);
    assertTrue(rows.get(0).contains(HEX.formatHex(rbHash)), rows.get(0));

    // Minutes later a peer's vote for the SAME rb arrives — a re-delivery (bean plainly saw and
    // voted this RB), not evidence of a follow gap.
    ledger.onUnknownRbVote(rbHash);
    ledger.onSlot(s + 12); // past UNKNOWN_RB_GRACE_SLOTS=3 — a genuine sighting would finalize now

    assertEquals(
        1,
        rows.size(),
        "no phantom UNKNOWN_RB row for an RB bean already voted and finalized: " + rows);
    assertTrue(!rows.get(0).contains("UNKNOWN_RB"), rows.get(0));
  }
}
