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
import java.util.stream.IntStream;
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
 * The T2 question, priced: verifying a whole block's worth of vkey witnesses <b>serially</b> (what
 * {@code Witnessing.vkeyWitnessesValid} does today — a {@code for} loop, one {@code Ed25519.verify}
 * at a time) versus <b>in parallel</b>. The research flags this as the cost that dominates the
 * moment CONS-2 moves from monitor to enforce: a full block can carry hundreds to thousands of
 * independent signatures, and {@link Ed25519VerifyBench} measured one verify at ~230&micro;s — so a
 * busy block is tens to hundreds of milliseconds of pure serial crypto (see {@code
 * lode/research/performance/chain-sync-and-block-adoption.md} §1-2, T2).
 *
 * <p>The parallel mode uses data-parallelism over the common {@link java.util.concurrent.ForkJoinPool
 * ForkJoinPool} ({@code IntStream.parallel}), <b>not</b> virtual threads. Each verify is CPU-bound
 * (no blocking I/O), so virtual threads would give no speed-up — they multiplex onto the same small
 * set of carrier threads. Real throughput here comes from spreading independent verifications across
 * physical cores, which is exactly what a fork/join data-parallel pipeline does. This benchmark is
 * therefore the faithful before/after for whatever {@code Witnessing} ends up doing.
 *
 * <p>Witness counts span a small ({@code 16}), medium ({@code 256}) and busy-block ({@code 1024})
 * load so the serial→parallel crossover is visible: at small N the fork/join overhead can dominate;
 * at large N the parallel speed-up approaches the core count. Synthesised signatures (deterministic
 * per index) keep the benchmark self-contained — the verify cost is identical to a real witness's,
 * so no corpus is needed for this micro-measurement.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
@Fork(value = 1)
@State(Scope.Benchmark)
public class WitnessVerifyBench {

    /** Number of independent vkey witnesses to verify per block — JMH injects each value. */
    @Param({"16", "256", "1024"})
    public int witnessCount;

    /** {@code serial} = today's loop; {@code parallel} = fork/join data-parallel (the T2 target). */
    @Param({"serial", "parallel"})
    public String mode;

    private byte[][] publicKeys;
    private byte[][] messages;
    private byte[][] signatures;

    @Setup
    public void setup() {
        publicKeys = new byte[witnessCount][];
        messages = new byte[witnessCount][];
        signatures = new byte[witnessCount][];
        for (int i = 0; i < witnessCount; i++) {
            byte[] secretKey = new byte[32];
            byte[] message = new byte[32]; // a tx id is 32 bytes
            for (int j = 0; j < 32; j++) {
                // Distinct, deterministic per (witness, byte) so every signature is independent.
                secretKey[j] = (byte) (i * 31 + j * 7 + 1);
                message[j] = (byte) (i * 13 + j * 3 + 2);
            }
            publicKeys[i] = Ed25519.derivePublicKey(secretKey);
            signatures[i] = Ed25519.sign(secretKey, message);
            messages[i] = message;
        }
    }

    @Benchmark
    public boolean verifyAll() {
        return switch (mode) {
            case "serial" -> verifySerial();
            case "parallel" -> verifyParallel();
            default -> throw new IllegalArgumentException("unknown mode: " + mode);
        };
    }

    /** The current behaviour: verify each witness in turn, short-circuiting on the first invalid. */
    private boolean verifySerial() {
        for (int i = 0; i < witnessCount; i++) {
            if (!Ed25519.verify(publicKeys[i], messages[i], signatures[i])) {
                return false;
            }
        }
        return true;
    }

    /** Fork/join data-parallel verification — the independent verifies spread across cores. */
    private boolean verifyParallel() {
        return IntStream.range(0, witnessCount)
            .parallel()
            .allMatch(i -> Ed25519.verify(publicKeys[i], messages[i], signatures[i]));
    }
}
