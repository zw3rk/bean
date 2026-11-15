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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Gap #102 — every phase-1 ({@link LedgerValidator}) rejection that bean's mempool can produce must
 * surface a <em>structured</em> Conway {@link ConwayApplyTxErr}, not just a text reason, so the
 * LocalTxSubmission {@code MsgRejectTx} the node sends back is a real {@code HardForkApplyTxErr}
 * the client ({@code cardano-cli}) can decode (rather than a CBOR text string that breaks it —
 * #42(B)).
 *
 * <p>Each test builds a transaction that breaks exactly one rule, asserts the {@link
 * ValidationException} carries the expected {@code ConwayApplyTxErr} subtype (with its fields), and
 * that {@link HardForkApplyTxErrCodec#encode} turns it into a CBOR <b>array</b> (major type 4), the
 * HardFork envelope — never a text string. The codec's deep byte-level golden + the exact ledger
 * Sum tags are pinned separately in {@link HardForkApplyTxErrCodecTest}; here the contract is the
 * <em>producing</em> side: the validator → structured-error mapping is wired for each cause.
 *
 * <p>Tx shapes mirror {@link LedgerValidatorTest} / {@code Phase1RejectCorpusTest} so each vector
 * trips exactly one rule.
 */
final class LedgerValidatorStructuredRejectTest {

  private static final byte[] SEED = filled(32, 0x42);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(coin));
  }

  private static WitnessSet witnessFor(byte[] txId) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    return new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))));
  }

  private static Map<Transaction.Input, UtxoEntry> utxoWith(Transaction.Input input, long coin) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, UtxoEntry.ofCoin(coin));
    return utxo;
  }

  /** Major CBOR type of the first byte (4 = array, 3 = text). */
  private static int majorType(byte[] cbor) {
    return (cbor[0] & 0xFF) >> 5;
  }

  /**
   * Asserts a rejection: the validator throws {@link ValidationException} carrying a structured
   * error of {@code type}, and that error encodes to a HardFork CBOR array (not text). Returns the
   * structured error for further field assertions.
   */
  private static <T extends ConwayApplyTxErr> T expectStructured(
      Class<T> type, org.junit.jupiter.api.function.Executable apply) {
    ValidationException ex = assertThrows(ValidationException.class, apply);
    Optional<ConwayApplyTxErr> structured = ex.structuredError();
    assertTrue(
        structured.isPresent(), "rejection must carry a structured error: " + ex.getMessage());
    T typed = assertInstanceOf(type, structured.get(), "structured error type");
    byte[] cbor = HardForkApplyTxErrCodec.encode(typed);
    assertEquals(4, majorType(cbor), "HardForkApplyTxErr must be a CBOR array, never text");
    // It must round-trip back to the same failure subtype through the decoder.
    assertTrue(
        HardForkApplyTxErrCodec.decodeFirst(cbor).filter(type::isInstance).isPresent(),
        "encoded reject reason must decode back to " + type.getSimpleName());
    return typed;
  }

  // ── UTXO failures ──────────────────────────────────────────────────────────────────────────

  @Test
  void emptyInputSetSurfacesInputSetEmpty() {
    byte[] txId = Blake2b.hash256(new byte[] {13});
    Transaction tx = new Transaction(txId, List.of(), List.of(output(1)), 0);
    LedgerValidator validator = new LedgerValidator(new HashMap<>());
    expectStructured(
        ConwayApplyTxErr.InputSetEmpty.class,
        () -> validator.applyTransaction(tx, new WitnessSet(List.of())));
  }

  @Test
  void missingInputSurfacesBadInputsUtxoWithEveryMissingInput() {
    Transaction.Input m0 = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction.Input m1 = new Transaction.Input(filled(32, 0x0B), 3);
    Transaction tx =
        new Transaction(filled(32, 0xAA), List.of(m0, m1), List.of(output(1_000_000)), 0);
    LedgerValidator validator = new LedgerValidator(Map.of());
    var bad =
        expectStructured(
            ConwayApplyTxErr.BadInputsUtxo.class,
            () -> validator.applyTransaction(tx, new WitnessSet(List.of())));
    assertTrue(
        bad.inputs().contains(m0) && bad.inputs().contains(m1), "all missing inputs reported");
  }

  @Test
  void feeBelowMinimumSurfacesFeeTooSmall() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {1});
    // minFee = 44*size + 155381; with fee 1 it is far below — FeeTooSmall.
    Transaction tx = new Transaction(txId, List.of(spent), List.of(output(900_000)), 1);
    ProtocolParams pp = new ProtocolParams(44, 155_381);
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1_000_000), pp);
    var fee =
        expectStructured(
            ConwayApplyTxErr.FeeTooSmall.class, () -> validator.requireFeeAndSize(tx, 200));
    assertEquals(1, fee.suppliedFee(), "supplied fee");
    assertTrue(fee.minFee() > fee.suppliedFee(), "min fee exceeds supplied");
  }

  @Test
  void overlargeTxSurfacesMaxTxSize() {
    ProtocolParams pp = new ProtocolParams(0, 0, 0, 0, 100); // maxTxSize 100
    LedgerValidator validator = new LedgerValidator(new HashMap<>(), pp);
    Transaction tx =
        new Transaction(
            filled(32, 0x01),
            List.of(new Transaction.Input(filled(32, 0x02), 0)),
            List.of(output(1)),
            0);
    var mx =
        expectStructured(
            ConwayApplyTxErr.MaxTxSize.class, () -> validator.requireFeeAndSize(tx, 4096));
    assertEquals(4096, mx.measured());
    assertEquals(100, mx.max());
  }

  @Test
  void outsideValidityIntervalSurfacesOutsideValidityInterval() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {2});
    // invalid_hereafter = 50; current slot 100 => expired.
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(output(1_000_000)),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(
                java.util.OptionalLong.empty(), java.util.OptionalLong.of(50)),
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            true,
            Governance.TxGovernance.EMPTY);
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1_000_000));
    var iv =
        expectStructured(
            ConwayApplyTxErr.OutsideValidityInterval.class,
            () -> validator.requireValidityInterval(tx, 100));
    assertEquals(100, iv.currentSlot());
    assertEquals(50, iv.invalidHereafter().getAsLong());
  }

  @Test
  void valueNotConservedSurfacesValueNotConserved() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    // input 1.17 ADA, output 5 ADA + fee 0.17 => produced > consumed.
    Transaction tx = new Transaction(txId, List.of(spent), List.of(output(5_000_000)), 170_000);
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1_170_000));
    var v =
        expectStructured(
            ConwayApplyTxErr.ValueNotConserved.class,
            () -> validator.applyTransaction(tx, witnessFor(txId)));
    assertEquals(1_170_000, v.consumedCoin());
    assertEquals(5_170_000, v.producedCoin());
  }

  @Test
  void valueNotConservedStaysStructuredForACoinSumAbove2Pow63() {
    // T20 / F10 ("structured payloads drop when values exceed long range"). A Coin is uint64 on
    // the wire (upstream's Coin is an unbounded Integer, and EncCBOR Integer emits a plain uint for
    // everything below 2^64), and bean holds coins as UNSIGNED longs — the u64() convention. The
    // guard that decides whether to attach the structured form must therefore admit the whole
    // uint64 range: a one-bit-too-tight "fits a SIGNED long" test silently degrades every sum in
    // [2^63, 2^64) to a text-only reject that cardano-cli cannot decode.
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {21});
    Transaction tx = new Transaction(txId, List.of(spent), List.of(output(1)), 0);
    // -1L as an unsigned coin is 2^64-1: bitLength 64, the largest value the wire can carry.
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, -1L));
    var v =
        expectStructured(
            ConwayApplyTxErr.ValueNotConserved.class,
            () -> validator.applyTransaction(tx, witnessFor(txId)));
    assertEquals(-1L, v.consumedCoin(), "2^64-1 consumed, held as an unsigned long");
    assertEquals(1L, v.producedCoin());
    // And the full uint64 survives the wire: encode -> decode is bit-exact, not saturated.
    var back =
        assertInstanceOf(
            ConwayApplyTxErr.ValueNotConserved.class,
            HardForkApplyTxErrCodec.decodeFirst(HardForkApplyTxErrCodec.encode(v)).orElseThrow());
    assertEquals(-1L, back.consumedCoin(), "the top-half coin must not be lost on the wire");
    assertEquals(1L, back.producedCoin());
  }

  @Test
  void outputBelowMinUtxoSurfacesBabbageOutputTooSmall() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {3});
    ProtocolParams pp = new ProtocolParams(0, 0, 0, 0, 0, 4_310); // coinsPerUtxoByte
    // A 1-coin output is far below the min-UTxO for its size. Input == output == 1, fee 0 so value
    // conservation holds and the min-UTxO check is the sole failure reached.
    Transaction.Output tiny =
        new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(1), 100, 0);
    Transaction tx = new Transaction(txId, List.of(spent), List.of(tiny), 0);
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1), pp);
    var small =
        expectStructured(
            ConwayApplyTxErr.BabbageOutputTooSmall.class,
            () -> validator.applyTransaction(tx, witnessFor(txId)));
    assertEquals(1, small.entries().size());
    assertEquals(1, small.entries().get(0).output().coin());
  }

  // ── UTXOW (witness) failures ─────────────────────────────────────────────────────────────────

  @Test
  void invalidVkeyWitnessSurfacesInvalidWitnesses() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {8});
    Transaction tx = new Transaction(txId, List.of(spent), List.of(output(1_000)), 0);
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] wrongSig = Ed25519.sign(SEED, Blake2b.hash256(new byte[] {99})); // signs a different id
    WitnessSet ws = new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, wrongSig)));
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1_000));
    var iw =
        expectStructured(
            ConwayApplyTxErr.InvalidWitnesses.class, () -> validator.applyTransaction(tx, ws));
    assertEquals(1, iw.vkeys().size());
    assertTrue(Arrays.equals(vkey, iw.vkeys().get(0)), "the offending vkey is reported");
  }

  @Test
  void missingRequiredSignatorySurfacesMissingSignatories() {
    // A key-locked input (payment credential = a key hash) with NO vkey witness present.
    byte[] keyHash = filled(28, 0x55);
    Credential keyCred = new Credential(false, keyHash);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, new UtxoEntry(1_000_000, keyCred, MultiAsset.EMPTY));
    byte[] txId = Blake2b.hash256(new byte[] {9});
    Transaction tx = new Transaction(txId, List.of(spent), List.of(output(1_000_000)), 0);
    LedgerValidator validator = new LedgerValidator(utxo);
    var ms =
        expectStructured(
            ConwayApplyTxErr.MissingSignatories.class,
            () -> validator.applyTransaction(tx, new WitnessSet(List.of())));
    assertEquals(1, ms.keyHashes().size());
    assertTrue(Arrays.equals(keyHash, ms.keyHashes().get(0)), "the missing key hash is reported");
  }

  // ── GOV failures ─────────────────────────────────────────────────────────────────────────────

  @Test
  void wrongProposalDepositSurfacesGovernanceProposalDepositMismatch() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {21});
    ProtocolParams pp =
        new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 100_000_000_000L);
    byte[] rewardAccount = filled(29, 0x00);
    rewardAccount[0] = (byte) 0xE0; // a key account address, testnet (network bit 0)
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(
            1, // wrong deposit (!= govActionDeposit) — but balanced so conservation passes first
            rewardAccount,
            new Governance.GovAction.InfoAction());
    // input 1_000_000 = output 999_999 + fee 0 + proposal deposit 1 (conservation holds), so the
    // deposit-mismatch is the sole failure reached.
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(output(999_999)),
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
            new Governance.TxGovernance(List.of(proposal), Map.of()));
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1_000_000), pp, 0);
    var g =
        expectStructured(
            ConwayApplyTxErr.GovernanceProposalDepositMismatch.class,
            () -> validator.applyTransaction(tx, witnessFor(txId)));
    assertEquals(1, g.provided());
    assertEquals(100_000_000_000L, g.required());
  }
}
