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
package com.zw3rk.bean.index.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link ReplaySafeBlockSource}. */
final class ReplaySafeBlockSourceTest {

  @Test
  void skipsDuplicateRollForwardPoints() throws Exception {
    ChainSyncFollower.BlockSource source =
        (resumeFrom, sink) -> {
          sink.accept(
              new ChainEvent.RollForward(
                  new IngestBlock(Fixtures.point(100, 0xA1), 10, List.of())));
          sink.accept(
              new ChainEvent.RollForward(
                  new IngestBlock(Fixtures.point(100, 0xA1), 10, List.of())));
          sink.accept(
              new ChainEvent.RollForward(
                  new IngestBlock(Fixtures.point(101, 0xB2), 11, List.of())));
        };

    ReplaySafeBlockSource replaySafe = new ReplaySafeBlockSource(source);
    List<ChainEvent> out = new ArrayList<>();
    replaySafe.stream(Optional.empty(), out::add);

    assertEquals(2, out.size());
    assertEquals(
        new ChainEvent.RollForward(new IngestBlock(Fixtures.point(100, 0xA1), 10, List.of())),
        out.get(0));
    assertEquals(
        new ChainEvent.RollForward(new IngestBlock(Fixtures.point(101, 0xB2), 11, List.of())),
        out.get(1));
  }

  @Test
  void clearsReplayedPointsAfterRollback() throws Exception {
    ChainSyncFollower.BlockSource source =
        (resumeFrom, sink) -> {
          sink.accept(
              new ChainEvent.RollForward(
                  new IngestBlock(Fixtures.point(100, 0xA1), 10, List.of())));
          sink.accept(
              new ChainEvent.RollForward(
                  new IngestBlock(Fixtures.point(101, 0xB2), 11, List.of())));
          sink.accept(new ChainEvent.RollBackward(new IndexPoint(100, Fixtures.hash32(0xA1))));
          sink.accept(
              new ChainEvent.RollForward(
                  new IngestBlock(Fixtures.point(101, 0xB2), 11, List.of())));
        };

    ReplaySafeBlockSource replaySafe = new ReplaySafeBlockSource(source);
    List<ChainEvent> out = new ArrayList<>();
    replaySafe.stream(Optional.empty(), out::add);

    assertEquals(
        List.of("RF 100", "RF 101", "RB 100", "RF 101"),
        out.stream()
            .map(
                e ->
                    switch (e) {
                      case ChainEvent.RollForward f -> "RF " + f.block().point().slot();
                      case ChainEvent.RollBackward r -> "RB " + r.target().slot();
                      case ChainEvent.RollBackwardToOrigin ignored -> "RB-ORIGIN";
                    })
            .toList());
  }

  @Test
  void rollbackDropsSameSlotCompetingHashRegardlessOfHashOrdering() throws Exception {
    IndexPoint target = Fixtures.point(100, 0xF0);
    IndexPoint competingLowerHash = Fixtures.point(100, 0x01);
    ChainSyncFollower.BlockSource source =
        (resumeFrom, sink) -> {
          sink.accept(new ChainEvent.RollForward(new IngestBlock(target, 10, List.of())));
          sink.accept(
              new ChainEvent.RollForward(new IngestBlock(competingLowerHash, 11, List.of())));
          sink.accept(new ChainEvent.RollBackward(target));
          sink.accept(
              new ChainEvent.RollForward(new IngestBlock(competingLowerHash, 12, List.of())));
        };

    ReplaySafeBlockSource replaySafe = new ReplaySafeBlockSource(source);
    List<ChainEvent> out = new ArrayList<>();
    replaySafe.stream(Optional.empty(), out::add);

    assertEquals(
        List.of("RF f0", "RF 01", "RB f0", "RF 01"),
        out.stream()
            .map(
                e ->
                    switch (e) {
                      case ChainEvent.RollForward f ->
                          "RF " + f.block().point().hashHex().substring(0, 2);
                      case ChainEvent.RollBackward r ->
                          "RB " + r.target().hashHex().substring(0, 2);
                      case ChainEvent.RollBackwardToOrigin ignored -> "RB-ORIGIN";
                    })
            .toList());
  }

  @Test
  void seedingResumePointSkipsDuplicateReplay() throws Exception {
    IndexPoint resumePoint = Fixtures.point(123, 0xA1);
    ChainSyncFollower.BlockSource source =
        (resumeFrom, sink) -> {
          assertEquals(
              resumePoint, resumeFrom.orElseThrow(), "resumes at the wrapper-provided tip");
          sink.accept(
              new ChainEvent.RollForward(
                  new IngestBlock(Fixtures.point(123, 0xA1), 100, List.of())));
          sink.accept(
              new ChainEvent.RollForward(
                  new IngestBlock(Fixtures.point(124, 0xB2), 101, List.of())));
        };

    ReplaySafeBlockSource replaySafe = new ReplaySafeBlockSource(source);
    List<ChainEvent> out = new ArrayList<>();
    replaySafe.stream(Optional.of(resumePoint), out::add);

    assertEquals(1, out.size(), "the resume tip itself is treated as already replayed");
    assertEquals(124L, ((ChainEvent.RollForward) out.get(0)).block().point().slot());
  }

  @Test
  void clearsAllStateAfterRollbackToOrigin() throws Exception {
    ChainSyncFollower.BlockSource source =
        (resumeFrom, sink) -> {
          sink.accept(
              new ChainEvent.RollForward(
                  new IngestBlock(Fixtures.point(100, 0xA1), 10, List.of())));
          sink.accept(new ChainEvent.RollBackwardToOrigin());
          sink.accept(
              new ChainEvent.RollForward(
                  new IngestBlock(Fixtures.point(100, 0xA1), 10, List.of())));
        };

    ReplaySafeBlockSource replaySafe = new ReplaySafeBlockSource(source);
    List<ChainEvent> out = new ArrayList<>();
    replaySafe.stream(Optional.empty(), out::add);

    assertEquals(
        List.of("RF 100", "RB-ORIGIN", "RF 100"),
        out.stream()
            .map(
                e ->
                    switch (e) {
                      case ChainEvent.RollForward f -> "RF " + f.block().point().slot();
                      case ChainEvent.RollBackward ignored -> "RB X";
                      case ChainEvent.RollBackwardToOrigin ignored -> "RB-ORIGIN";
                    })
            .toList());
  }
}
