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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * SNAP30-1: {@link SnapshotLoader#enterSnapshot} enters a bare {@code SnapShot} ({@code
 * [stakeAndDelegation, poolParams]}, the UTxO-HD file form) as well as the pinned cardano-ledger
 * ({@code 505fa722} {@code State/SnapShots.hs:414-536, 576-583}) wrappers — {@code MarkSnapShot}
 * (arity 4), {@code SetSnapShot} (arity 2 with an array element 0), {@code GoSnapShot} (arity 1).
 * The discriminator is the arity plus element 0's major type (array = nested snapshot, map = bare
 * stake field).
 */
final class Regression_sec19_snap30_1_snapshot_wrappers {

  /** A minimal bare SnapShot: {@code [{}, {}]}. */
  private static byte[] bareSnapshot() {
    return new CborWriter().writeArrayHeader(2).writeMapHeader(0).writeMapHeader(0).toByteArray();
  }

  private static CborReader reader(byte[] cbor) {
    return new CborReader(MemorySegment.ofArray(cbor));
  }

  /** After entering, the reader is at the stake+delegation map with both fields readable. */
  private static void assertAtStakeField(CborReader r) {
    assertEquals(5, r.peekMajorType(), "element 0 is the combined stake+delegation map");
    assertEquals(0, r.readMapHeader(), "the synthetic stake map is empty");
    assertEquals(0, r.readMapHeader(), "field 1 (pool params) follows");
  }

  @Test
  void bareSnapshotIsEnteredUnchanged() {
    CborReader r = reader(bareSnapshot());
    SnapshotLoader.enterSnapshot(r);
    assertAtStakeField(r);
  }

  @Test
  void goSnapshotArity1Unwraps() {
    byte[] wrapped =
        new CborWriter().writeArrayHeader(1).writeEncoded(bareSnapshot()).toByteArray();
    CborReader r = reader(wrapped);
    SnapshotLoader.enterSnapshot(r);
    assertAtStakeField(r);
  }

  @Test
  void setSnapshotArity2WithArrayElem0Unwraps() {
    byte[] wrapped =
        new CborWriter()
            .writeArrayHeader(2)
            .writeEncoded(bareSnapshot())
            .writeArrayHeader(0) // leiosCommittee placeholder — content is not judged here
            .toByteArray();
    CborReader r = reader(wrapped);
    SnapshotLoader.enterSnapshot(r);
    assertAtStakeField(r);
  }

  @Test
  void markSnapshotArity4Unwraps() {
    byte[] wrapped =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(bareSnapshot())
            .writeUInt(0) // epochNo
            .writeUInt(0) // committeeSize
            .writeUInt(0) // maxKeyAge
            .toByteArray();
    CborReader r = reader(wrapped);
    SnapshotLoader.enterSnapshot(r);
    assertAtStakeField(r);
  }
}
