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
import java.util.Locale;
import java.util.Optional;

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

  /** One judged block (round 11 item 3 makes this public so the sink path is testable). */
  public synchronized void recordBlock(
      long slot, int redeemers, long phase1Nanos, long phase2Nanos) {
    blocks.addLast(new BlockSample(slot, redeemers, phase1Nanos, phase2Nanos));
    judgedBlocks++;
    phase1Total += phase1Nanos;
    phase2Total += phase2Nanos;
    while (blocks.size() > maxSamples) {
      blocks.removeFirst(); // ZD160: a long armed run must not grow without bound
    }
  }

  /**
   * Ancestor-state work in {@link AnchoredBranchLedger} that is not phase-1 or phase-2 (round 11
   * item 3 makes this public so the sink path is testable).
   */
  public synchronized void addReconstruct(long nanos) {
    reconstructNanos += nanos;
    reconstructCalls++;
  }

  /**
   * Wall time of one {@code validate} call, including decode, both phases, and reconstruction
   * (round 11 item 3 makes this public so the sink path is testable).
   */
  public synchronized void addGateTotal(long nanos) {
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

  // ---- round 11 item 3: one summary line per sync-timers interval ----
  private long lastSummaryJudged;
  private long lastSummaryGateTotal;
  private long lastSummaryPhase1;
  private long lastSummaryPhase2;
  private long lastSummaryReconstruct;

  /**
   * Round 11 item 3: a one-line judge-cost summary — gate total, phase-1, phase-2,
   * ancestor-state reconstruction and the decode remainder (gate total less both phases and
   * reconstruction) — once per {@code sampleEvery} judged blocks, as marginal wall ms per block
   * over the interval (the sync-timers convention). Empty until a full interval of newly judged
   * blocks has accumulated. The caller prints the line to the sync-timers sink.
   */
  public synchronized Optional<String> summaryIfDue(int sampleEvery) {
    long newlyJudged = judgedBlocks - lastSummaryJudged;
    if (newlyJudged < Math.max(1, sampleEvery)) {
      return Optional.empty();
    }
    double d = (double) newlyJudged;
    double gate = (gateTotalNanos - lastSummaryGateTotal) / 1e6 / d;
    double phase1 = (phase1Total - lastSummaryPhase1) / 1e6 / d;
    double phase2 = (phase2Total - lastSummaryPhase2) / 1e6 / d;
    double reconstruct = (reconstructNanos - lastSummaryReconstruct) / 1e6 / d;
    lastSummaryJudged = judgedBlocks;
    lastSummaryGateTotal = gateTotalNanos;
    lastSummaryPhase1 = phase1Total;
    lastSummaryPhase2 = phase2Total;
    lastSummaryReconstruct = reconstructNanos;
    return Optional.of(
        String.format(
            Locale.ROOT,
            "[gate-timers] judged %d..%d per block wall ms:"
                + " gate=%.3f phase1=%.3f phase2=%.3f reconstruct=%.3f decode-rest=%.3f",
            lastSummaryJudged - newlyJudged + 1,
            lastSummaryJudged,
            gate,
            phase1,
            phase2,
            reconstruct,
            Math.max(0.0, gate - phase1 - phase2 - reconstruct)));
  }

  public synchronized long phase2Nanos() {
    return phase2Total;
  }

  /** Phase-1 plus phase-2. Reconstruction subtracts this from the ancestor-judge wall time. */
  synchronized long phaseNanos() {
    return phase1Nanos() + phase2Nanos();
  }
}
