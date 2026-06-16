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
 * Regression: the {@code TxOutRef}'s (and {@code txInfoId}'s) {@code TxId} is encoded differently
 * by Plutus version. V1/V2 use {@code makeIsDataIndexed ''TxId [('TxId,0)]} → {@code Constr 0 [B]};
 * the V3 {@code TxId} newtype derives {@code ToData} from its bytestring → BARE {@code B}. bean
 * emitted the bare V3 form for ALL versions, so every V1/V2 own-input / purpose / id TxOutRef had a
 * bare-B TxId where the node has a Constr — a script that {@code unConstrData}s it saw "expected
 * tagged CBOR, got major type 2" and bean's phase-2 falsely failed (a self-inflicted divergence;
 * the dominant V1/V2 SPEND/MINT class on the live PV11 Preprod soak, e.g. tx 31eb4a48…, f6f7ffdf…).
 *
 * <p>Verified against upstream {@code PlutusLedgerApi.V1/V3.Tx} (IntersectMBO/plutus@252301c).
 */
final class Regression_phase2_v1v2_txid_wrapping {

  private static final byte[] TXID = filled(32, 0xAB);
  private static final byte[] SCRIPT_HASH = filled(28, 0xEE);

  private static Transaction spendTx() {
    return new Transaction(
        filled(32, 0x01),
        List.of(new Transaction.Input(TXID, 0)),
        List.of(),
        0,
        0,
        0,
        Certificates.NONE,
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

  private static WitnessSet ws() {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.SPEND, 0, null, new byte[] {0x00}, 1_000_000, 1_000_000)));
  }

  private static UtxoEntry scriptEntry() {
    return new UtxoEntry(
        1000, Credential.scriptHash(SCRIPT_HASH), null, MultiAsset.EMPTY, null, null, null, 0);
  }

  /** The first own-input's TxOutRef.TxId (txInfo → inputs → [0] → TxOutRef → TxId). */
  private static D inputTxId(WitnessSet.PlutusScript.Language lang) {
    Constr ctx = (Constr) parse(build(lang));
    Constr txInfo = (Constr) ctx.fields.get(0);
    Arr inputs = (Arr) txInfo.fields.get(0); // field 0 = inputs (CBOR array of TxInInfo)
    Constr txInInfo = (Constr) inputs.elements.get(0); // Constr 0 [TxOutRef, TxOut]
    Constr txOutRef = (Constr) txInInfo.fields.get(0); // Constr 0 [TxId, idx]
    return txOutRef.fields.get(0); // TxId
  }

  private static byte[] build(WitnessSet.PlutusScript.Language lang) {
    return ScriptContextBuilder.buildContext(
        lang,
        ws().redeemers().getFirst(),
        spendTx(),
        ws(),
        Map.of(new Transaction.Input(TXID, 0), scriptEntry()));
  }

  @Test
  void v1TxIdIsWrappedConstr() {
    Constr txId = assertInstanceOf(Constr.class, inputTxId(WitnessSet.PlutusScript.Language.V1));
    assertEquals(0, txId.tag, "V1 TxId must be Constr 0 [B]");
    assertEquals(1, txId.fields.size(), "V1 TxId Constr wraps a single bytestring");
  }

  @Test
  void v2TxIdIsWrappedConstr() {
    Constr txId = assertInstanceOf(Constr.class, inputTxId(WitnessSet.PlutusScript.Language.V2));
    assertEquals(0, txId.tag, "V2 TxId must be Constr 0 [B]");
    assertEquals(1, txId.fields.size(), "V2 TxId Constr wraps a single bytestring");
  }

  @Test
  void v3TxIdIsBareByteString() {
    // V3 TxId derives ToData from its bytestring → a bare B, NOT a Constr.
    assertInstanceOf(
        Bytes.class,
        inputTxId(WitnessSet.PlutusScript.Language.V3),
        "V3 TxId must be a bare bytestring");
  }

  // ---- a minimal Plutus-Data CBOR walker (Constr / Bytes / Other) ----------

  private record Constr(long tag, List<D> fields) implements D {}

  private record Arr(List<D> elements) implements D {}

  private record Bytes(int len) implements D {}

  private record Other() implements D {}

  private sealed interface D permits Constr, Arr, Bytes, Other {}

  private static D parse(byte[] cbor) {
    return parse(new CborReader(MemorySegment.ofArray(cbor)));
  }

  private static D parse(CborReader r) {
    int major = r.peekMajorType();
    if (major == 6) {
      long tag = r.readTag();
      if (tag == 2 || tag == 3) { // bignum
        r.readByteString();
        return new Other();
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
    if (major == 2) {
      return new Bytes(r.readByteString().byteSize() == 0 ? 0 : 1);
    }
    if (major == 4) { // CBOR array (Plutus List / TxInfo inputs)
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
