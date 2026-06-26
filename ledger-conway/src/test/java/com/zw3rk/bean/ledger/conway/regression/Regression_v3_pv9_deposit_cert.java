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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ScriptContextBuilder;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Regression: the V3 {@code txInfoTxCerts} field used to emit the deposit of a Conway
 * <em>deposit-carrying</em> stake registration ({@code RegDepositTxCert}, on-chain tag 7) and
 * deregistration ({@code UnRegDepositTxCert}, tag 8) as {@code Just deposit} at <b>all</b> protocol
 * versions. Upstream cardano-ledger Conway {@code transTxCert} ({@code Conway/TxInfo.hs}) instead
 * emits the deposit/refund {@code Maybe Lovelace} as <b>{@code Nothing}</b> during the Conway
 * bootstrap phase (protocol major {@code 9}, {@code hardforkConwayBootstrapPhase pv = pvMajor pv ==
 * 9}) — a deliberately-preserved PV9 bug (cardano-ledger issue #4863, "can never be removed for
 * Conway"); only PV10+ emits {@code Just deposit}. Verbatim:
 *
 * <pre>{@code
 * RegDepositTxCert stakeCred deposit ->
 *   let transDeposit | hardforkConwayBootstrapPhase pv = Nothing
 *                    | otherwise = Just (transCoinToLovelace deposit)
 *    in PV3.TxCertRegStaking (transCred stakeCred) transDeposit
 * UnRegDepositTxCert stakeCred refund ->
 *   let transRefund  | hardforkConwayBootstrapPhase pv = Nothing
 *                    | otherwise = Just (transCoinToLovelace refund)
 *    in PV3.TxCertUnRegStaking (transCred stakeCred) transRefund
 * }</pre>
 *
 * <p>So at PV9 bean over-included the deposit → a V3 CERT validator that inspected the cert's
 * deposit {@code Maybe} saw {@code Just} where the node saw {@code Nothing}, a different {@code
 * TxInfo} cert, and {@code error}ed. Verified on preprod tx {@code d4fb0cf2…}: patching bean's
 * {@code Just 2000000} → {@code Nothing} made the same V3 CERT script under the same CEK succeed
 * with cpu/mem == the declared exUnits exactly.
 *
 * <p>The fix threads the per-block protocol major into the builder and emits {@code Nothing} when
 * {@code protocolMajor == 9}. The bare Shelley register/deregister (tags 0/1, empty {@code
 * OptionalLong}) always emit {@code Nothing} regardless of version and are unaffected; only the
 * deposit-carrying tags 7/8 flip. {@code RegDepositDelegTxCert} (tags 11/12/13) carries an
 * unconditional bare {@code Lovelace} deposit (not a {@code Maybe}) and is also unaffected.
 */
final class Regression_v3_pv9_deposit_cert {

  private static final int PV9_BOOTSTRAP = 9; // hardforkConwayBootstrapPhase pv
  private static final int PV10_POST_BOOTSTRAP = 10;
  private static final long DEPOSIT = 2_000_000L; // the d4fb0cf2 deposit the node dropped at PV9

  private static final byte[] OWN_TXID = filled(32, 0x11);
  private static final byte[] STAKE_KEY = filled(28, 0x77);

  /** A tx carrying a single certificate. */
  private static Transaction txWith(Certificates certs) {
    return new Transaction(
        OWN_TXID,
        List.of(new Transaction.Input(OWN_TXID, 0)),
        List.of(),
        0,
        0,
        0,
        certs,
        Transaction.Collateral.NONE,
        List.of(),
        new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
        MultiAsset.EMPTY,
        List.of(),
        0,
        -1,
        List.of(),
        List.of());
  }

  private static Certificates oneCert(Cert c) {
    return new Certificates(0, 0, false, 0, 0, List.of(c));
  }

  private static WitnessSet certRedeemer() {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.CERT, 0, null, new byte[] {0x00}, 1_000_000, 1_000_000)));
  }

  private static UtxoEntry ownInputEntry() {
    return new UtxoEntry(
        1000, Credential.keyHash(filled(28, 0x22)), null, MultiAsset.EMPTY, null, null, null, 0);
  }

  /** Build the V3 ScriptContext at {@code protocolMajor} and return the cert[0] {@code TxCert}. */
  private static Constr txCert0(Cert c, int protocolMajor) {
    WitnessSet ws = certRedeemer();
    byte[] ctx =
        ScriptContextBuilder.buildContext(
            WitnessSet.PlutusScript.Language.V3,
            ws.redeemers().getFirst(),
            txWith(oneCert(c)),
            ws,
            Map.of(new Transaction.Input(OWN_TXID, 0), ownInputEntry()),
            null,
            protocolMajor);
    // ScriptContext (Constr 0) → TxInfo (field 0) → txInfoTxCerts (field 5) → cert[0].
    Constr scriptContext = (Constr) parse(ctx);
    Constr txInfo = (Constr) scriptContext.fields.get(0);
    Arr txCerts = (Arr) txInfo.fields.get(5);
    assertEquals(1, txCerts.elements.size(), "one cert in the tx");
    return assertInstanceOf(Constr.class, txCerts.elements.get(0));
  }

  // ---- the V3 Maybe Lovelace flips on the PV9 bootstrap boundary ------------

  @Test
  void regDepositCertEmitsNothingAtPv9() {
    // RegDepositTxCert (tag 7) at PV9: TxCertRegStaking cred Nothing (Constr 0 [cred, Constr 1
    // []]).
    Constr reg = txCert0(new Cert.RegStaking(stakeCred(), OptionalLong.of(DEPOSIT)), PV9_BOOTSTRAP);
    assertEquals(0, reg.tag, "RegStaking → TxCert Constr 0");
    Constr maybe = assertInstanceOf(Constr.class, reg.fields.get(1), "deposit Maybe Lovelace");
    assertEquals(1, maybe.tag, "PV9 bootstrap drops the deposit → Nothing (Constr 1)");
    assertEquals(0, maybe.fields.size(), "Nothing has no fields");
  }

  @Test
  void regDepositCertEmitsJustDepositAtPv10() {
    // Post-bootstrap (PV10+): TxCertRegStaking cred (Just deposit) (Constr 0 [cred, Constr 0 [I]]).
    Constr reg =
        txCert0(new Cert.RegStaking(stakeCred(), OptionalLong.of(DEPOSIT)), PV10_POST_BOOTSTRAP);
    assertEquals(0, reg.tag, "RegStaking → TxCert Constr 0");
    Constr maybe = assertInstanceOf(Constr.class, reg.fields.get(1), "deposit Maybe Lovelace");
    assertEquals(0, maybe.tag, "PV10+ emits Just deposit (Constr 0)");
    assertEquals(1, maybe.fields.size(), "Just carries the deposit Lovelace");
    assertInstanceOf(IntD.class, maybe.fields.get(0), "the deposit is a bare Integer (Lovelace)");
  }

  @Test
  void unRegDepositCertEmitsNothingAtPv9ButRefundAtPv10() {
    // UnRegDepositTxCert (tag 8): the refund Maybe flips on the same boundary.
    Constr atPv9 =
        txCert0(new Cert.UnRegStaking(stakeCred(), OptionalLong.of(DEPOSIT)), PV9_BOOTSTRAP);
    assertEquals(1, atPv9.tag, "UnRegStaking → TxCert Constr 1");
    assertEquals(1, ((Constr) atPv9.fields.get(1)).tag, "PV9 drops the refund → Nothing");

    Constr atPv10 =
        txCert0(new Cert.UnRegStaking(stakeCred(), OptionalLong.of(DEPOSIT)), PV10_POST_BOOTSTRAP);
    assertEquals(0, ((Constr) atPv10.fields.get(1)).tag, "PV10+ emits Just refund");
  }

  // ---- the bare Shelley register/deregister are version-independent Nothing -

  @Test
  void bareRegisterIsNothingAtAllVersions() {
    // Shelley RegTxCert (tag 0, empty OptionalLong) is Nothing regardless of version — the
    // bootstrap
    // conditional only guards the deposit-CARRYING tags 7/8.
    for (int pv : new int[] {PV9_BOOTSTRAP, PV10_POST_BOOTSTRAP}) {
      Constr reg = txCert0(new Cert.RegStaking(stakeCred(), OptionalLong.empty()), pv);
      assertEquals(1, ((Constr) reg.fields.get(1)).tag, "bare register → Nothing at pv=" + pv);
    }
  }

  private static Credential stakeCred() {
    return Credential.keyHash(STAKE_KEY);
  }

  // ---- a minimal Plutus-Data CBOR walker (Constr / Arr / IntD / Bytes / Other) ----

  private record Constr(long tag, List<D> fields) implements D {}

  private record Arr(List<D> elements) implements D {}

  private record IntD() implements D {}

  private record Bytes() implements D {}

  private record Other() implements D {}

  private sealed interface D permits Constr, Arr, IntD, Bytes, Other {}

  private static D parse(byte[] cbor) {
    return parse(new CborReader(MemorySegment.ofArray(cbor)));
  }

  private static D parse(CborReader r) {
    int major = r.peekMajorType();
    if (major == 6) {
      long tag = r.readTag();
      if (tag == 2 || tag == 3) {
        r.readByteString();
        return new IntD(); // bignum
      }
      long ct = tag >= 1280 ? tag - 1280 + 7 : tag - 121;
      long n = r.readArrayHeader();
      var fields = new java.util.ArrayList<D>();
      if (n < 0) {
        while (!r.tryReadBreak()) {
          fields.add(parse(r));
        }
      } else {
        for (long i = 0; i < n; i++) {
          fields.add(parse(r));
        }
      }
      return new Constr(ct, fields);
    }
    if (major == 0 || major == 1) {
      r.readBigInteger();
      return new IntD();
    }
    if (major == 2) {
      r.readByteString();
      return new Bytes();
    }
    if (major == 4) {
      long n = r.readArrayHeader();
      var elems = new java.util.ArrayList<D>();
      if (n < 0) {
        while (!r.tryReadBreak()) {
          elems.add(parse(r));
        }
      } else {
        for (long i = 0; i < n; i++) {
          elems.add(parse(r));
        }
      }
      return new Arr(elems);
    }
    skip(r);
    return new Other();
  }

  private static void skip(CborReader r) {
    switch (r.peekMajorType()) {
      case 0, 1 -> r.readBigInteger();
      case 2 -> r.readByteString();
      case 4 -> {
        long n = r.readArrayHeader();
        if (n < 0) {
          while (!r.tryReadBreak()) {
            skip(r);
          }
        } else {
          for (long i = 0; i < n; i++) {
            skip(r);
          }
        }
      }
      case 5 -> {
        long n = r.readMapHeader();
        if (n < 0) {
          while (!r.tryReadBreak()) {
            skip(r);
            skip(r);
          }
        } else {
          for (long i = 0; i < n; i++) {
            skip(r);
            skip(r);
          }
        }
      }
      case 6 -> parse(r);
      default -> throw new IllegalStateException("unexpected CBOR major type " + r.peekMajorType());
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }
}
