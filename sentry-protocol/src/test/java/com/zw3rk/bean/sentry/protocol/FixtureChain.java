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
package com.zw3rk.bean.sentry.protocol;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Optional;

/**
 * A shared test fixture: a one-block {@link ChainReader} that reveals the real Conway block (the
 * ported {@code preview-conway-block.cbor}) only after {@link #reveal()} — so a follower first
 * positions at a synthetic tip (never decoded), then rolls forward to the real block, avoiding the
 * race where it positions directly at the fixture (its tip) and skips it. Used by the
 * SentryFollower and CapturePeerConnection capture tests.
 */
final class FixtureChain implements ChainReader {

  private final Point tipPoint;
  private final byte[] tipHeader;
  private final Point fixturePoint;
  private final byte[] fixtureNs8Header;
  private final byte[] fixtureBlock;
  private volatile boolean revealed = false;

  FixtureChain(byte[] fixtureBlock) {
    this.fixtureBlock = fixtureBlock;
    BlockView view = BlockView.decode(fixtureBlock);
    this.fixturePoint = Point.at(view.header().slot(), view.headerHash());
    this.fixtureNs8Header = ns8(BlockHeader.CONWAY_ERA, view.headerCbor());
    byte[] h0 = new byte[32];
    h0[31] = 1;
    this.tipPoint = Point.at(Math.max(0, view.header().slot() - 1), h0);
    this.tipHeader = new CborWriter().writeBytes("synthetic-tip".getBytes()).toByteArray();
  }

  /** The ported real Conway block fixture bytes. */
  static byte[] readFixture() {
    try (var in = FixtureChain.class.getResourceAsStream("/block/preview-conway-block.cbor")) {
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Wrap a bare Conway header in the ns8 envelope ChainSync's RollForward carries. */
  private static byte[] ns8(int eraIndex, byte[] innerHeader) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(eraIndex)
        .writeCborInCbor(innerHeader)
        .toByteArray();
  }

  void reveal() {
    revealed = true;
  }

  @Override
  public Tip tip() {
    return revealed ? new Tip(fixturePoint, 2) : new Tip(tipPoint, 1);
  }

  @Override
  public Optional<Point> findIntersect(List<Point> candidates) {
    for (Point c : candidates) {
      if (c.equals(tipPoint) || (revealed && c.equals(fixturePoint))) {
        return Optional.of(c);
      }
    }
    for (Point c : candidates) {
      if (c.isOrigin()) {
        return Optional.of(Point.ORIGIN);
      }
    }
    return Optional.empty();
  }

  @Override
  public Optional<ServedHeader> nextHeader(Point cursor) {
    if (cursor.isOrigin()) {
      return Optional.of(new ServedHeader(tipPoint, tipHeader));
    }
    if (cursor.equals(tipPoint)) {
      if (revealed) {
        return Optional.of(new ServedHeader(fixturePoint, fixtureNs8Header));
      }
    }
    return Optional.empty();
  }

  @Override
  public Optional<byte[]> block(Point point) {
    return point.equals(fixturePoint) ? Optional.of(fixtureBlock) : Optional.empty();
  }
}
