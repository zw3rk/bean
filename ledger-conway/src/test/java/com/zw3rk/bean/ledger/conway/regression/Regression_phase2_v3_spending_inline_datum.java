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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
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
 * Regression: the V3 {@code SpendingScript} scriptInfo's {@code Maybe Datum} must mirror the datum
 * cardano-ledger feeds — Conway resolves it with {@code getBabbageSpendingDatum = inlineDatum <|>
 * witnessByHash}: {@code Just} for an <b>inline</b> datum (taken directly from the spent output),
 * {@code Just} for a datum <b>HASH</b> (resolved from the witness {@code data} set), and {@code
 * Nothing} only when the output carries no datum. (NOT the hash-only {@code getAlonzoSpendingDatum}
 * — that is the Alonzo default which Conway overrides via {@code Cardano.Ledger.Babbage.UTxO}.)
 *
 * <p>A prior fix wrongly made this hash-only ({@code getAlonzoSpendingDatum}), so bean emitted
 * {@code Nothing} for inline-datum spends where the node emits {@code Just(datum)}. A
 * context-inspecting V3 spending validator (e.g. a Bitcoin-SPV bridge) then took the wrong branch
 * and {@code error}ed even though the chain accepted the tx (isValid=True) — the captured {@code
 * b760df3f…} (and {@code f6e749e7…}) "V3 SPEND Encountered error term" divergences. Proven via the
 * ctxdump oracle running cardano-ledger's real {@code toPlutusArgs} (child2 = {@code Just(inline)})
 * cross-checked against {@code getBabbageSpendingDatum}.
 *
 * <p>See lode/research/plutus/phase2-live-differential.md and
 * lode/runbooks/phase2-divergence-forensics.md.
 */
final class Regression_phase2_v3_spending_inline_datum {

  private static final byte[] TXID = filled(32, 0xAB);
  private static final byte[] SCRIPT_HASH = filled(28, 0xEE);
  private static final byte[] DATUM =
      new byte[] {(byte) 0xd8, 0x79, (byte) 0x9f, 0x01, (byte) 0xff};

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

  private static WitnessSet spendWitness(byte[] datumInWitness) {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        datumInWitness == null ? List.of() : List.of(datumInWitness),
        List.of(
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.SPEND, 0, null, new byte[] {0x00}, 1_000_000, 1_000_000)));
  }

  private static UtxoEntry entry(Transaction.Output.OutputDatum datum) {
    return new UtxoEntry(
        1000, Credential.scriptHash(SCRIPT_HASH), null, MultiAsset.EMPTY, null, null, datum, 0);
  }

  /**
   * The SpendingScript's Maybe Datum (3rd child of the V3 ScriptContext → 2nd field of scriptInfo).
   */
  private static Constr spendingScriptDatum(WitnessSet ws, UtxoEntry e) {
    byte[] ctx =
        ScriptContextBuilder.buildContext(
            WitnessSet.PlutusScript.Language.V3,
            ws.redeemers().getFirst(),
            spendTx(),
            ws,
            Map.of(new Transaction.Input(TXID, 0), e));
    Constr sc = (Constr) parse(ctx); // Constr 0 [TxInfo, Redeemer, ScriptInfo]
    Constr scriptInfo =
        (Constr) sc.fields.get(2); // SpendingScript = Constr 1 [TxOutRef, MaybeDatum]
    assertEquals(1, scriptInfo.tag, "V3 spend scriptInfo must be SpendingScript (Constr 1)");
    return (Constr) scriptInfo.fields.get(1);
  }

  @Test
  void inlineDatumYieldsJust() {
    // getBabbageSpendingDatum takes the inline datum directly (dataTxOutL), so the SpendingScript's
    // Maybe Datum is Just(inline). bean's earlier hash-only fix wrongly emitted Nothing here.
    Constr maybeDatum =
        spendingScriptDatum(
            spendWitness(null), entry(new Transaction.Output.OutputDatum(null, DATUM)));
    assertEquals(
        0, maybeDatum.tag, "inline datum → SpendingScript Maybe must be Just (Constr 0)");
    assertEquals(1, maybeDatum.fields.size(), "Just carries the inline datum");
  }

  @Test
  void hashDatumYieldsJust() {
    byte[] hash = Blake2b.hash256(DATUM);
    Constr maybeDatum =
        spendingScriptDatum(
            spendWitness(DATUM), entry(new Transaction.Output.OutputDatum(hash, null)));
    assertEquals(
        0,
        maybeDatum.tag,
        "hash datum (in witness) → SpendingScript Maybe must be Just (Constr 0)");
    assertEquals(1, maybeDatum.fields.size(), "Just carries the datum");
  }

  // ---- a minimal Plutus-Data CBOR walker (Constr tags + nesting only) -------

  private record Constr(long tag, List<D> fields) implements D {}

  private sealed interface D permits Constr, Other {}

  private record Other() implements D {}

  private static D parse(byte[] cbor) {
    return parse(new CborReader(MemorySegment.ofArray(cbor)));
  }

  private static D parse(CborReader r) {
    if (r.peekMajorType() == 6) {
      long tag = r.readTag();
      if (tag == 2 || tag == 3) {
        r.readByteString();
        return new Other();
      }
      long ct = tag >= 1280 ? tag - 1280 + 7 : tag - 121;
      long n = r.readArrayHeader(); // Constr args: DEFINITE (bean) or INDEFINITE (canonical node)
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
      case 6 -> {
        parse(r);
      }
      default ->
          throw new IllegalStateException(
              "unexpected CBOR major type " + r.peekMajorType() + " at pos " + r.position());
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }
}
