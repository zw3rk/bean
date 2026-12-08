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

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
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
 * Epoch-boundary stake aggregation: the snapshot freeze plus the read-outs the boundary and the
 * reward calculation pay.
 *
 * <p>{@code freeze} constructs a {@link StakeSnapshot} from plain maps, exercising the
 * epoch-boundary freeze path (the constructor copies the stake map into the {@code
 * CredentialLongMap}-backed view once). {@code totalStake} and {@code stakeByPool} run on the
 * frozen snapshot, the same calls the boundary read-out makes. Run: {@code gradle :benchmark:jmh
 * -q "-PjmhArgs=-f 1 -wi 2 -i 3 StakeSnapshot"}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@State(Scope.Thread)
public class StakeSnapshotBench {

  /** Delegated credentials in the synthesised snapshot. */
  @Param({"4096", "65536"})
  public int size;

  private Map<Credential, Long> stake;
  private Map<Credential, byte[]> delegations;
  private StakeSnapshot snapshot;

  @Setup
  public void setup() {
    byte[][] pools = new byte[8][];
    for (int p = 0; p < pools.length; p++) {
      pools[p] = new byte[28];
      pools[p][0] = (byte) (0x70 + p);
    }
    stake = new LinkedHashMap<>(size * 2);
    delegations = new HashMap<>(size * 2);
    for (int i = 0; i < size; i++) {
      byte[] hash = new byte[28];
      ByteBuffer.wrap(hash).putInt(i);
      Credential credential = Credential.keyHash(hash);
      stake.put(credential, 1_000_000L + i);
      delegations.put(credential, pools[i % pools.length]);
    }
    snapshot = new StakeSnapshot(stake, delegations);
  }

  /** Freeze plain maps into the boundary snapshot (the per-epoch copy into compact storage). */
  @Benchmark
  public StakeSnapshot freeze() {
    return new StakeSnapshot(stake, delegations);
  }

  /** Sum the delegated stake without the per-pool grouping. */
  @Benchmark
  public long totalStake() {
    return snapshot.totalStake();
  }

  /** Aggregate stake by pool, keyed by pool-id hex. */
  @Benchmark
  public Map<String, Long> stakeByPool() {
    return snapshot.stakeByPool();
  }
}
