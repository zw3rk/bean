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
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.infra.Blackhole;

/** Isolated asset-copy/net and e70 raw-output decode work; no phase-2 verdict is inferred. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
public class ValidationAssetBench {
  @State(Scope.Thread)
  public static class Assets {
    @Param({"sequential", "collision"})
    public String shape;

    @Param({"512"})
    public int size;

    Map<AssetId, BigInteger> source;
    MultiAsset bundle;

    @Setup
    public void setup() {
      source = new LinkedHashMap<>();
      for (int i = 0; i < size; i++) {
        byte[] name = new byte[6];
        if (shape.equals("collision")) {
          for (int pair = 0; pair < 3; pair++) {
            int a = (i >>> (3 * pair)) & 7;
            name[2 * pair] = (byte) a;
            name[2 * pair + 1] = (byte) (127 - 31 * a);
          }
        } else {
          name[4] = (byte) (i / 31);
          name[5] = (byte) (i % 31);
        }
        source.put(new AssetId(new byte[28], name), BigInteger.ONE);
      }
      if (source.size() != size) throw new IllegalStateException("duplicate asset names");
      bundle = new MultiAsset(source);
    }
  }

  @State(Scope.Thread)
  public static class HeavyReferences {
    List<byte[]> outputs;

    @Setup
    public void setup() throws Exception {
      Path fixture =
          Path.of(
              System.getProperty(
                  "e55.fixture",
                  "../node-app/src/test/resources/leios/magic164-e70-refscript-tx-74364070.cbor.gz"));
      if (!Files.exists(fixture) && System.getProperty("e55.fixture") == null) {
        fixture =
            Path.of("node-app/src/test/resources/leios/magic164-e70-refscript-tx-74364070.cbor.gz");
      }
      byte[] bytes;
      try (var in = new GZIPInputStream(Files.newInputStream(fixture))) {
        bytes = in.readAllBytes();
      }
      CborReader r = new CborReader(MemorySegment.ofArray(bytes));
      if (r.readArrayHeader() != 4) throw new IllegalStateException("fixture envelope");
      byte[] entry = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
      long count = r.readMapHeader();
      Map<Transaction.Input, byte[]> byInput = new HashMap<>();
      for (long i = 0; i < count; i++) {
        if (r.readArrayHeader() != 2) throw new IllegalStateException("fixture input");
        Transaction.Input input =
            new Transaction.Input(r.readByteString().toArray(ValueLayout.JAVA_BYTE), r.readUInt());
        byInput.put(input, r.readByteString().toArray(ValueLayout.JAVA_BYTE));
      }
      LeiosPrototype.arm(LeiosPrototype.W42);
      var tx = DijkstraTx.decodeClosureEntry(entry);
      outputs = new ArrayList<>();
      for (Transaction.Input input : tx.body().conway().referenceInputs()) {
        byte[] raw = byInput.get(input);
        if (raw == null || ConwayTx.decodeTxOutEntry(raw).assets().quantities().size() != 1024)
          throw new IllegalStateException("fixture missing 1024-asset reference");
        outputs.add(raw);
      }
      if (outputs.size() != 180) throw new IllegalStateException("expected 180 references");
    }
  }

  @Benchmark
  public MultiAsset immutableCopy(Assets assets) {
    return new MultiAsset(assets.source);
  }

  @Benchmark
  public Map<AssetId, BigInteger> netAssets(Assets assets) {
    Map<AssetId, BigInteger> net = new HashMap<>();
    assets.bundle.addInto(net, 1);
    return net;
  }

  @Benchmark
  public void decodeE70References(HeavyReferences references, Blackhole sink) {
    for (byte[] output : references.outputs) sink.consume(ConwayTx.decodeTxOutEntry(output));
  }
}
