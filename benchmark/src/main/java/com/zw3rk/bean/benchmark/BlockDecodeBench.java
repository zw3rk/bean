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
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * The cost of decoding one block — {@link BlockView#decode} (era + header + body segments) followed
 * by {@link ConwayBlockBody#decode} (the transactions). The pre-refactor follow path paid this 3×
 * per block; T1.1 cut it to once (see {@code
 * lode/research/performance/chain-sync-and-block-adoption.md} §2). This measures the single decode
 * that remains. Uses a small synthetic empty-body Conway block so the benchmark is self-contained;
 * point it at corpus blocks later for a realistic transaction mix.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
@Fork(value = 1)
@State(Scope.Benchmark)
public class BlockDecodeBench {

    private byte[] block;

    @Setup
    public void setup() {
        this.block = emptyConwayBlock();
    }

    @Benchmark
    public int decode() {
        BlockView view = BlockView.decode(block);
        ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
        return body.transactions().size(); // returned so JMH cannot dead-code-eliminate the work
    }

    private static byte[] filled(int n, int b) {
        byte[] a = new byte[n];
        Arrays.fill(a, (byte) b);
        return a;
    }

    /** A structurally-valid era-tagged Conway block [7, [header, 4 empty body segments]]. */
    private static byte[] emptyConwayBlock() {
        byte[] header =
            new CborWriter()
                .writeArrayHeader(2)
                .writeArrayHeader(10)
                .writeUInt(1) // block_number
                .writeUInt(42) // slot
                .writeNull() // prev_hash
                .writeBytes(filled(32, 0x11)) // issuer_vkey
                .writeBytes(filled(32, 0x22)) // vrf_vkey
                .writeArrayHeader(2)
                .writeBytes(filled(64, 0x33))
                .writeBytes(filled(80, 0x44)) // vrf_cert
                .writeUInt(4) // block_body_size
                .writeBytes(filled(32, 0x55)) // block_body_hash (not verified by decode)
                .writeArrayHeader(4)
                .writeBytes(filled(32, 0x66))
                .writeUInt(0)
                .writeUInt(0)
                .writeBytes(filled(64, 0x77)) // operational_cert
                .writeArrayHeader(2)
                .writeUInt(9)
                .writeUInt(0) // [protocol_version]
                .writeBytes(filled(448, 0x88)) // body_signature
                .toByteArray();
        List<byte[]> segments =
            List.of(
                new byte[] {(byte) 0x80}, // transaction_bodies = []
                new byte[] {(byte) 0x80}, // transaction_witness_sets = []
                new byte[] {(byte) 0xA0}, // auxiliary_data_set = {}
                new byte[] {(byte) 0x80}); // invalid_transactions = []
        CborWriter w =
            new CborWriter()
                .writeArrayHeader(2)
                .writeUInt(BlockView.CONWAY_BLOCK)
                .writeArrayHeader(1 + segments.size())
                .writeEncoded(header);
        for (byte[] seg : segments) {
            w.writeEncoded(seg);
        }
        return w.toByteArray();
    }
}
