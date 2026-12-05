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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import org.junit.jupiter.api.Test;

/**
 * DEBUG-EPOCHSTATE live assembly: {@link SnapshotLoader#rawEsNonMyopic} reads the snapshot's
 * {@code esNonMyopic} ({@code EpochState} index 3 = {@code [likelihoods, rewardPot]}) as verbatim
 * bytes — the seed of the live {@link NonMyopicFold}. Positive: the exact item bytes come back.
 * Negative: a 3-field epoch state (no NonMyopic arm) refuses instead of returning a neighbour's
 * bytes.
 */
final class SnapshotEsNonMyopicTest {

  /** A minimal snapshot telescope with {@code nm} as EpochState[3]. */
  private static byte[] state(byte[] nm) {
    CborWriter epochState =
        new CborWriter().writeArrayHeader(4).writeUInt(0).writeUInt(1).writeUInt(2);
    epochState.writeEncoded(nm); // esNonMyopic (index 3)
    return telescope(epochState.toByteArray());
  }

  /** The same telescope around an arbitrary EpochState encoding. */
  private static byte[] telescope(byte[] epochState) {
    CborWriter newEpochState =
        new CborWriter()
            .writeArrayHeader(4)
            .writeUInt(10) // nesEL
            .writeUInt(0) // nesBprev
            .writeUInt(0) // nesBcur
            .writeEncoded(epochState); // nesEs
    // shelleyLedgerState = [tip, newEpochState]; versionedState = [2, shelleyLedgerState].
    CborWriter versioned =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(0) // the ledger tip (skipped)
            .writeEncoded(newEpochState.toByteArray());
    // current era = [bound, versionedState]; the telescope holds one earlier arm (skipped).
    CborWriter telescope =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(0) // an earlier era arm (skipped)
            .writeArrayHeader(2)
            .writeUInt(0) // bound (skipped)
            .writeEncoded(versioned.toByteArray());
    CborWriter outer =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1) // snapshot version
            .writeArrayHeader(2)
            .writeEncoded(telescope.toByteArray())
            .writeUInt(0); // headerState (skipped)
    return outer.toByteArray();
  }

  @Test
  void readsTheNonMyopicItemVerbatim() {
    byte[] nm =
        new CborWriter()
            .writeArrayHeader(2)
            .writeMapHeader(1)
            .writeBytes(new byte[28])
            .writeArrayHeader(2)
            .writeFloat(0.5f)
            .writeFloat(-1.25f)
            .writeUInt(7_000_000L)
            .toByteArray();
    assertArrayEquals(nm, SnapshotLoader.rawEsNonMyopic(state(nm)), "verbatim esNonMyopic");
    // The float words are the pinned 0xFA form the fold's decoder requires.
    assertEqualsFa(nm);
  }

  private static void assertEqualsFa(byte[] nm) {
    int fa = 0;
    for (byte b : nm) {
      if (b == (byte) 0xFA) {
        fa++;
      }
    }
    if (fa != 2) {
      throw new AssertionError("expected two 0xFA float words, found " + fa);
    }
  }

  @Test
  void presentArmIsOfferedButAbsentIsEmpty() {
    byte[] nm =
        new CborWriter().writeArrayHeader(2).writeMapHeader(0).writeUInt(0).toByteArray();
    assertArrayEquals(
        nm,
        SnapshotLoader.rawEsNonMyopicIfPresent(state(nm)).orElseThrow(),
        "a carried arm is offered");
    byte[] epochState =
        new CborWriter().writeArrayHeader(3).writeUInt(0).writeUInt(1).writeUInt(2).toByteArray();
    assertTrue(
        SnapshotLoader.rawEsNonMyopicIfPresent(telescope(epochState)).isEmpty(),
        "a 3-field EpochState (synthetic fixtures) seeds nothing");
  }

  @Test
  void aThreeFieldEpochStateRefuses() {
    byte[] epochState =
        new CborWriter().writeArrayHeader(3).writeUInt(0).writeUInt(1).writeUInt(2).toByteArray();
    boolean refused;
    try {
      SnapshotLoader.rawEsNonMyopic(telescope(epochState));
      refused = false;
    } catch (RuntimeException e) {
      refused = true;
    }
    if (!refused) {
      throw new AssertionError("a 3-field EpochState must refuse, not return neighbour bytes");
    }
  }
}
