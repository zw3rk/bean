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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosLateVoteGate;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosVotable;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.LongFunction;
import java.util.function.LongUnaryOperator;
import java.util.function.Supplier;

/**
 * BF-4: upstream's receive deadline {@code voteUntil} for the announcing RBs a node RELAYS votes
 * for — the newest {@link LeiosVotable#LEIOS_VOTE_WINDOW} blocks of its chain, the same window
 * {@link LeiosChainVoteWindow} answers — from each block's slot: its onset plus {@code 3·key40 +
 * key41 + key42} in force in its epoch ({@link LeiosParams#voteUntilOffsetMs}).
 *
 * <p>It is what lets a node WITHOUT a producer (a relay: no announcing-RB contexts, no committee)
 * stop relaying a votable vote once it is late, so it never forwards a vote a downstream producer
 * would penalize ({@link LeiosLateVoteGate}). A producer asks its own contexts first and falls back
 * to this. Any other RB is {@link LeiosLateVoteGate#UNKNOWN_DEADLINE}: its votes are not relayed
 * anyway (the relay filter's window check).
 *
 * <p>Cached against the tip like {@link LeiosChainVoteWindow}: one lock-free tip read and at most
 * {@code LEIOS_VOTE_WINDOW} array compares per vote; a new tip re-reads the window and its slots.
 */
public final class LeiosChainVoteDeadlines implements LeiosLateVoteGate.Deadlines {

  /** The window last read: {@code hashes[0]} is the tip it was read at. Immutable once set. */
  private record Window(byte[][] hashes, long[] voteUntil) {}

  private static final Window EMPTY = new Window(new byte[0][], new long[0]);

  private final Supplier<Optional<byte[]>> tipHash;
  private final IntFunction<List<byte[]>> newestHashes;
  private final Function<byte[], OptionalLong> slotOf;
  private final LongUnaryOperator onsetMillis;
  private final LongFunction<LeiosParams> paramsForSlot;

  private volatile Window window = EMPTY;

  /**
   * @param tipHash the selected tip's header hash, cheap
   * @param newestHashes the newest {@code n} header hashes of the selected chain, newest first
   * @param slotOf a chain block's slot by header hash (empty when unknown)
   * @param onsetMillis a slot's onset in epoch milliseconds ({@code <= 0}: unknown)
   * @param paramsForSlot the Leios parameters in force in a slot's epoch
   */
  public LeiosChainVoteDeadlines(
      Supplier<Optional<byte[]>> tipHash,
      IntFunction<List<byte[]>> newestHashes,
      Function<byte[], OptionalLong> slotOf,
      LongUnaryOperator onsetMillis,
      LongFunction<LeiosParams> paramsForSlot) {
    this.tipHash = Objects.requireNonNull(tipHash, "tipHash");
    this.newestHashes = Objects.requireNonNull(newestHashes, "newestHashes");
    this.slotOf = Objects.requireNonNull(slotOf, "slotOf");
    this.onsetMillis = Objects.requireNonNull(onsetMillis, "onsetMillis");
    this.paramsForSlot = Objects.requireNonNull(paramsForSlot, "paramsForSlot");
  }

  /** Over a live {@link com.zw3rk.bean.storage.ChainDb}. */
  public static LeiosChainVoteDeadlines of(
      com.zw3rk.bean.storage.ChainDb chainDb,
      LongUnaryOperator onsetMillis,
      LongFunction<LeiosParams> paramsForSlot) {
    return new LeiosChainVoteDeadlines(
        () -> chainDb.tipParent().map(com.zw3rk.bean.storage.ChainExtension.Parent::hash),
        chainDb::newestHashes,
        hash ->
            chainDb
                .extensionParent(hash)
                .map(p -> OptionalLong.of(p.slotNo()))
                .orElse(OptionalLong.empty()),
        onsetMillis,
        paramsForSlot);
  }

  @Override
  public long voteUntilMillis(byte[] rbHash) {
    if (rbHash == null) {
      return LeiosLateVoteGate.UNKNOWN_DEADLINE;
    }
    Window w = current();
    for (int i = 0; i < w.hashes().length; i++) {
      if (Arrays.equals(w.hashes()[i], rbHash)) {
        return w.voteUntil()[i];
      }
    }
    return LeiosLateVoteGate.UNKNOWN_DEADLINE;
  }

  /** The window for the current tip, re-read when the tip moved. */
  private Window current() {
    Window cached = window;
    Optional<byte[]> tip = tipHash.get();
    if (tip.isEmpty()) {
      return EMPTY; // no chain: nothing is relayed
    }
    if (cached.hashes().length > 0 && Arrays.equals(cached.hashes()[0], tip.get())) {
      return cached;
    }
    List<byte[]> newest = newestHashes.apply(LeiosVotable.LEIOS_VOTE_WINDOW);
    int n = Math.min(newest.size(), LeiosVotable.LEIOS_VOTE_WINDOW);
    byte[][] hashes = new byte[n][];
    long[] voteUntil = new long[n];
    for (int i = 0; i < n; i++) {
      hashes[i] = newest.get(i).clone();
      voteUntil[i] = deadlineOf(hashes[i]);
    }
    Window fresh = new Window(hashes, voteUntil);
    window = fresh;
    return fresh;
  }

  private long deadlineOf(byte[] hash) {
    try {
      OptionalLong slot = slotOf.apply(hash);
      if (slot.isEmpty()) {
        return LeiosLateVoteGate.UNKNOWN_DEADLINE;
      }
      long onset = onsetMillis.applyAsLong(slot.getAsLong());
      if (onset <= 0) {
        return LeiosLateVoteGate.UNKNOWN_DEADLINE;
      }
      return Math.addExact(onset, paramsForSlot.apply(slot.getAsLong()).voteUntilOffsetMs());
    } catch (RuntimeException unplaceable) {
      return LeiosLateVoteGate.UNKNOWN_DEADLINE;
    }
  }
}
