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
import com.zw3rk.bean.ledger.conway.Certificates;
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
 * Regression — Class A phase-2 cost over-count, V1-SPEND memory cluster (work/classA-rca).
 *
 * <p><b>Bug.</b> A transaction may carry the <em>same datum twice</em> in its witness {@code
 * plutus_data} field (a CBOR set/array on the wire). The node stores witness datums in a {@code
 * Map DatumHash Data} ({@code TxDats} — Alonzo {@code TxWits.hs}: {@code TxDatsRaw (Map DataHash
 * Data)}) and builds both the V1 {@code txInfoData} ({@code map transDataPair (Map.toList (unTxDats
 * …))}, Alonzo {@code TxInfo.hs}) and the V2/V3 datum {@code Map} from it — so duplicates collapse
 * to a single entry. Bean decoded {@code plutus_data} as a flat list ({@code ConwayTx} witness key
 * 4) and emitted <em>both</em> copies into {@code txInfoData}. The extra {@code (DatumHash, Datum)}
 * tuple is a constant, input-independent chunk of {@code Data} the script folds over — a
 * safe-direction phase-2 ExBudget over-count (bean rejects a tx the chain accepted). Found on
 * preprod tx {@code 6d6dadc37ad3fbc6c67d53865102826e7c025f60217fbd3d633f8ac0e3b9fadd}, whose
 * witness set carries datum hash {@code 4ba6b831…} twice: bean's V1 {@code txInfoData} had 4
 * entries where the node has 3.
 *
 * <p><b>Fix.</b> {@code ScriptContextBuilder.sortedDatums} now deduplicates by Blake2b-256 hash
 * before sorting (keep-first), so both the V1 assoc-list and the V2/V3 map carry one entry per
 * distinct datum hash — matching the node's {@code TxDats} Map.
 *
 * <p>This is a synthetic ground-truth test (CLAUDE.md): the witness set is built with a known
 * duplicate, so the expected {@code txInfoData} size (1, not 2) is hand-known. The live
 * byte-for-byte oracle confirmation against the node's {@code v1info} TxInfo is in the RCA writeup.
 */
final class Regression_duplicate_witness_datum_dedup {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] baseAddress(byte[] payHash) {
    byte[] addr = new byte[57];
    addr[0] = 0x00;
    System.arraycopy(payHash, 0, addr, 1, 28);
    System.arraycopy(filled(28, 0xDD), 0, addr, 29, 28);
    return addr;
  }

  private static final byte[] IN_TXID = filled(32, 0xAA);
  private static final byte[] SCRIPT_HASH = filled(28, 0xEE);
  // One witness datum, supplied TWICE in the witness set — the duplicate the bug double-counted.
  private static final byte[] DATUM = Builtins.encodeCborInteger(BigInteger.valueOf(42));
  private static final byte[] REDEEMER = Builtins.encodeCborInteger(BigInteger.valueOf(7));

  private static Transaction spendingTx() {
    return new Transaction(
        filled(32, 0x01),
        List.of(new Transaction.Input(IN_TXID, 0)),
        List.of(new Transaction.Output(baseAddress(filled(28, 0xCC)), Transaction.Value.ada(1000))),
        100,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(filled(28, 0xBB)),
        new Transaction.ValidityInterval(OptionalLong.of(10), OptionalLong.of(20)),
        MultiAsset.EMPTY);
  }

  /** Witness set with the SAME datum supplied twice (the on-chain duplicate-datum shape). */
  private static WitnessSet witnessWithDuplicateDatum() {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(DATUM, DATUM), // <-- duplicate datum
        List.of(
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.SPEND, 0, new byte[0], REDEEMER, 1000, 1000)));
  }

  private static Map<Transaction.Input, UtxoEntry> utxo() {
    return Map.of(
        new Transaction.Input(IN_TXID, 0),
        new UtxoEntry(1000, Credential.scriptHash(SCRIPT_HASH), MultiAsset.EMPTY));
  }

  @Test
  void v1TxInfoDataDedupsDuplicateWitnessDatum() {
    byte[] ctx =
        ScriptContextBuilder.buildContext(
            WitnessSet.PlutusScript.Language.V1,
            witnessWithDuplicateDatum().redeemers().getFirst(),
            spendingTx(),
            witnessWithDuplicateDatum(),
            utxo());
    // V1 ScriptContext = Constr 0 [TxInfo, Purpose]; TxInfo field 8 = txInfoData (assoc List).
    D txInfo = ((Constr) parse(ctx)).fields().get(0);
    D data = ((Constr) txInfo).fields().get(8);
    assertEquals(
        1,
        ((ListD) data).items().size(),
        "duplicate witness datum must collapse to ONE txInfoData entry (node TxDats is a Map)");
  }

  @Test
  void v2TxInfoDataDedupsDuplicateWitnessDatum() {
    byte[] ctx =
        ScriptContextBuilder.buildContext(
            WitnessSet.PlutusScript.Language.V2,
            witnessWithDuplicateDatum().redeemers().getFirst(),
            spendingTx(),
            witnessWithDuplicateDatum(),
            utxo());
    // V2 ScriptContext = Constr 0 [TxInfo, Purpose]; TxInfo field 10 = txInfoData (a Map).
    D txInfo = ((Constr) parse(ctx)).fields().get(0);
    D data = ((Constr) txInfo).fields().get(10);
    assertEquals(
        1,
        ((MapD) data).pairs().size(),
        "duplicate witness datum must collapse to ONE txInfoData map entry");
  }

  // ---- minimal Plutus Data decoder (handles bean's indefinite list/map nodes) ----

  private sealed interface D permits Constr, MapD, ListD, IntD, BytesD {}

  private record Constr(long tag, List<D> fields) implements D {}

  private record MapD(List<D[]> pairs) implements D {}

  private record ListD(List<D> items) implements D {}

  private record IntD(BigInteger v) implements D {}

  private record BytesD(byte[] v) implements D {}

  private static D parse(byte[] cbor) {
    return parse(new CborReader(MemorySegment.ofArray(cbor)));
  }

  private static D parse(CborReader r) {
    int m = r.peekMajorType();
    switch (m) {
      case 6 -> {
        long tag = r.readTag();
        long ct;
        if (tag >= 121 && tag <= 127) {
          ct = tag - 121;
        } else if (tag >= 1280 && tag <= 1407) {
          ct = tag - 1280 + 7;
        } else {
          throw new IllegalStateException("unexpected Data tag " + tag);
        }
        long n = r.readArrayHeader();
        List<D> fields = new java.util.ArrayList<>();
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
        return new BytesD(r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
      }
      case 4 -> {
        long n = r.readArrayHeader();
        List<D> items = new java.util.ArrayList<>();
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
        List<D[]> pairs = new java.util.ArrayList<>();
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
