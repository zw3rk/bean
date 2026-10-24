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

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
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
import org.openjdk.jmh.infra.Blackhole;

/**
 * NDC-4 (PLAN 6.16, NDC-C3): what folding {@code n} transactions' certificates, one transaction at
 * a time, costs with an immutable {@link CertState} per step versus one {@link
 * CertState.Accumulator}. {@code MempoolRevalidationBench} measures the mempool passes end to end;
 * this isolates the fold, and prices the passes that are NOT in that bench: the forge's re-check of
 * the packed subset ({@code ForgeRetention}), which folds each kept transaction into a copy of the
 * parent snapshot. A block holds at most {@code maxBlockBodySize / ~250 B} such transactions, so
 * {@code n = 450} is the forge-shaped size and {@code n = 4000} the mempool-shaped one.
 *
 * <p>Run: {@code gradle :benchmark:jmh -q "-PjmhArgs=-f 1 -wi 2 -i 3 -w 1 -r 1 CertStateFold"}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 1)
@State(Scope.Benchmark)
public class CertStateFoldBench {

  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long POOL_DEPOSIT = 500_000_000L;

  /** Transactions folded: forge-shaped (one block) and mempool-shaped. */
  @Param({"450", "4000"})
  public int n;

  private List<Certificates> txs;

  @Setup
  public void setUp() {
    byte[] pool = new byte[28];
    pool[0] = 0x77;
    txs = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      byte[] hash = new byte[28];
      ByteBuffer.wrap(hash).putInt(i);
      Credential stake = Credential.keyHash(hash);
      txs.add(
          new Certificates(
              0,
              0,
              false,
              KEY_DEPOSIT,
              0,
              List.of(
                  new Cert.RegStaking(stake, OptionalLong.of(KEY_DEPOSIT)),
                  new Cert.DelegStaking(stake, new Cert.Delegatee.Stake(pool)))));
    }
  }

  /** One new immutable state per transaction: what the forge re-check still does. */
  @Benchmark
  public void immutablePerTransaction(Blackhole bh) {
    CertState state = CertState.EMPTY;
    for (Certificates certs : txs) {
      state = state.applyCertificates(certs, KEY_DEPOSIT, POOL_DEPOSIT, 0L);
    }
    bh.consume(state);
  }

  /** One accumulator for the whole pass: what the mempool passes do now. */
  @Benchmark
  public void accumulator(Blackhole bh) {
    CertState.Accumulator acc = new CertState.Accumulator(CertState.EMPTY);
    for (Certificates certs : txs) {
      acc.apply(certs, KEY_DEPOSIT, POOL_DEPOSIT, 0L);
      bh.consume(acc.state()); // a read between transactions, as a pass does
    }
    bh.consume(acc.state());
  }
}
