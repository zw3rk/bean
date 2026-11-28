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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * DEBUG-EPOCHSTATE gate 10 (R1): the previous protocol parameters ({@code cgsPrevPParams}) are
 * retained — seeded from the snapshot's field 4, shifted on every folded enactment, honest
 * (null) wherever the chain of custody breaks — instead of being unheld.
 *
 * <p>Before, no holder carried the previous array: the snapshot loader decoded only the
 * reward-relevant fields, and the enact sinks kept no superseded array, so the encoder had
 * nothing exact to serve for {@code ConwayGovState} idx 4. Now the query state seeds it from
 * the snapshot and derives it from the rollback-truncated enactment window; every path that
 * cannot name it answers null.
 */
final class Regression_gate10_r1_prev_pparams_retained {

  /** (+) the snapshot's field 4 seeds the previous array. Fails before R1 (no API). */
  @Test
  void bootSeedsPrevFromSnapshotFieldFour(@TempDir Path dir) throws Exception {
    byte[] prev = update(101L);
    Path state = dir.resolve("state");
    SnapshotBootFixture.writeStateWithPrev(state, prev);
    SnapshotNodeQueryState served =
        new SnapshotNodeQueryState(Files.readAllBytes(state), reader(new AtomicLong(0)));

    assertArrayEquals(
        prev, served.prevProtocolParamsInEpoch(4L), "the snapshot's field 4 is the previous array");
    assertTrue(
        !Arrays.equals(served.protocolParametersCbor(), served.prevProtocolParamsInEpoch(4L)),
        "previous differs from current");
  }

  /** (+) a 4-field snapshot (no prev) leaves the previous array unknown. Fails before R1. */
  @Test
  void shortSnapshotLeavesPrevUnknown(@TempDir Path dir) throws Exception {
    Path state = dir.resolve("state");
    SnapshotBootFixture.writeState(state);
    SnapshotNodeQueryState served =
        new SnapshotNodeQueryState(Files.readAllBytes(state), reader(new AtomicLong(0)));

    assertNull(served.prevProtocolParamsInEpoch(4L), "no field 4: unknown, never a guess");
  }

  /**
   * (-) a folded enactment shifts the previous array to the superseded one, and the next
   * boundary shifts it again. Fails before R1 (no API).
   */
  @Test
  void enactmentsShiftPrevToTheSupersededArray(@TempDir Path dir) throws Exception {
    byte[] prev = update(101L);
    Path state = dir.resolve("state");
    SnapshotBootFixture.writeStateWithPrev(state, prev);
    SnapshotNodeQueryState served =
        new SnapshotNodeQueryState(Files.readAllBytes(state), reader(new AtomicLong(0)));
    byte[] boot = served.protocolParametersCbor();
    byte[] first = Enact.applyParameterChange(boot, update(102L));
    byte[] second = Enact.applyParameterChange(first, update(103L));

    served.enactInEpoch(10L, first);

    assertArrayEquals(boot, served.prevProtocolParamsInEpoch(10L), "first shift: the boot array");
    assertArrayEquals(first, served.protocolParametersCbor(), "current moved on");

    served.enactInEpoch(20L, second);

    assertArrayEquals(second, served.protocolParametersCbor(), "current moved on again");
    assertArrayEquals(
        first, served.prevProtocolParamsInEpoch(20L), "second shift: the superseded array");
    assertArrayEquals(
        boot,
        served.prevProtocolParamsInEpoch(10L),
        "a past epoch still answers the array its own boundary superseded");
  }

  /**
   * (-) re-delivering the same array (re-crossing, re-affirmation) does not move the previous
   * array. Fails before R1.
   */
  @Test
  void readoptingTheSameArrayKeepsPrev(@TempDir Path dir) throws Exception {
    byte[] prev = update(101L);
    Path state = dir.resolve("state");
    SnapshotBootFixture.writeStateWithPrev(state, prev);
    SnapshotNodeQueryState served =
        new SnapshotNodeQueryState(Files.readAllBytes(state), reader(new AtomicLong(0)));
    byte[] boot = served.protocolParametersCbor();
    byte[] first = Enact.applyParameterChange(boot, update(102L));
    served.enactInEpoch(10L, first);

    served.enactInEpoch(20L, first); // re-crossed boundary re-delivers the same array

    assertArrayEquals(first, served.protocolParametersCbor());
    assertArrayEquals(
        boot, served.prevProtocolParamsInEpoch(20L), "no new array: previous stands");
  }

  /**
   * (-) a rollback below an enactment boundary puts the parent array back and restores the
   * previous array from the recorded window (the one-shot {@code ReversibleSink.restore} shape:
   * the boundary's entry is overwritten with its parent). Fails before R1.
   */
  @Test
  void rollbackBelowABoundaryRestoresParentAndPrev(@TempDir Path dir) throws Exception {
    byte[] prev = update(101L);
    Path state = dir.resolve("state");
    SnapshotBootFixture.writeStateWithPrev(state, prev);
    SnapshotNodeQueryState served =
        new SnapshotNodeQueryState(Files.readAllBytes(state), reader(new AtomicLong(0)));
    byte[] boot = served.protocolParametersCbor();
    byte[] first = Enact.applyParameterChange(boot, update(102L));
    byte[] second = Enact.applyParameterChange(first, update(103L));
    served.enactInEpoch(10L, first);
    served.enactInEpoch(20L, second);

    served.enactInEpoch(20L, first); // restore: the parent array back over the boundary's entry

    assertArrayEquals(first, served.protocolParametersCbor(), "the parent array is current again");
    assertArrayEquals(
        boot,
        served.prevProtocolParamsInEpoch(20L),
        "the previous array is the boot array again, not the orphaned one");
  }

  /**
   * (-) a boot hand-over to a different array (TRUST resume past the snapshot) clears the stale
   * seed instead of serving the snapshot's field as previous. Fails before R1.
   */
  @Test
  void divergentHandOverClearsTheStaleSeed(@TempDir Path dir) throws Exception {
    byte[] prev = update(101L);
    Path state = dir.resolve("state");
    SnapshotBootFixture.writeStateWithPrev(state, prev);
    SnapshotNodeQueryState served =
        new SnapshotNodeQueryState(Files.readAllBytes(state), reader(new AtomicLong(0)));
    byte[] resumed = Enact.applyParameterChange(served.protocolParametersCbor(), update(104L));

    served.enact(resumed);

    assertNull(
        served.prevProtocolParamsInEpoch(4L),
        "the resume moved past the snapshot: previous unknown");
    assertArrayEquals(resumed, served.protocolParametersCbor(), "the resumed array is served");
  }

  /**
   * (-) a re-affirming hand-over (same array) keeps the boot seed. Fails before R1.
   */
  @Test
  void reaffirmingHandOverKeepsTheSeed(@TempDir Path dir) throws Exception {
    byte[] prev = update(101L);
    Path state = dir.resolve("state");
    SnapshotBootFixture.writeStateWithPrev(state, prev);
    SnapshotNodeQueryState served =
        new SnapshotNodeQueryState(Files.readAllBytes(state), reader(new AtomicLong(0)));

    served.enact(served.protocolParametersCbor());

    assertArrayEquals(
        prev, served.prevProtocolParamsInEpoch(4L), "same array: the seed stands");
  }

  /**
   * (-) a query past the retained window's evicted bottom answers unknown instead of the stale
   * boot seed. Fails before R1.
   */
  @Test
  void preWindowQueryAfterEvictionAnswersUnknown(@TempDir Path dir) throws Exception {
    byte[] prev = update(101L);
    Path state = dir.resolve("state");
    SnapshotBootFixture.writeStateWithPrev(state, prev);
    SnapshotNodeQueryState served =
        new SnapshotNodeQueryState(Files.readAllBytes(state), reader(new AtomicLong(0)));
    byte[] array = served.protocolParametersCbor();
    for (long epoch = 10L; epoch <= 60L; epoch += 10L) {
      array = Enact.applyParameterChange(array, update(100L + epoch));
      served.enactInEpoch(epoch, array);
    }

    assertNull(
        served.prevProtocolParamsInEpoch(5L),
        "the evicted bottom's predecessor is unknown, not the stale seed");
    assertArrayEquals(
        array,
        served.protocolParametersInEpoch(60L),
        "the current window still answers the current array");
  }

  /** A {@code ParameterChange}-style update map setting {@code govActionDeposit} (key 30). */
  private static byte[] update(long deposit) {
    return new CborWriter().writeMapHeader(1).writeUInt(30).writeUInt(deposit).toByteArray();
  }

  private static ChainReader reader(AtomicLong tipSlot) {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(new Point(tipSlot.get(), new byte[32]), tipSlot.get());
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ChainReader.ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }
}
