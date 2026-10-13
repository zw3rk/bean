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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.CONWAY;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.DIJKSTRA;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.GOOD_ANCHOR;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertBlockDecoded;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.filled;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.proposal;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.segments;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.txOf;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.uint;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Governance.CommitteeMember;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A cold credential appears once among the members an {@code update_committee} action adds.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}: the members to add are a {@code Map
 * (Credential ColdCommitteeRole) EpochNo} ({@code Procedures.hs:888-897} in {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Governance}), read by {@code From} ({@code
 * Procedures.hs:943}; from decoder version 12 by {@code ccToAdd <- decCBOR}, {@code
 * Procedures.hs:965-970}), which is the {@code DecCBOR} of a {@code Map}: {@code decodeMap} ({@code
 * DecCBOR.hs:473-474} in {@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding}),
 * that is {@code decodeMapByKey} ({@code Decoder.hs:791-796}). From decoder version 9 it is {@code
 * decodeMapLikeEnforceNoDuplicates} ({@code Decoder.hs:800-813}): the entries are collected, {@code
 * Map.fromList} builds the map ({@code Decoder.hs:824-846}), and {@code
 * decodeListLikeEnforceNoDuplicates} fails the decode when the size of the map differs from the
 * number of entries read ({@code Decoder.hs:1033-1053}). A key is a {@code Credential}, the kind
 * and the hash, compared as decoded ({@code Credential.hs:98-101} in {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger}).
 *
 * <p>The same at {@code cardano-ledger-conway-1.22.1.0}: {@code Procedures.hs:818-827}, {@code
 * Procedures.hs:866}; {@code DecCBOR.hs:405-406}; {@code Decoder.hs:766-771}, {@code
 * Decoder.hs:775-788}, {@code Decoder.hs:799-821}, {@code Decoder.hs:1008-1028}; {@code
 * Credential.hs:92-95}. That tag has no version 12 arm of the action; the map is read the same.
 * Conway decodes at version 9 and Dijkstra at 12, so both refuse the transaction, and a block that
 * carries it. Hand-built.
 */
final class UpdateCommitteeAddedDuplicateTest {

  private static final String RULE = "Binary/Decoding/Decoder.hs:800-813 (decodeMapByKey)";

  /** {@code credential = [kind, hash28]}: kind 0 is a key hash, kind 1 a script hash. */
  private static byte[] cold(int kind, int fill) {
    return cat(hex("82"), uint(kind), bstr(filled(28, fill)));
  }

  /** One entry of the map: {@code cold credential => the epoch its term ends}. */
  private static byte[] member(byte[] cold, long term) {
    return cat(cold, uint(term));
  }

  /** A body with one proposal {@code [4, null, [], added, 1/2]}: no member removed. */
  private static TailFieldFixtures.Case updateCommittee(String name, byte[] added) {
    return new TailFieldFixtures.Case(
        name,
        RULE,
        proposal(cat(hex("8504f680"), added, hex("d81e820102")), GOOD_ANCHOR),
        hex("a0"));
  }

  /** The members to add as a definite map. */
  private static TailFieldFixtures.Case definite(String name, byte[]... members) {
    return updateCommittee(name, cat(new byte[] {(byte) (0xa0 | members.length)}, cat(members)));
  }

  /** The members to add as an indefinite map. */
  private static TailFieldFixtures.Case indefinite(String name, byte[]... members) {
    return updateCommittee(name, cat(hex("bf"), cat(members), hex("ff")));
  }

  /**
   * The wire decoder refuses the transaction in both eras and the block decoder the block, each for
   * the repeated credential.
   */
  private static void assertRefused(TailFieldFixtures.Case c) {
    for (int major : new int[] {CONWAY, DIJKSTRA}) {
      assertRepeat(
          assertThrows(
              TxFieldRefused.class,
              () -> ConwayTx.decodeTransaction(txOf(c), major),
              c.name() + " on the wire at major " + major),
          c.name());
    }
    assertRepeat(
        assertThrows(
            TxFieldRefused.class,
            () -> ConwayBlockBody.decode(segments(c)),
            c.name() + " in a block: the block is refused, the transaction is not contained"),
        c.name());
  }

  private static void assertRepeat(TxFieldRefused refusal, String name) {
    assertTrue(
        refusal.getMessage().contains("update_committee adds the cold credential"),
        name + ": refused for the repeat, was: " + refusal.getMessage());
  }

  /** The members the action adds, as the wire decoder reads them at {@code major}. */
  private static List<CommitteeMember> added(TailFieldFixtures.Case c, int major) {
    return ((GovAction.UpdateCommittee)
            ConwayTx.decodeTransaction(txOf(c), major)
                .body()
                .governance()
                .proposals()
                .get(0)
                .action())
        .added();
  }

  /** The transaction decodes in both eras and in a block, with exactly {@code expected}. */
  private static void assertAdded(TailFieldFixtures.Case c, CommitteeMember... expected) {
    for (int major : new int[] {CONWAY, DIJKSTRA}) {
      assertEquals(List.of(expected), added(c, major), c.name() + " at major " + major);
    }
    assertBlockDecoded(c);
  }

  private static CommitteeMember key(int fill, long term) {
    return new CommitteeMember(Credential.keyHash(filled(28, fill)), term);
  }

  private static CommitteeMember script(int fill, long term) {
    return new CommitteeMember(Credential.scriptHash(filled(28, fill)), term);
  }

  @Test
  void aColdCredentialAddedTwiceIsRefused() {
    byte[] c = cold(0, 0x1c);
    assertRefused(definite("one credential with two terms", member(c, 100), member(c, 200)));
    assertRefused(definite("one credential with one term twice", member(c, 100), member(c, 100)));
    assertRefused(
        definite(
            "a credential repeated after another",
            member(c, 100),
            member(cold(0, 0x2d), 100),
            member(c, 300)));
    assertRefused(
        indefinite(
            "one credential with two terms in an indefinite map", member(c, 100), member(c, 200)));
    byte[] s = cold(1, 0x1c);
    assertRefused(definite("one script credential with two terms", member(s, 100), member(s, 200)));
  }

  /**
   * The key is the decoded credential, not its bytes: the second entry writes the kind and the
   * length of the hash with a longer head.
   */
  @Test
  void oneCredentialInTwoSpellingsIsOneKey() {
    byte[] longHeads = cat(hex("82"), hex("1800"), hex("59001c"), filled(28, 0x1c));
    assertRefused(
        definite(
            "kind 00 and 1800, hash head 581c and 59001c",
            member(cold(0, 0x1c), 100),
            member(longHeads, 200)));
  }

  /** The valid neighbour: no member, one member, and two members with different hashes. */
  @Test
  void distinctColdCredentialsAreAllAdded() {
    assertAdded(definite("no member"));
    assertAdded(definite("one member", member(cold(0, 0x1c), 100)), key(0x1c, 100));
    assertAdded(
        definite("two key hashes", member(cold(0, 0x1c), 100), member(cold(0, 0x2d), 100)),
        key(0x1c, 100),
        key(0x2d, 100));
    assertAdded(
        indefinite(
            "two key hashes in an indefinite map",
            member(cold(0, 0x1c), 100),
            member(cold(0, 0x2d), 200)),
        key(0x1c, 100),
        key(0x2d, 200));
  }

  /** The valid neighbour: the kind is part of the key, so one hash as a key and a script is two. */
  @Test
  void oneHashAsAKeyAndAsAScriptIsTwoMembers() {
    assertAdded(
        definite(
            "one hash, a key and a script", member(cold(0, 0x1c), 100), member(cold(1, 0x1c), 200)),
        key(0x1c, 100),
        script(0x1c, 200));
  }

  /**
   * The re-readers of an admitted or stored body (the folds, the archive, the snapshot) are not
   * gated: they read the action as it stands, as before.
   */
  @Test
  void theArchiveReadersStillReadARepeatedCredential() {
    byte[] c = cold(0, 0x1c);
    byte[] body = definite("one credential with two terms", member(c, 100), member(c, 200)).body();
    Governance.TxGovernance gov = assertDoesNotThrow(() -> Governance.fromTxBody(body));
    assertEquals(
        List.of(key(0x1c, 100), key(0x1c, 200)),
        ((GovAction.UpdateCommittee) gov.proposals().get(0).action()).added());
    assertDoesNotThrow(() -> ConwayTx.decodeBody(body, false));
  }
}
