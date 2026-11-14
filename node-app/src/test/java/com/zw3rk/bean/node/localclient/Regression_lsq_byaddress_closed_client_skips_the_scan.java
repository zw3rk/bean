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

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>LSQ collapse 2026-11-14: the N2C connection probe reaches the by-address scan.</b> The
 * darwin-2 producer kept running ~5.5 s full UTxO scans for clients that had long hung up, because
 * the {@code GetUTxOByAddress} path never asked whether its connection was still there. The server
 * hands {@code () -> !channel.isClosed()} to the dispatcher; it must arrive — through the
 * session-pinned view — at the UTxO source, so a closed client's query is dropped before it scans.
 */
final class Regression_lsq_byaddress_closed_client_skips_the_scan {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  /** {@code [0, [0, [7, [6, addrs]]]]}: BlockQuery / QueryIfCurrent Dijkstra / GetUTxOByAddress. */
  private static byte[] byAddressQuery(byte[] addr) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(7)
        .writeArrayHeader(2)
        .writeUInt(6)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeBytes(addr)
        .toByteArray();
  }

  @Test
  @DisplayName("(-) the session view passes the connection probe on to the UTxO source")
  void thePinnedSessionForwardsTheProbe() {
    AtomicReference<BooleanSupplier> seen = new AtomicReference<>();
    NodeQueryState state =
        new NodeQueryState() {
          @Override
          public byte[] utxoByAddressCbor(byte[] addressSetCbor, BooleanSupplier clientOpen) {
            seen.set(clientOpen);
            return null;
          }
        };
    LocalStateQueryDispatcher d =
        new LocalStateQueryDispatcher(
            2, state, () -> Era.DIJKSTRA, null, null, () -> LeiosPrototype.W42);
    LocalStateQueryHandler session = d.snapshotForSession();
    BooleanSupplier probe = () -> false;
    session.answer(byAddressQuery(addr(1)), probe);
    assertSame(probe, seen.get(), "the server's probe reached the UTxO source");
  }

  @Test
  @DisplayName(
      "(-) a closed client's GetUTxOByAddress fails without an answer; an open one is served")
  void aClosedClientIsDroppedAnOpenOneServed(@TempDir Path dir) throws Exception {
    byte[] owner = addr(1);
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(new RawUtxoStore.Entry(txId(7), 0, conwayTxOut(owner, 4_000_000)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, 0, base, overlay, new LedgerPoint(50, new byte[32]), 2160, null);
      LocalStateQueryDispatcher d =
          new LocalStateQueryDispatcher(
              2,
              new ChainNodeQueryState(originReader(), utxo),
              () -> Era.DIJKSTRA,
              null,
              null,
              () -> LeiosPrototype.W42);
      LocalStateQueryHandler session = d.snapshotForSession();

      RuntimeException dropped =
          assertThrows(
              RuntimeException.class, () -> session.answer(byAddressQuery(owner), () -> false));
      assertTrue(
          dropped.getMessage().contains("connection closed"),
          "dropped as abandoned: " + dropped.getMessage());

      byte[] served = session.answer(byAddressQuery(owner), () -> true);
      assertTrue(contains(served, owner), "the owner's output is in the answer");
    }
  }

  private static boolean contains(byte[] haystack, byte[] needle) {
    for (int i = 0; i + needle.length <= haystack.length; i++) {
      if (Arrays.equals(haystack, i, i + needle.length, needle, 0, needle.length)) {
        return true;
      }
    }
    return false;
  }

  private static ChainReader originReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  private static byte[] txId(int seed) {
    byte[] id = new byte[32];
    id[31] = (byte) seed;
    return id;
  }

  private static byte[] addr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static byte[] conwayTxOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }
}
