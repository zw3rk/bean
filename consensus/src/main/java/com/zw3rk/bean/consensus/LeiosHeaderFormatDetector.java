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
package com.zw3rk.bean.consensus;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Detects when the network has moved to the 12-field Dijkstra Leios {@code header_body} so a
 * producer in {@link LeiosHeaderMode#AUTO} can auto-switch its own forge with no operator action
 * (task #168 / LX2).
 *
 * <p>The follow path feeds this detector the format of every header bean <b>adopts into its
 * canonical chain</b> — {@link #observe(boolean) observe(twelveField)} where {@code twelveField} is
 * {@code true} iff the adopted header is a 12-field Dijkstra Leios header. It records a rolling
 * window of the last {@code K} adopts and {@link #shouldForgeV2()} returns {@code true} only once
 * those last {@code K} are <em>all</em> 12-field.
 *
 * <p><b>Conservative + hysteretic by construction.</b> The verdict starts (and stays) on the
 * 10-field form (v1) until the network has <em>definitively</em> moved: a single 10-field adopt
 * anywhere in the window keeps it v1, so a lone straggler or the brief mixed window during the
 * transition never flaps the forge. This asymmetry is deliberate — forging a 12-field header before
 * the network accepts it is rejected (bad); staying on 10-field a few blocks too long merely
 * orphans a handful of forges that self-correct the instant the {@code K}-th consecutive 12-field
 * adopt lands. bean's decoder follows BOTH shapes regardless ({@link PraosHeader#decode}), so the
 * follow never wedges either way.
 *
 * <p>Only adopted <em>canonical</em> headers are observed — never a peer's candidate/fork header —
 * so a 10-field block the (now 12-field) network itself rejects never enters the window.
 * <b>Adoption is not final under Praos</b>, though: an adopted header can be rolled back by a reorg,
 * and a rolled-off 12-field run must not keep the forge on v2 (A-MED-14). The follow path therefore
 * calls {@link #rollback(int)} with the number of headers a reorg drops, which un-observes them and
 * returns the verdict to the conservative v1 form until genuinely canonical 12-field adopts refill
 * the window.
 *
 * <p>Thread-safe and lock-free: the window is an immutable snapshot behind a single {@link
 * AtomicReference}, written from the follow thread(s) and read from the forge thread.
 */
public final class LeiosHeaderFormatDetector {

  /**
   * Default confirmation window {@code K}: consecutive canonical 12-field adopts to switch to v2.
   */
  public static final int DEFAULT_CONFIRMATION_WINDOW = 3;

  /**
   * The rolling window: {@code recent}'s low {@code window} bits (bit 0 = newest, 1 ⇒ 12-field).
   */
  private record State(long recent, int observed) {}

  private final int window;
  private final long mask;
  private final AtomicReference<State> state = new AtomicReference<>(new State(0L, 0));

  /** A detector with the default confirmation window ({@link #DEFAULT_CONFIRMATION_WINDOW}). */
  public LeiosHeaderFormatDetector() {
    this(DEFAULT_CONFIRMATION_WINDOW);
  }

  /**
   * A detector requiring {@code window} consecutive canonical 12-field adopts to switch to v2.
   *
   * @throws IllegalArgumentException if {@code window} is not in {@code [1, 62]} (the window is
   *     packed into a {@code long})
   */
  public LeiosHeaderFormatDetector(int window) {
    if (window < 1 || window > 62) {
      throw new IllegalArgumentException("confirmation window must be in [1, 62], got: " + window);
    }
    this.window = window;
    this.mask = (1L << window) - 1;
  }

  /**
   * Record the format of one header adopted into bean's canonical chain, newest last.
   *
   * @param twelveField {@code true} iff the adopted header is a 12-field Dijkstra Leios header (a
   *     10-field Dijkstra header, a Conway header, or any non-Leios adopt is {@code false} — it
   *     keeps the verdict conservatively on v1)
   */
  public void observe(boolean twelveField) {
    state.updateAndGet(
        s ->
            new State(
                ((s.recent() << 1) | (twelveField ? 1L : 0L)) & mask,
                Math.min(s.observed() + 1, window)));
  }

  /**
   * Un-observe the {@code rolledBack} newest adopts, because a reorg dropped them from the canonical
   * chain (A-MED-14). Without this, {@code K} adopted-then-reorged 12-field headers latch {@link
   * #shouldForgeV2()} true and the producer forges born-orphan v2 headers that a still-10-field
   * canonical chain rejects, until unrelated adopts happen to scroll the window clear.
   *
   * <p>Rolling back shifts the window right, so <b>zeros</b> (the conservative 10-field form) enter
   * behind the dropped bits and the observed count drops with them: the detector never invents
   * history it no longer holds, and it needs that many genuinely canonical 12-field adopts again
   * before it will switch the forge. A count at or above {@code window} is a full reset. Zero (or a
   * negative, a caller that has nothing to drop) is a no-op.
   *
   * @param rolledBack how many previously observed adopts the reorg removed
   */
  public void rollback(int rolledBack) {
    if (rolledBack <= 0) {
      return;
    }
    int drop = Math.min(rolledBack, window);
    state.updateAndGet(
        s -> new State((s.recent() >>> drop) & mask, Math.max(0, s.observed() - rolledBack)));
  }

  /**
   * The live verdict: {@code true} (forge the 12-field header) iff at least {@code window} headers
   * have been adopted AND the last {@code window} adopts were <em>all</em> 12-field. Cold start (no
   * adopts) and any 10-field adopt within the window both yield {@code false} — the deploy-safe
   * 10-field default.
   */
  public boolean shouldForgeV2() {
    State s = state.get();
    return s.observed() >= window && (s.recent() & mask) == mask;
  }

  /** The confirmation window {@code K} (consecutive 12-field adopts needed to switch to v2). */
  public int window() {
    return window;
  }
}
