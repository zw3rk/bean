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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.Governance;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>BEAN-AR2-23</b> — the F5 set-tag rule ({@code ConwayCbor.requireSetTag258}) was
 * applied to the 15+ {@code ConwayTx} decode sites but not to the private {@code forEachItem}
 * copies in {@code Governance} and {@code DelegationCerts}, which swallowed a CBOR tag of
 * <em>any</em> value. Both are reached from a wire transaction body, so bean decoded — and its
 * governance admission path then accepted — transactions the node rejects at deserialisation.
 *
 * <p>Upstream (cardano-ledger {@code 9edd1c664054803348e5f9edfa13529e4e844284}):
 *
 * <pre>{@code
 * -- libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:872-873
 * setTag :: Word
 * setTag = 258
 *
 * -- Decoder.hs:1357-1364
 * allowTag :: Word -> Decoder s ()
 * allowTag tagExpected = do
 *   mTagReceived <- decodeTagMaybe
 *   forM_ mTagReceived $ \tagReceived ->
 *     unless (tagReceived == (fromIntegral tagExpected :: Word64)) $
 *       fail $ "Expecteg tag " <> show tagExpected <> " but got tag " <> show tagReceived
 *
 * -- Decoder.hs:1052-1055
 * decodeSetLikeEnforceNoDuplicates insert getFinalWithLen decodeElement = do
 *   allowTag setTag
 *   decodeListLikeEnforceNoDuplicates decodeListLenOrIndef insert getFinalWithLen decodeElement
 *
 * -- Decoder.hs:921-931 (decoder version >= 9, i.e. Conway)
 * decodeSet valueDecoder = … (decodeSetEnforceNoDuplicates valueDecoder) …
 * }</pre>
 *
 * <p>So the tag is optional, but a <em>different</em> tag fails the decode, and at Conway's decoder
 * version a repeated element fails it too.
 *
 * <p>Reachability: tx body key 20 {@code proposal_procedures} is an {@code OSet ProposalProcedure}
 * ({@code eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:191}, {@code
 * libs/cardano-data/src/Data/OSet/Strict.hs:109-110} — {@code decodeOSet =
 * decodeSetLikeEnforceNoDuplicates …}), and {@code UpdateCommittee}'s second field is a {@code Set
 * (Credential ColdCommitteeRole)} ({@code Conway/Governance/Procedures.hs:839-844}). Key 4 {@code
 * certificates} — what {@code DelegationCerts.fromTxBody} reads for the governance tracker — is an
 * {@code OSet TxCert}.
 */
final class Regression_ar2_23_governance_set_tag_258 {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A minimal tx body {1: 20 => proposal_procedures} whose outer set tag is {@code tag}. */
  private static byte[] proposalsWithOuterTag(long tag, boolean tagged) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(20);
    if (tagged) {
      w.writeTag(tag);
    }
    return w.writeArrayHeader(1)
        .writeArrayHeader(4) // [deposit, reward_account, gov_action, anchor]
        .writeUInt(1_000_000L)
        .writeBytes(filled(29, 0xE0))
        .writeArrayHeader(1)
        .writeUInt(6) // gov_action = info_action [6]
        .writeNull() // anchor / nil
        .toByteArray();
  }

  /**
   * A tx body tabling one {@code UpdateCommittee} whose {@code removed} set carries {@code tag}
   * (when {@code tagged}) and lists {@code coldCredentials} cold key-hashes.
   */
  private static byte[] updateCommitteeRemoved(long tag, boolean tagged, int... coldCredentials) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(20)
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(1_000_000L)
            .writeBytes(filled(29, 0xE0))
            .writeArrayHeader(5) // gov_action = [4, prev/nil, removed, added, quorum]
            .writeUInt(4)
            .writeNull(); // prev gov_action_id / nil
    if (tagged) {
      w.writeTag(tag);
    }
    w.writeArrayHeader(coldCredentials.length);
    for (int c : coldCredentials) {
      w.writeArrayHeader(2).writeUInt(0).writeBytes(filled(28, c)); // [0, addr_keyhash]
    }
    return w.writeMapHeader(0) // added = {}
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(2) // quorum = 1/2
        .writeNull() // the proposal's own anchor / nil
        .toByteArray();
  }

  /** A tx body {1: 4 => certificates} whose set tag is {@code tag}; one vote-delegation cert. */
  private static byte[] certificatesWithTag(long tag, boolean tagged) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(4);
    if (tagged) {
      w.writeTag(tag);
    }
    return w.writeArrayHeader(1)
        .writeArrayHeader(3) // (9, stake_credential, drep)
        .writeUInt(9)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(filled(28, 0x51)) // stake_credential = [0, keyhash]
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(filled(28, 0xD1)) // drep = [0, keyhash]
        .toByteArray();
  }

  // ---- proposal_procedures (tx body key 20) ------------------------------

  @Test
  void proposalProceduresRejectANonSetTag() {
    // Tag 259 (a real IANA "map/dict" tag) in a `set<>` position: upstream's `allowTag setTag`
    // fails, bean's private copy silently swallowed it.
    assertThrows(
        IllegalStateException.class,
        () -> Governance.fromTxBody(proposalsWithOuterTag(259, true)),
        "a proposal_procedures tag other than 258 must fail the decode");
  }

  @Test
  void proposalProceduresAcceptTag258AndNoTagAtAll() {
    assertEquals(
        1,
        Governance.fromTxBody(proposalsWithOuterTag(258, true)).proposals().size(),
        "tag 258 is the set tag and is accepted");
    assertEquals(
        1,
        Governance.fromTxBody(proposalsWithOuterTag(0, false)).proposals().size(),
        "the tag is OPTIONAL — a bare list must still decode");
  }

  // ---- UpdateCommittee.removed (a set<committee_cold_credential>) --------

  @Test
  void updateCommitteeRemovedRejectsANonSetTag() {
    assertThrows(
        IllegalStateException.class,
        () -> Governance.fromTxBody(updateCommitteeRemoved(259, true, 0xA1)),
        "an UpdateCommittee removed-set tag other than 258 must fail the decode");
  }

  @Test
  void updateCommitteeRemovedRejectsDuplicates() {
    // decodeSet at decoder version >= 9 is decodeSetEnforceNoDuplicates.
    assertThrows(
        IllegalStateException.class,
        () -> Governance.fromTxBody(updateCommitteeRemoved(258, true, 0xA1, 0xA1)),
        "a repeated committee_cold_credential must fail the decode");
  }

  @Test
  void updateCommitteeRemovedAcceptsDistinctMembersWithAndWithoutTheTag() {
    assertDoesNotThrow(() -> Governance.fromTxBody(updateCommitteeRemoved(258, true, 0xA1, 0xA2)));
    assertDoesNotThrow(() -> Governance.fromTxBody(updateCommitteeRemoved(0, false, 0xA1, 0xA2)));
  }

  // ---- certificates (tx body key 4), the DelegationCerts copy ------------

  @Test
  void certificatesRejectANonSetTag() {
    assertThrows(
        IllegalStateException.class,
        () -> DelegationCerts.fromTxBody(certificatesWithTag(259, true)),
        "a certificates tag other than 258 must fail the decode");
  }

  @Test
  void certificatesAcceptTag258AndNoTagAtAll() {
    assertEquals(
        1, DelegationCerts.fromTxBody(certificatesWithTag(258, true)).voteDelegations().size());
    assertEquals(
        1, DelegationCerts.fromTxBody(certificatesWithTag(0, false)).voteDelegations().size());
  }
}
