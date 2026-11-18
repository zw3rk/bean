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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * RV3 review N3-1: the N2C reject envelope for {@code DisallowedProposalDuringBootstrap} carries
 * the refused {@code ProposalProcedure}, as upstream's does.
 *
 * <p>cardano-ledger {@code a8202cd7f3}: {@code ConwayGovPredFailure} encodes {@code
 * DisallowedProposalDuringBootstrap proposal -> Sum DisallowedProposalDuringBootstrap 12 !> To
 * proposal} and decodes it with {@code SumD … <! From} ({@code Conway/Rules/Gov.hs:205, 249,
 * 285-286}); LEDGER wraps it as {@code ConwayGovFailure x -> Sum … 3 !> To x} ({@code
 * Conway/Rules/Ledger.hs:249}); the procedure is {@code Rec ProposalProcedure !> To pProcDeposit !>
 * To pProcReturnAddr !> To pProcGovAction !> To pProcAnchor} ({@code
 * Conway/Governance/Procedures.hs:574-581}). Bean wrote GOV {@code [12]} with no argument, which a
 * client cannot decode; dead before RV3, reachable after it.
 *
 * <p>The golden vectors are hand-built from the Conway CDDL: each {@code proposal_procedure} is
 * decoded into bean's typed form and re-encoded; the result must equal the stock node's encoding of
 * the original bytes ({@link StockShapes#proposalProcedure}).
 */
final class Regression_rv3_disallowed_proposal_envelope_carries_the_procedure {

  private static final HexFormat HEX = HexFormat.of();

  /** 100 000 ada, {@code 1b 000000174876e800}. */
  private static final String DEPOSIT = "1b000000174876e800";

  /** A testnet key reward account, {@code 581d e0 11×28}. */
  private static final String RETURN = "581de0" + "11".repeat(28);

  /** {@code anchor = ["https://a.example", 0xaa×32]}. */
  private static final String ANCHOR =
      "82" + "71" + hex("https://a.example") + "5820" + "aa".repeat(32);

  private static String hex(String text) {
    return HEX.formatHex(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  /** {@code [deposit, reward_account, gov_action, anchor]}. */
  private static byte[] procedure(String govAction) {
    return HEX.parseHex("84" + DEPOSIT + RETURN + govAction + ANCHOR);
  }

  /** One wire vector per gov_action kind (Conway CDDL tags 0..6). */
  private static Map<String, String> vectors() {
    Map<String, String> v = new LinkedHashMap<>();
    v.put("ParameterChange", "8400" + "f6" + "a100182c" + "f6"); // {0: 44}
    v.put("HardForkInitiation", "8301" + "f6" + "820a00"); // [10, 0]
    v.put(
        "TreasuryWithdrawals", // two accounts, written out of order: the stock map sorts them
        "8302"
            + "a2"
            + "581de0"
            + "33".repeat(28)
            + "1a000f4240"
            + "581de0"
            + "22".repeat(28)
            + "1a001e8480"
            + "f6");
    v.put("NoConfidence", "8203" + "825820" + "44".repeat(32) + "01");
    v.put(
        "UpdateCommittee",
        "8504"
            + "f6"
            + "d9010281" // #6.258 [ [0, h] ]
            + "8200581c"
            + "55".repeat(28)
            + "a1"
            + "8200581c"
            + "66".repeat(28)
            + "19012c" // epoch 300
            + "d81e820102"); // 1/2
    v.put("NewConstitution", "8305" + "f6" + "82" + ANCHOR + "f6");
    v.put("InfoAction", "8106");
    return v;
  }

  private static byte[] stock(byte[] raw) {
    return StockCbor.reencode(StockShapes.proposalProcedure(LeiosPrototype.active()), raw);
  }

  /** Bean's typed procedure re-encodes to the stock node's bytes, for every kind. */
  @Test
  void theTypedProcedureEncodesAsTheStockNodeDoes() {
    vectors()
        .forEach(
            (name, action) -> {
              byte[] raw = procedure(action);
              Governance.ProposalProcedure typed =
                  Governance.decodeProposalProcedure(new CborReader(MemorySegment.ofArray(raw)));
              assertArrayEquals(stock(raw), ConwayEncoders.proposalProcedure(typed), name);
            });
  }

  /** The canonical InfoAction procedure, byte for byte. */
  @Test
  void theInfoActionProcedureIsByteExact() {
    byte[] raw = procedure("8106");
    Governance.ProposalProcedure typed =
        Governance.decodeProposalProcedure(new CborReader(MemorySegment.ofArray(raw)));
    assertEquals(HEX.formatHex(raw), HEX.formatHex(ConwayEncoders.proposalProcedure(typed)));
  }

  /**
   * The envelope: {@code [[6, [[3, [12, proposal_procedure]]]]]} — Right, the Conway era index, one
   * LEDGER failure {@code ConwayGovFailure (3)}, GOV {@code DisallowedProposalDuringBootstrap (12)}
   * with its argument — and its decode returns the same procedure.
   */
  @Test
  void theEnvelopeCarriesTheProcedureAndRoundTrips() {
    byte[] proposal = procedure("8203" + "825820" + "44".repeat(32) + "01");
    byte[] envelope =
        HardForkApplyTxErrCodec.encode(
            List.of(new ConwayApplyTxErr.DisallowedProposalDuringBootstrap(proposal)));
    assertEquals("81820681" + "8203" + "820c" + HEX.formatHex(proposal), HEX.formatHex(envelope));
    ConwayApplyTxErr.DisallowedProposalDuringBootstrap decoded =
        assertInstanceOf(
            ConwayApplyTxErr.DisallowedProposalDuringBootstrap.class,
            HardForkApplyTxErrCodec.decodeFirst(envelope).orElseThrow());
    assertArrayEquals(proposal, decoded.proposal());
  }

  /** The validator's refusal carries the procedure it refused, in the stock encoding. */
  @Test
  void theRefusalCarriesTheRefusedProcedure() {
    byte[] raw = procedure("8203" + "f6");
    Governance.ProposalProcedure typed =
        Governance.decodeProposalProcedure(new CborReader(MemorySegment.ofArray(raw)));
    Transaction.Input in = new Transaction.Input(new byte[32], 0);
    Transaction tx =
        new Transaction(
            com.zw3rk.bean.crypto.Blake2b.hash256(new byte[] {0x12}),
            List.of(in),
            List.of(),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            true,
            new Governance.TxGovernance(List.of(typed), Map.of()));
    Map<Transaction.Input, UtxoEntry> utxo = new java.util.HashMap<>();
    utxo.put(in, UtxoEntry.ofCoin(100_000_000_000L)); // pays the proposal deposit
    LedgerValidator v = new LedgerValidator(utxo, new ProtocolParams(0, 0));
    v.setProtocolMajor(9);
    v.beginBlock();
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                v.applyBlockTransaction(
                    new ConwayBlockBody.BlockTransaction(
                        tx, new byte[1], new WitnessSet(List.of()), new byte[1], null, true),
                    10));
    ConwayApplyTxErr.DisallowedProposalDuringBootstrap err =
        assertInstanceOf(
            ConwayApplyTxErr.DisallowedProposalDuringBootstrap.class,
            refused.structuredError().orElseThrow());
    assertArrayEquals(stock(raw), err.proposal());
  }
}
