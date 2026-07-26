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
package com.zw3rk.bean.sentry.fork;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

final class ForkEventJsonTest {

  @Test
  void publicValueBoundaryCopiesAndFreezesRelatedHashes() {
    List<String> callerOwned = new ArrayList<>(List.of("bb", "cc"));
    ForkEvent event =
        new ForkEvent("preview", "fork_created", "aa", callerOwned, 7, 8, "block_no");

    callerOwned.set(0, "mutated");
    callerOwned.add("dd");

    assertEquals(List.of("bb", "cc"), event.related());
    assertThrows(UnsupportedOperationException.class, () -> event.related().add("ee"));
  }

  @Test
  void publicValueBoundaryRejectsNullRelatedListOrElement() {
    assertThrows(
        NullPointerException.class,
        () -> new ForkEvent("preview", "fork_created", "aa", null, 7, 8, "block_no"));

    List<String> nullElement = new ArrayList<>();
    nullElement.add(null);
    assertThrows(
        NullPointerException.class,
        () -> new ForkEvent("preview", "fork_created", "aa", nullElement, 7, 8, "block_no"));
  }

  @Test
  void forkCreatedJsonIsByteStable() {
    assertEquals(
        "{\"network\":\"preview\",\"kind\":\"fork_created\",\"anchor_hash\":\"aa\","
            + "\"related\":[\"bb\",\"cc\"],\"slot_no\":7,\"block_no\":8}",
        ForkEvent.forkCreated("preview", "aa", List.of("bb", "cc"), 7, 8).toJson());
  }

  @Test
  void rollbackObservedJsonIsByteStable() {
    assertEquals(
        "{\"network\":\"preview\",\"kind\":\"rollback_observed\",\"anchor_hash\":\"aa\","
            + "\"related\":[\"bb\"],\"slot_no\":7,\"rollback_depth_slots\":8}",
        ForkEvent.rollbackObserved("preview", "aa", "bb", 7, 8).toJson());
  }

  @Test
  void forkResolvedJsonKeepsWinnerBeforeLosers() {
    assertEquals(
        "{\"network\":\"preview\",\"kind\":\"fork_resolved\",\"anchor_hash\":\"aa\","
            + "\"related\":[\"winner\",\"loser-a\",\"loser-b\"],\"slot_no\":7,"
            + "\"settle_depth\":8}",
        ForkEvent.forkResolved("preview", "aa", "winner", List.of("loser-a", "loser-b"), 7, 8)
            .toJson());
  }
}
