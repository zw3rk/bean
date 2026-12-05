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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * DEBUG-EPOCHSTATE (tag 8): {@link SnapshotLoader#loadGenDelegs} reads {@code DState.dsGenDelegs}
 * — the genesis-key → (delegate, VRF) map the {@code gen-delegs} section serves. The loader walks
 * the same NewEpochState path as {@code loadAccounts} (DState index 2, after the accounts map and
 * the future genesis delegations), so the fixture builds a minimal but complete snapshot envelope
 * around a crafted DState; every other section is a skippable placeholder.
 */
final class SnapshotLoaderGenDelegsTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A minimal snapshot envelope whose NewEpochState carries the given DState array: {@code
   * [version, [ledgerState(telescope, Conway current), headerState]]} with the shelley ledger
   * state reduced to {@code [tip, NewEpochState]} and every untouched section a placeholder the
   * loader skips.
   */
  private static byte[] stateWithDState(byte[] dstateCbor) {
    CborWriter nes =
        new CborWriter()
            .writeArrayHeader(4)
            .writeUInt(669) // nesEL
            .writeNull() // nesBprev
            .writeNull() // nesBcur
            .writeArrayHeader(2) // EpochState
            .writeNull() // AccountState
            .writeArrayHeader(1) // LedgerState = [CertState]
            .writeArrayHeader(3) // CertState = [VState, PState, DState]
            .writeNull() // VState
            .writeNull() // PState
            .writeEncoded(dstateCbor); // DState
    CborWriter shelley =
        new CborWriter()
            .writeArrayHeader(2)
            .writeNull() // ledger tip (skipped)
            .writeEncoded(nes.toByteArray()); // NewEpochState
    CborWriter ledger =
        new CborWriter()
            .writeArrayHeader(1) // telescope: Conway current is the only arm
            .writeArrayHeader(2)
            .writeUInt(0) // bound placeholder (skipped)
            .writeArrayHeader(2)
            .writeUInt(2) // shelley encoding version
            .writeEncoded(shelley.toByteArray());
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1) // snapshot encoding version
        .writeArrayHeader(2)
        .writeEncoded(ledger.toByteArray())
        .writeNull() // headerState (never read by loadGenDelegs)
        .toByteArray();
  }

  /** A DState array with the given accounts/future/genDelegs items (raw CBOR for the neg‑atives). */
  private static byte[] dstate(byte[] accounts, byte[] future, byte[] genDelegs) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(accounts)
        .writeEncoded(future)
        .writeEncoded(genDelegs)
        .toByteArray();
  }

  private static byte[] emptyMap() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  /** {@code {genesis => [delegate, vrf]}}, 28-byte genesis/delegate hashes, 32-byte VRF hashes. */
  private static byte[] genDelegs(int... tags) {
    CborWriter w = new CborWriter().writeMapHeader(tags.length);
    for (int tag : tags) {
      w.writeBytes(filled(28, tag)).writeArrayHeader(2);
      w.writeBytes(filled(28, tag + 1)).writeBytes(filled(32, tag + 2));
    }
    return w.toByteArray();
  }

  @Test
  void genDelegsRoundTripThroughTheSnapshotWalk() {
    Map<String, GenesisDelegations.Delegate> loaded =
        SnapshotLoader.loadGenDelegs(stateWithDState(dstate(emptyMap(), emptyMap(), genDelegs(0xA0, 0xB0))));

    assertEquals(
        Map.of(
            HEX.formatHex(filled(28, 0xA0)),
            new GenesisDelegations.Delegate(
                HEX.formatHex(filled(28, 0xA1)), HEX.formatHex(filled(32, 0xA2))),
            HEX.formatHex(filled(28, 0xB0)),
            new GenesisDelegations.Delegate(
                HEX.formatHex(filled(28, 0xB1)), HEX.formatHex(filled(32, 0xB2)))),
        loaded,
        "both genesis delegations arrive with their delegate + VRF hashes");
  }

  @Test
  void emptyGenDelegsReadsEmpty() {
    assertTrue(
        SnapshotLoader.loadGenDelegs(stateWithDState(dstate(emptyMap(), emptyMap(), emptyMap())))
            .isEmpty(),
        "no genesis delegations is a valid (empty) answer, not a failure");
  }

  @Test
  void shortDStateIsRejected() {
    // A DState without dsGenDelegs (fewer than 3 items) cannot serve the section — fail loudly
    // rather than misreading whatever follows as delegations.
    byte[] two =
        new CborWriter().writeArrayHeader(2).writeEncoded(emptyMap()).writeEncoded(emptyMap())
            .toByteArray();
    assertThrows(
        CborException.class,
        () -> SnapshotLoader.loadGenDelegs(stateWithDState(two)),
        "a DState without dsGenDelegs must be rejected");
  }

  @Test
  void nonPairDelegationValueIsRejected() {
    // A dsGenDelegs value that is not a [delegate, vrf] pair is malformed — fail loudly rather
    // than serving half a delegation.
    byte[] bad =
        new CborWriter()
            .writeMapHeader(1)
            .writeBytes(filled(28, 0xA0))
            .writeArrayHeader(3)
            .writeBytes(filled(28, 0xA1))
            .writeBytes(filled(32, 0xA2))
            .writeBytes(filled(32, 0xA3))
            .toByteArray();
    assertThrows(
        CborException.class,
        () -> SnapshotLoader.loadGenDelegs(stateWithDState(dstate(emptyMap(), emptyMap(), bad))),
        "a non-pair delegation value must be rejected");
  }
}
