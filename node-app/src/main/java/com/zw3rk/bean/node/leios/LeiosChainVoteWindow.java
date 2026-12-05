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

import com.zw3rk.bean.network.protocols.leios.demo.LeiosVotable;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.IntFunction;
import java.util.function.Supplier;

/**
 * The rc-2026w47 votable predicate over bean's selected chain: a vote's announcing RB is votable
 * exactly when it is among the newest {@link LeiosVotable#LEIOS_VOTE_WINDOW} block hashes of the
 * current chain — upstream's {@code withinVoteWindow . take leiosVoteWindow . AF.toNewestFirst <$>
 * ChainDB.getCurrentChain} ({@code NodeKernel.hs:988-998}, {@code LeiosVoteState.hs:152-158} at
 * ouroboros-consensus {@code d91b35575}).
 *
 * <p>Asked once per relayed vote, so the window is cached against the tip it was read at: the
 * common case is one lock-free tip read and at most {@code LEIOS_VOTE_WINDOW} array compares. A new
 * tip (an append, a rollback or a fork switch) re-reads the window from the chain's index. The
 * cache is tagged with the newest hash the window itself returned, not with the tip read before
 * it, so a tip that moves in between only costs one more re-read.
 */
public final class LeiosChainVoteWindow implements LeiosVotable {

  private final Supplier<Optional<byte[]>> tipHash;
  private final IntFunction<List<byte[]>> newestHashes;

  /** The window last read: {@code hashes[0]} is the tip it was read at. Immutable once set. */
  private volatile byte[][] window = new byte[0][];

  /**
   * @param tipHash the selected tip's header hash, cheap (ChainDb's lock-free tip)
   * @param newestHashes the newest {@code n} header hashes of the selected chain, newest first
   */
  public LeiosChainVoteWindow(
      Supplier<Optional<byte[]>> tipHash, IntFunction<List<byte[]>> newestHashes) {
    this.tipHash = Objects.requireNonNull(tipHash, "tipHash");
    this.newestHashes = Objects.requireNonNull(newestHashes, "newestHashes");
  }

  /** Over a live {@link com.zw3rk.bean.storage.ChainDb}. */
  public static LeiosChainVoteWindow of(com.zw3rk.bean.storage.ChainDb chainDb) {
    return new LeiosChainVoteWindow(
        () -> chainDb.tipParent().map(com.zw3rk.bean.storage.ChainExtension.Parent::hash),
        chainDb::newestHashes);
  }

  @Override
  public boolean votable(byte[] rbHash) {
    if (rbHash == null) {
      return false;
    }
    for (byte[] h : current()) {
      if (Arrays.equals(h, rbHash)) {
        return true;
      }
    }
    return false;
  }

  /** The window for the current tip, re-read when the tip moved. */
  private byte[][] current() {
    byte[][] cached = window;
    Optional<byte[]> tip = tipHash.get();
    if (tip.isEmpty()) {
      return new byte[0][]; // no chain: nothing is votable
    }
    if (cached.length > 0 && Arrays.equals(cached[0], tip.get())) {
      return cached;
    }
    List<byte[]> newest = newestHashes.apply(LEIOS_VOTE_WINDOW);
    int n = Math.min(newest.size(), LEIOS_VOTE_WINDOW);
    byte[][] fresh = new byte[n][];
    for (int i = 0; i < n; i++) {
      fresh[i] = newest.get(i).clone();
    }
    window = fresh;
    return fresh;
  }
}
