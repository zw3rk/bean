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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MuxChannel;
import java.util.Arrays;
import java.util.List;

/**
 * The <b>EB-layer follower</b> client driver: drains {@code LeiosNotify} (mux 18) and, for each
 * offer, fetches over {@code LeiosFetch} (mux 19) and deposits the result into a {@link
 * LeiosRelayStore} — <b>verifying as it goes</b> (the EB hashes to the offered point; each tx
 * hashes to its EB reference). Reused by the runnable follower and by the relay tests; storing into
 * a {@link LeiosRelayStore} is what lets bean <em>re-serve</em> what it followed (follow → store →
 * serve).
 *
 * <p>The fetch contract matches the live relay (verified): tx bodies are requested only after a
 * {@code BlockTxsOffer}, and only after fetching the EB body to learn the tx count.
 */
public final class LeiosEbFollower {

  private LeiosEbFollower() {}

  /** Result of a follow run: how much was acquired + verified. */
  public record Stats(int ebsStored, int txBatchesStored, int votesStored, int verifiedTxs) {}

  /**
   * Drain up to {@code maxNotifications} notifications, fetching + verifying + storing each offer.
   * Caps tx fetches at the first 64 of an EB (one TxBitmaps chunk).
   */
  public static Stats followInto(
      MuxChannel notify, MuxChannel fetch, LeiosRelayStore store, int maxNotifications) {
    int ebs = 0;
    int txBatches = 0;
    int votes = 0;
    int verifiedTxs = 0;
    for (int i = 0; i < maxNotifications; i++) {
      notify.send(new DemoLeiosNotify.RequestNext().encode());
      switch (DemoLeiosNotify.decode(notify.receiveItem())) {
        case DemoLeiosNotify.BlockOffer offer -> {
          DemoLeiosFetch.Block eb = fetchBlock(fetch, offer.point());
          if (Arrays.equals(eb.computeEbHash(), offer.point().ebHash())) {
            store.putEb(offer.point(), eb);
            ebs++;
          }
        }
        case DemoLeiosNotify.BlockTxsOffer txOffer -> {
          DemoLeiosFetch.Block eb = fetchBlock(fetch, txOffer.point());
          int want = Math.min(eb.references().size(), 64);
          if (want > 0) {
            fetch.send(
                new DemoLeiosFetch.BlockTxsRequest(
                        txOffer.point(), DemoLeiosFetch.selectFirst(want))
                    .encode());
            if (DemoLeiosFetch.decode(fetch.receiveItem()) instanceof DemoLeiosFetch.BlockTxs txs) {
              for (int t = 0; t < txs.txs().size(); t++) {
                if (Arrays.equals(
                    Blake2b.hash256(txs.txs().get(t)), eb.references().get(t).txHash())) {
                  verifiedTxs++;
                }
              }
              store.putTxs(txOffer.point(), txs.txs());
              txBatches++;
            }
          }
        }
        case DemoLeiosNotify.Votes v -> {
          store.putVotes(v.votes());
          votes += v.votes().size();
        }
        case DemoLeiosNotify.Done ignored -> {
          return new Stats(ebs, txBatches, votes, verifiedTxs);
        }
        default -> {
          /* bare announcement — nothing to fetch */
        }
      }
    }
    return new Stats(ebs, txBatches, votes, verifiedTxs);
  }

  private static DemoLeiosFetch.Block fetchBlock(MuxChannel fetch, DemoPoint point) {
    fetch.send(new DemoLeiosFetch.BlockRequest(point).encode());
    DemoLeiosFetch reply = DemoLeiosFetch.decode(fetch.receiveItem());
    if (reply instanceof DemoLeiosFetch.Block block) {
      return block;
    }
    throw new IllegalStateException("expected a Block for " + point + " but got " + reply);
  }

  /** Convenience: a fresh selection of all of {@code count} indices (delegates to the codec). */
  public static List<DemoLeiosFetch.ChunkBitmap> selectAll(int count) {
    return DemoLeiosFetch.selectFirst(count);
  }
}
