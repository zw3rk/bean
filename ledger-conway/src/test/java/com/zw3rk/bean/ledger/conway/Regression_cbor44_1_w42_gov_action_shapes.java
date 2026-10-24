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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * CBOR44-1: on a W42 network the governance shapes read the parameter-update map with the
 * generation-aware {@link StockShapes#pparamsUpdate}, so a parameter-change proposal carrying the
 * Leios tags 49-56 canonicalizes instead of falling back to raw wire bytes (the OSet
 * duplicate-join) or throwing {@code IllegalArgumentException} (the {@code GetProposals} reply).
 *
 * <p>(-) cases fail before the fix and pass after; (+) cases hold on both.
 */
final class Regression_cbor44_1_w42_gov_action_shapes {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code {49: 100}} in canonical form (tag 49 is {@code perasMinCandidateBlockAge}). */
  private static final byte[] UPDATE_CANONICAL = HEX.parseHex("a118311864");

  /** {@code {49: 100}} with the value in 8-byte width: the same value, another spelling. */
  private static final byte[] UPDATE_WIDE = HEX.parseHex("a118311b0000000000000064");

  @BeforeEach
  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** {@code [deposit, reward_account, [0, nil, update, nil], [url, hash]]}. */
  private static byte[] procedure(byte[] ppUpdate) {
    byte[] rewardAccount = filled(29, 0x00);
    rewardAccount[0] = (byte) 0xE1;
    return new CborWriter()
        .writeArrayHeader(4)
        .writeUInt(1_000_000L)
        .writeBytes(rewardAccount)
        .writeArrayHeader(4)
        .writeUInt(0)
        .writeNull()
        .writeEncoded(ppUpdate)
        .writeNull()
        .writeArrayHeader(2)
        .writeText("https://example.com")
        .writeBytes(filled(32, 0x02))
        .toByteArray();
  }

  /** {@code [id, {}, {}, {}, procedure, proposedIn, expiresAfter]}. */
  private static byte[] govActionState(byte[] proc) {
    return new CborWriter()
        .writeArrayHeader(7)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0xAB))
        .writeUInt(0)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeEncoded(proc)
        .writeUInt(600)
        .writeUInt(606)
        .toByteArray();
  }

  private static CborReader reader(byte[] b) {
    return new CborReader(MemorySegment.ofArray(b));
  }

  /** (-) A W42 proposal carrying tag 49 re-encodes to one canonical spelling. */
  @Test
  void w42ProposalWithLeiosTagCanonicalizes() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    byte[] canonical = procedure(UPDATE_CANONICAL);
    assertArrayEquals(
        canonical,
        StockCbor.reencode(StockShapes.proposalProcedure(LeiosPrototype.W42), canonical));
    assertArrayEquals(
        canonical,
        StockCbor.reencode(
            StockShapes.proposalProcedure(LeiosPrototype.W42), procedure(UPDATE_WIDE)));
  }

  /** (-) Two spellings of one W42 proposal join as duplicates in the verdict OSet. */
  @Test
  void w42DuplicateProposalsDetected() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    byte[] body =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(20)
            .writeArrayHeader(2)
            .writeEncoded(procedure(UPDATE_CANONICAL))
            .writeEncoded(procedure(UPDATE_WIDE))
            .toByteArray();
    TxFieldRefused refused =
        assertThrows(
            TxFieldRefused.class, () -> Governance.fromTxBody(body, Governance.Rules.verdict(9)));
    assertTrue(refused.getMessage().contains("twice"), refused.getMessage());
  }

  /** (-) A W42 {@code GovActionState} holding the proposal re-encodes. */
  @Test
  void w42GovActionStateReencodes() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    byte[] canonical = govActionState(procedure(UPDATE_CANONICAL));
    assertArrayEquals(
        canonical, StockCbor.reencode(StockShapes.govActionState(LeiosPrototype.W42), canonical));
    assertArrayEquals(
        canonical,
        StockCbor.reencode(
            StockShapes.govActionState(LeiosPrototype.W42),
            govActionState(procedure(UPDATE_WIDE))));
  }

  /** (+) Off W42 the same proposal is still refused (the new arm is W42-only). */
  @Test
  void preW42ProposalWithLeiosTagRefused() {
    for (LeiosPrototype generation :
        new LeiosPrototype[] {LeiosPrototype.NONE, LeiosPrototype.W36}) {
      assertThrows(
          CborException.class,
          () ->
              StockCbor.reencode(
                  StockShapes.proposalProcedure(generation), procedure(UPDATE_CANONICAL)),
          generation.toString());
    }
  }

  /** (+) A tag-48 proposal canonicalizes at every generation (no behaviour change). */
  @Test
  void tag48ProposalCanonicalizesAtEveryGeneration() {
    byte[] update = new CborWriter().writeMapHeader(1).writeUInt(48).writeUInt(7).toByteArray();
    byte[] canonical = procedure(update);
    for (LeiosPrototype generation :
        new LeiosPrototype[] {
          LeiosPrototype.NONE, LeiosPrototype.W36, LeiosPrototype.W42,
        }) {
      LeiosPrototype.resetForTesting();
      LeiosPrototype.arm(generation);
      assertArrayEquals(
          canonical,
          StockCbor.reencode(StockShapes.proposalProcedure(generation), canonical),
          generation.toString());
    }
    List<Governance.ProposalProcedure> ps =
        Governance.decodeProposalProcedures(reader(canonicalList(canonical)));
    assertEquals(1, ps.size());
  }

  private static byte[] canonicalList(byte[] proc) {
    return new CborWriter().writeArrayHeader(1).writeEncoded(proc).toByteArray();
  }
}
