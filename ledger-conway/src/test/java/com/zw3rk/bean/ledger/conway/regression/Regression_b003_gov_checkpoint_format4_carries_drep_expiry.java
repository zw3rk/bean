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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The governance checkpoint persists what RATIFY needs to leave an expired DRep out of the ratio:
 * every registered DRep's {@code drepExpiry} and {@code vsNumDormantEpochs} (cardano-ledger {@code
 * a8202cd7f3} {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:267}; the values
 * live in the certificate state's {@code VState} and move with every DRep vote, {@code update_drep}
 * and dormant epoch, {@code Rules/Certs.hs:266-338}). A checkpoint without them cannot be resumed
 * from: nothing else in it lets a node rebuild them.
 */
final class Regression_b003_gov_checkpoint_format4_carries_drep_expiry {

  private static Credential key(int b) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) b);
    return Credential.keyHash(hash);
  }

  private static Credential script(int b) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) b);
    return Credential.scriptHash(hash);
  }

  @Test
  void theExpiriesAndTheDormantCounterRoundTrip() {
    DRepActivity activity = DRepActivity.of(Map.of(key(0xA0), 650L, script(0xB0), 12L), 3);
    byte[] cbor =
        GovStateCheckpointCodec.encode(
            GovState.EMPTY.withDRepActivity(activity), VoteDelegationState.EMPTY);

    GovStateCheckpointCodec.GovStateCheckpoint decoded = GovStateCheckpointCodec.decode(cbor);
    assertEquals(4, GovStateCheckpointCodec.FORMAT_VERSION);
    assertFalse(decoded.legacyWithoutDRepActivity());
    assertEquals(activity, decoded.gov().drepActivity());
    assertEquals(3, decoded.gov().drepActivity().numDormantEpochs());
    assertArrayEquals(
        cbor, GovStateCheckpointCodec.encode(decoded.gov(), decoded.voteDelegation()));
  }

  /**
   * The bytes do not depend on how the state was built: the same expiries inserted in another order
   * encode identically (the checkpoint is compared byte for byte between a fresh fold and a resume,
   * and it is the payload of the pulser freeze sidecar).
   */
  @Test
  void theEncodingDoesNotDependOnInsertionOrder() {
    Map<Credential, Long> forward = new LinkedHashMap<>();
    Map<Credential, Long> backward = new LinkedHashMap<>();
    for (int i = 1; i <= 40; i++) {
      forward.put(key(i), 100L + i);
      backward.put(key(41 - i), 100L + (41 - i));
    }
    forward.put(script(7), 9L);
    backward.put(script(7), 9L);
    assertArrayEquals(
        GovStateCheckpointCodec.encode(
            GovState.EMPTY.withDRepActivity(DRepActivity.of(forward, 1)),
            VoteDelegationState.EMPTY),
        GovStateCheckpointCodec.encode(
            GovState.EMPTY.withDRepActivity(DRepActivity.of(backward, 1)),
            VoteDelegationState.EMPTY));
  }

  /** The valid neighbour: a state that tracks no expiry round-trips as one that tracks none. */
  @Test
  void aStateThatTracksNoExpiryRoundTripsUntracked() {
    byte[] cbor = GovStateCheckpointCodec.encode(GovState.EMPTY, VoteDelegationState.EMPTY);
    GovStateCheckpointCodec.GovStateCheckpoint decoded = GovStateCheckpointCodec.decode(cbor);
    assertFalse(decoded.legacyWithoutDRepActivity(), "format 4 says so itself");
    assertFalse(decoded.gov().drepActivity().tracked());
    assertArrayEquals(
        cbor, GovStateCheckpointCodec.encode(decoded.gov(), decoded.voteDelegation()));
  }

  /**
   * For a state that tracks no expiry, format 4 moved three bytes and nothing else: the array
   * header (11 fields to 12), the version (3 to 4) and one trailing CBOR null. Undoing the three
   * gives a blob the decoder reads as format 3 of the same state. Every pinned hash of an untracked
   * governance checkpoint changed for this reason alone.
   */
  @Test
  void anUntrackedFormatFourBlobIsItsFormatThreeBytesWithANewHeaderAndATrailingNull() {
    VoteDelegationState delegation =
        VoteDelegationState.restore(
            Map.of(key(0x11), new DRep.Credentialed(key(0x21)), key(0x12), new DRep.Abstain()),
            Set.of(key(0x21), key(0x22)));
    byte[] four = GovStateCheckpointCodec.encode(GovState.EMPTY, delegation);
    int version = 1 + 1 + "bean-gov-checkpoint".length(); // array header, text header, the text
    assertEquals((byte) 0x8c, four[0], "a definite array of 12");
    assertEquals(0x04, four[version]);
    assertEquals((byte) 0xf6, four[four.length - 1], "null: no DRep activity");

    byte[] three = Arrays.copyOf(four, four.length - 1);
    three[0] = (byte) 0x8b;
    three[version] = 0x03;
    GovStateCheckpointCodec.GovStateCheckpoint decoded = GovStateCheckpointCodec.decode(three);
    assertTrue(decoded.legacyWithoutDRepActivity(), "read as format 3");
    assertEquals(delegation.delegations(), decoded.voteDelegation().delegations());
    assertArrayEquals(
        four,
        GovStateCheckpointCodec.encode(decoded.gov(), decoded.voteDelegation()),
        "the same state, written again, is the format-4 blob");
  }

  @Test
  void anEmptyTrackedStateIsNotAnUntrackedOne() {
    byte[] tracked =
        GovStateCheckpointCodec.encode(
            GovState.EMPTY.withDRepActivity(DRepActivity.EMPTY), VoteDelegationState.EMPTY);
    assertTrue(GovStateCheckpointCodec.decode(tracked).gov().drepActivity().tracked());
    assertFalse(
        Arrays.equals(
            tracked, GovStateCheckpointCodec.encode(GovState.EMPTY, VoteDelegationState.EMPTY)));
  }

  /**
   * A format-3 blob, as the build before this change wrote it ({@code [magic, 3, tabled, votes,
   * meta, delegations, dReps, major, drepDelegs, snapshotEpoch, pulser]}), still decodes; it is
   * marked as holding no DRep expiry, and its state tracks none.
   */
  @Test
  void aFormatThreeBlobDecodesAndIsMarkedAsHoldingNoExpiry() {
    GovStateCheckpointCodec.GovStateCheckpoint decoded =
        GovStateCheckpointCodec.decode(formatThree());
    assertTrue(decoded.legacyWithoutDRepActivity());
    assertFalse(decoded.legacyWithoutMajor(), "format 3 does carry the major");
    assertFalse(decoded.gov().drepActivity().tracked());
    assertEquals(10, decoded.voteDelegation().enactedMajor());
  }

  static byte[] formatThree() {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(11).writeText("bean-gov-checkpoint").writeUInt(3);
    w.writeMapHeader(0); // tabled
    w.writeMapHeader(0); // votes
    w.writeMapHeader(0); // meta
    w.writeMapHeader(0); // delegations
    w.writeArrayHeader(0); // registered DReps
    w.writeUInt(10); // enacted major
    w.writeMapHeader(0); // drepDelegs
    w.writeNull(); // snapshotEpoch
    w.writeMapHeader(0); // snapshot pulser
    return w.toByteArray();
  }
}
