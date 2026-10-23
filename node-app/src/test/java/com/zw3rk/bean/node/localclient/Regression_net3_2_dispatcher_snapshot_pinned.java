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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler;
import java.lang.foreign.MemorySegment;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Regression (NET3-2, security audit Round 3) — <b>the dispatcher must freeze a point-pinned view
 * per {@code Acquired} session</b>.
 *
 * <p>The server answers every {@code MsgQuery} of a session from {@link
 * LocalStateQueryHandler#snapshotForSession()}. The dispatcher's snapshot pins the tip (and tip
 * era) captured at bind time: a {@code GetChainPoint} answered from the snapshot keeps reporting
 * the bound slot while the live tip advances, and a snapshot taken after the advance sees the new
 * slot. Pre-fix the snapshot is the live dispatcher itself, so the "pinned" answer follows the tip.
 */
final class Regression_net3_2_dispatcher_snapshot_pinned {

  private static final byte[] HASH = new byte[32];
  private static final byte[] OTHER_HASH = new byte[32];

  static {
    OTHER_HASH[0] = 1;
  }

  /** Top-level {@code GetChainPoint} query ({@code [3]}). */
  private static final byte[] GET_CHAIN_POINT =
      new CborWriter().writeArrayHeader(1).writeUInt(3).toByteArray();

  private static long pointSlot(byte[] chainPointCbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(chainPointCbor));
    long n = r.readArrayHeader();
    if (n == 0) {
      return -1;
    }
    if (n != 2) {
      throw new IllegalStateException("expected a [slot, hash] point, got arity " + n);
    }
    return r.readUInt();
  }

  @Test
  void snapshotPinsTheTipWhileTheLiveViewAdvances() {
    AtomicReference<Optional<Tip>> liveTip =
        new AtomicReference<>(Optional.of(new Tip(Point.at(100, HASH), 7)));
    NodeQueryState live =
        new NodeQueryState() {
          @Override
          public Optional<Tip> tip() {
            return liveTip.get();
          }
        };
    LocalStateQueryDispatcher dispatcher = new LocalStateQueryDispatcher(2, live);

    // Positive control: the live dispatcher tracks the tip.
    assertEquals(100, pointSlot(dispatcher.answer(GET_CHAIN_POINT)));

    LocalStateQueryHandler session = dispatcher.snapshotForSession();
    assertNotSame(dispatcher, session, "the session view must be its own instance");
    assertEquals(100, pointSlot(session.answer(GET_CHAIN_POINT)));

    // The adversarial case: the chain advances (and once rolls back) mid-session.
    liveTip.set(Optional.of(new Tip(Point.at(101, HASH), 8)));
    assertEquals(101, pointSlot(dispatcher.answer(GET_CHAIN_POINT)));
    assertEquals(
        100,
        pointSlot(session.answer(GET_CHAIN_POINT)),
        "the bound session must keep answering the pinned slot 100");
    liveTip.set(Optional.of(new Tip(Point.at(99, OTHER_HASH), 8)));
    assertEquals(
        100,
        pointSlot(session.answer(GET_CHAIN_POINT)),
        "the bound session must not follow a rollback either");

    // Positive control: a snapshot bound after the move sees the new tip.
    LocalStateQueryHandler refreshed = dispatcher.snapshotForSession();
    assertEquals(99, pointSlot(refreshed.answer(GET_CHAIN_POINT)));
  }
}
