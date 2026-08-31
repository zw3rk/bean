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
package com.zw3rk.bean.network.protocols.leios.demo;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * The <b>consumer</b> half of a votes-only {@link DemoLeiosNotify} (mux 18) drain
 * (PLAN-RELAY-leios-carriage.md §2.1.B): repeatedly request the next notification and hand every
 * {@link DemoLeiosNotify.Votes} batch to a {@link VoteSink}; every other notification kind
 * (announcement / EB offer / tx offer) is silently ignored — this drain carries votes only.
 *
 * <p>Never verifies a vote (a relay cannot — see the plan §1.7); it only shapes and forwards. It
 * never throws to the caller: a peer's {@code Done} or a dropped bearer ({@link MuxException}) both
 * return quietly, so the caller's accept/serve loop can move on to the next connection.
 */
public final class LeiosVoteCarry {

  private LeiosVoteCarry() {}

  /** Admits a batch of votes; returns how many were newly admitted (a test/observability seam). */
  @FunctionalInterface
  public interface VoteSink {
    int accept(List<DemoLeiosNotify.Vote> votes);
  }

  /**
   * Drive the {@link DemoLeiosNotify} consumer role on {@code notify} until the peer sends {@code
   * Done}, the bearer drops, or {@code running} goes false.
   */
  public static void drain(MuxChannel notify, VoteSink sink, BooleanSupplier running) {
    try {
      while (running.getAsBoolean()) {
        notify.send(new DemoLeiosNotify.RequestNext().encode());
        DemoLeiosNotify message = DemoLeiosNotify.decode(notify.receiveItem());
        switch (message) {
          case DemoLeiosNotify.Votes votes -> sink.accept(votes.votes());
          case DemoLeiosNotify.Done ignored -> {
            return;
          }
          default -> {
            // BlockAnnouncement / BlockOffer / BlockTxsOffer: this link carries votes only.
          }
        }
      }
    } catch (MuxException gone) {
      // the bearer dropped — the caller's accept/dial loop re-establishes it
    }
  }
}
