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

import java.util.List;

/**
 * Default-off samples for the multi-peer branch ledger gate's adoption cost.
 *
 * <p>Armed only by {@code -Dcardano.bean.multipeer.ledgerGate.timing=true}. Unset, {@link
 * MultiPeerBranchLedgerGate#configure} installs no recorder and calls the untimed judge methods.
 * Samples do not change the verdict, the counters, or the log lines.
 *
 * <p>One recorder belongs to one gate. MONITOR writes it on the worker; a direct {@code validate}
 * writes it on the caller. The mutators and readers are synchronized so those two do not tear a
 * sample.
 */
public final class MultiPeerGateTiming {

  /** Default off. Only the string {@code true} arms it, via {@link Boolean#getBoolean}. */
  public static final String PROPERTY = "cardano.bean.multipeer.ledgerGate.timing";

  /** One judged block: phase-1 and phase-2 are the two loops inside {@code judgeBranch}. */
  public record BlockSample(long slot, int redeemers, long phase1Nanos, long phase2Nanos) {}

  /** Retained per-block samples; older ones are dropped (ZD160) but stay in the running totals. */
  static final int DEFAULT_MAX_SAMPLES = 100_000;

  private final int maxSamples;
  private final java.util.ArrayDeque<BlockSample> blocks = new java.util.ArrayDeque<>();
  private long judgedBlocks;
  private long phase1Total;
  private long phase2Total;
  private long gateTotalNanos;
  private long reconstructNanos;
  private int reconstructCalls;

  public MultiPeerGateTiming() {
    this(DEFAULT_MAX_SAMPLES);
  }

  MultiPeerGateTiming(int maxSamples) {
    this.maxSamples = maxSamples;
  }

  public static boolean enabled() {
    return Boolean.getBoolean(PROPERTY);
  }

  synchronized void recordBlock(long slot, int redeemers, long phase1Nanos, long phase2Nanos) {
    blocks.addLast(new BlockSample(slot, redeemers, phase1Nanos, phase2Nanos));
    judgedBlocks++;
    phase1Total += phase1Nanos;
    phase2Total += phase2Nanos;
    while (blocks.size() > maxSamples) {
      blocks.removeFirst(); // ZD160: a long armed run must not grow without bound
    }
  }

  /** Ancestor-state work in {@link AnchoredBranchLedger} that is not phase-1 or phase-2. */
  synchronized void addReconstruct(long nanos) {
    reconstructNanos += nanos;
    reconstructCalls++;
  }

  /** Wall time of one {@code validate} call, including decode, both phases, and reconstruction. */
  synchronized void addGateTotal(long nanos) {
    gateTotalNanos += nanos;
  }

  /** Retained samples (at most the cap); {@link #judgedBlocks()} counts every judged block. */
  public synchronized int blockCount() {
    return blocks.size();
  }

  /** Every block judged since the recorder was armed, including samples already dropped. */
  public synchronized long judgedBlocks() {
    return judgedBlocks;
  }

  /** The {@code index}-th oldest retained sample. */
  public synchronized BlockSample blockAt(int index) {
    return List.copyOf(blocks).get(index);
  }

  public synchronized List<BlockSample> blocks() {
    return List.copyOf(blocks);
  }

  public synchronized long gateTotalNanos() {
    return gateTotalNanos;
  }

  public synchronized long reconstructNanos() {
    return reconstructNanos;
  }

  public synchronized int reconstructCalls() {
    return reconstructCalls;
  }

  public synchronized long phase1Nanos() {
    return phase1Total;
  }

  public synchronized long phase2Nanos() {
    return phase2Total;
  }

  /** Phase-1 plus phase-2. Reconstruction subtracts this from the ancestor-judge wall time. */
  synchronized long phaseNanos() {
    return phase1Nanos() + phase2Nanos();
  }
}
