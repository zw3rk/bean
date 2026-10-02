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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS94 (c). WS92's pre-fix refold logged {@code [stake-check] epoch 51: σ UTxO-stake DRIFT …
 * key:42b60e04… Δ=12000000000000} nine times. Every one of those checks ran while the boot replayed
 * the UTxO overlay from slot 0 (03:33:04 → 03:42:52, reaching slot 631799) after σ's CertState
 * rebuild had already reached the chain tip (slot 1112334): the check compared σ at the tip with
 * the UTxO hundreds of thousands of slots behind. On the oracle node's own chain (WS92 chain
 * reader) credential 42b60e04 holds 3 001 000 ADA from slot 324225 to 668331, then 15 001 000 ADA
 * (3M consumed at 668331, 15M produced at 668815): exactly the logged +12M. A check artifact, not σ
 * drift.
 *
 * <p>The check now compares only when σ and the UTxO stand at the same block, for the whole scan,
 * and otherwise reports that it did not compare.
 */
final class Regression_ws94_stake_check_compares_one_block {

  private static final byte[] STAKE = Ws39SettledFixtures.filled(28, 0x42);
  private static final Credential CRED = Credential.keyHash(STAKE);
  private static final long THREE_M = 3_000_000_000_000L;
  private static final long FIFTEEN_M = 15_000_000_000_000L;
  private static final Transaction.Input OLD = new Transaction.Input(new byte[32], 0);
  private static final Transaction.Input NEW =
      new Transaction.Input(Ws39SettledFixtures.filled(32, 1), 0);

  /** σ at block 1 with the 15M output. */
  private static LedgerStateTracker sigmaAtBlock1() {
    LedgerStateTracker sigma = Ws58ChainFixtures.sigma();
    sigma.ledgerState().seedUtxo(NEW, baseAddress(STAKE), FIFTEEN_M);
    sigma.applyBlock(Ws58ChainFixtures.point(0), Ws58ChainFixtures.block(new byte[][] {}));
    return sigma;
  }

  /**
   * (+) Red before the fix: σ at block 1, the UTxO still at an earlier block — reported as drift.
   */
  @Test
  void aUtxoBehindSigmaIsNotCompared() {
    LedgerStateTracker sigma = sigmaAtBlock1();
    Utxo utxo = new Utxo(new LedgerPoint(5, Ws39SettledFixtures.hashFor(99)));
    utxo.outputs.put(OLD, THREE_M);

    StakeConsistencyCheck.Aligned a = StakeConsistencyCheck.checkAligned(utxo, sigma);

    assertTrue(a.result().isEmpty(), "different blocks: no verdict, not a DRIFT of +12M");
    assertEquals(5, a.utxoPoint().slot());
    assertEquals(Ws58ChainFixtures.point(0), a.sigmaPoint());
  }

  /** (+) Red before the fix: the UTxO advanced while it was scanned. */
  @Test
  void aUtxoThatMovesDuringTheScanIsNotCompared() {
    LedgerStateTracker sigma = sigmaAtBlock1();
    Utxo utxo = new Utxo(Ws58ChainFixtures.point(0));
    utxo.outputs.put(NEW, FIFTEEN_M);
    utxo.moveOnScan = new LedgerPoint(20, Ws39SettledFixtures.hashFor(2));

    assertTrue(StakeConsistencyCheck.checkAligned(utxo, sigma).result().isEmpty());
  }

  /** (−) Same block, same stake: exact. */
  @Test
  void theSameBlockWithTheSameStakeIsExact() {
    LedgerStateTracker sigma = sigmaAtBlock1();
    Utxo utxo = new Utxo(Ws58ChainFixtures.point(0));
    utxo.outputs.put(NEW, FIFTEEN_M);

    assertTrue(StakeConsistencyCheck.checkAligned(utxo, sigma).result().orElseThrow().exact());
  }

  /** (−) Same block, different stake: a real drift is still reported. */
  @Test
  void theSameBlockWithDifferentStakeIsADrift() {
    LedgerStateTracker sigma = sigmaAtBlock1();
    Utxo utxo = new Utxo(Ws58ChainFixtures.point(0));
    utxo.outputs.put(OLD, THREE_M);

    StakeConsistencyCheck.Result r =
        StakeConsistencyCheck.checkAligned(utxo, sigma).result().orElseThrow();
    assertFalse(r.exact());
    assertEquals(FIFTEEN_M - THREE_M, r.netDelta());
  }

  private static byte[] baseAddress(byte[] stake) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    System.arraycopy(stake, 0, a, 29, 28);
    return a;
  }

  /** A UTxO at one point; optionally moves to {@link #moveOnScan} while it is scanned. */
  private static final class Utxo implements LiveUtxo {
    final Map<Transaction.Input, Long> outputs = new LinkedHashMap<>();
    LedgerPoint point;
    LedgerPoint moveOnScan;

    Utxo(LedgerPoint point) {
      this.point = point;
    }

    @Override
    public void forEachLiveOutput(LiveOutputVisitor visitor) {
      outputs.forEach((in, coin) -> visitor.visit(in, baseAddress(STAKE), coin));
      if (moveOnScan != null) {
        point = moveOnScan;
      }
    }

    @Override
    public LedgerPoint currentPoint() {
      return point;
    }

    @Override
    public Map<Transaction.Input, com.zw3rk.bean.ledger.conway.UtxoEntry> liveView() {
      return Map.of();
    }

    @Override
    public void attachBaseStore(RawUtxoStore base) {}

    @Override
    public void persist() {}

    @Override
    public void reset(LedgerPoint base) {}

    @Override
    public byte[] byTxIn(byte[] txInSetCbor) {
      return new byte[0];
    }

    @Override
    public byte[] byAddress(byte[] addressSetCbor) {
      return new byte[0];
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }
}
