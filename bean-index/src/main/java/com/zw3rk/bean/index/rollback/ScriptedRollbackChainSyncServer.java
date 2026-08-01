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
package com.zw3rk.bean.index.rollback;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.api.InboundN2nListener;
import com.zw3rk.bean.network.protocols.api.N2nResponderSession;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Owner-local chain view that scripts one controlled rollback through the supported N2N listener.
 *
 * <p>The provider responder supplies the mandatory cursor-positioning rollback after intersection.
 * This view then serves a configured number of real headers and reports one reorg back to the
 * original point through {@link #rollbackPoint(N2nResponderSession.Point)}.
 */
public final class ScriptedRollbackChainSyncServer implements InboundN2nListener.ChainView {

  private static final HexFormat HEX = HexFormat.of();

  private final RollbackWindowChainReader reader;
  private final Point rollbackPoint;
  private final int forwardCount;
  private final long rollbackDelayMillis;
  private final Consumer<String> eventSink;

  private Point intersection;
  private int requestCount;
  private int emittedForwards;
  private boolean emittedRealRollback;

  public ScriptedRollbackChainSyncServer(
      RollbackWindowChainReader reader,
      Point rollbackPoint,
      int forwardCount,
      long rollbackDelayMillis,
      Consumer<String> eventSink) {
    if (forwardCount < 1) {
      throw new IllegalArgumentException("forwardCount must be at least 1");
    }
    if (forwardCount >= reader.windowSize()) {
      throw new IllegalArgumentException(
          "forwardCount "
              + forwardCount
              + " exceeds rollback window forward blocks "
              + (reader.windowSize() - 1));
    }
    reader
        .block(rollbackPoint)
        .orElseThrow(() -> new IllegalArgumentException("rollback point is not in the window"));
    this.reader = reader;
    this.rollbackPoint = rollbackPoint;
    this.forwardCount = forwardCount;
    this.rollbackDelayMillis = Math.max(0L, rollbackDelayMillis);
    this.eventSink = eventSink == null ? ignored -> {} : eventSink;
  }

  @Override
  public synchronized N2nResponderSession.Tip tip() {
    com.zw3rk.bean.network.protocols.Tip tip =
        emittedRealRollback ? reader.tipAt(rollbackPoint) : reader.tip();
    return new N2nResponderSession.Tip(external(tip.point()), tip.blockNo());
  }

  @Override
  public synchronized Optional<N2nResponderSession.Point> findIntersect(
      List<N2nResponderSession.Point> points) {
    List<Point> candidates =
        points.stream().map(ScriptedRollbackChainSyncServer::internal).toList();
    Optional<Point> found = reader.findIntersect(candidates);
    if (found.isPresent()) {
      intersection = found.orElseThrow();
      requestCount = 0;
      emittedForwards = 0;
      emittedRealRollback = false;
      emit("intersect", intersection);
    } else {
      emit("intersect-not-found", reader.tip().point());
    }
    return found.map(ScriptedRollbackChainSyncServer::external);
  }

  @Override
  public synchronized Optional<N2nResponderSession.Header> nextHeader(
      N2nResponderSession.Point cursor) {
    Point internalCursor = internal(cursor);
    // ChainSync parks at the scripted rollback point, while BlockFetch must still traverse the
    // immutable forward window it was previously shown.
    if (emittedRealRollback && internalCursor.equals(rollbackPoint)) {
      return Optional.empty();
    }
    return reader
        .nextHeader(internalCursor)
        .map(header -> new N2nResponderSession.Header(external(header.point()), header.header()));
  }

  @Override
  public Optional<byte[]> block(N2nResponderSession.Point point) {
    return reader.block(internal(point));
  }

  @Override
  public Optional<byte[]> peekBlock(N2nResponderSession.Point point) {
    return reader.peekBlock(internal(point));
  }

  @Override
  public synchronized Optional<N2nResponderSession.Point> rollbackPoint(
      N2nResponderSession.Point cursor) {
    if (emittedRealRollback || emittedForwards < forwardCount) {
      return Optional.empty();
    }
    sleepBeforeRollback();
    emittedRealRollback = true;
    emit("roll-backward", rollbackPoint);
    return Optional.of(external(rollbackPoint));
  }

  @Override
  public boolean servesCursor(N2nResponderSession.Point cursor) {
    Point point = internal(cursor);
    return point.isOrigin() || reader.block(point).isPresent();
  }

  @Override
  public synchronized void onServedForward(N2nResponderSession.Point point) {
    emittedForwards++;
    emit("roll-forward", internal(point));
  }

  @Override
  public synchronized void onRequestNext() {
    if (requestCount++ == 0 && intersection != null) {
      emit("cursor-rollback", intersection);
    }
  }

  @Override
  public List<byte[]> blockRange(N2nResponderSession.Point from, N2nResponderSession.Point to) {
    Point cursor = internal(from);
    Point last = internal(to);
    List<byte[]> blocks = new ArrayList<>();
    while (true) {
      Optional<byte[]> block = reader.block(cursor);
      if (block.isEmpty()) {
        return List.of();
      }
      blocks.add(block.orElseThrow());
      if (cursor.equals(last)) {
        return List.copyOf(blocks);
      }
      Optional<com.zw3rk.bean.network.protocols.ChainReader.ServedHeader> next =
          reader.nextHeader(cursor);
      if (next.isEmpty()) {
        return List.of();
      }
      cursor = next.orElseThrow().point();
    }
  }

  private void sleepBeforeRollback() {
    if (rollbackDelayMillis == 0L) {
      return;
    }
    try {
      Thread.sleep(rollbackDelayMillis);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private void emit(String kind, Point point) {
    long blockNo = point.isOrigin() ? -1L : reader.blockNo(point);
    eventSink.accept(
        Instant.now()
            + "\t"
            + kind
            + "\tblockNo="
            + blockNo
            + "\tslot="
            + point.slotNo()
            + "\thash="
            + HEX.formatHex(point.hash()));
  }

  private static N2nResponderSession.Point external(Point point) {
    return point.isOrigin()
        ? N2nResponderSession.Point.origin()
        : N2nResponderSession.Point.at(point.slotNo(), point.hash());
  }

  private static Point internal(N2nResponderSession.Point point) {
    return point.isOrigin() ? Point.ORIGIN : Point.at(point.slot(), point.hash());
  }
}
