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
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ScriptContextBuilder;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.plutus.uplc.Builtins;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Regression — the final all-era from-genesis phase-2 soak residual: a transaction's wire redeemer
 * <em>list</em> (the legacy array form) may carry the same {@code RdmrPtr (tag, index)} more than
 * once. The node stores redeemers as a {@code Map RdmrPtr (Data, ExUnits)} (Alonzo {@code
 * TxWits.hs}: {@code RedeemersRaw (Map RdmrPtr (Data era, ExUnits))}), decoded from the list by
 * {@code RedeemersRaw . Map.fromList <$> decodeList …} — and {@code Data.Map.fromList} keeps the
 * <b>last</b> value for a duplicate key. So duplicate pointers collapse, at the node, to a single
 * redeemer (the last one). Bean kept every wire entry in a flat list, so it evaluated the
 * duplicates too. Two safe-direction divergence classes resulted (both {@code dangerous=0} — bean
 * rejected a tx the chain accepted):
 *
 * <ul>
 *   <li><b>V1 MINT +5342 cpu</b> — preprod {@code
 *       1e204f30b1f1daba5c4c94c01a5c9eff8522dac9cf03ae8e581414ec252a60db} (Babbage pv8): six {@code
 *       (MINT, 0)} redeemers on the wire, data {@code 01,01,02,02,03,03}. The validator errors on
 *       the "wrong" redeemer value; the node keeps only the last ({@code 03}, which succeeds within
 *       budget), but bean ran all six — the four {@code 01/02} copies take the wrong-redeemer
 *       branch, which costs +5342 cpu and overruns the declared exUnits, so bean wrongly marked the
 *       tx phase-2-invalid.
 *   <li><b>V2 SPEND +66 mem</b> — preprod {@code
 *       936a2562ee730125f1fd1461757e4e439d3368d461a44b1ab123f64d5c14ba39} (Babbage pv8): three
 *       redeemers {@code (SPEND,0), (SPEND,1), (SPEND,0)} — a duplicate {@code (SPEND,0)} pointer.
 *       The extra entry inflated the V2 {@code txInfoRedeemers} map the validator folds over by
 *       one, a constant +66 mem over the declared exUnits on the {@code (SPEND,0)} redeemer.
 * </ul>
 *
 * <p><b>Fix.</b> {@link ConwayTx} now deduplicates redeemers by {@code (tag, index)} at decode,
 * last-wins, mirroring the node's {@code Map.fromList}. Both the phase-2 eval loop and the {@code
 * ScriptContextBuilder} {@code txInfoRedeemers} map then see exactly the node's set.
 *
 * <p>These are synthetic ground-truth tests (CLAUDE.md): the duplicate pointers + the last-wins
 * survivor are constructed by hand, so the expected redeemer count and the surviving {@code Data}
 * are known by construction. The live byte-for-byte confirmation — both real txs go from
 * SAFE-DIRECTION to MATCH, with bean's restricting-mode budget equal to the on-chain declared
 * exUnits — is in lode/research/plutus/preconway-v1v2-budget-no-evaluator-drift.md.
 */
final class Regression_duplicate_redeemer_pointer_dedup {

  /**
   * Data integer {@code i} — the per-copy redeemer payload, so last-wins is observable by value.
   */
  private static byte[] dataInt(long i) {
    return Builtins.encodeCborInteger(BigInteger.valueOf(i));
  }

  /**
   * The V1-MINT shape: a witness set whose legacy-array redeemers carry the SAME {@code (MINT, 0)}
   * pointer six times with payloads {@code 1,1,2,2,3,3} — the node keeps the last ({@code 3}).
   */
  @Test
  void legacyArrayDuplicatePointersDedupLastWins() {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(5) // redeemers — legacy array form
            .writeArrayHeader(6);
    for (long payload : new long[] {1, 1, 2, 2, 3, 3}) {
      w.writeArrayHeader(4)
          .writeUInt(1) // tag = MINT
          .writeUInt(0) // index = 0  (the SAME RdmrPtr for every entry)
          .writeEncoded(dataInt(payload))
          .writeArrayHeader(2)
          .writeUInt(1_082_108) // ex_units mem
          .writeUInt(286_617_657); // ex_units steps
    }
    WitnessSet ws = ConwayTx.decodeWitnessSet(w.toByteArray());

    assertEquals(
        1,
        ws.redeemers().size(),
        "six duplicate (MINT,0) pointers must collapse to ONE redeemer (node Map.fromList)");
    WitnessSet.Redeemer survivor = ws.redeemers().getFirst();
    assertEquals(WitnessSet.Redeemer.Tag.MINT, survivor.tag());
    assertEquals(0, survivor.index());
    assertEquals(
        BigInteger.valueOf(3),
        redeemerPayloadInt(survivor),
        "Map.fromList keeps the LAST duplicate — payload 3 (the on-chain success branch), not 1");
  }

  /**
   * The V2-SPEND shape: redeemers {@code (SPEND,0), (SPEND,1), (SPEND,0)} — a duplicate {@code
   * (SPEND,0)} pointer. After dedup there are exactly two distinct redeemers, and the {@code
   * (SPEND,0)} survivor is the LAST copy (payload {@code 9}).
   */
  @Test
  void duplicateSpendPointerDedupsToTwoLastWins() {
    long[][] entries = {
      {0, 0, 7}, // (SPEND,0) payload 7
      {0, 1, 8}, // (SPEND,1) payload 8
      {0, 0, 9}, // (SPEND,0) DUPLICATE — last wins (payload 9)
    };
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(5).writeArrayHeader(entries.length);
    for (long[] e : entries) {
      w.writeArrayHeader(4)
          .writeUInt(e[0])
          .writeUInt(e[1])
          .writeEncoded(dataInt(e[2]))
          .writeArrayHeader(2)
          .writeUInt(370_273)
          .writeUInt(145_284_434);
    }
    WitnessSet ws = ConwayTx.decodeWitnessSet(w.toByteArray());

    assertEquals(
        2, ws.redeemers().size(), "the duplicate (SPEND,0) pointer must collapse — two distinct");
    WitnessSet.Redeemer spend0 =
        ws.redeemers().stream().filter(r -> r.index() == 0).findFirst().orElseThrow();
    assertEquals(
        BigInteger.valueOf(9),
        redeemerPayloadInt(spend0),
        "Map.fromList keeps the LAST (SPEND,0) copy — payload 9");
  }

  /**
   * The {@code txInfoRedeemers} map a V2 validator folds over must carry one entry per distinct
   * {@code (tag,index)} — the dedup must reach the ScriptContext, not just the eval loop. With a
   * duplicate {@code (SPEND,0)} pointer the map has TWO entries (SPEND-0, SPEND-1), not three; the
   * extra entry was the constant +66-mem over-count of the V2-SPEND soak cluster.
   */
  @Test
  void txInfoRedeemersMapDedupsDuplicatePointer() {
    // Build a witness set carrying the duplicate (SPEND,0) pointer via the production decoder, so
    // the
    // ScriptContext sees exactly the deduplicated redeemer set the node would.
    long[][] entries = {
      {0, 0, 7}, {0, 1, 8}, {0, 0, 9},
    };
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(5).writeArrayHeader(entries.length);
    for (long[] e : entries) {
      w.writeArrayHeader(4)
          .writeUInt(e[0])
          .writeUInt(e[1])
          .writeEncoded(dataInt(e[2]))
          .writeArrayHeader(2)
          .writeUInt(1000)
          .writeUInt(1000);
    }
    WitnessSet ws = ConwayTx.decodeWitnessSet(w.toByteArray());

    byte[] ctx =
        ScriptContextBuilder.buildContext(
            WitnessSet.PlutusScript.Language.V2,
            ws.redeemers().stream().filter(r -> r.index() == 0).findFirst().orElseThrow(),
            twoInputTx(),
            ws,
            twoInputUtxo());
    // V2 ScriptContext = Constr 0 [TxInfo, Purpose]; TxInfo field 9 = txInfoRedeemers (a Map).
    Constr txInfo = (Constr) ((Constr) parse(ctx)).fields().get(0);
    MapD redeemers = (MapD) txInfo.fields().get(9);
    assertEquals(
        2,
        redeemers.pairs().size(),
        "duplicate (SPEND,0) pointer must collapse to ONE txInfoRedeemers entry (node Map"
            + " RdmrPtr)");
  }

  // ---- fixtures: a two-input script tx so SPEND index 0/1 both resolve --------

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final byte[] IN0 = filled(32, 0xA0);
  private static final byte[] IN1 = filled(32, 0xB1);
  private static final byte[] SCRIPT_HASH = filled(28, 0xEE);

  private static Transaction twoInputTx() {
    return new Transaction(
        filled(32, 0x01),
        List.of(new Transaction.Input(IN0, 0), new Transaction.Input(IN1, 0)),
        List.of(),
        100,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
        MultiAsset.EMPTY);
  }

  private static Map<Transaction.Input, UtxoEntry> twoInputUtxo() {
    return Map.of(
        new Transaction.Input(IN0, 0),
            new UtxoEntry(1000, Credential.scriptHash(SCRIPT_HASH), MultiAsset.EMPTY),
        new Transaction.Input(IN1, 0),
            new UtxoEntry(2000, Credential.scriptHash(SCRIPT_HASH), MultiAsset.EMPTY));
  }

  /** Decode a redeemer's payload (an integer Data) for the last-wins assertions. */
  private static BigInteger redeemerPayloadInt(WitnessSet.Redeemer r) {
    return ((IntD) parse(r.redeemerCbor())).v();
  }

  // ---- minimal Plutus-Data CBOR walker (Constr + Map + Int; others skipped) ---

  private sealed interface D permits Constr, MapD, ListD, IntD, Other {}

  private record Constr(long tag, List<D> fields) implements D {}

  private record MapD(List<D[]> pairs) implements D {}

  private record ListD(List<D> items) implements D {}

  private record IntD(BigInteger v) implements D {}

  private record Other() implements D {}

  private static D parse(byte[] cbor) {
    return parse(new CborReader(MemorySegment.ofArray(cbor)));
  }

  private static D parse(CborReader r) {
    int m = r.peekMajorType();
    switch (m) {
      case 6 -> {
        long tag = r.readTag();
        if (tag == 2 || tag == 3) {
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
      case 0, 1 -> {
        return new IntD(r.readBigInteger());
      }
      case 2 -> {
        r.readByteString();
        return new Other();
      }
      case 4 -> {
        long n = r.readArrayHeader();
        var items = new java.util.ArrayList<D>();
        if (n < 0) {
          while (!r.tryReadBreak()) {
            items.add(parse(r));
          }
        } else {
          for (long i = 0; i < n; i++) {
            items.add(parse(r));
          }
        }
        return new ListD(items);
      }
      case 5 -> {
        long n = r.readMapHeader();
        var pairs = new java.util.ArrayList<D[]>();
        if (n < 0) {
          while (!r.tryReadBreak()) {
            pairs.add(new D[] {parse(r), parse(r)});
          }
        } else {
          for (long i = 0; i < n; i++) {
            pairs.add(new D[] {parse(r), parse(r)});
          }
        }
        return new MapD(pairs);
      }
      default -> throw new IllegalStateException("unexpected CBOR major type " + m);
    }
  }
}
