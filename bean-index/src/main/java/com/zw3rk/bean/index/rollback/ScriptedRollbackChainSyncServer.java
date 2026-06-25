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

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Responders;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSync;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncRequest;
import java.time.Instant;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * ChainSync responder for a controlled rollback drill.
 *
 * <p>The first {@code RequestNext} after {@code FindIntersect} emits the normal cursor-positioning
 * rollback. It then emits a configured number of real roll-forward headers and finally emits the
 * rollback event under test back to the original rollback point.
 */
public final class ScriptedRollbackChainSyncServer {

  private final MuxChannel channel;
  private final RollbackWindowChainReader reader;
  private final Point rollbackPoint;
  private final int forwardCount;
  private final long rollbackDelayMillis;
  private final Consumer<String> eventSink;

  private Point cursor;
  private boolean cursorRollbackPending;
  private int nextForwardWindowIndex;
  private int emittedForwards;
  private boolean emittedRealRollback;

  public ScriptedRollbackChainSyncServer(
      MuxChannel channel,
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
    reader.block(rollbackPoint)
        .orElseThrow(() -> new IllegalArgumentException("rollback point is not in the window"));
    this.channel = channel;
    this.reader = reader;
    this.rollbackPoint = rollbackPoint;
    this.forwardCount = forwardCount;
    this.rollbackDelayMillis = Math.max(0L, rollbackDelayMillis);
    this.eventSink = eventSink == null ? ignored -> {} : eventSink;
  }

  public void run() {
    try {
      while (true) {
        ChainSyncRequest request = channel.receive(ChainSync::decodeRequest);
        switch (request) {
          case ChainSyncRequest.ClientDone ignored -> {
            return;
          }
          case ChainSyncRequest.FindIntersect findIntersect -> handleFindIntersect(findIntersect);
          case ChainSyncRequest.RequestNext ignored -> handleRequestNext();
        }
      }
    } catch (MuxException disconnected) {
      // Expected when the drill client disconnects or the peer is closed.
    } catch (RuntimeException violation) {
      Responders.endOnViolation("scripted-rollback-chain-sync", violation);
    }
  }

  private void handleFindIntersect(ChainSyncRequest.FindIntersect request) {
    Optional<Point> intersection = reader.findIntersect(request.points());
    if (intersection.isEmpty()) {
      channel.send(ChainSync.intersectNotFound(reader.tip()));
      emit("intersect-not-found", reader.tip().point());
      return;
    }
    cursor = intersection.get();
    cursorRollbackPending = true;
    nextForwardWindowIndex = cursor.isOrigin() ? 0 : windowIndexAfter(cursor);
    emittedForwards = 0;
    emittedRealRollback = false;
    channel.send(ChainSync.intersectFound(cursor, reader.tip()));
    emit("intersect", cursor);
  }

  private int windowIndexAfter(Point point) {
    for (int i = 0; i < reader.windowSize(); i++) {
      if (reader.pointAtWindowIndex(i).equals(point)) {
        return i + 1;
      }
    }
    throw new IllegalStateException("cursor disappeared from rollback window: " + point);
  }

  private void handleRequestNext() {
    if (cursor == null) {
      channel.send(ChainSync.intersectNotFound(reader.tip()));
      emit("request-before-intersect", reader.tip().point());
      return;
    }
    if (cursorRollbackPending) {
      channel.send(ChainSync.rollBackward(cursor, reader.tip()));
      cursorRollbackPending = false;
      emit("cursor-rollback", cursor);
      return;
    }
    if (emittedForwards < forwardCount) {
      Optional<ChainReader.ServedHeader> next = reader.nextHeader(cursor);
      if (next.isEmpty()) {
        channel.send(ChainSync.awaitReply());
        emit("await", cursor);
        parkUntilDisconnected();
        return;
      }
      ChainReader.ServedHeader header = next.get();
      if (nextForwardWindowIndex >= reader.windowSize()
          || !reader.pointAtWindowIndex(nextForwardWindowIndex).equals(header.point())) {
        throw new IllegalStateException("rollback window cursor advanced unexpectedly");
      }
      cursor = header.point();
      emittedForwards++;
      nextForwardWindowIndex++;
      reader.onServedForward(cursor);
      channel.send(ChainSync.rollForward(header.header(), reader.tip()));
      emit("roll-forward", cursor);
      return;
    }
    if (!emittedRealRollback) {
      sleepBeforeRollback();
      cursor = rollbackPoint;
      emittedRealRollback = true;
      Tip rollbackTip = reader.tipAt(rollbackPoint);
      channel.send(ChainSync.rollBackward(rollbackPoint, rollbackTip));
      emit("roll-backward", rollbackPoint);
      return;
    }
    channel.send(ChainSync.awaitReply());
    emit("await-after-rollback", cursor);
    parkUntilDisconnected();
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

  private void parkUntilDisconnected() {
    channel.receive(ChainSync::decodeRequest);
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
            + java.util.HexFormat.of().formatHex(point.hash()));
  }
}
