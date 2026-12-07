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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * The mempool's orchestration: validate against the tip-plus-mempool state, chain dependent
 * transactions, reject double-spends and missing inputs, honour the byte budget, and re-validate on
 * a tip change. Uses script-locked outputs (address header 0x10), which need no vkey witness, to
 * focus on the mempool logic rather than witness construction.
 */
final class MempoolTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * An output to the fixture spender ({@link MempoolTxs#spenderAddress}); the helpers below sign
   * every tx with the spender, so a dependent can spend it. (It was a no-credential header-0x80
   * output, spendable with no witness, until an unused header bit failed the decode of an output,
   * F4; before TX-10 it was a script-locked output.)
   */
  private static Transaction.Output out(long coin) {
    return new Transaction.Output(MempoolTxs.spenderAddress(), Transaction.Value.ada(coin));
  }

  /** A tx spending {@code inputs} into one {@code coin} output; its id is its body's hash. */
  private static Mempool.Tx tx(List<Transaction.Input> inputs, long coin) {
    return tx(inputs, coin, 0);
  }

  private static Mempool.Tx tx(List<Transaction.Input> inputs, long coin, long fee) {
    return MempoolTxs.ofSpender(new Transaction(id(0), inputs, List.of(out(coin)), fee));
  }

  /** Output 0 of {@code parent}, for a chained dependent. */
  private static Transaction.Input outputOf(Mempool.Tx parent) {
    return new Transaction.Input(parent.transaction().txId(), 0);
  }

  private static byte[] id(int n) {
    return Blake2b.hash256(new byte[] {(byte) n});
  }

  private Map<Transaction.Input, UtxoEntry> tipWith(Transaction.Input input, long coin) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, UtxoEntry.ofCoin(coin));
    return utxo;
  }

  @Test
  void forgesABlockBodyFromAcceptedTransactions() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = new Mempool(tipWith(a, 1000), null, -1, 1 << 20);

    // A standalone Conway tx spending the tip input into a script-locked output (no witness
    // needed),
    // built so its raw parts are preserved through the mempool to the forged body.
    byte[] addr = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10);
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(a.txId())
            .writeUInt(a.index())
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addr)
            .writeUInt(1)
            .writeUInt(1000)
            .writeUInt(2) // fee
            .writeUInt(0)
            .toByteArray();
    byte[] rawWits = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] txCbor =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(rawBody)
            .writeEncoded(rawWits)
            .writeBool(true)
            .writeNull()
            .toByteArray();

    Mempool.Tx tx = Mempool.Tx.decode(txCbor);
    assertTrue(mempool.add(tx), "the decoded transaction validates against the tip");

    List<RawTx> rawTxs = mempool.bodyTxs();
    assertEquals(1, rawTxs.size());
    // Verify raw tx bytes roundtrip (BlockForge.body tested in consensus module)
    RawTx rawTx = rawTxs.get(0);
    assertArrayEquals(rawBody, rawTx.body(), "tx body preserved in mempool");
    assertArrayEquals(rawWits, rawTx.witnessSet(), "witness set preserved in mempool");
  }

  @Test
  void acceptsValidTransactionsAndChainsDependents() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = new Mempool(tipWith(a, 1000), null, -1, 1 << 20);

    Mempool.Tx t1 = tx(List.of(a), 1000);
    assertTrue(mempool.add(t1), "a valid tx spending a tip UTxO is accepted");

    // t2 spends t1's output (Input(id1, 0)) — a chained, mempool-dependent tx.
    Mempool.Tx t2 = tx(List.of(outputOf(t1)), 1000);
    assertTrue(mempool.add(t2), "a tx spending a mempool output chains correctly");

    assertEquals(2, mempool.size());
    assertEquals(Mempool.measure(t1) + Mempool.measure(t2), mempool.byteSize()); // CN19: +4 per tx
    assertEquals(2, mempool.snapshot().size());
  }

  @Test
  void rejectsDoubleSpendsAndMissingInputs() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = new Mempool(tipWith(a, 1000), null, -1, 1 << 20);

    assertTrue(mempool.add(tx(List.of(a), 1000)));
    // A different transaction (fee 1) over the same input: a double spend, not a duplicate.
    assertFalse(mempool.add(tx(List.of(a), 999, 1)), "spending an already-spent input is rejected");
    assertFalse(
        mempool.add(tx(List.of(new Transaction.Input(filled(32, 0xFF), 0)), 1000)),
        "spending an unknown input is rejected");
    assertEquals(1, mempool.size(), "rejections leave the mempool unchanged");
  }

  @Test
  void enforcesTheByteBudget() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool.Tx t1 = tx(List.of(a), 1000);
    Mempool.Tx t2 = tx(List.of(outputOf(t1)), 1000);
    // The budget holds the first transaction but not both.
    Mempool mempool = new Mempool(tipWith(a, 1000), null, -1, t1.size() + t2.size() - 1);

    assertTrue(mempool.add(t1));
    assertFalse(mempool.add(t2), "a tx that would exceed the byte budget is rejected");
    assertEquals(1, mempool.size());
  }

  /**
   * A standalone Conway tx [body, wits, true, null] spending {@code input} into a script output.
   */
  private static byte[] standaloneTx(Transaction.Input input, long coin, byte[] rawWits) {
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input.txId())
            .writeUInt(input.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(coin)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /**
   * A standalone Conway tx spending {@code input} (worth {@code inputCoin}) with an explicit fee.
   */
  private static byte[] standaloneTxWithFee(
      Transaction.Input input, long inputCoin, long fee, byte[] rawWits) {
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input.txId())
            .writeUInt(input.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.uniform(0x60))
            .writeUInt(1)
            .writeUInt(inputCoin - fee) // value conservation: input == output + fee
            .writeUInt(2)
            .writeUInt(fee)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  @Test
  void fullValidationRejectsAnUnderpayingFee() {
    // A full-validation mempool must reject a transaction paying below the min-fee — otherwise it
    // admits (and diffuses) a transaction the network rejects, then never prunes it. The min-fee is
    // charged over the block-tx (3-element) size, so the relevant size is computed from the raw tx.
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    long inputCoin = 10_000_000;
    Mempool mempool =
        new Mempool(tipWith(a, inputCoin), new ProtocolParams(44, 155_381), 0, 1 << 20);
    byte[] noWits = new CborWriter().writeMapHeader(0).toByteArray();

    assertInstanceOf(
        Mempool.Rejected.class,
        mempool.admit(standaloneTxWithFee(a, inputCoin, 1_000, noWits)),
        "a fee far below the min-fee is rejected");
    assertEquals(0, mempool.size(), "a rejected tx leaves the mempool unchanged");

    assertInstanceOf(
        Mempool.Accepted.class,
        mempool.admit(standaloneTxWithFee(a, inputCoin, 1_000_000, noWits)),
        "a fee above the min-fee is admitted");
    assertEquals(1, mempool.size());
  }

  @Test
  void validationPostureIsObservableForForgeSafety() {
    Mempool relaxed = Mempool.witnessesValid(1 << 20);
    assertFalse(
        relaxed.isFullValidationEnabled(),
        "a snapshot-less relaxed mempool must advertise that it is not forge-safe");

    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool bareUtxoOnly = new Mempool(tipWith(a, 10_000_000), null, -1, 1 << 20);
    assertFalse(
        bareUtxoOnly.isFullValidationEnabled(),
        "UTxO-only validation without pparams is still not forge-safe");

    Mempool full = new Mempool(tipWith(a, 10_000_000), new ProtocolParams(0, 0), 0, 1 << 20);
    assertTrue(full.isFullValidationEnabled(), "a ledger-backed mempool is forge-safe");
  }

  @Test
  void relaxedMempoolAdmitsByWitnessValidityAndDedupes() {
    // A node with no ledger loaded: admit on decode + witness validity, so a local client's
    // transactions are accepted, deduped, and available to forge/diffuse.
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    byte[] noWits = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] txCbor = standaloneTx(a, 1000, noWits);

    Mempool.Result first = mempool.admit(txCbor);
    assertInstanceOf(Mempool.Accepted.class, first);
    byte[] txId = ((Mempool.Accepted) first).txId();
    assertTrue(mempool.hasTx(txId));
    assertEquals(1, mempool.size());
    assertEquals(1, mempool.txIds().size());

    // CN78: re-submitting a held tx is refused, as upstream's MEMPOOL rule refuses it
    assertInstanceOf(Mempool.Rejected.class, mempool.admit(txCbor));
    assertEquals(1, mempool.size());

    // malformed CBOR is rejected with a reason
    assertInstanceOf(Mempool.Rejected.class, mempool.admit(new byte[] {0x00, 0x01}));

    // dropping it (e.g. once it lands in a block) empties the mempool
    mempool.remove(List.of(txId));
    assertEquals(0, mempool.size());
    assertFalse(mempool.hasTx(txId));
  }

  @Test
  void relaxedMempoolRejectsAnInvalidWitness() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    byte[] secret = filled(32, 0x42);
    byte[] vkey = Ed25519.derivePublicKey(secret);
    // a signature over the wrong message — not valid over this tx's id
    byte[] wrongSig = Ed25519.sign(secret, Blake2b.hash256(new byte[] {9}));
    byte[] badWits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(vkey)
            .writeBytes(wrongSig)
            .toByteArray();

    assertInstanceOf(Mempool.Rejected.class, mempool.admit(standaloneTx(a, 1000, badWits)));
    assertEquals(0, mempool.size());
  }

  @Test
  void rejectsAnOversizedSubmissionBeforeDecoding() {
    // POOL-6: a blob far larger than any valid tx is rejected pre-decode, not buffered/decoded.
    Mempool mempool = Mempool.witnessesValid(8L << 20);
    Mempool.Result result = mempool.admit(new byte[(1 << 20) + 1]);
    Mempool.Rejected rejected = (Mempool.Rejected) result;
    assertTrue(rejected.reason().contains("too large"), rejected.reason());
    assertEquals(0, mempool.size());
  }

  @Test
  void rejectsAuxiliaryDataHashMismatch() {
    // TX-12: a body declaring an auxiliary_data_hash (key 7) but carrying no auxiliary data must be
    // rejected (the node's validateMetadata). Keys are written ascending (canonical CBOR).
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(a.txId())
            .writeUInt(a.index())
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(1000)
            .writeUInt(2) // fee
            .writeUInt(0)
            .writeUInt(7) // auxiliary_data_hash declared...
            .writeBytes(filled(32, 0xAB))
            .toByteArray();
    byte[] noWits = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] tx =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(body)
            .writeEncoded(noWits)
            .writeBool(true)
            .writeNull() // ...but no auxiliary data
            .toByteArray();
    assertInstanceOf(
        Mempool.Rejected.class,
        mempool.admit(tx),
        "declared aux hash with no aux data is rejected");
  }

  @Test
  void refusesPlutusScriptTransactions() {
    // TX-1: until phase-2 (M5), a tx carrying a redeemer (or a Plutus script) must be refused —
    // bean cannot determine its is_valid outcome, so admitting/diffusing/forging it would put a
    // block the network rejects on the wire. Refused on the relaxed path too.
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction t = new Transaction(id(7), List.of(a), List.of(out(1000)), 0);
    WitnessSet withRedeemer =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND, 0, new byte[0], new byte[] {0x00}, 0, 0)));
    assertFalse(
        mempool.add(MempoolTxs.of(t, withRedeemer)),
        "a tx carrying a redeemer is refused (phase-2 deferred)");
    assertEquals(0, mempool.size());
  }

  // ---- M5: mempool phase-2 enforcement (full-validation mode) -----------------

  /** A V3 Plutus script from a UPLC program, flat-encoded as the witness carries it. */
  private static WitnessSet.PlutusScript v3Script(String program) {
    UplcAst.Program p = UplcParser.toDeBruijn(UplcParser.parse(program));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3,
        new CborWriter().writeBytes(UplcFlatEncoder.encode(p)).toByteArray());
  }

  /**
   * The vkey-locked collateral every redeemers-bearing transaction must pledge (BEAN-AR2-02).
   *
   * <p>Upstream's {@code feesOK} runs the whole collateral family for any transaction carrying
   * redeemers, gated on redeemers alone and independent of {@code is_valid} (Babbage {@code
   * Utxo.hs:194-196}). A Plutus fixture with no collateral is therefore one no stock node would
   * admit; pledging it keeps these tests exercising their own subjects rather than tripping over an
   * invalid transaction.
   */
  private static final Transaction.Input COLLATERAL = new Transaction.Input(filled(32, 0xCC), 0);

  /** A full-validation mempool whose single input {@code in} is locked by {@code script}. */
  private Mempool plutusMempool(Transaction.Input in, WitnessSet.PlutusScript script, long coin) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        in,
        new UtxoEntry(
            coin + PLUTUS_FEE, Credential.scriptHash(script.scriptHash()), MultiAsset.EMPTY));
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000L));
    return new Mempool(utxo, new ProtocolParams(44, 155_381), -1, 1 << 20);
  }

  /** A tx spending {@code in} (script-locked), carrying {@code script} + a SPEND redeemer. */
  /**
   * A Shelley enterprise (key) output for the Plutus fixtures. The shared {@link #out} helper
   * builds a bootstrap-header (Byron) address as a no-witness shortcut, but a Byron TxOut in a
   * transaction that runs a Plutus script fails the ScriptContext translation outright
   * (ByronTxOutInContext) — so the Plutus fixtures need a well-formed Shelley address. Non-Plutus
   * tests keep the shortcut.
   */
  private static Transaction.Output plutusOut(long coin) {
    return new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(coin));
  }

  /**
   * The fee every Plutus fixture pays: above the {@code ProtocolParams(44, 155_381)} minimum of a
   * transaction this size (feesOK runs on admission), funded by {@link #plutusMempool}'s input.
   */
  private static final long PLUTUS_FEE = 1_000_000L;

  private static Mempool.Tx plutusTx(
      byte[] txId, Transaction.Input in, WitnessSet.PlutusScript script, long coin) {
    Transaction t =
        new Transaction(
            txId,
            List.of(in),
            List.of(plutusOut(coin)),
            PLUTUS_FEE,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(COLLATERAL), null, 0));
    WitnessSet ws =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(script), // plutusV3
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND,
                    0,
                    new byte[0],
                    new byte[] {0x00}, // redeemer Data = I 0
                    10_000_000,
                    10_000_000)));
    return MempoolTxs.of(t, ws);
  }

  @Test
  void fullMempoolAdmitsValidPlutusTxWhenEnforced() {
    // M5 flip: a Plutus tx whose script passes phase-2 is now evaluated and ADMITTED (the mempool
    // used to blanket-refuse all Plutus txs). Always-valid V3 validator: (lam ctx (con unit ())).
    Transaction.Input in = new Transaction.Input(id(0x0B), 0);
    WitnessSet.PlutusScript pass = v3Script("(program 1.0.0 (lam ctx (con unit ())))");
    Mempool mempool = plutusMempool(in, pass, 1000);
    assertTrue(
        mempool.add(plutusTx(id(8), in, pass, 1000)),
        "a valid Plutus tx is admitted under phase-2 enforcement");
    assertEquals(1, mempool.size());
  }

  @Test
  void fullMempoolDefersPlutusTxWhenEnforcementDisabled() {
    // The reversible flag: with enforcement off, the same valid tx reverts to being refused.
    Transaction.Input in = new Transaction.Input(id(0x0B), 0);
    WitnessSet.PlutusScript pass = v3Script("(program 1.0.0 (lam ctx (con unit ())))");
    Mempool mempool = plutusMempool(in, pass, 1000);
    mempool.setPhase2Enforce(false);
    assertFalse(
        mempool.add(plutusTx(id(8), in, pass, 1000)),
        "a Plutus tx is refused when phase-2 enforcement is disabled");
    assertEquals(0, mempool.size());
  }

  @Test
  void fullMempoolRejectsFailingPlutusScript() {
    // A script that fails phase-2 is rejected (never admitted/diffused). (lam ctx (error)).
    Transaction.Input in = new Transaction.Input(id(0x0C), 0);
    WitnessSet.PlutusScript fail = v3Script("(program 1.0.0 (lam ctx (error)))");
    Mempool mempool = plutusMempool(in, fail, 1000);
    assertFalse(
        mempool.add(plutusTx(id(9), in, fail, 1000)),
        "a Plutus tx whose script fails phase-2 is rejected");
    assertEquals(0, mempool.size());
  }

  @Test
  void fullValidationRejectsAnExpiredTransactionAtTheCurrentSlot() {
    // TX-4: the network's mempool checks the validity interval against the current slot; so must
    // bean — else it admits and diffuses expired transactions that then sit in the mempool.
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = new Mempool(tipWith(a, 1000), null, -1, 1 << 20);
    mempool.setCurrentSlot(100);

    Transaction expired =
        new Transaction(
            id(4),
            List.of(a),
            List.of(out(1000)),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.of(50)),
            MultiAsset.EMPTY);
    assertFalse(
        mempool.add(MempoolTxs.of(expired)),
        "invalid_hereafter 50 <= current slot 100 → expired, rejected");
    assertEquals(0, mempool.size());

    Transaction stillValid =
        new Transaction(
            id(5),
            List.of(a),
            List.of(out(1000)),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.of(200)),
            MultiAsset.EMPTY);
    assertTrue(
        mempool.add(MempoolTxs.of(stillValid)),
        "invalid_hereafter 200 > current slot 100 → still valid, admitted");
    assertEquals(1, mempool.size());
  }

  @Test
  void validityIntervalIsJudgedAgainstTheWallClockSlotNotTheTip() {
    // TX-4: cardano-node's mempool ticks to the current (wall-clock) slot, not the chain tip. A
    // follower lagging the tip must still reject a tx already expired in real time. Tip slot 50,
    // but
    // wall-clock slot 100: a tx with invalid_hereafter 80 is expired now (rejected) even though it
    // would look valid against the tip alone.
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = new Mempool(tipWith(a, 1000), null, -1, 1 << 20);
    mempool.setCurrentSlot(50); // the chain tip lags
    mempool.setWallClockSlot(() -> 100L); // but real time is at slot 100

    Transaction expiredNow =
        new Transaction(
            id(6),
            List.of(a),
            List.of(out(1000)),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.of(80)),
            MultiAsset.EMPTY);
    assertFalse(
        mempool.add(MempoolTxs.of(expiredNow)),
        "invalid_hereafter 80 <= wall-clock 100 → expired now, rejected (not judged against tip"
            + " 50)");
    assertEquals(100L, mempool.currentSlot(), "the mempool reports the wall-clock slot");
  }

  @Test
  void admitsTxSpendingAnOutputThatAppearsInTheLiveBase() {
    // POOL-1: the mempool validates against a LIVE base (here a mutable map standing in for
    // SnapshotUtxo's live view). An output that arrives after startup (e.g. a post-snapshot UTxO a
    // followed block created) becomes spendable with no re-snapshot — the reject-divergence the
    // frozen-base wiring caused.
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    Mempool mempool = new Mempool(live, null, -1, 1 << 20);

    assertFalse(mempool.add(tx(List.of(a), 1000)), "absent input → rejected initially");
    live.put(a, UtxoEntry.ofCoin(1000)); // a followed block created A on-chain
    assertTrue(
        mempool.add(tx(List.of(a), 1000)),
        "the post-snapshot output is now spendable against the live base");
  }

  @Test
  void revalidateDropsTxsWhoseInputsLeftTheLiveBase() {
    // POOL-1/POOL-4: when a block spends an input out from under an admitted tx, the no-arg
    // revalidate() (re-wrapping the live base) drops it rather than holding it forever to
    // re-diffuse.
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> live = tipWith(a, 1000);
    Mempool mempool = new Mempool(live, null, -1, 1 << 20);
    assertTrue(mempool.add(tx(List.of(a), 1000)));
    assertEquals(1, mempool.size());

    live.remove(a); // a block spent A on-chain
    mempool.revalidate(); // no-arg: re-validate the mempool against the (now-changed) live base
    assertEquals(0, mempool.size(), "a tx whose input was spent on-chain is dropped");
  }

  @Test
  void revalidateDropsTransactionsTheNewTipInvalidates() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = new Mempool(tipWith(a, 1000), null, -1, 1 << 20);
    assertTrue(mempool.add(tx(List.of(a), 1000)));

    // The adopted block spent A, so the new tip no longer has it: the tx must drop.
    mempool.revalidate(new HashMap<>());
    assertEquals(0, mempool.size(), "a tx whose input is gone is dropped on revalidation");
    assertEquals(0, mempool.byteSize());
  }

  // ---- P0: AdmissionMode + TxObserver (strict/lenient + the record-don't-drop observer door) ---

  /** A bad-witness (decodable but invalid) standalone tx spending {@code input}. */
  private static byte[] invalidWitnessTx(Transaction.Input input) {
    byte[] secret = filled(32, 0x42);
    byte[] vkey = Ed25519.derivePublicKey(secret);
    byte[] wrongSig = Ed25519.sign(secret, Blake2b.hash256(new byte[] {9})); // signs the wrong msg
    byte[] badWits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(vkey)
            .writeBytes(wrongSig)
            .toByteArray();
    return standaloneTx(input, 1000, badWits);
  }

  @Test
  void admissionModeDefaultsToStrict() {
    assertEquals(AdmissionMode.STRICT, Mempool.witnessesValid(1 << 20).admissionMode());
    assertEquals(
        AdmissionMode.STRICT, new Mempool(new HashMap<>(), null, -1, 1 << 20).admissionMode());
  }

  @Test
  void observerSeesEveryVerdictWithRawBytesAndId() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    List<TxObserver.Observation> seen = new ArrayList<>();
    mempool.observe(seen::add);

    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    byte[] noWits = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] good = standaloneTx(a, 1000, noWits);

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(good)); // ACCEPTED
    mempool.admit(new byte[] {0x00, 0x01}); // MALFORMED (undecodable)
    mempool.admit(invalidWitnessTx(new Transaction.Input(filled(32, 0x0B), 0))); // INVALID

    assertEquals(3, seen.size(), "the observer is notified once per admission attempt");

    TxObserver.Observation accepted = seen.get(0);
    assertEquals(TxObserver.Verdict.ACCEPTED, accepted.verdict());
    assertTrue(accepted.txId().isPresent(), "an accepted tx carries its id");
    assertArrayEquals(good, accepted.rawTx(), "the observer receives the exact submitted bytes");
    assertEquals(AdmissionMode.STRICT, accepted.mode());

    TxObserver.Observation malformed = seen.get(1);
    assertEquals(TxObserver.Verdict.MALFORMED, malformed.verdict());
    assertFalse(malformed.txId().isPresent(), "undecodable bytes have no id");

    TxObserver.Observation invalid = seen.get(2);
    assertEquals(TxObserver.Verdict.INVALID, invalid.verdict());
    assertTrue(invalid.txId().isPresent(), "a decodable-but-invalid tx still has an id");
    assertFalse(invalid.reason().isBlank(), "a rejection carries a human-readable reason");
  }

  @Test
  void lenientModeRecordsInvalidTxWithoutAdmittingItToTheForgeSet() {
    // The passive-observer substrate: a lenient node surfaces even an invalid (but decodable) tx
    // to the observer rather than dropping it silently — yet it must NEVER hold it in the
    // forge/diffuse set. No mode may make the node forge a fundamentally invalid transaction.
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.setAdmissionMode(AdmissionMode.LENIENT);
    List<TxObserver.Observation> seen = new ArrayList<>();
    mempool.observe(seen::add);

    Mempool.Result result =
        mempool.admit(invalidWitnessTx(new Transaction.Input(filled(32, 0x0A), 0)));

    assertInstanceOf(
        Mempool.Rejected.class, result, "an invalid tx is never admitted to the forge set");
    assertEquals(
        0, mempool.size(), "a lenient node still keeps invalid txs out of the forge/diffuse set");
    assertEquals(1, seen.size(), "but the invalid tx is recorded, not dropped silently");
    assertEquals(TxObserver.Verdict.INVALID, seen.get(0).verdict());
    assertEquals(AdmissionMode.LENIENT, seen.get(0).mode());
  }

  @Test
  void aThrowingObserverNeverBreaksAdmission() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.observe(
        observation -> {
          throw new RuntimeException("observer blew up");
        });
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    byte[] noWits = new CborWriter().writeMapHeader(0).toByteArray();
    Mempool.Result result = mempool.admit(standaloneTx(a, 1000, noWits));
    assertInstanceOf(
        Mempool.Accepted.class, result, "a misbehaving observer cannot fail admission");
    assertEquals(1, mempool.size());
  }

  // ---- MW3: defensive anti-wedge backstop (capacity-pressure eviction + TTL) --------------------

  @Test
  void capacityPressureEvictsOldestToAdmitNewTx() {
    // #135 backstop: when the byte budget is full, admit() evicts the OLDEST held tx to make room,
    // so a full mempool can never PERMANENTLY reject new submits (the wedge this guards against).
    // This deliberately deviates from cardano-node's hard-reject-when-full; it is a safety net
    // secondary to the #133 follow-path drain, which keeps the mempool bounded in normal operation.
    Transaction.Input inA = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction.Input inB = new Transaction.Input(filled(32, 0x0B), 0);
    byte[] noWits = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] txA = standaloneTx(inA, 1000, noWits);
    byte[] txB = standaloneTx(inB, 1000, noWits);
    Mempool mempool = Mempool.witnessesValid(txA.length + Mempool.PER_TX_OVERHEAD); // budget holds exactly one tx

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txA));
    assertEquals(1, mempool.size());
    byte[] idA = Mempool.Tx.decode(txA).transaction().txId();
    byte[] idB = Mempool.Tx.decode(txB).transaction().txId();
    assertTrue(mempool.hasTx(idA), "txA admitted");

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txB)); // must evict txA to fit txB
    assertEquals(1, mempool.size(), "still exactly one tx — the oldest evicted for the newer");
    assertTrue(mempool.hasTx(idB), "the newer tx was admitted under pressure");
    assertFalse(mempool.hasTx(idA), "the oldest tx was evicted under capacity pressure");
    assertEquals(
        txB.length + Mempool.PER_TX_OVERHEAD,
        mempool.byteSize(),
        "byte counter reflects only the surviving tx");
  }

  @Test
  void singleTxLargerThanBudgetIsStillRejected() {
    // A tx that alone exceeds the whole budget can never fit — eviction of an empty mempool cannot
    // make room, so admission still rejects (the pre-backstop behaviour for this case is
    // preserved).
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    byte[] noWits = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] tx = standaloneTx(a, 1000, noWits);
    Mempool mempool = Mempool.witnessesValid(tx.length - 1); // one byte too small for any single tx

    Mempool.Result r = mempool.admit(tx);
    assertInstanceOf(Mempool.Rejected.class, r);
    assertTrue(
        ((Mempool.Rejected) r).reason().contains("byte budget exceeded"),
        "the oversize tx is rejected with the budget message");
    assertEquals(0, mempool.size(), "nothing is held after rejecting an oversize tx");
  }

  @Test
  void budgetFullThenRemoveFreesSpaceThenAdmitSucceeds() {
    // The follow-path drain invariant: removing a confirmed tx frees its bytes, so a subsequent
    // admit fits — the mempool is never permanently wedged (this is what MempoolPruneBlockSink
    // does).
    Transaction.Input inA = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction.Input inB = new Transaction.Input(filled(32, 0x0B), 0);
    byte[] noWits = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] txA = standaloneTx(inA, 1000, noWits);
    byte[] txB = standaloneTx(inB, 1000, noWits);
    Mempool mempool = Mempool.witnessesValid(txA.length + Mempool.PER_TX_OVERHEAD); // holds exactly one tx
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txA));

    byte[] idA = Mempool.Tx.decode(txA).transaction().txId();
    mempool.remove(List.of(idA));
    assertEquals(0, mempool.size(), "remove frees the slot");
    assertEquals(0, mempool.byteSize(), "and its bytes");
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txB), "a subsequent admit now fits");
    assertEquals(1, mempool.size());
  }

  @Test
  void ttlEvictionDropsStaleEntriesOnRevalidate() {
    // A tx that has lingered longer than the TTL is dropped on revalidate even though it is still
    // ledger-valid — the age backstop, so a stuck tx cannot pin capacity forever.
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = new Mempool(tipWith(a, 1000), null, -1, 1 << 20);
    mempool.setMaxAgeSlots(10);
    mempool.setCurrentSlot(0);
    assertTrue(mempool.add(tx(List.of(a), 1000)), "admitted at slot 0");
    assertEquals(1, mempool.size());

    mempool.setCurrentSlot(100); // 100 slots later — well past the 10-slot TTL
    mempool.revalidate();
    assertEquals(0, mempool.size(), "a tx older than the TTL is dropped on revalidate");
    assertEquals(0, mempool.byteSize());
  }

  @Test
  void ttlEvictionKeepsARecentValidTxWithinTheWindow() {
    // Negative: a still-valid tx younger than the TTL is kept — eviction must not drop fresh txs.
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = new Mempool(tipWith(a, 1000), null, -1, 1 << 20);
    mempool.setMaxAgeSlots(10);
    mempool.setCurrentSlot(0);
    assertTrue(mempool.add(tx(List.of(a), 1000)));

    mempool.setCurrentSlot(5); // age 5 < TTL 10
    mempool.revalidate();
    assertEquals(1, mempool.size(), "a valid tx within the TTL window is kept");
  }

  @Test
  void ttlDisabledByDefaultKeepsAnOldTxOnRevalidate() {
    // With no setMaxAgeSlots (the default, disabled) a still-valid tx is never aged out, no matter
    // how many slots pass — the zero-behaviour-change guarantee when the backstop is unwired.
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = new Mempool(tipWith(a, 1000), null, -1, 1 << 20);
    mempool.setCurrentSlot(0);
    assertTrue(mempool.add(tx(List.of(a), 1000)));

    mempool.setCurrentSlot(1_000_000);
    mempool.revalidate();
    assertEquals(1, mempool.size(), "TTL disabled ⇒ age never drops a still-valid tx");
  }
}
