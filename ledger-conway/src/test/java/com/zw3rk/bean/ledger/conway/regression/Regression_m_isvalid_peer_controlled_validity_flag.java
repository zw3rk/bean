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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.ScriptPurposePlan;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>M-ISVALID</b> (2026-09-21 adversarial review, High): any peer controlled the
 * {@code is_valid} flag bean forged into {@code invalid_transactions}.
 *
 * <p>{@code ConwayTx.decodeTransaction} reads the Conway envelope's third element — the top-level
 * {@code bool valid} — straight off the wire, and {@code Mempool.Tx} carries it into the held set.
 * The only normalisation ({@code withDerivedValidity(true)}, plus the paired refusal of a
 * standalone submission declaring {@code false}) sat inside {@code if (scriptPlanEnforce)}, whose
 * gate {@code ScriptPurposePlan.enforcementConfigured()} is {@code Boolean.getBoolean(…)} —
 * <b>false by default</b>. So in the shipped posture a peer could submit a perfectly ordinary,
 * funded, script-free transaction with the single byte {@code 0xf4} in that slot; bean admitted it,
 * re-diffused it, packed it, and at its leader slot {@code BlockForge.body} / {@code ForgeLoop}
 * wrote that index into the block's {@code invalid_transactions}. Every stock node recomputes the
 * tag, finds the transaction valid, and rejects the block: bean self-orphans and the attacker pays
 * nothing, because a rejected block charges no fee. The flag lives outside the transaction body, so
 * the txid and the advertised size are unchanged and the TxSubmission2 round-trip check passes —
 * the attacker can therefore also re-stamp a copy of somebody else's honest transaction.
 *
 * <p>Upstream never has this exposure: the node's mempool runs UTXOS with the submitted {@code
 * IsValid} and answers a mismatch with {@code ValidationTagMismatch} at admission. {@code
 * is_valid=false} is therefore admit-table only when the local phase-2 verdict agrees the scripts
 * fail (the collateral case, B1) — never on a peer's bare claim about a passing (or scriptless)
 * transaction.
 *
 * <p>The fix moves both halves out of the owner gate: admission judges a standalone submission
 * declaring {@code is_valid=false} against the local phase-2 verdict — a genuine script failure
 * is admitted and held invalid, while a mismatch (passing or scriptless) is refused with {@code
 * ValidationTagMismatch} — and the validity that reaches the held set is therefore always the
 * locally confirmed verdict, never an unjudged peer byte.
 *
 * <p>RED before the fix: {@link #scriptFreeWireFalseIsRefusedInTheDefaultPosture}, {@link
 * #aDijkstraTipDoesNotLaunderTheWireFalseFlag} and {@link
 * #aPlutusTxWhoseScriptsPassButDeclaresFalseIsRefused} all see {@code Accepted}.
 */
final class Regression_m_isvalid_peer_controlled_validity_flag {

  private static final int NETWORK = 0;
  private static final long MAX_BYTES = 1 << 20;

  /** Every economic rule switched off, so a fixture trips only the rule under test. */
  private static final ProtocolParams FREE = new ProtocolParams(0, 0);

  /** The owner gate's prior value, restored after each test. */
  private String priorGate;

  @BeforeEach
  void clearOwnerGate() {
    priorGate = System.getProperty(ScriptPurposePlan.ENFORCE_PROPERTY);
    // THE POSTURE UNDER TEST: the script-purpose owner gate is OFF — the shipped default. The
    // refusal must not depend on it.
    System.clearProperty(ScriptPurposePlan.ENFORCE_PROPERTY);
  }

  @AfterEach
  void restoreOwnerGate() {
    if (priorGate == null) {
      System.clearProperty(ScriptPurposePlan.ENFORCE_PROPERTY);
    } else {
      System.setProperty(ScriptPurposePlan.ENFORCE_PROPERTY, priorGate);
    }
  }

  // ---- (-) a script-free transaction that declares itself phase-2 invalid --------------------

  @Test
  void scriptFreeWireFalseIsRefusedInTheDefaultPosture() {
    Transaction.Input in = input(0xA0, 0);
    long coin = 5_000_000L;
    Mempool mempool = new Mempool(new HashMap<>(utxo(in, coin)), FREE, -1, MAX_BYTES);

    byte[] hostile = standalone(transferBody(in, coin), noWits(), false);

    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(hostile),
            "a standalone transaction may never declare is_valid=false: phase-2 invalidity is a"
                + " block-forge outcome, not something the submitter asserts");
    assertTrue(
        rejected.reason().contains("is_valid=false"),
        () -> "the refusal must name the declared flag, got: " + rejected.reason());
    assertEquals(0, mempool.snapshot().size(), "a refused transaction is not held");
    assertEquals(0, mempool.bodyTxs().size(), "a refused transaction never reaches the forge");
  }

  @Test
  void theSameTransferWithWireTrueIsAdmittedAndForgesValid() {
    // The control: the fix must not over-reject. The identical transaction with the honest flag is
    // admitted, and what reaches the forge carries valid=true, so no invalid_transactions index is
    // ever written for it.
    Transaction.Input in = input(0xA0, 0);
    long coin = 5_000_000L;
    Mempool mempool = new Mempool(new HashMap<>(utxo(in, coin)), FREE, -1, MAX_BYTES);

    assertInstanceOf(
        Mempool.Accepted.class, mempool.admit(standalone(transferBody(in, coin), noWits(), true)));
    assertEquals(1, mempool.snapshot().size());
    assertTrue(mempool.snapshot().get(0).valid(), "an admitted transaction is held as valid");
    List<RawTx> forge = mempool.bodyTxs();
    assertEquals(1, forge.size());
    assertTrue(forge.get(0).valid(), "the forge input carries the locally derived verdict");
  }

  // ---- (-) the Dijkstra tip must not launder the flag ----------------------------------------

  @Test
  void aDijkstraTipDoesNotLaunderTheWireFalseFlag() {
    // On a Dijkstra tip admission reshapes a Conway 4-element submission to the native 3-element
    // form, which DROPS is_valid from the stored bytes — but the decoded Tx.valid field survives
    // into ForgeLoop, which writes the w35 body-level invalid_transactions set (and the w36
    // per-transaction trailing bool) from it. So the magic-164 producer is exposed too, and the
    // refusal has to happen BEFORE the reshape.
    Transaction.Input in = input(0xB0, 0);
    long coin = 5_000_000L;
    Mempool mempool = new Mempool(new HashMap<>(utxo(in, coin)), FREE, -1, MAX_BYTES);
    mempool.setDijkstraTip(() -> true);

    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(standalone(transferBody(in, coin), noWits(), false)),
            "the Conway->Dijkstra reshape must not launder a peer-declared is_valid=false into a"
                + " held transaction whose Tx.valid still reads false at forge time");
    assertTrue(rejected.reason().contains("is_valid=false"), rejected.reason());
    assertEquals(0, mempool.bodyTxs().size(), "nothing reaches the Dijkstra forge");
  }

  // ---- (-)/(+) a Plutus transaction whose scripts PASS ---------------------------------------

  @Test
  void aPlutusTxWhoseScriptsPassButDeclaresFalseIsRefused() {
    // Not a script-free shortcut: this transaction carries a V3 script and a SPEND redeemer, the
    // script evaluates successfully under full validation with phase-2 enforced (proven by the
    // paired positive below), and it still declares is_valid=false. The local verdict is VALID, so
    // forging the peer's claim would produce a block every stock node rejects.
    Plutus fixture = passingPlutus(0x10);

    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            fixture.mempool().admit(fixture.standalone(false)),
            "a Plutus transaction whose scripts pass locally may not be admitted carrying the"
                + " submitter's is_valid=false claim");
    assertTrue(rejected.reason().contains("is_valid=false"), rejected.reason());
    assertEquals(0, fixture.mempool().bodyTxs().size());
  }

  @Test
  void theSamePlutusTxWithWireTrueIsAdmittedAndCarriesNoInvalidVerdict() {
    Plutus fixture = passingPlutus(0x20);

    assertInstanceOf(
        Mempool.Accepted.class,
        fixture.mempool().admit(fixture.standalone(true)),
        "the same transaction with the honest flag passes phase-2 and is admitted — which is what"
            + " makes the negative above a genuine tag mismatch and not a failing script");

    List<Mempool.Tx> held = fixture.mempool().snapshot();
    assertEquals(1, held.size());
    assertTrue(held.get(0).valid(), "the held validity is the locally derived verdict");
    List<RawTx> forge = fixture.mempool().bodyTxs();
    assertEquals(1, forge.size());
    assertTrue(
        forge.get(0).valid(),
        "no forge input may carry valid=false — that is the only source of an"
            + " invalid_transactions index");
  }

  // ---- fixtures ------------------------------------------------------------------------------

  /** A full-validation mempool plus the parts of a Plutus transaction whose script succeeds. */
  private record Plutus(Mempool mempool, byte[] body, byte[] wits) {
    byte[] standalone(boolean valid) {
      return Regression_m_isvalid_peer_controlled_validity_flag.standalone(body, wits, valid);
    }
  }

  /**
   * A full-validation, phase-2-enforcing mempool holding one script-locked input, plus a
   * transaction spending it with a trivially succeeding V3 script and the vkey-locked collateral
   * every redeemers-bearing transaction owes (BEAN-AR2-02).
   */
  private static Plutus passingPlutus(int seed) {
    UplcAst.Program parsed =
        UplcParser.toDeBruijn(UplcParser.parse("(program 1.0.0 (lam ctx (con unit ())))"));
    WitnessSet.PlutusScript script =
        new WitnessSet.PlutusScript(
            WitnessSet.PlutusScript.Language.V3,
            new CborWriter().writeBytes(UplcFlatEncoder.encode(parsed)).toByteArray());

    Transaction.Input in = input(0xB0 + seed, 0);
    Transaction.Input collateral = input(0xCC, seed);
    long coin = 5_000_000L;
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, new UtxoEntry(coin, Credential.scriptHash(script.scriptHash()), MultiAsset.EMPTY));
    utxo.put(collateral, UtxoEntry.ofCoin(5_000_000L));

    Mempool mempool = new Mempool(utxo, FREE, -1, MAX_BYTES);
    mempool.setPhase2Enforce(true);
    return new Plutus(mempool, plutusBody(in, collateral, coin), plutusWits(script));
  }

  // ---- CBOR construction ---------------------------------------------------------------------

  /** {@code [transaction_body, transaction_witness_set, bool valid, auxiliary_data/null]}. */
  private static byte[] standalone(byte[] rawBody, byte[] rawWits, boolean valid) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeBool(valid)
        .writeNull()
        .toByteArray();
  }

  /** A plain value transfer: one input, one output of the same coin, zero fee. */
  private static byte[] transferBody(Transaction.Input in, long coin) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeEncoded(inputs(in))
        .writeUInt(1)
        .writeEncoded(outputs(out(NETWORK, coin)))
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }

  /** The same, plus collateral_inputs (key 13) — required of a redeemers-bearing transaction. */
  private static byte[] plutusBody(Transaction.Input in, Transaction.Input collateral, long coin) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeEncoded(inputs(in))
        .writeUInt(1)
        .writeEncoded(outputs(out(NETWORK, coin)))
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(13)
        .writeEncoded(inputs(collateral))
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

  /** A Babbage-form output {@code {0: address, 1: coin}}. */
  private static byte[] out(int networkId, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address(networkId))
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] noWits() {
    return new CborWriter().writeMapHeader(0).toByteArray();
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
            .writeUInt(10_000_000) // ex_units memory
            .writeUInt(10_000_000) // ex_units steps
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

  private static Map<Transaction.Input, UtxoEntry> utxo(Transaction.Input in, long coin) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, UtxoEntry.ofCoin(coin));
    return utxo;
  }

  private static Transaction.Input input(int fill, int index) {
    return new Transaction.Input(filled(32, fill), index);
  }

  /** A 29-byte CIP-19 enterprise payment address on {@code networkId}. */
  private static byte[] address(int networkId) {
    byte[] a = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11);
    a[0] = (byte) (0x60 | (networkId & 0x0F));
    return a;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
