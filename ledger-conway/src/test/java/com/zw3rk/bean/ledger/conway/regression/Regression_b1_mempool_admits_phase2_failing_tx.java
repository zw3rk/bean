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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>B1</b> (node-gym QUAD-CLIENT-B1): a valid Conway phase-2-failing transaction
 * submitted with {@code is_valid = false} must be admitted to the mempool, held invalid, diffused
 * with the flag intact, and forged with its index in {@code invalid_transactions} — exactly what
 * cardano-node, amaru and dingo do, and what bean refused with {@code DecoderFailure
 * (LocalTxSubmission / mempool)}.
 *
 * <p>The exact artifact is tx {@code 84066014...e96957be} ({@code docs/replays/B1/repro-b1.jsonl}):
 * a 4-element standalone {@code [body, witness_set, 0xf4, null]} spending a Plutus V3
 * {@code always_fail} script UTxO with valid collateral, {@code collateral_return} (key 16),
 * {@code total_collateral} (key 17), a redeemer and a {@code script_data_hash} (key 11).
 *
 * <p>Upstream semantics (cardano-ledger Alonzo {@code Utxos.hs}): the mempool runs UTXOS with the
 * submitted {@code IsValid} and answers a mismatch with {@code ValidationTagMismatch} — a declared
 * false whose scripts genuinely fail is the collateral case (admitted, held {@code valid=false});
 * a declared false whose scripts pass, that runs no scripts, or whose collateral is
 * missing/invalid/insufficient is refused. That last clause is the M-ISVALID direction and stays
 * closed: a mismatch is never stored, so the forge can never self-orphan on a peer's byte.
 */
final class Regression_b1_mempool_admits_phase2_failing_tx {

  private static final HexFormat HEX = HexFormat.of();

  // The exact B1 standalone transaction (348 bytes, [body, wits, 0xf4, null]).
  private static final String B1_HEX =
      "84a700d9010281825820d4266f8c1173451910ee8976356546953e866a92abdddb7990ee140cd6f57c080001"
          + "8182581d60c48d4b9b908b82fafa40561b4aa8c150486b33ad656da348a19f82f11a004c4b40021a00061a800b5"
          + "82018855bfae36bf4401cc1c4d59ebf337f1291dc518be6c9b8a02f30cabf17960f0dd9010281825820481a99062"
          + "7ad7e24cb9d75bc6637944e3e44a5d8275aa278edf47a7f7a675dfd001082581d60c48d4b9b908b82fafa40561b4a"
          + "a8c150486b33ad656da348a19f82f11b000000e8d498db00111a000c3500a300d9010281825820bffa8d0f205e09a04"
          + "362792f49cb44f1e43c9b8ff19f96783b3579fd6be08daf584018987a5289d8245da440cff010c0e7143befd13327639"
          + "647eef2c8fd9b9e511442697ee379c924bb98c56b1057383ec46be36159531e8e03cc91f4a8ac610a0105a1820000820"
          + "082194e201a000f424007d9010281454401010061f4f6";

  private static final String B1_TXID =
      "8406601458f98741bc5623c802a477620a1b163d6bb9f4701bfc53a7e96957be";

  private static final long MIN_FEE = 1_000L;
  private static final long MAX_MEM = 14_000_000L;
  private static final long MAX_STEPS = 10_000_000_000L;
  private static final long MAX_BYTES = 1 << 20;

  /** Fails whenever it runs. */
  private static final String FAILING = "(program 1.0.0 (lam ctx (error)))";

  /** Succeeds at once. */
  private static final String PASSING = "(program 1.0.0 (lam ctx (con unit ())))";

  private static byte[] b1() {
    return HEX.parseHex(B1_HEX);
  }

  private static ProtocolParams params() {
    return new ProtocolParams(0, MIN_FEE, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, MAX_MEM, MAX_STEPS);
  }

  private static Mempool fullValidation(Map<Transaction.Input, UtxoEntry> utxo) {
    Mempool mempool = new Mempool(new HashMap<>(utxo), params(), -1, MAX_BYTES);
    mempool.setPhase2Enforce(true);
    return mempool;
  }

  private static WitnessSet.PlutusScript v3(String program) {
    UplcAst.Program parsed = UplcParser.toDeBruijn(UplcParser.parse(program));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3,
        new CborWriter().writeBytes(UplcFlatEncoder.encode(parsed)).toByteArray());
  }

  // ---- the exact B1 artifact --------------------------------------------------------

  @Test
  void exactB1BytesDecodeWithoutDecoderFailure() {
    byte[] standalone = b1();
    assertEquals((byte) 0x84, standalone[0], "a definite 4-element standalone envelope");
    assertEquals((byte) 0xF4, standalone[standalone.length - 2], "is_valid = false (0xf4)");

    Mempool.Tx decoded = Mempool.Tx.decode(standalone);
    assertFalse(decoded.valid(), "the flag decodes verbatim, no DecoderFailure");
    assertEquals(
        B1_TXID,
        HEX.formatHex(decoded.transaction().txId()),
        "Blake2b-256 of the body is the reported txid");
    assertEquals(1, decoded.witnessSet().plutusV3Scripts().size(), "one Plutus V3 script");
    assertFalse(decoded.witnessSet().redeemers().isEmpty(), "a redeemer is present");
    assertFalse(
        decoded.transaction().collateral().inputs().isEmpty(), "a collateral input is present");
    assertTrue(
        decoded.transaction().collateral().returnOutput() != null, "collateral_return is present");
  }

  @Test
  void exactB1IsAdmittedHeldInvalidAndDiffusedVerbatim() {
    byte[] standalone = b1();
    Mempool.Tx decoded = Mempool.Tx.decode(standalone);
    Transaction body = decoded.transaction();
    Transaction.Input spend = body.inputs().get(0);
    Transaction.Input collateral = body.collateral().inputs().get(0);
    byte[] scriptHash =
        decoded.witnessSet().plutusV3Scripts().get(0).scriptHash();

    // Conservation: the funding input covers outputs + fee; the collateral input covers
    // collateral_return + total_collateral (1_000_000_000_000 = 999_999_200_000 + 800_000).
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        spend,
        new UtxoEntry(5_400_000L, Credential.scriptHash(scriptHash), MultiAsset.EMPTY));
    utxo.put(collateral, UtxoEntry.ofCoin(1_000_000_000_000L));
    Mempool mempool = fullValidation(utxo);
    // The declared script_data_hash binds the testnet's own cost models, which this test does
    // not reproduce; phase-2 still runs (and fails) with the test cost models, which is what
    // the flag match turns on. A synthetic test below covers integrity end to end.
    mempool.setScriptIntegrityEnforce(false);

    Mempool.Result result = mempool.admit(standalone);
    assertInstanceOf(
        Mempool.Accepted.class,
        result,
        () ->
            "a valid phase-2-failing tx with is_valid=false is admitted (cardano-node 202), got: "
                + (result instanceof Mempool.Rejected rejected ? rejected.reason() : result));

    assertEquals(1, mempool.snapshot().size(), "exactly one tx held");
    Mempool.Tx held = mempool.snapshot().get(0);
    assertFalse(held.valid(), "held invalid, not laundered to valid");
    assertArrayEquals(
        standalone,
        held.standaloneCbor().orElseThrow(),
        "the diffused N2N standalone CBOR preserves is_valid=false byte-for-byte");

    List<RawTx> forgeInputs = mempool.bodyTxs();
    assertEquals(1, forgeInputs.size(), "the admitted invalid tx is a forge input");
    assertFalse(forgeInputs.get(0).valid(), "it carries valid=false into invalid_transactions");

    // The overlay consumed the collateral, not the regular inputs: re-spending the collateral
    // is refused (BadInputsUTxO), while the funding input is still unspent.
    Mempool.Rejected collateralRespend =
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(transferSpending(collateral, 1_000_000_000_000L)),
            "the consumed collateral input no longer resolves");
    assertInstanceOf(
        ConwayApplyTxErr.MempoolFailure.class,
        collateralRespend.structured().orElseThrow(),
        () ->
            "a collateral double-spend reports MempoolFailure (all inputs spent), got: "
                + collateralRespend.reason());
    // The regular input is locked by the always_fail V3 script, so a key-only spend fails witness
    // validation — crucially NOT BadInputsUtxo / MempoolFailure ("All inputs are spent"), proving
    // the invalid tx left its regular input unspent in the mempool UTxO view.
    Mempool.Rejected spendProbe =
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(transferSpending(spend, 5_400_000L)),
            "a key-only spend of the script-locked regular input fails witness validation");
    assertFalse(
        spendProbe.structured().orElse(null) instanceof ConwayApplyTxErr.MempoolFailure
            || spendProbe.structured().orElse(null) instanceof ConwayApplyTxErr.BadInputsUtxo,
        () ->
            "the regular input of an invalid tx stays unspent (must not report missing/spent), got: "
                + spendProbe.reason());
  }

  @Test
  void exactB1SurvivesRevalidationAndDropsWhenCollateralIsSpent() {
    Mempool mempool = b1Mempool();
    Mempool.Result first = mempool.admit(b1());
    assertInstanceOf(
        Mempool.Accepted.class,
        first,
        () ->
            "B1 admits, got: "
                + (first instanceof Mempool.Rejected rejected ? rejected.reason() : first));

    // A new tip carrying the same UTxO keeps the invalid tx: phase-2 still fails, collateral
    // still resolves.
    mempool.revalidate(new HashMap<>(b1Utxo()));
    assertEquals(1, mempool.snapshot().size(), "a genuine invalid tx survives revalidation");
    assertFalse(mempool.snapshot().get(0).valid(), "still held invalid");

    // A tip that spent the collateral drops it: the collateral case no longer resolves.
    Map<Transaction.Input, UtxoEntry> spent = new HashMap<>(b1Utxo());
    Mempool.Tx decoded = Mempool.Tx.decode(b1());
    spent.remove(decoded.transaction().collateral().inputs().get(0));
    mempool.revalidate(spent);
    assertEquals(0, mempool.snapshot().size(), "an invalid tx whose collateral is gone drops");
  }

  private static Map<Transaction.Input, UtxoEntry> b1Utxo() {
    Mempool.Tx decoded = Mempool.Tx.decode(b1());
    Transaction body = decoded.transaction();
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        body.inputs().get(0),
        new UtxoEntry(
            5_400_000L,
            Credential.scriptHash(
                decoded.witnessSet().plutusV3Scripts().get(0).scriptHash()),
            MultiAsset.EMPTY));
    utxo.put(body.collateral().inputs().get(0), UtxoEntry.ofCoin(1_000_000_000_000L));
    return utxo;
  }

  private static Mempool b1Mempool() {
    Mempool mempool = fullValidation(b1Utxo());
    mempool.setScriptIntegrityEnforce(false);
    return mempool;
  }

  /** A script-free transfer spending {@code in}'s full coin (fee 0, empty witnesses). */
  private static byte[] transferSpending(Transaction.Input in, long coin) {
    return transferSpending(in, coin, true);
  }

  /** As {@link #transferSpending(Transaction.Input, long)} with an explicit flag. */
  private static byte[] transferSpending(Transaction.Input in, long coin, boolean valid) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeEncoded(inputs(in))
            .writeUInt(1)
            .writeEncoded(outputs(out(coin - MIN_FEE)))
            .writeUInt(2)
            .writeUInt(MIN_FEE)
            .toByteArray();
    return standalone(body, new CborWriter().writeMapHeader(0).toByteArray(), valid);
  }

  // ---- synthetic flag-match matrix --------------------------------------------------

  /** A failing script under is_valid=false is the collateral case: admitted, held invalid. */
  @Test
  void failingScriptWithFalseIsAdmittedHeldInvalid() {
    WitnessSet.PlutusScript script = v3(FAILING);
    Transaction.Input in = input(0x10, 0);
    Transaction.Input collateral = input(0x1C, 0);
    Mempool mempool = fullValidation(plutusUtxo(script, in, collateral));

    assertInstanceOf(
        Mempool.Accepted.class,
        mempool.admit(plutusTx(in, collateral, script, false)),
        "a genuinely failing script with is_valid=false is admitted");
    assertEquals(1, mempool.snapshot().size());
    assertFalse(mempool.snapshot().get(0).valid(), "held invalid");
    List<RawTx> forgeInputs = mempool.bodyTxs();
    assertEquals(1, forgeInputs.size(), "it is a forge input");
    assertFalse(forgeInputs.get(0).valid(), "carrying valid=false for invalid_transactions");
    byte[] stored = mempool.snapshot().get(0).standaloneCbor().orElseThrow();
    assertEquals((byte) 0x84, stored[0], "stored as the Conway 4-element envelope");
    assertEquals((byte) 0xF4, stored[stored.length - 2], "the diffused flag stays false");
  }

  /** A passing script under is_valid=false is PassedUnexpectedly: refused, never held. */
  @Test
  void passingScriptWithFalseIsRejectedPassedUnexpectedly() {
    WitnessSet.PlutusScript script = v3(PASSING);
    Transaction.Input in = input(0x20, 0);
    Transaction.Input collateral = input(0x2C, 0);
    Mempool mempool = fullValidation(plutusUtxo(script, in, collateral));

    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(plutusTx(in, collateral, script, false)),
            "a passing script with is_valid=false is a tag mismatch");
    ConwayApplyTxErr.ValidationTagMismatch mismatch =
        assertInstanceOf(
            ConwayApplyTxErr.ValidationTagMismatch.class,
            rejected.structured().orElseThrow(),
            () -> "structured PassedUnexpectedly, got: " + rejected.reason());
    assertFalse(mismatch.declaredValid(), "the declared tag travels in the error");
    assertTrue(mismatch.failures().isEmpty(), "PassedUnexpectedly carries no failures");
    assertTrue(rejected.reason().contains("is_valid=false"), rejected.reason());
    assertEquals(0, mempool.snapshot().size(), "a mismatch is never held");
    assertEquals(0, mempool.bodyTxs().size(), "and never reaches the forge");
  }

  /** A failing script under is_valid=true is FailedUnexpectedly: refused, never held. */
  @Test
  void failingScriptWithTrueIsRejectedFailedUnexpectedly() {
    WitnessSet.PlutusScript script = v3(FAILING);
    Transaction.Input in = input(0x30, 0);
    Transaction.Input collateral = input(0x3C, 0);
    Mempool mempool = fullValidation(plutusUtxo(script, in, collateral));

    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(plutusTx(in, collateral, script, true)),
            "a failing script with is_valid=true is a tag mismatch");
    ConwayApplyTxErr.ValidationTagMismatch mismatch =
        assertInstanceOf(
            ConwayApplyTxErr.ValidationTagMismatch.class,
            rejected.structured().orElseThrow(),
            () -> "structured FailedUnexpectedly, got: " + rejected.reason());
    assertTrue(mismatch.declaredValid());
    assertFalse(mismatch.failures().isEmpty(), "FailedUnexpectedly names the failing script");
    assertEquals(0, mempool.snapshot().size());
  }

  /** A scriptless transaction under is_valid=false can never fail phase-2: refused. */
  @Test
  void scriptlessWithFalseIsRejected() {
    Transaction.Input in = input(0x40, 0);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, UtxoEntry.ofCoin(5_000_000L));
    Mempool mempool = fullValidation(utxo);

    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(transferSpending(in, 5_000_000L, false)),
            "no scripts can fail, so the flag cannot match");
    assertTrue(rejected.reason().contains("is_valid=false"), rejected.reason());
    assertEquals(0, mempool.snapshot().size());
  }

  /** A declared false with no collateral fails phase-1, however the scripts behave. */
  @Test
  void falseWithMissingCollateralIsRejected() {
    WitnessSet.PlutusScript script = v3(FAILING);
    Transaction.Input in = input(0x50, 0);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        in, new UtxoEntry(5_000_000L, Credential.scriptHash(script.scriptHash()), MultiAsset.EMPTY));
    Mempool mempool = fullValidation(utxo);

    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(plutusTxNoCollateral(in, script, false)),
            "collateral is phase-1: a declared false without any is refused, not admitted");
    assertTrue(
        rejected.reason().toLowerCase().contains("collateral"), rejected.reason());
    assertEquals(0, mempool.snapshot().size());
  }

  /** A declared false whose collateral does not cover the total is refused. */
  @Test
  void falseWithInsufficientCollateralIsRejected() {
    WitnessSet.PlutusScript script = v3(FAILING);
    Transaction.Input in = input(0x60, 0);
    Transaction.Input collateral = input(0x6C, 0);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        in, new UtxoEntry(5_000_000L, Credential.scriptHash(script.scriptHash()), MultiAsset.EMPTY));
    utxo.put(collateral, UtxoEntry.ofCoin(1_000L));
    Mempool mempool = fullValidation(utxo);

    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(plutusTx(in, collateral, script, false)),
            "1_000 lovelace of collateral cannot cover the 1_000_000 total");
    assertTrue(
        rejected.reason().toLowerCase().contains("collateral"), rejected.reason());
    assertEquals(0, mempool.snapshot().size());
  }

  /** A Dijkstra tip has no mempool-invalid representation: refused. */
  @Test
  void dijkstraTipRefusesFalse() {
    WitnessSet.PlutusScript script = v3(FAILING);
    Transaction.Input in = input(0x70, 0);
    Transaction.Input collateral = input(0x7C, 0);
    Mempool mempool = fullValidation(plutusUtxo(script, in, collateral));
    mempool.setDijkstraTip(() -> true);

    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(plutusTx(in, collateral, script, false)));
    assertTrue(rejected.reason().contains("is_valid=false"), rejected.reason());
    assertEquals(0, mempool.snapshot().size());
  }

  /** A relaxed mempool cannot build a ScriptContext: refused, never held. */
  @Test
  void relaxedMempoolRefusesFalse() {
    WitnessSet.PlutusScript script = v3(FAILING);
    Transaction.Input in = input(0x80, 0);
    Mempool mempool = Mempool.witnessesValid(MAX_BYTES);

    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(plutusTx(in, input(0x8C, 0), script, false)));
    assertTrue(rejected.reason().contains("is_valid=false"), rejected.reason());
    assertEquals(0, mempool.snapshot().size());
  }

  // ---- fixtures ----------------------------------------------------------------------

  private static final long COIN = 5_000_000L;
  private static final long COLLATERAL_COIN = 5_000_000L;
  private static final long RETURN_COIN = 4_000_000L;
  private static final long TOTAL_COLLATERAL = COLLATERAL_COIN - RETURN_COIN;

  private static Map<Transaction.Input, UtxoEntry> plutusUtxo(
      WitnessSet.PlutusScript script, Transaction.Input in, Transaction.Input collateral) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, new UtxoEntry(COIN, Credential.scriptHash(script.scriptHash()), MultiAsset.EMPTY));
    utxo.put(collateral, UtxoEntry.ofCoin(COLLATERAL_COIN));
    return utxo;
  }

  /**
   * {@code [body, wits, valid, null]} spending script-locked {@code in} with {@code script}, one
   * SPEND redeemer, collateral {@code collateral} with return and total, fee {@link #MIN_FEE}.
   */
  private static byte[] plutusTx(
      Transaction.Input in,
      Transaction.Input collateral,
      WitnessSet.PlutusScript script,
      boolean valid) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(6)
            .writeUInt(0)
            .writeEncoded(inputs(in))
            .writeUInt(1)
            .writeEncoded(outputs(out(COIN - MIN_FEE)))
            .writeUInt(2)
            .writeUInt(MIN_FEE)
            .writeUInt(13)
            .writeEncoded(inputs(collateral))
            .writeUInt(16)
            .writeEncoded(out(RETURN_COIN))
            .writeUInt(17)
            .writeUInt(TOTAL_COLLATERAL)
            .toByteArray();
    return standalone(body, plutusWits(script), valid);
  }

  /** As {@link #plutusTx} but with no collateral keys at all. */
  private static byte[] plutusTxNoCollateral(
      Transaction.Input in, WitnessSet.PlutusScript script, boolean valid) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeEncoded(inputs(in))
            .writeUInt(1)
            .writeEncoded(outputs(out(COIN - MIN_FEE)))
            .writeUInt(2)
            .writeUInt(MIN_FEE)
            .toByteArray();
    return standalone(body, plutusWits(script), valid);
  }

  /** One V3 script (key 7) and one SPEND redeemer (key 5, the Conway map form). */
  private static byte[] plutusWits(WitnessSet.PlutusScript script) {
    byte[] redeemers =
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0) // tag: spend
            .writeUInt(0) // index
            .writeArrayHeader(2)
            .writeUInt(0) // redeemer data: I 0
            .writeArrayHeader(2)
            .writeUInt(1_000_000L) // ex_units memory
            .writeUInt(1_000_000L) // ex_units steps
            .toByteArray();
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(5)
        .writeEncoded(redeemers)
        .writeUInt(7)
        .writeArrayHeader(1)
        .writeBytes(script.cbor())
        .toByteArray();
  }

  private static byte[] standalone(byte[] body, byte[] wits, boolean valid) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(valid)
        .writeNull()
        .toByteArray();
  }

  private static byte[] inputs(Transaction.Input... inputs) {
    CborWriter w = new CborWriter().writeArrayHeader(inputs.length);
    for (Transaction.Input in : inputs) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    return w.toByteArray();
  }

  private static byte[] outputs(byte[]... outputs) {
    CborWriter w = new CborWriter().writeArrayHeader(outputs.length);
    for (byte[] o : outputs) {
      w.writeEncoded(o);
    }
    return w.toByteArray();
  }

  /** A Babbage-form output {@code {0: enterprise address, 1: coin}} on network 0. */
  private static byte[] out(long coin) {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11);
    address[0] = (byte) 0x60;
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static Transaction.Input input(int fill, int index) {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) fill);
    return new Transaction.Input(id, index);
  }
}
