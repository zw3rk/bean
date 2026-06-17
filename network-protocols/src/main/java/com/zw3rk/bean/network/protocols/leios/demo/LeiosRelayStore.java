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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * In-memory <b>store-and-forward</b> backing for bean as a Leios relay: it holds the EB bodies, EB
 * transaction bodies, and votes the node has acquired (e.g. while following), serves them by {@link
 * DemoPoint} to {@link DemoLeiosFetchServer}, and feeds a notification queue that {@link
 * DemoLeiosNotifyServer} drains to push offers/votes onward. This is the bridge that turns a
 * <em>follower</em> into a <em>relay</em>: follow → store → serve.
 *
 * <p>Transactions are kept in EB-reference order (index-aligned with {@link
 * DemoLeiosFetch.Block#references}), so a {@code TxBitmaps} request selects exactly the right
 * transactions (LSB-first within each chunk — the convention verified against the live relay).
 * Thread-safe: follower threads write while server threads read.
 */
public final class LeiosRelayStore implements DemoLeiosFetchServer.Store {

  private final Map<DemoPoint, DemoLeiosFetch.Block> ebs = new ConcurrentHashMap<>();
  private final Map<DemoPoint, List<byte[]>> ebTxs = new ConcurrentHashMap<>();
  private final LinkedBlockingQueue<DemoLeiosNotify> notifications = new LinkedBlockingQueue<>();

  /** Store an EB body and enqueue a {@link DemoLeiosNotify.BlockOffer} for downstream peers. */
  public void putEb(DemoPoint point, DemoLeiosFetch.Block eb) {
    ebs.put(point, eb);
    notifications.add(new DemoLeiosNotify.BlockOffer(point, eb.totalTxBytes()));
  }

  /**
   * Store an EB's transaction bodies in reference order (index 0 = {@code references().get(0)}),
   * and enqueue a {@link DemoLeiosNotify.BlockTxsOffer} so peers know they can be fetched.
   */
  public void putTxs(DemoPoint point, List<byte[]> txsInReferenceOrder) {
    List<byte[]> copy = new ArrayList<>(txsInReferenceOrder.size());
    for (byte[] t : txsInReferenceOrder) {
      copy.add(t.clone());
    }
    ebTxs.put(point, List.copyOf(copy));
    notifications.add(new DemoLeiosNotify.BlockTxsOffer(point));
  }

  /** Enqueue committee votes to push to downstream peers. */
  public void putVotes(List<DemoLeiosNotify.Vote> votes) {
    notifications.add(new DemoLeiosNotify.Votes(votes));
  }

  @Override
  public Optional<DemoLeiosFetch.Block> block(DemoPoint point) {
    return Optional.ofNullable(ebs.get(point));
  }

  @Override
  public List<byte[]> txs(DemoPoint point, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
    List<byte[]> all = ebTxs.getOrDefault(point, List.of());
    List<byte[]> out = new ArrayList<>();
    for (int idx : selectedIndices(bitmaps)) {
      if (idx >= 0 && idx < all.size()) {
        out.add(all.get(idx));
      }
    }
    return out;
  }

  /** A blocking source of the next notification to push (for {@link DemoLeiosNotifyServer}). */
  public DemoLeiosNotifyServer.Source notificationSource() {
    return notifications::take;
  }

  /**
   * The transaction indices a {@code TxBitmaps} selects: bit {@code j} of chunk {@code c} ⇒ {@code
   * c*64+j}, ascending.
   */
  static List<Integer> selectedIndices(List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
    List<Integer> indices = new ArrayList<>();
    for (DemoLeiosFetch.ChunkBitmap cb : bitmaps) {
      for (int j = 0; j < 64; j++) {
        if (((cb.bitmap() >>> j) & 1L) != 0) {
          indices.add(cb.chunk() * 64 + j);
        }
      }
    }
    indices.sort(Integer::compareTo);
    return indices;
  }
}
