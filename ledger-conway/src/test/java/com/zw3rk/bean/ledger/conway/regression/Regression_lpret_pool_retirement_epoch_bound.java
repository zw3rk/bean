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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * <b>L-PRET</b> — a {@code pool_retirement} certificate's declared epoch was never bounded.
 *
 * <p>cardano-ledger's POOL rule (Shelley {@code Rules/Pool.hs poolDelegationTransition}, which
 * Conway's CERT rule reuses unchanged) requires
 *
 * <pre>{@code cepoch < e && e <= cepoch + eMax}</pre>
 *
 * and raises {@code StakePoolRetirementWrongEpochPOOL} otherwise. bean checked neither half:
 * {@code ProtocolParams} carried no {@code eMax} at all (Conway pparams index <b>7</b> — index 8 is
 * {@code nOpt}), and {@code LedgerState.applyStakeCerts} scheduled whatever epoch the certificate
 * named.
 *
 * <p><b>What that costs.</b> {@code (4, poolId, 0)} is wire-legal and needs only the pool's own
 * cold key. bean accepted it; the next boundary's {@code reapRetiredPools} reaps at {@code
 * retiring <= newEpoch}, so the pool was dropped and every delegation to it cleared. The network
 * rejected the transaction, so on chain the pool stays registered — bean's {@code nesPd} and its σ
 * denominator diverge two epochs later, with no error anywhere. On the admission side bean packs
 * and forges a transaction every stock node refuses.
 *
 * <p><b>Fail-open where the context is unknown (#156).</b> The bound binds only when all three of
 * its inputs are present: a wired slot → epoch map, a positive {@code eMax}, and a known slot. Any
 * missing one leaves the rule inert — {@link #withoutAnEpochScheduleNothingIsRejected} and {@link
 * #withoutAnEnactedEMaxNothingIsRejected} pin that, because a tightening whose context is not
 * established must accept, not guess. Inside the bound there is no false-reject room: it is
 * upstream's predicate verbatim over the enacted {@code eMax} and the epoch of the very slot the
 * transaction is judged at, so a certificate the network accepted satisfies it by construction.
 */
final class Regression_lpret_pool_retirement_epoch_bound {

  /** Mainnet/preprod/preview all run eMax = 18. */
  private static final long E_MAX = 18;

  /** Preview's schedule: no Byron prefix, 86 400-slot epochs from genesis. */
  private static final long EPOCH_LENGTH = 86_400;

  /** A slot in the middle of epoch 500. */
  private static final long SLOT = 500 * EPOCH_LENGTH + 17;

  private static final long CURRENT_EPOCH = 500;

  private static final byte[] POOL_ID = filled(28, 0xA7);

  // ---- (−) the two halves of the bound ----------------------------------------------------------

  @Test
  void retiringInThePastIsRejected() {
    // (4, poolId, 0): the cheapest form of the attack — bean reaped the pool at the very next
    // boundary and cleared every delegation to it.
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> followBlockRetiring(0),
            "cepoch < e is the lower half of the POOL bound");
    ConwayApplyTxErr.StakePoolRetirementWrongEpoch structured =
        assertInstanceOf(
            ConwayApplyTxErr.StakePoolRetirementWrongEpoch.class,
            rejected.structuredError().orElse(null),
            "the N2C reject must be the real POOL error, not a text string");
    assertEquals(CURRENT_EPOCH, structured.currentEpoch());
    assertEquals(0, structured.declaredEpoch());
    // HC27: upstream's ltExpected is limitEpoch = cEpoch + eMax (Shelley/Rules/Pool.hs:309-321),
    // not one above it; this assertion pinned the old +1.
    assertEquals(CURRENT_EPOCH + E_MAX, structured.firstInvalidEpoch());
  }

  @Test
  void retiringInTheCurrentEpochIsRejected() {
    // The lower bound is STRICT: e == cepoch is already too late to announce.
    assertThrows(
        ValidationException.class,
        () -> followBlockRetiring(CURRENT_EPOCH),
        "cepoch < e, strictly — retiring at the current epoch is rejected upstream");
  }

  @Test
  void retiringBeyondEMaxIsRejected() {
    assertThrows(
        ValidationException.class,
        () -> followBlockRetiring(CURRENT_EPOCH + E_MAX + 1),
        "e <= cepoch + eMax is the upper half of the POOL bound");
  }

  @Test
  void beyondEMaxCarriesUpstreamsLimitEpochOnTheWire() {
    // HC27 (-): one epoch past eMax. Upstream encodes [1, gtExpected=cEpoch, ltSupplied=e,
    // ltExpected=limitEpoch] with limitEpoch = cEpoch + eMax (Shelley/Rules/Pool.hs:157-162,
    // :309-321 at a8202cd7f3); bean wrote cEpoch + eMax + 1 in the last word.
    ValidationException rejected =
        assertThrows(
            ValidationException.class, () -> followBlockRetiring(CURRENT_EPOCH + E_MAX + 1));
    ConwayApplyTxErr failure = rejected.structuredError().orElseThrow();
    assertEquals(
        new ConwayApplyTxErr.StakePoolRetirementWrongEpoch(
            CURRENT_EPOCH, CURRENT_EPOCH + E_MAX + 1, CURRENT_EPOCH + E_MAX),
        failure);
    // The POOL array on the wire: [1, 500, 519, 518].
    byte[] wire =
        com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec.encodePoolFailure(
            failure, com.zw3rk.bean.ledger.conway.LeiosPrototype.NONE);
    assertEquals("84011901f4190207190206", java.util.HexFormat.of().formatHex(wire));
    // (+) and bean's own decoder reads the identical wire word back unchanged.
    assertEquals(
        failure,
        com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec.decodePoolFailure(
                wire, com.zw3rk.bean.ledger.conway.LeiosPrototype.NONE)
            .orElseThrow());
  }

  @Test
  void admissionRefusesTheSameCertificate() {
    // The mempool-facing entry point: without it bean admits, diffuses and packs a certificate the
    // network refuses.
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> validator(E_MAX, true).requirePoolRetirementEpoch(txRetiring(0), SLOT),
            "admission must bind the same bound the follow path does");
    assertTrue(
        rejected.getMessage().contains("StakePoolRetirementWrongEpochPOOL"),
        rejected.getMessage());
  }

  // ---- (+) every canonical retirement still passes -----------------------------------------------

  @Test
  void theNextEpochIsAccepted() {
    // The tightest legal announcement: cepoch + 1. This is what an ordinary operator submits.
    assertDoesNotThrow(
        () -> followBlockRetiring(CURRENT_EPOCH + 1),
        "the first legal epoch must still be followed");
  }

  @Test
  void exactlyEMaxAheadIsAccepted() {
    // The upper bound is INCLUSIVE — the rule decides acceptance at one epoch, so the boundary is
    // pinned rather than left to inspection.
    assertDoesNotThrow(
        () -> followBlockRetiring(CURRENT_EPOCH + E_MAX),
        "e <= cepoch + eMax is inclusive; rejecting this would be the false reject");
  }

  @Test
  void aTransactionWithNoRetirementIsUntouched() {
    assertDoesNotThrow(() -> followBlock(Certificates.NONE), "no pool_retirement, no bound");
  }

  // ---- (+) fail-open wherever the context is missing ----------------------------------------------

  @Test
  void withoutAnEpochScheduleNothingIsRejected() {
    // An unwired composition root (a tool, a test, an unnamed network) must accept exactly what it
    // accepted before. The worst a missing map can do is leave the rule off.
    ConwayBlockBody.BlockTransaction blockTx = blockTxRetiring(0);
    assertDoesNotThrow(
        () -> validator(E_MAX, /* wireEpochs= */ false).applyBlockTransaction(blockTx, SLOT));
  }

  @Test
  void withoutAnEnactedEMaxNothingIsRejected() {
    // eMax = 0 is "unset", the same posture keyDeposit / govActionDeposit / drepDeposit take.
    ConwayBlockBody.BlockTransaction blockTx = blockTxRetiring(0);
    assertDoesNotThrow(() -> validator(0, true).applyBlockTransaction(blockTx, SLOT));
  }

  @Test
  void withoutAKnownSlotNothingIsRejected() {
    // The no-slot overload of applyBlockTransaction (used where the containing block's slot is not
    // threaded) cannot resolve an epoch, so it cannot bound one.
    ConwayBlockBody.BlockTransaction blockTx = blockTxRetiring(0);
    assertDoesNotThrow(() -> validator(E_MAX, true).applyBlockTransaction(blockTx));
    assertDoesNotThrow(
        () -> validator(E_MAX, true).requirePoolRetirementEpoch(txRetiring(0), -1L),
        "a negative slot means unknown, exactly as requireValidityInterval reads it");
  }

  @Test
  void theDecodedEMaxIsIndexSevenNotEight() {
    // The review named pparams key 8; 8 is nOpt. Pinned here because getting it wrong would bound
    // retirements against the desired-pool-count (500 on mainnet) — a silent over-acceptance.
    ProtocolParams pp = pparams(E_MAX);
    assertEquals(E_MAX, pp.eMax(), "eMax is Conway pparams index 7");
  }

  // ---- harness ------------------------------------------------------------------------------------

  private static void followBlockRetiring(long retirementEpoch) {
    validator(E_MAX, true).applyBlockTransaction(blockTxRetiring(retirementEpoch), SLOT);
  }

  private static void followBlock(Certificates certs) {
    validator(E_MAX, true).applyBlockTransaction(blockTx(tx(certs)), SLOT);
  }

  private static ConwayBlockBody.BlockTransaction blockTxRetiring(long retirementEpoch) {
    return blockTx(txRetiring(retirementEpoch));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx,
        new byte[100],
        new WitnessSet(List.of()),
        new byte[10],
        null,
        /* valid= */ true);
  }

  private static Transaction txRetiring(long retirementEpoch) {
    return tx(
        new Certificates(0, 0, false, 0, 0, List.of(new Cert.PoolRetire(POOL_ID, retirementEpoch))));
  }

  /** A balanced, fee-free, witness-free transaction carrying {@code certs}. */
  private static Transaction tx(Certificates certs) {
    return new Transaction(
        Blake2b.hash256(new byte[] {0x4E}),
        List.of(SPENT),
        List.of(output(FUNDED)),
        0,
        0,
        0,
        certs,
        new Transaction.Collateral(List.of(), null, 0));
  }

  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0x02), 0);

  private static final long FUNDED = 10_000_000L;

  private static LedgerValidator validator(long eMax, boolean wireEpochs) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(FUNDED));
    LedgerValidator v = new LedgerValidator(utxo, pparams(eMax));
    if (wireEpochs) {
      v.setEpochOfSlot(slot -> slot / EPOCH_LENGTH); // the Preview/leios schedule
    }
    return v;
  }

  private static ProtocolParams pparams(long eMax) {
    return new ProtocolParams(
        0, // minFeeA — the fee rule is not what this test is about
        0, // minFeeB
        0, // keyDeposit
        0, // poolDeposit
        0, // maxTxSize
        0, // coinsPerUtxoByte
        Ratio.ZERO, // minFeeRefScriptCostPerByte
        0, // collateralPercentage
        0, // maxValSize
        0, // maxCollateralInputs
        0, // maxTxExUnitsMem
        0, // maxTxExUnitsSteps
        0, // govActionDeposit
        null, // costModels
        Ratio.ZERO, // priceMem
        Ratio.ZERO, // priceSteps
        0, // maxBlockBodySize
        0, // maxBlockExUnitsMem
        0, // maxBlockExUnitsSteps
        0, // drepDeposit
        eMax);
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(coin));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
