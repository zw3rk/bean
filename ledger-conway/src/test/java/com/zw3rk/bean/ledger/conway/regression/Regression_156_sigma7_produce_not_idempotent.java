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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.IncrementalStake;
import com.zw3rk.bean.ledger.conway.Transaction;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * σ-7 mechanism (#156, task #33): {@link IncrementalStake#produce} is <b>not idempotent by output
 * ref</b>, and the asymmetry with {@link IncrementalStake#consume} makes a duplicate produce
 * <em>permanent</em> rather than transient.
 *
 * <p><b>The asymmetry, in two lines of {@code produce}:</b>
 *
 * <pre>{@code
 * byCredential.merge(stakeCred, coin, Long::sum);   // ALWAYS adds
 * index.put(outRef, new StakeRef(stakeCred, coin)); // OVERWRITES — one entry per ref
 * }</pre>
 *
 * Producing the same {@code outRef} twice adds {@code coin} twice to the aggregate but leaves a
 * single index entry, so the matching {@code consume} — which is driven by {@code index.remove} —
 * subtracts {@code coin} exactly once. The credential keeps {@code +coin} for the remainder of the
 * fold, and every later {@code freezeLiveSnapshot} carries it into {@code ssTotalActiveStake}: the
 * denominator of every pool's σ.
 *
 * <p><b>Why this matters for #156.</b> An inflated denominator pushes <em>every other</em> pool's σ
 * down. σ-7's certified measurement puts bean's mainnet total ~+0.31 % above cardano-node's, which
 * is enough to false-reject roughly one canonical header in 330 — the leadership false-reject that
 * wedged node-1's follow for 9.5 days. See {@code
 * lode/research/consensus/sigma7-certified-measurement.md} §4, which observed the affected
 * credentials carrying ~1.94× their true UTxO stake and inferred a produce/consume asymmetry; this
 * test names the exact lines and proves the residue is permanent.
 *
 * <p><b>Scope — mechanism, not trigger.</b> This pins how a duplicate produce becomes permanent
 * inflation. It does <em>not</em> claim the live fold performs one: what double-produces on the
 * mainnet path is still open (§8's offline replay). The fix for the mechanism is to make {@code
 * produce} idempotent by ref (ignore, or subtract the prior entry before adding), which is safe
 * regardless of trigger — but it is consensus-critical and owner-gated, so this test asserts
 * today's behaviour and must be inverted by whoever lands that fix.
 */
final class Regression_156_sigma7_produce_not_idempotent {

  private static Credential cred(String hex) {
    return new Credential(false, java.util.HexFormat.of().parseHex(hex));
  }

  /** A stake-bearing base address embedding {@code hash} as the staking credential. */
  private static byte[] baseAddress(byte[] payment, byte[] stakeHash) {
    byte[] a = new byte[57];
    a[0] = 0x01; // base address, key payment + key stake, mainnet
    System.arraycopy(payment, 0, a, 1, 28);
    System.arraycopy(stakeHash, 0, a, 29, 28);
    return a;
  }

  private static byte[] hash28(byte fill) {
    byte[] h = new byte[28];
    java.util.Arrays.fill(h, fill);
    return h;
  }

  @Test
  @DisplayName("(+) control: one produce then one consume returns the credential to zero")
  void singleProduceThenConsumeIsExact() {
    IncrementalStake stake = new IncrementalStake();
    byte[] stakeHash = hash28((byte) 0xAA);
    byte[] addr = baseAddress(hash28((byte) 0x01), stakeHash);
    Credential c = cred(java.util.HexFormat.of().formatHex(stakeHash));
    Transaction.Input ref = new Transaction.Input(hash28((byte) 0x77), 0);
    long coin = 4_618_524_812_947L;

    stake.produce(ref, addr, coin);
    assertEquals(coin, stake.stakeOf(c), "one produce contributes exactly its coin");

    stake.consume(ref);
    assertEquals(0L, stake.stakeOf(c), "the matching consume returns the credential to zero");
    assertEquals(0, stake.indexedOutputCount(), "and releases the index entry");
  }

  @Test
  @DisplayName("(−) defect: the same outRef produced twice leaves a permanent residue after consume")
  void duplicateProduceLeavesPermanentResidue() {
    IncrementalStake stake = new IncrementalStake();
    byte[] stakeHash = hash28((byte) 0xBB);
    byte[] addr = baseAddress(hash28((byte) 0x02), stakeHash);
    Credential c = cred(java.util.HexFormat.of().formatHex(stakeHash));
    Transaction.Input ref = new Transaction.Input(hash28((byte) 0x88), 0);
    long coin = 4_618_524_812_947L;

    stake.produce(ref, addr, coin);
    stake.produce(ref, addr, coin); // the duplicate

    assertEquals(2 * coin, stake.stakeOf(c), "the aggregate double-counts the duplicate produce");
    assertEquals(1, stake.indexedOutputCount(), "but the index holds a SINGLE entry for the ref");

    stake.consume(ref);

    // The whole defect in one assertion: consume can only undo what the index remembers.
    assertEquals(
        coin,
        stake.stakeOf(c),
        "PERMANENT RESIDUE: consume subtracts once, so one duplicate produce inflates this "
            + "credential by exactly one coin for the rest of the fold");
    assertNotEquals(0L, stake.stakeOf(c), "the credential never returns to zero");
    assertEquals(0, stake.indexedOutputCount(), "with no index entry left to ever undo it");
  }

  @Test
  @DisplayName("partial duplication reproduces the ~1.94× per-credential ratio observed on mainnet")
  void partialDuplicationReproducesTheObservedRatio() {
    IncrementalStake stake = new IncrementalStake();
    byte[] stakeHash = hash28((byte) 0xCC);
    byte[] addr = baseAddress(hash28((byte) 0x03), stakeHash);
    Credential c = cred(java.util.HexFormat.of().formatHex(stakeHash));

    // 19 of 20 outputs double-produced ⇒ 39/20 = 1.95×, inside the 1.935–1.969 band the certified
    // measurement reports for the six worst credentials (sigma7-certified-measurement.md §4).
    int outputs = 20;
    int duplicated = 19;
    long each = 100_000_000L;
    for (int i = 0; i < outputs; i++) {
      Transaction.Input ref = new Transaction.Input(hash28((byte) 0x99), i);
      stake.produce(ref, addr, each);
      if (i < duplicated) {
        stake.produce(ref, addr, each);
      }
    }

    long truth = (long) outputs * each;
    double ratio = (double) stake.stakeOf(c) / truth;
    assertEquals(
        1.95d,
        ratio,
        1e-9,
        "a per-credential ratio just under 2 is the signature of partial duplication, not of a "
            + "wholesale double-seed (which would be exactly 2.000)");
  }
}
