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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * X61 follow-up: a PlutusV1 or V2 script in a transaction with a Conway-only body field is refused
 * at script collection, and that refusal reaches a node-to-client submitter as upstream's bytes —
 * {@code CollectErrors [BadTranslation <ConwayContextError>]} — and a dry run classifies it as a
 * phase-one refusal, not an internal error. The verdict (refused) is unchanged; the shape is not.
 *
 * <p><b>The rule.</b> UTXOS turns a translation failure into {@code CollectErrors} on both {@code
 * is_valid} arms (cardano-ledger pin {@code a8202cd7f3} {@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:143, :206}; {@code
 * cardano-ledger-conway-1.22.1.0} {@code :181-193, :251-267}). Bytes: {@code CollectErrors} is
 * UTXOS tag 1 (pin {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxos.hs:120}; relays
 * {@code :139}), {@code BadTranslation} is {@code CollectError} tag 3 (pin {@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Context.hs:431}; relays {@code
 * Alonzo/Plutus/Evaluate.hs:106}), and {@code TreasuryDonationFieldNotSupported} is {@code [14,
 * coin]} (pin {@code Conway/TxInfo.hs:261-262}; relays {@code :245-246}). Only the first script
 * whose translation fails is reported ({@code scriptsWithContextFromLedgerTxInfoWithResult}'s
 * {@code merge}, pin {@code Alonzo/Plutus/Evaluate.hs:141-185}).
 */
final class Regression_x61_refusal_reaches_the_client_as_collect_errors {

  /**
   * {@code [[6, [[1, [0, [0, [1, [[3, [14, 1000]]]]]]]]]]}: Conway, UTXOW → UTXO → UTXOS →
   * CollectErrors [BadTranslation (TreasuryDonationFieldNotSupported 1000)].
   */
  private static final String DONATION_REFUSED = "818206818201820082008201818203820e1903e8";

  private static final long DONATION = 1_000L;
  private static final long COIN = 5_000_000L;
  private static final byte[] ASSET = {'t'};

  /** The key both inputs are locked by; it signs every transaction here. */
  private static final byte[] SEED = filled(32, 0x6A);

  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0x61), 0);
  private static final Transaction.Input COLLATERAL = new Transaction.Input(filled(32, 0x62), 0);

  /** (−) Mempool admission: the refusal carries the structured CollectErrors bytes. */
  @Test
  void theMempoolRefusalIsCollectErrorsBadTranslation() {
    for (WitnessSet.PlutusScript.Language language :
        java.util.List.of(
            WitnessSet.PlutusScript.Language.V1, WitnessSet.PlutusScript.Language.V2)) {
      WitnessSet.PlutusScript script = legacyScript(language);
      Mempool mempool = new Mempool(utxo(), new ProtocolParams(0, 0), -1, 1 << 20);
      Mempool.Rejected rejected =
          assertInstanceOf(
              Mempool.Rejected.class, mempool.admit(transaction(script, DONATION)), language + "");
      ConwayApplyTxErr structured =
          rejected
              .structured()
              .orElseThrow(
                  () -> new AssertionError(language + ": text only: " + rejected.reason()));
      assertEquals(
          DONATION_REFUSED,
          HexFormat.of().formatHex(HardForkApplyTxErrCodec.encode(structured)),
          language + ": " + rejected.reason());
    }
  }

  /** (+) The same transaction without the donation is admitted: nothing else refuses it. */
  @Test
  void withoutTheDonationTheTransactionIsAdmitted() {
    WitnessSet.PlutusScript script = legacyScript(WitnessSet.PlutusScript.Language.V2);
    Mempool mempool = new Mempool(utxo(), new ProtocolParams(0, 0), -1, 1 << 20);
    Mempool.Result result = mempool.admit(transaction(script, 0));
    assertFalse(result instanceof Mempool.Rejected, result.toString());
  }

  /**
   * (−) A dry run with the script-purpose plan enforced classifies the refusal as phase one, with
   * the same structured error, not as an internal error.
   */
  @Test
  void aDryRunClassifiesTheRefusalAsPhaseOne() {
    WitnessSet.PlutusScript script = legacyScript(WitnessSet.PlutusScript.Language.V2);
    LedgerDryRun.Outcome outcome = withEnforcement(() -> dryRun(transaction(script, DONATION)));
    assertEquals(LedgerDryRun.Rejection.PHASE_ONE, outcome.rejection(), outcome.reason());
    assertTrue(outcome.reason().contains("CollectErrors"), outcome.reason());
  }

  /** (+) Without the donation the dry run accepts it, scripts included. */
  @Test
  void withoutTheDonationTheDryRunAccepts() {
    WitnessSet.PlutusScript script = legacyScript(WitnessSet.PlutusScript.Language.V2);
    LedgerDryRun.Outcome outcome = withEnforcement(() -> dryRun(transaction(script, 0)));
    assertTrue(outcome.accepted(), outcome.reason());
  }

  // ---- the context error's bytes --------------------------------------------------------------

  /**
   * (−) Votes: the {@code VotingProcedures} argument is re-encoded as upstream encodes the map, in
   * {@code Ord Voter} order (committee before DRep before pool, script before key) and {@code Ord
   * GovActionId} order inside, whatever order the transaction wrote them in.
   */
  @Test
  void theVotingProceduresAreInKeyOrder() {
    byte[] drepKey = voter(2, 0x22);
    byte[] committeeScript = voter(1, 0x11);
    byte[] actionA = actionId(0xAA, 0);
    byte[] actionB = actionId(0xBB, 1);
    CborWriter votes = new CborWriter().writeMapHeader(2);
    votes.writeEncoded(drepKey).writeMapHeader(1).writeEncoded(actionA).writeEncoded(vote(2));
    votes.writeEncoded(committeeScript).writeMapHeader(2);
    votes.writeEncoded(actionB).writeEncoded(vote(1)).writeEncoded(actionA).writeEncoded(vote(0));
    byte[] body = governanceBody(19, votes.toByteArray());

    CborWriter expected = new CborWriter().writeArrayHeader(2).writeUInt(12).writeMapHeader(2);
    expected.writeEncoded(committeeScript).writeMapHeader(2);
    expected
        .writeEncoded(actionA)
        .writeEncoded(vote(0))
        .writeEncoded(actionB)
        .writeEncoded(vote(1));
    expected.writeEncoded(drepKey).writeMapHeader(1).writeEncoded(actionA).writeEncoded(vote(2));
    assertEquals(
        HexFormat.of().formatHex(expected.toByteArray()),
        HexFormat.of().formatHex(contextError(body)));
  }

  /**
   * (−) Proposals: the {@code OSet ProposalProcedure} argument carries the set tag and keeps the
   * transaction's order.
   */
  @Test
  void theProposalProceduresKeepTheirOrderUnderTheSetTag() {
    byte[] second = proposal(2_000);
    byte[] first = proposal(1_000);
    byte[] proposals =
        new CborWriter().writeArrayHeader(2).writeEncoded(second).writeEncoded(first).toByteArray();
    byte[] body = governanceBody(20, proposals);

    byte[] expected =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(13)
            .writeTag(258)
            .writeArrayHeader(2)
            .writeEncoded(second)
            .writeEncoded(first)
            .toByteArray();
    assertEquals(HexFormat.of().formatHex(expected), HexFormat.of().formatHex(contextError(body)));
  }

  /** (+) The structured error decodes back to itself and re-encodes byte for byte. */
  @Test
  void itRoundTrips() {
    byte[] wire = HexFormat.of().parseHex(DONATION_REFUSED);
    ConwayApplyTxErr decoded = HardForkApplyTxErrCodec.decodeFirst(wire).orElseThrow();
    ConwayApplyTxErr.BadTranslation bad =
        assertInstanceOf(ConwayApplyTxErr.BadTranslation.class, decoded);
    assertEquals("820e1903e8", HexFormat.of().formatHex(bad.contextError()));
    assertEquals(DONATION_REFUSED, HexFormat.of().formatHex(HardForkApplyTxErrCodec.encode(bad)));
  }

  /** (+) A transaction without a Conway-only field has no such error. */
  @Test
  void noConwayOnlyFieldNoError() {
    byte[] body = governanceBody(-1, null);
    assertTrue(
        HardForkApplyTxErrCodec.plutusV1V2ContextError(ConwayTx.decodeBody(body), body).isEmpty());
  }

  // ---- fixtures -------------------------------------------------------------------------------

  private static byte[] contextError(byte[] body) {
    ConwayApplyTxErr.BadTranslation bad =
        assertInstanceOf(
            ConwayApplyTxErr.BadTranslation.class,
            HardForkApplyTxErrCodec.plutusV1V2ContextError(ConwayTx.decodeBody(body), body)
                .orElseThrow());
    return bad.contextError();
  }

  /** {@code {0: [SPENT], 1: [out], 2: 0, key: value}} ({@code key} {@code < 0}: none). */
  private static byte[] governanceBody(int key, byte[] value) {
    CborWriter body = new CborWriter().writeMapHeader(key < 0 ? 3 : 4);
    body.writeUInt(0).writeArrayHeader(1).writeArrayHeader(2);
    body.writeBytes(SPENT.txId()).writeUInt(SPENT.index());
    body.writeUInt(1).writeArrayHeader(1).writeEncoded(txOut(COIN));
    body.writeUInt(2).writeUInt(0);
    if (key >= 0) {
      body.writeUInt(key).writeEncoded(value);
    }
    return body.toByteArray();
  }

  private static byte[] voter(int tag, int fill) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(tag)
        .writeBytes(filled(28, fill))
        .toByteArray();
  }

  private static byte[] actionId(int fill, int index) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeBytes(filled(32, fill))
        .writeUInt(index)
        .toByteArray();
  }

  /** {@code [vote, null]}. */
  private static byte[] vote(int vote) {
    return new CborWriter().writeArrayHeader(2).writeUInt(vote).writeNull().toByteArray();
  }

  /** {@code [deposit, reward_account, [6] (info), [url, hash]]}. */
  private static byte[] proposal(long deposit) {
    byte[] account = filled(29, 0x7A);
    account[0] = (byte) 0xe0;
    return new CborWriter()
        .writeArrayHeader(4)
        .writeUInt(deposit)
        .writeBytes(account)
        .writeArrayHeader(1)
        .writeUInt(6)
        .writeArrayHeader(2)
        .writeText("https://example.invalid/a")
        .writeBytes(filled(32, 0x5E))
        .toByteArray();
  }

  private static LedgerDryRun.Outcome dryRun(byte[] tx) {
    Map<LedgerDryRun.InputRef, byte[]> outputs = new HashMap<>();
    outputs.put(new LedgerDryRun.InputRef(SPENT.txId(), SPENT.index()), txOut(COIN));
    outputs.put(new LedgerDryRun.InputRef(COLLATERAL.txId(), COLLATERAL.index()), txOut(COIN));
    return LedgerDryRun.validate(
        new LedgerDryRun.Request(
            tx,
            ref -> Optional.ofNullable(outputs.get(ref)),
            null,
            -1,
            null,
            OptionalLong.empty(),
            LedgerDryRun.ValidationMode.PHASE_ONE_AND_SCRIPTS));
  }

  private static <T> T withEnforcement(java.util.function.Supplier<T> body) {
    String prior = System.getProperty(ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY);
    try {
      System.setProperty(ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY, "true");
      return body.get();
    } finally {
      if (prior == null) {
        System.clearProperty(ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY);
      } else {
        System.setProperty(ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY, prior);
      }
    }
  }

  /** A legacy minting policy that ends in unit whatever it is applied to; it never runs here. */
  private static WitnessSet.PlutusScript legacyScript(WitnessSet.PlutusScript.Language language) {
    byte[] flat =
        UplcFlatEncoder.encode(
            UplcParser.toDeBruijn(
                UplcParser.parse("(program 1.0.0 (lam r (lam ctx (con unit ()))))")));
    return new WitnessSet.PlutusScript(language, new CborWriter().writeBytes(flat).toByteArray());
  }

  private static Map<Transaction.Input, UtxoEntry> utxo() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, ConwayTx.decodeTxOutEntry(txOut(COIN)));
    utxo.put(COLLATERAL, ConwayTx.decodeTxOutEntry(txOut(COIN)));
    return utxo;
  }

  /**
   * {@code [body, witnesses, true, null]}: spends {@link #SPENT} into one output holding the coin
   * less the donation and the token {@code script} mints; pledges {@link #COLLATERAL}; donates
   * {@code donation} (key 22) when non-zero. The witness set carries the script (key 3 or 6) and
   * its minting redeemer.
   */
  private static byte[] transaction(WitnessSet.PlutusScript script, long donation) {
    CborWriter body = new CborWriter().writeMapHeader(donation == 0 ? 5 : 6);
    body.writeUInt(0).writeArrayHeader(1).writeArrayHeader(2);
    body.writeBytes(SPENT.txId()).writeUInt(SPENT.index());
    body.writeUInt(1).writeArrayHeader(1).writeMapHeader(2);
    body.writeUInt(0).writeBytes(address());
    body.writeUInt(1).writeArrayHeader(2).writeUInt(COIN - donation);
    body.writeMapHeader(1).writeBytes(script.scriptHash()).writeMapHeader(1);
    body.writeBytes(ASSET).writeUInt(1);
    body.writeUInt(2).writeUInt(0);
    body.writeUInt(9).writeMapHeader(1).writeBytes(script.scriptHash()).writeMapHeader(1);
    body.writeBytes(ASSET).writeUInt(1);
    body.writeUInt(13).writeArrayHeader(1).writeArrayHeader(2);
    body.writeBytes(COLLATERAL.txId()).writeUInt(COLLATERAL.index());
    if (donation != 0) {
      body.writeUInt(22).writeUInt(donation);
    }
    // Keys ascending: the vkey witness (0), PlutusV1 scripts (3), redeemers (5), PlutusV2 (6).
    byte[] bodyBytes = body.toByteArray();
    boolean v1 = script.language() == WitnessSet.PlutusScript.Language.V1;
    CborWriter witnesses = new CborWriter().writeMapHeader(3);
    witnesses.writeUInt(0).writeArrayHeader(1).writeArrayHeader(2);
    witnesses.writeBytes(Ed25519.derivePublicKey(SEED));
    witnesses.writeBytes(Ed25519.sign(SEED, Blake2b.hash256(bodyBytes)));
    if (v1) {
      witnesses.writeUInt(3).writeArrayHeader(1).writeBytes(script.cbor());
    }
    witnesses.writeUInt(5).writeMapHeader(1).writeArrayHeader(2).writeUInt(1).writeUInt(0);
    witnesses.writeArrayHeader(2).writeUInt(0).writeArrayHeader(2);
    witnesses.writeUInt(10_000_000).writeUInt(10_000_000);
    if (!v1) {
      witnesses.writeUInt(6).writeArrayHeader(1).writeBytes(script.cbor());
    }
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(bodyBytes)
        .writeEncoded(witnesses.toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /** The enterprise key address of {@link #SEED} on the test network. */
  private static byte[] address() {
    byte[] address = new byte[29];
    address[0] = 0x60;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, address, 1, 28);
    return address;
  }

  /** A Babbage output {@code {0: address, 1: coin}}. */
  private static byte[] txOut(long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address())
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
