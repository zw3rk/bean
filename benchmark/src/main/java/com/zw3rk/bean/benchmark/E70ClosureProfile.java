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
package com.zw3rk.bean.benchmark;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ValidationCostProbe;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.node.localclient.LedgerHandleTxApplier;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;

/** Valid, distinct transactions sharing the 180 heavy references from the captured e70 fixture. */
public final class E70ClosureProfile {
  private static final byte[] SEED = filled(32, 0x11);
  private static final byte[] KH = Blake2b.hash224(Ed25519.derivePublicKey(SEED));
  private static final WitnessSet.PlutusScript SUCCEEDS =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V4,
          HexFormat.of()
              .parseHex(
                  "58590102003322232993370e90014800c880094a39900191000a4532600c00328009803800a500249285"
                      + "28899319801a49035054350049a930dd54c9bac001914800c8a400645001006802400a6eb8c02400424"
                      + "4440045742ae701"));

  private E70ClosureProfile() {}

  public static void main(String[] args) throws Exception {
    boolean verifyOnly = Arrays.asList(args).contains("--verify-only");
    Path fixture =
        Path.of("node-app/src/test/resources/leios/magic164-e70-refscript-tx-74364070.cbor.gz");
    if (!Files.exists(fixture))
      fixture =
          Path.of(
              "../node-app/src/test/resources/leios/magic164-e70-refscript-tx-74364070.cbor.gz");
    byte[] bytes;
    try (var in = new GZIPInputStream(Files.newInputStream(fixture))) {
      bytes = in.readAllBytes();
    }
    CborReader r = new CborReader(MemorySegment.ofArray(bytes));
    if (r.readArrayHeader() != 4) throw new IllegalStateException("fixture envelope");
    byte[] captured = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    long count = r.readMapHeader();
    Map<Transaction.Input, byte[]> outputs = new HashMap<>();
    for (long i = 0; i < count; i++) {
      if (r.readArrayHeader() != 2) throw new IllegalStateException("fixture input");
      var key =
          new Transaction.Input(r.readByteString().toArray(ValueLayout.JAVA_BYTE), r.readUInt());
      outputs.put(key, r.readByteString().toArray(ValueLayout.JAVA_BYTE));
    }
    long[] v3 = costs(r), v4 = costs(r);
    LeiosPrototype.arm(LeiosPrototype.W42);
    var refs = DijkstraTx.decodeClosureEntry(captured).body().conway().referenceInputs();
    if (refs.size() != 180) throw new IllegalStateException("expected 180 references");
    for (var ref : refs) {
      byte[] raw = outputs.get(ref);
      if (raw == null || ConwayTx.decodeTxOutEntry(raw).assets().quantities().size() != 1024)
        throw new IllegalStateException("reference is not the e70 1024-asset shape");
    }
    List<DijkstraTx.DecodedTransaction> transactions = new ArrayList<>();
    for (int i = 0; i < 50; i++) {
      byte[] spend = Blake2b.hash256(new byte[] {11, (byte) i});
      byte[] collateral = Blake2b.hash256(new byte[] {12, (byte) i});
      outputs.put(new Transaction.Input(spend, 0), txOut(2_000_000));
      outputs.put(new Transaction.Input(collateral, 0), txOut(5_000_000));
      transactions.add(DijkstraTx.decodeClosureEntry(signed(body(spend, collateral, refs))));
    }
    SettledStore store =
        new SettledStore() {
          public UtxoLookup lookup(byte[] id, long index) {
            byte[] raw = outputs.get(new Transaction.Input(id, index));
            return raw == null ? UtxoLookup.ABSENT : new UtxoLookup.Present(raw);
          }

          public void put(byte[] id, long index, byte[] value, long slot) {
            throw new UnsupportedOperationException();
          }

          public void delete(byte[] id, long index, long slot) {
            throw new UnsupportedOperationException();
          }

          public UtxoRun flush(long slot) {
            throw new UnsupportedOperationException();
          }

          public long highestFlushedSlot() {
            return 0;
          }
        };
    ProtocolParams params =
        new ProtocolParams(
            0,
            0,
            0,
            0,
            0,
            0,
            Ratio.ZERO,
            0,
            0,
            0,
            0,
            0,
            0,
            new CostModels(Map.of(CostModels.PLUTUS_V3, v3, CostModels.PLUTUS_V4, v4)));
    int runs = verifyOnly ? 1 : 20;
    for (int i = 0; i < runs; i++) {
      var applier =
          new LedgerHandleTxApplier(
              42, params, -1, CertState.EMPTY, GovState.seeded(Map.of(), Map.of()), true);
      LedgerHandle state = LedgerHandle.base(store);
      try (var probe = ValidationCostProbe.begin()) {
        long start = verifyOnly ? 0 : System.nanoTime();
        for (var tx : transactions) state = applier.applyDecoded(state, tx);
        long elapsed = verifyOnly ? 0 : System.nanoTime() - start;
        if (state.depth() != 50)
          throw new IllegalStateException("expected 50 applied transactions");
        var counts = probe.counts();
        System.out.printf(
            "%d,%s,%d,%d,%d%n",
            i,
            verifyOnly ? "verify" : (i < 10 ? "warmup" : "sample"),
            elapsed,
            counts.getOrDefault(ValidationCostProbe.Work.RAW_LOOKUP, 0L),
            counts.getOrDefault(ValidationCostProbe.Work.OUTPUT_DECODE, 0L));
      }
    }
  }

  private static byte[] body(byte[] spend, byte[] collateral, List<Transaction.Input> refs) {
    Map<Integer, byte[]> f = new TreeMap<>();
    f.put(0, inputSet(List.of(new Transaction.Input(spend, 0))));
    f.put(1, encoded(w -> w.writeArrayHeader(1).writeEncoded(txOut(1_800_000))));
    f.put(2, encoded(w -> w.writeUInt(200_000)));
    f.put(13, inputSet(List.of(new Transaction.Input(collateral, 0))));
    f.put(
        14,
        encoded(
            w ->
                w.writeTag(258)
                    .writeArrayHeader(2)
                    .writeArrayHeader(2)
                    .writeUInt(0)
                    .writeBytes(KH)
                    .writeArrayHeader(2)
                    .writeUInt(1)
                    .writeBytes(SUCCEEDS.scriptHash())));
    f.put(18, inputSet(refs));
    return map(f);
  }

  private static byte[] signed(byte[] body) {
    Map<Integer, byte[]> ws = new TreeMap<>();
    ws.put(
        0,
        encoded(
            w ->
                w.writeArrayHeader(1)
                    .writeArrayHeader(2)
                    .writeBytes(Ed25519.derivePublicKey(SEED))
                    .writeBytes(Ed25519.sign(SEED, Blake2b.hash256(body)))));
    ws.put(
        5,
        encoded(
            w ->
                w.writeMapHeader(1)
                    .writeArrayHeader(2)
                    .writeUInt(6)
                    .writeUInt(1)
                    .writeArrayHeader(2)
                    .writeUInt(0)
                    .writeArrayHeader(2)
                    .writeUInt(14_000_000)
                    .writeUInt(10_000_000_000L)));
    ws.put(8, encoded(w -> w.writeTag(258).writeArrayHeader(1).writeBytes(SUCCEEDS.cbor())));
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(map(ws))
        .writeNull()
        .writeBool(true)
        .toByteArray();
  }

  private static byte[] inputSet(List<Transaction.Input> inputs) {
    return encoded(
        w -> {
          w.writeTag(258).writeArrayHeader(inputs.size());
          for (var in : inputs)
            w.writeArrayHeader(2).writeBytes(in.txIdReadOnly()).writeUInt(in.index());
        });
  }

  private static byte[] txOut(long coin) {
    byte[] address = new byte[29];
    address[0] = 0x60;
    System.arraycopy(KH, 0, address, 1, 28);
    return encoded(
        w -> w.writeMapHeader(2).writeUInt(0).writeBytes(address).writeUInt(1).writeUInt(coin));
  }

  private static byte[] map(Map<Integer, byte[]> fields) {
    CborWriter w = new CborWriter().writeMapHeader(fields.size());
    for (var e : fields.entrySet()) w.writeUInt(e.getKey()).writeEncoded(e.getValue());
    return w.toByteArray();
  }

  private static byte[] encoded(Consumer<CborWriter> f) {
    CborWriter w = new CborWriter();
    f.accept(w);
    return w.toByteArray();
  }

  private static long[] costs(CborReader r) {
    long[] a = new long[(int) r.readArrayHeader()];
    for (int i = 0; i < a.length; i++) a[i] = r.readInt();
    return a;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
