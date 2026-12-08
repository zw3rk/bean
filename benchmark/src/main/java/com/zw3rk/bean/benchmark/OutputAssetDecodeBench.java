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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

/**
 * Multi-asset output decode sweep: the alpha.3/alpha.4 hot path every UTxO read pays.
 *
 * <p>A Babbage {@code [addr, [coin, multiasset]]} output is synthesised once per {@code assets}
 * count (one policy, fixed-width big-endian names so keys stay in canonical byte order) and each
 * invocation decodes it via {@link ConwayTx#decodeTxOutEntry}, the same entry point the ledger and
 * the N2C UTxO queries use. Run: {@code gradle :benchmark:jmh -q
 * "-PjmhArgs=-f 1 -wi 2 -i 3 OutputAssetDecode"}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@State(Scope.Thread)
public class OutputAssetDecodeBench {

  /** Assets under one policy in the synthesised output. */
  @Param({"1", "16", "64", "256"})
  public int assets;

  private byte[] outputCbor;

  @Setup
  public void setup() {
    byte[] policy = new byte[28];
    policy[0] = 0x11;
    byte[] address = new byte[29];
    address[0] = 0x61;
    for (int i = 1; i < address.length; i++) {
      address[i] = 0x22;
    }
    CborWriter w = new CborWriter(64 + assets * 16);
    w.writeArrayHeader(2);
    w.writeBytes(address);
    w.writeArrayHeader(2);
    w.writeUInt(1_000_000L);
    w.writeMapHeader(1);
    w.writeBytes(policy);
    w.writeMapHeader(assets);
    for (int i = 0; i < assets; i++) {
      byte[] name = ByteBuffer.allocate(4).putInt(i).array();
      w.writeBytes(name);
      w.writeUInt(1_000_000L + i);
    }
    outputCbor = w.toByteArray();
  }

  /**
   * Decode one multi-asset output; the per-read cost of UTxO-heavy validation. Returns the asset
   * count so the harness (and the smoke test) consumes the decoded value.
   */
  @Benchmark
  public int decode() {
    UtxoEntry entry = ConwayTx.decodeTxOutEntry(outputCbor);
    if (entry.coin() != 1_000_000L) {
      throw new IllegalStateException("fixture coin mismatch: " + entry.coin());
    }
    return entry.assets().quantities().size();
  }
}
