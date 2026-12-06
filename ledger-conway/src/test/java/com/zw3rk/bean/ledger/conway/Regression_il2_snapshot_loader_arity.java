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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * IL2: snapshot-loader decode defects. AD92/AD93 (an indefinite PParams header is counted, not read
 * as a short array) and CN95 (an account DRep consumes exactly its declared items, as the
 * reference's {@code matchSize} requires).
 */
final class Regression_il2_snapshot_loader_arity {

  // ── AD92 / AD93 ─────────────────────────────────────────────────────────────────────────────

  private static byte[] pparams(int fields, boolean indefinite) {
    CborWriter w = new CborWriter();
    if (indefinite) {
      w.writeEncoded(new byte[] {(byte) 0x9f});
    } else {
      w.writeArrayHeader(fields);
    }
    for (int i = 0; i < fields; i++) {
      w.writeUInt(i == 24 ? 3 : i == 26 ? 17 : i);
    }
    if (indefinite) {
      w.writeBreak();
    }
    return w.toByteArray();
  }

  @Test
  void ad92_indefinitePParamsCommitteeMinSizeIsRead() {
    assertEquals(3L, SnapshotLoader.loadCommitteeMinSize(pparams(31, true))); // AD92 regression
    assertEquals(3L, SnapshotLoader.loadCommitteeMinSize(pparams(31, false))); // +
  }

  @Test
  void ad92_shortPParamsStillDefaultToZero() {
    assertEquals(0L, SnapshotLoader.loadCommitteeMinSize(pparams(20, false))); // - definite short
    assertEquals(0L, SnapshotLoader.loadCommitteeMinSize(pparams(20, true))); // - indefinite short
  }

  @Test
  void ad93_indefinitePParamsGovActionLifetimeIsRead() {
    assertEquals(17L, SnapshotLoader.loadGovActionLifetime(pparams(31, true))); // AD93 regression
    assertEquals(17L, SnapshotLoader.loadGovActionLifetime(pparams(31, false))); // +
  }

  @Test
  void ad93_shortPParamsStillDefaultToThirty() {
    assertEquals(30L, SnapshotLoader.loadGovActionLifetime(pparams(20, false))); // -
    assertEquals(30L, SnapshotLoader.loadGovActionLifetime(pparams(20, true))); // -
  }

  // ── CN95 ────────────────────────────────────────────────────────────────────────────────────

  private static byte[] credHash(int fill) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) fill);
    return h;
  }

  /** A snapshot state whose single {@code DState} account carries the drep written by {@code drep}. */
  private static byte[] stateWithDRep(Consumer<CborWriter> drep) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeArrayHeader(3)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(4)
            .writeUInt(7)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(1) // LedgerState = [CertState]
            .writeArrayHeader(3) // CertState = [VState, PState, DState]
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(4) // DState
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(credHash(0xA1))
            .writeArrayHeader(4)
            .writeUInt(11)
            .writeUInt(2_000_000)
            .writeNull();
    drep.accept(w);
    return w.toByteArray();
  }

  @Test
  void cn95_exactDRepShapesAreAccepted() {
    byte[] key = stateWithDRep(w -> w.writeArrayHeader(2).writeUInt(0).writeBytes(credHash(1)));
    assertEquals(1, SnapshotLoader.loadVoteDelegations(key).size()); // +
    byte[] script = stateWithDRep(w -> w.writeArrayHeader(2).writeUInt(1).writeBytes(credHash(2)));
    assertEquals(1, SnapshotLoader.loadVoteDelegations(script).size()); // +
    byte[] abstain = stateWithDRep(w -> w.writeArrayHeader(1).writeUInt(2));
    assertEquals(1, SnapshotLoader.loadVoteDelegations(abstain).size()); // +
  }

  @Test
  void cn95_trailingDRepItemsAreRefused() {
    byte[] keyTrailing =
        stateWithDRep(
            w -> w.writeArrayHeader(3).writeUInt(0).writeBytes(credHash(1)).writeUInt(0)); // -
    assertThrows(CborException.class, () -> SnapshotLoader.loadVoteDelegations(keyTrailing));
    byte[] abstainTrailing = stateWithDRep(w -> w.writeArrayHeader(2).writeUInt(2).writeUInt(0)); // -
    assertThrows(CborException.class, () -> SnapshotLoader.loadVoteDelegations(abstainTrailing));
  }
}
