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
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.ledger.conway.RawTx;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * The cost of one forge-time body pack — {@link BlockPacker#packRaw} over a mempool snapshot at the
 * enacted block limits. The instrument for M-PACKQ.
 *
 * <p><b>What it is measuring.</b> {@code pack} calls {@code BlockForge.body(selectedRaw).size()}
 * once per accepted candidate and has no early exit once the body is full, so the structure is
 * {@code O(N × maxBlockBodySize)} in re-encoded bytes: past the point where the block fills, every
 * remaining candidate still appends, re-encodes the whole ~88 KiB body, and is removed again.
 * {@code ProducerWiring.packForForgeRechecked} can run it twice per forge tick.
 *
 * <p>Whether that structure is a <b>material</b> cost is the question the finding is marked P for,
 * and the house rule is to measure before optimising. The sweep over {@code candidates} is the
 * measurement: the per-tick budget is the forge slot (1 s on every network bean follows), so read
 * the numbers against that, not against each other.
 *
 * <p>Parameters are the deployed ones: {@code maxBlockBodySize} 90112 (Conway preview/preprod/
 * mainnet) and a ~330-byte payment transaction (one input, two outputs, one vkey witness) — the
 * shape of the flood traffic that produces a deep mempool in the first place. ~250 such
 * transactions fill a body, so every candidate beyond that is a re-encode that yields nothing.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 1)
@State(Scope.Benchmark)
public class BlockPackerBench {

  /** Conway's deployed maxBlockBodySize on preview, preprod and mainnet. */
  private static final long MAX_BLOCK_BODY_SIZE = 90_112L;

  /** Mempool depth. 250 fills a body; the rest is the part the packer re-encodes for nothing. */
  @Param({"250", "1000", "10000", "50000"})
  public int candidates;

  private List<RawTx> snapshot;
  private BlockPacker.Limits limits;

  @Setup
  public void setup() {
    this.limits = new BlockPacker.Limits(MAX_BLOCK_BODY_SIZE, 0, 0);
    List<RawTx> txs = new ArrayList<>(candidates);
    for (int i = 0; i < candidates; i++) {
      txs.add(paymentTx(i));
    }
    this.snapshot = List.copyOf(txs);
  }

  @Benchmark
  public int pack() {
    return BlockPacker.packRaw(snapshot, limits).selected().size();
  }

  /** A ~330-byte one-input / two-output payment with a single vkey witness, distinct per {@code i}. */
  private static RawTx paymentTx(int i) {
    byte[] txId = new byte[32];
    txId[0] = (byte) (i >>> 24);
    txId[1] = (byte) (i >>> 16);
    txId[2] = (byte) (i >>> 8);
    txId[3] = (byte) i;
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(txId)
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(2)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addr(0x11))
            .writeUInt(1)
            .writeUInt(1_500_000L)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addr(0x22))
            .writeUInt(1)
            .writeUInt(2_500_000L)
            .writeUInt(2) // fee
            .writeUInt(170_000L)
            .writeUInt(3) // ttl
            .writeUInt(100_000_000L + i)
            .toByteArray();
    byte[] witnessSet =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0) // vkey witnesses
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(new byte[32]) // vkey
            .writeBytes(new byte[64]) // signature
            .toByteArray();
    return new RawTx(body, witnessSet, null, true);
  }

  private static byte[] addr(int fill) {
    byte[] a = new byte[57]; // base address (header + payment hash + stake hash)
    a[0] = 0x00;
    java.util.Arrays.fill(a, 1, a.length, (byte) fill);
    return a;
  }
}
