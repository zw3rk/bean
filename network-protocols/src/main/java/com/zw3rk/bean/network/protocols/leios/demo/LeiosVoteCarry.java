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
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * The <b>consumer</b> half of a votes-only {@link DemoLeiosNotify} (mux 18) drain
 * (PLAN-RELAY-leios-carriage.md §2.1.B): repeatedly request the next notification and hand every
 * {@link DemoLeiosNotify.Votes} batch to a {@link VoteSink}; every other notification kind
 * (announcement / EB offer / tx offer) is silently ignored — this drain carries votes only.
 *
 * <p>Never verifies a vote (a relay cannot — see the plan §1.7); it only shapes and forwards. A
 * peer's {@code Done} (W36) or a dropped bearer ({@link MuxException}) both return quietly, so the
 * caller's accept/serve loop can move on to the next connection. Under {@link WireGeneration#W41}
 * the drain ends with {@code MsgQuit} → {@code MsgDone} when {@code running} goes false, and a
 * message that breaks the W41 discipline ({@link LeiosNotifyConsumer}) throws, as a message that
 * does not decode always has.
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
    drain(notify, sink, running, WireGeneration.W36);
  }

  /** As above, speaking {@code wire}'s LeiosNotify ({@link LeiosNotifyConsumer}). */
  public static void drain(
      MuxChannel notify, VoteSink sink, BooleanSupplier running, WireGeneration wire) {
    // One drain is one connection, so it holds that connection's offer state. This link reads no
    // immutable tip, so the too-old rule waits for the caller that has one.
    LeiosOfferDiscipline.Receiver offers =
        new LeiosOfferDiscipline.Receiver(LeiosOfferDiscipline.ORIGIN);
    // One drain is one connection, so it holds that connection's request window too.
    LeiosNotifyWindow window = LeiosNotifyWindow.forConnection("carry", notify.mux().peerLabel());
    try {
      while (running.getAsBoolean()) {
        DemoLeiosNotify message =
            LeiosNotifyConsumer.reply(window.receive(notify, wire), wire, offers);
        window.observe(message);
        switch (message) {
          case DemoLeiosNotify.Votes votes -> sink.accept(votes.votes());
          case DemoLeiosNotify.Done ignored -> {
            return; // W36 only: under W41 a Done without our MsgQuit does not reach here
          }
          default -> {
            // BlockAnnouncement / BlockOffer / BlockTxsOffer: this link carries votes only.
          }
        }
      }
      LeiosNotifyConsumer.quit(notify, wire, window.outstanding());
    } catch (MuxException gone) {
      // the bearer dropped — the caller's accept/dial loop re-establishes it
    } finally {
      window.close();
    }
  }
}
