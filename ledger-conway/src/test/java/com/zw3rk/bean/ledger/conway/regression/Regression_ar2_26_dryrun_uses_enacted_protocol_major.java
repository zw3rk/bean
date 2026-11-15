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
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.Arrays;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Regression for the <b>BEAN-AR2-26</b> dry-run half — {@code LedgerDryRun}'s script-mode arm
 * evaluated Plutus under the compiled-in {@code Phase2Validator.DEFAULT_PROTOCOL_MAJOR} (PV11)
 * while the block path used the enacted major, so the facade could report a transaction valid that
 * bean's own block apply then rejects (and vice versa).
 *
 * <p>Unlike the mempool half this needs no new API: the request already carries the served pparams
 * array, and index 12 of that array is the enacted {@code protocol_version} — the same field {@code
 * Enact.applyHardFork} maintains and {@code LedgerValidator.setProtocolMajor} is fed from
 * (deliberately not the block header's SIGNALLED version; see that method's javadoc). The
 * derivation falls back to the constant when no pparams are supplied, which is what every existing
 * caller in the suite does, so their behaviour is unchanged.
 *
 * <p>The observable is the protocol-major-keyed builtin table: {@code ExpModInteger} is {@code 11
 * 11 11} in {@code plutus-uplc/src/main/resources/builtin-availability/builtins-introduced-in.txt},
 * so a PlutusV3 script mentioning it decodes at PV11 and is refused at PV10.
 */
final class Regression_ar2_26_dryrun_uses_enacted_protocol_major {

  private static final byte[] BOOTSTRAP_ADDRESS = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);

  /**
   * The collateral owner (L-COLW). Collateral inputs are part of {@code spendableInputsTxBodyF} =
   * {@code inputs ∪ collateral}, the set {@code getShelleyWitsVKeyNeeded} folds over (catalogue
   * UTX-32), so a key-locked collateral input needs its payment key's signature. This fixture used
   * to resolve its collateral to an output at {@link #BOOTSTRAP_ADDRESS} — despite the name, 29
   * zero bytes is header {@code 0x00}, a <em>Shelley</em> key-locked address whose key hash is 28
   * zero bytes, not a Byron address — and carried no vkey witness at all, which is {@code
   * MissingVKeyWitnessesUTXOW} upstream too. The transaction under test is now witness-complete, so
   * what it pins is the protocol-major gating below and nothing else.
   */
  private static final byte[] COLLATERAL_SEED = filled(32, 0x51);

  private static final byte[] COLLATERAL_VKEY = Ed25519.derivePublicKey(COLLATERAL_SEED);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static LedgerDryRun.InputRef input(int marker) {
    return new LedgerDryRun.InputRef(filled(32, marker), 0);
  }

  private static WitnessSet.PlutusScript v3Script(String source) {
    UplcAst.Program program = UplcParser.toDeBruijn(UplcParser.parse(source));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3,
        new CborWriter().writeBytes(UplcFlatEncoder.encode(program)).toByteArray());
  }

  /** Succeeds, but mentions a builtin PlutusV3 only gets at PV11. */
  private static WitnessSet.PlutusScript pv11GatedScript() {
    return v3Script(
        "(program 1.1.0 (lam ctx [ (lam gated (con unit ())) (builtin expModInteger) ]))");
  }

  private static byte[] scriptTxOut(long coin, byte[] scriptHash) {
    byte[] address = new byte[29];
    address[0] = 0x10;
    System.arraycopy(scriptHash, 0, address, 1, scriptHash.length);
    return new CborWriter().writeArrayHeader(2).writeBytes(address).writeUInt(coin).toByteArray();
  }

  /** The collateral output: a CIP-19 type-6 enterprise address over {@link #COLLATERAL_VKEY}. */
  private static byte[] txOut(long coin) {
    byte[] address = new byte[29];
    address[0] = 0x60; // type 6 = enterprise, key-hash payment credential; low nibble = testnet
    System.arraycopy(Blake2b.hash224(COLLATERAL_VKEY), 0, address, 1, 28);
    return new CborWriter().writeArrayHeader(2).writeBytes(address).writeUInt(coin).toByteArray();
  }

  /** Body { 0: [spent], 1: [out], 2: fee, 13: [collateral] } — collateral is required (AR2-02). */
  private static byte[] body(
      LedgerDryRun.InputRef spent, LedgerDryRun.InputRef collateral, long inputCoin, long fee) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(spent.transactionId())
        .writeUInt(spent.index())
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(BOOTSTRAP_ADDRESS)
        .writeUInt(1)
        .writeUInt(inputCoin - fee)
        .writeUInt(2)
        .writeUInt(fee)
        .writeUInt(13)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(collateral.transactionId())
        .writeUInt(collateral.index())
        .toByteArray();
  }

  /** Witness set { 0: [[vkey, sig]], 5: redeemers, 7: [v3 script] }. Key 0 signs the collateral. */
  private static byte[] witnesses(WitnessSet.PlutusScript script, byte[] txId) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(COLLATERAL_VKEY)
        .writeBytes(Ed25519.sign(COLLATERAL_SEED, txId))
        .writeUInt(5)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(10_000_000)
        .writeUInt(10_000_000)
        .writeUInt(7)
        .writeArrayHeader(1)
        .writeBytes(script.cbor())
        .toByteArray();
  }

  private static byte[] standalone(byte[] body, byte[] witnesses) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(witnesses)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /**
   * A 20-field Conway pparams positional array whose index-12 {@code protocol_version} is {@code
   * major}. Deliberately short of 31: {@code SnapshotLoader.decodePParamsArray} only decodes the
   * cost-model/limit tail when the array carries more than 30 fields, so a short array keeps every
   * scalar at 0 (no size, fee, min-UTxO or collateral-percentage limit engaged) while still
   * carrying the one field under test. Indices 7..13 are skipped wholesale by that decoder, which
   * is why index 12 can be the {@code [major, minor]} array.
   */
  private static byte[] pparamsAtMajor(int major) {
    CborWriter w = new CborWriter().writeArrayHeader(20);
    for (int i = 0; i < 20; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(major).writeUInt(0);
      } else {
        w.writeUInt(0);
      }
    }
    return w.toByteArray();
  }

  private static LedgerDryRun.Outcome runAt(int major) {
    LedgerDryRun.InputRef spent = input(0x41);
    LedgerDryRun.InputRef collateral = input(0x42);
    WitnessSet.PlutusScript script = pv11GatedScript();
    byte[] scriptLocked = scriptTxOut(1_000_000, script.scriptHash());
    byte[] body = body(spent, collateral, 1_000_000, 0);
    // The witnesses sign the tx id, which is blake2b-256 of the body — so the body comes first.
    byte[] cbor = standalone(body, witnesses(script, Blake2b.hash256(body)));
    LedgerDryRun.InputResolver resolver =
        ref -> {
          if (ref.equals(spent)) {
            return Optional.of(scriptLocked);
          }
          return ref.equals(collateral) ? Optional.of(txOut(5_000_000)) : Optional.empty();
        };
    return LedgerDryRun.validate(
        new LedgerDryRun.Request(
            cbor,
            resolver,
            pparamsAtMajor(major),
            -1,
            null,
            OptionalLong.empty(),
            LedgerDryRun.ValidationMode.PHASE_ONE_AND_SCRIPTS));
  }

  @Test
  void theDryRunDecidesWithTheEnactedMajorFromTheSuppliedPparams() {
    LedgerDryRun.Outcome atPv11 = runAt(11);
    LedgerDryRun.Outcome atPv10 = runAt(10);

    assertEquals(
        LedgerDryRun.Rejection.NONE,
        atPv11.rejection(),
        "precondition: the script is fine when the supplied pparams enact PV11 — "
            + atPv11.reason());
    assertEquals(
        LedgerDryRun.Rejection.PHASE_TWO,
        atPv10.rejection(),
        "the same transaction must be refused when the supplied pparams enact PV10: "
            + "expModInteger is not available to PlutusV3 before PV11");
    assertNotEquals(
        atPv11.rejection(),
        atPv10.rejection(),
        "before the fix both ran under the compiled-in PV11 constant and agreed");
  }
}
