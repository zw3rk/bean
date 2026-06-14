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

import com.zw3rk.bean.crypto.Ed25519;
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
 * The irreducible cryptographic unit on the witness-verification path: one Ed25519 signature
 * verification (the default BouncyCastle backend — pure JVM, no native access). A full block can
 * carry thousands of these, verified serially today (see {@code
 * lode/research/performance/chain-sync-and-block-adoption.md} §2); this isolates the per-signature
 * cost that parallelising the witness loop (T2) would amortise.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
@Fork(value = 1)
@State(Scope.Benchmark)
public class Ed25519VerifyBench {

    private byte[] publicKey;
    private byte[] message;
    private byte[] signature;

    @Setup
    public void setup() {
        byte[] secretKey = new byte[32];
        for (int i = 0; i < 32; i++) {
            secretKey[i] = (byte) (i * 7 + 1);
        }
        this.publicKey = Ed25519.derivePublicKey(secretKey);
        this.message = new byte[32]; // a tx id is 32 bytes
        for (int i = 0; i < 32; i++) {
            this.message[i] = (byte) (i * 3 + 2);
        }
        this.signature = Ed25519.sign(secretKey, message);
    }

    @Benchmark
    public boolean verify() {
        return Ed25519.verify(publicKey, message, signature);
    }
}
