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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression (W2a): a <em>frozen go snapshot</em> — the oldest of the mark/set/go triple and the
 * reward calculation's input — must survive a checkpoint {@code snapshot() -> CBOR -> restore()}
 * <b>byte-identically</b>, so a bounded restart of the bean-index accounting projection resumes on
 * the exact settled σ it wrote, never a re-derived approximation.
 *
 * <p>The invariant is locked two ways: (1) the CBOR of the restored state's go snapshot equals the
 * original's, and (2) the per-pool go-snapshot σ (the reward calc input) is unchanged. A future
 * change that reorders map serialization, drops a field, or mangles a {@code byte[]} pool key would
 * break the byte-exact equality here even if the higher-level query surfaces still happened to
 * agree.
 */
final class Regression_ledgerstate_checkpoint_roundtrip {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  @Test
  void frozenGoSnapshotSurvivesRoundTripByteIdentically() {
    Credential d1 = key(0x01);
    Credential d2 = key(0x02);
    Credential d3 = key(0x03);
    byte[] poolX = filled(28, 0xF1);
    byte[] poolY = filled(28, 0xF2);

    // A go snapshot with two pools; the mark/set are deliberately different so a mix-up surfaces.
    StakeSnapshot go =
        new StakeSnapshot(
            new HashMap<>(Map.of(d1, 1_000_000L, d2, 2_000_000L, d3, 3_000_000L)),
            new HashMap<>(Map.of(d1, poolX, d2, poolY, d3, poolX)));
    StakeSnapshot set =
        new StakeSnapshot(new HashMap<>(Map.of(d1, 10L)), new HashMap<>(Map.of(d1, poolX)));
    StakeSnapshot mark =
        new StakeSnapshot(new HashMap<>(Map.of(d2, 20L)), new HashMap<>(Map.of(d2, poolY)));

    LedgerState orig = new LedgerState();
    orig.seedSnapshots(mark, set, go, 1337);
    orig.seedPoolVrfKeys(
        new HashMap<>(
            Map.of(
                HEX.formatHex(poolX), filled(32, 0x11), HEX.formatHex(poolY), filled(32, 0x22))));

    byte[] beforeCbor = LedgerStateCheckpointCodec.encode(orig.snapshot());

    LedgerState restored = new LedgerState();
    restored.restore(LedgerStateCheckpointCodec.decode(beforeCbor));
    byte[] afterCbor = LedgerStateCheckpointCodec.encode(restored.snapshot());

    assertArrayEquals(
        beforeCbor, afterCbor, "the whole checkpoint (incl. the frozen go) is byte-exact");

    // The go snapshot governs the reward calc; its per-pool σ (via the boundary rotation) must be
    // identical. After one epoch tick, go rotates into the reward input; here we lock the
    // aggregate.
    Map<String, Long> beforeGo = go.stakeByPool();
    Map<String, Long> afterGo =
        LedgerStateCheckpointCodec.decode(afterCbor).snapshots().orElseThrow().go().stakeByPool();
    assertEquals(beforeGo, afterGo, "frozen go-snapshot per-pool σ is unchanged");
  }
}
