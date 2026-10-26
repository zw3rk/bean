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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.node.perf.MetricsSections;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Says when the vote window the governed parameters imply (keys 40 and 41) differs from the fixed
 * window bean votes by ({@link LeiosParams#withinFixedVoteWindow}: upstream's {@code lHdrWait = 3
 * s} and {@code lVoteWindow = 4 s}, which ignore the governed keys; {@code LeiosVoting.hs} at
 * ouroboros-consensus {@code 7ff142d5}).
 *
 * <p>Bean mirrors upstream so a peer's vote inside upstream's window is never judged late. The
 * price is that a governed change of key 40 or 41 (the F6/F7 graduation steps) is not followed.
 * This says so: one WARNING per epoch in which the two differ, the gauge {@code
 * bean_leios_vote_window_param_differs} (1 while the epoch last observed differs) and the counter
 * {@code bean_leios_vote_window_param_differs_epochs_total}. It changes no decision.
 */
public final class LeiosVoteWindowWatch {

  private static final System.Logger LOG = System.getLogger(LeiosVoteWindowWatch.class.getName());

  private final AtomicLong loggedEpoch = new AtomicLong(-1);
  private final AtomicLong differsGauge = new AtomicLong();
  private final AtomicLong differingEpochs = new AtomicLong();

  /** The previous registration, so a second boot in one JVM (a test) does not double the lines. */
  private static MetricsSections.Registration registration;

  /**
   * Note the parameters in force during {@code epoch}. Cheap enough for a per-slot call: the epoch
   * is logged at most once, and a repeat of an already-seen epoch only refreshes the gauge.
   */
  public void observe(long epoch, LeiosParams params) {
    boolean differs = params.voteWindowParamDiffers();
    differsGauge.set(differs ? 1 : 0);
    if (!differs) {
      return;
    }
    long seen = loggedEpoch.get();
    if (epoch > seen && loggedEpoch.compareAndSet(seen, epoch)) {
      differingEpochs.incrementAndGet();
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🌿 [leios] epoch %d: the governed vote window (opens announce+%d, deadline"
                  + " announce+%d; L_hdr=%d, L_vote=%d slots) differs from the fixed window bean"
                  + " votes by, which mirrors upstream (opens announce+%d, deadline announce+%d)."
                  + " Upstream ignores keys 40/41 (LeiosVoting.hs lHdrWait/lVoteWindow).",
              epoch,
              params.equivocationWindow(),
              params.voteDeadlineSlot(0),
              params.lHdr(),
              params.lVote(),
              params.fixedVoteWaitSlots(),
              params.fixedVoteDeadlineSlot(0)));
    }
  }

  /** Whether the epoch last observed differs. */
  public boolean differs() {
    return differsGauge.get() == 1;
  }

  /** The number of epochs logged as differing. */
  public long differingEpochs() {
    return differingEpochs.get();
  }

  /** The Prometheus lines. */
  public String prometheus() {
    return "# HELP bean_leios_vote_window_param_differs 1 when the vote window implied by the"
        + " governed Leios parameters (keys 40/41) differs from the fixed upstream window bean"
        + " votes by.\n"
        + "# TYPE bean_leios_vote_window_param_differs gauge\n"
        + "bean_leios_vote_window_param_differs "
        + differsGauge.get()
        + "\n"
        + "# HELP bean_leios_vote_window_param_differs_epochs_total Epochs in which the two"
        + " windows differed.\n"
        + "# TYPE bean_leios_vote_window_param_differs_epochs_total counter\n"
        + "bean_leios_vote_window_param_differs_epochs_total "
        + differingEpochs.get()
        + "\n";
  }

  /** Export this watch on {@code /metrics}, replacing a previous one. */
  public void register() {
    synchronized (LeiosVoteWindowWatch.class) { // the registration is static: the class lock
      if (registration != null) {
        registration.close();
      }
      registration = MetricsSections.shared().register("leios-vote-window", this::prometheus);
    }
  }
}
