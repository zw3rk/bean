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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * N1: a witness set that carries a Dijkstra guard arm has every native script read whole, so the
 * deferral of the novelty cannot hide a script the Haskell decoder fails.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}. A Dijkstra native script is {@code
 * decodeRecordSum "DijkstraNativeScriptRaw"} ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:291-316}): tags 0 to 6, any other is
 * {@code invalidKey}; a definite header must equal the record size (2, or 3 for m-of-n) and an
 * indefinite one must end on the break ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:660-664, :690-698}); a
 * sub-script list is a {@code StrictSeq}, which takes no tag. The witness set's scripts are a list
 * that may carry tag 258 and no other ({@code allowTag setTag}, {@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:689-700}, {@code Decoder.hs:1338-1345}). The
 * tag the relays run, {@code cardano-ledger-conway-1.22.1.0}, has no guard arm on a network they
 * serve; its record-sum rule is the same ({@code Decoder.hs:635-639, :665-672}).
 *
 * <p>Before the fix the typed Conway decode stopped at the first guard arm, and the scan that stood
 * in for it read tags and hash sizes only: it dropped the definite count, skipped a tag it did not
 * know, let a tag stand before a sub-script list and never asked whether the witness set had ended.
 * Hand-built inputs.
 */
final class DijkstraWitnessSetNativeScriptRecordsTest {

  private static final String H28 = "581c" + "1c".repeat(28);
  private static final String H32 = "5820" + "1c".repeat(32);
  private static final String H64 = "5840" + "1c".repeat(64);

  /** {@code [6, [0, keyhash]]}: the Dijkstra guard arm. */
  private static final String GUARD = "82 06 82 00 " + H28;

  /** {@code [0, keyhash]}. */
  private static final String PUBKEY = "82 00 " + H28;

  private static byte[] hex(String spaced) {
    return HexFormat.of().parseHex(spaced.replace(" ", ""));
  }

  private static void refused(String witnessSet) {
    assertThrows(
        RuntimeException.class, () -> DijkstraTx.typeWitnessSet(hex(witnessSet)), witnessSet);
    assertThrows(
        RuntimeException.class,
        () -> DijkstraWitnessSet.requireFixedSizes(hex(witnessSet)),
        witnessSet);
  }

  /** T14: from decoder version 12 the typed decode reads the guard arm; the scan accepts it too. */
  private static void typed(String witnessSet) {
    assertDoesNotThrow(() -> DijkstraWitnessSet.requireFixedSizes(hex(witnessSet)), witnessSet);
    assertTrue(
        assertDoesNotThrow(() -> DijkstraTx.typeWitnessSet(hex(witnessSet)), witnessSet)
            .isPresent(),
        "the guard arm is typed: " + witnessSet);
  }

  // ---- (-) the defect --------------------------------------------------------------------------

  @Test
  void aScriptWithTheWrongFieldCountBesideAGuardArmIsRefused() {
    refused("a1 01 82 " + GUARD + " 83 00 " + H28 + " 00"); // [0, keyhash, extra]
    refused("a1 01 82 " + GUARD + " 83 04 05 00"); // [4, slot, extra]
    refused("a1 01 82 " + GUARD + " 83 01 80 00"); // [1, [], extra]
    refused("a1 01 82 " + GUARD + " 84 03 01 80 00"); // [3, m, [], extra]
  }

  @Test
  void aGuardArmWithTheWrongFieldCountIsRefused() {
    refused("a1 01 81 83 06 82 00 " + H28 + " 00"); // [6, credential, extra]
    refused("a1 01 81 82 01 81 83 06 82 00 " + H28 + " 00"); // the same, one level down
  }

  @Test
  void anUnknownNativeScriptTagBesideAGuardArmIsRefused() {
    refused("a1 01 82 " + GUARD + " 82 07 00");
    refused("a1 01 82 " + GUARD + " 82 01 81 82 07 00");
  }

  @Test
  void aTagBeforeASubScriptListIsRefused() {
    refused("a1 01 81 82 01 d9 0102 81 " + GUARD);
    refused("a1 01 81 83 03 01 d9 0102 81 " + GUARD);
  }

  @Test
  void aForeignTagOnTheScriptSetIsRefused() {
    refused("a1 01 d9 0103 81 " + GUARD);
  }

  @Test
  void bytesAfterTheWitnessSetAreRefused() {
    refused("a1 01 81 " + GUARD + " 00");
  }

  // ---- (+) the valid neighbours ----------------------------------------------------------------

  @Test
  void aWellFormedGuardWitnessSetIsTyped() {
    typed("a1 01 81 " + GUARD);
    typed("a1 01 82 " + GUARD + PUBKEY);
    typed("a1 01 82 " + PUBKEY + GUARD);
    typed("a1 01 81 82 06 82 01 " + H28); // a script-hash credential
    typed("a1 01 d9 0102 81 " + GUARD); // the set tag
    typed("a2 00 81 82 " + H32 + H64 + " 01 81 " + GUARD); // beside a vkey witness
  }

  @Test
  void nestedAndTimeLockScriptsBesideAGuardArmAreTyped() {
    typed("a1 01 81 82 01 82 " + GUARD + " 83 03 01 81 " + PUBKEY); // all [guard, 1 of [key]]
    typed("a1 01 82 " + GUARD + " 82 04 05"); // invalid_before
    typed("a1 01 82 " + GUARD + " 82 05 1b ffffffffffffffff"); // invalid_hereafter 2^64 - 1
    typed("a1 01 82 " + GUARD + " 83 03 20 80"); // m = -1 is an Int
    typed("a1 01 82 " + GUARD + " 82 02 80"); // any of nothing
  }

  @Test
  void theIndefiniteSpellingsAreTyped() {
    typed("a1 01 81 9f 06 82 00 " + H28 + " ff"); // the arm as an indefinite record
    typed("a1 01 9f " + GUARD + " ff"); // the set as an indefinite list
    typed("a1 01 81 82 01 9f " + GUARD + " ff"); // an indefinite sub-script list
    typed("bf 01 81 " + GUARD + " ff"); // the witness set as an indefinite map
  }

  /** A witness set with no Dijkstra novelty never reaches the scan: the typed decode judges it. */
  @Test
  void aWitnessSetWithoutANoveltyIsTypedAsBefore() {
    assertEquals(
        1,
        DijkstraTx.typeWitnessSet(hex("a1 01 81 " + PUBKEY)).orElseThrow().nativeScripts().size());
    assertThrows(
        RuntimeException.class,
        () -> DijkstraTx.typeWitnessSet(hex("a1 01 81 83 00 " + H28 + " 00")));
  }
}
