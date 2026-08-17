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
package com.zw3rk.bean.network.protocols.leios;

import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.Set;

/**
 * The Leios <b>reuse set</b> {@code S} (CIP-0164 §9; M8.2): the set of transaction hashes already
 * seen (and validated) in Endorser Blocks, so the node can skip re-validating them when the same
 * transactions reappear in a later certified EB. Re-validating whole transaction sequences against
 * multiple divergent ledger states is the protocol's central cost; this set is the work-reuse
 * shortcut.
 *
 * <p><b>Mutable, confined</b>: mutable state is permitted only when it stays confined to one owner,
 * so this type is not thread-safe and callers must guard it externally. Pure, freeze-independent —
 * it keys on transaction hashes only.
 */
public final class LeiosSeenTxSet {

  private final Set<ByteBuffer> seen = new HashSet<>();

  /** Record a transaction hash as seen; returns {@code true} if it was newly added. */
  public boolean markSeen(byte[] txHash) {
    return seen.add(ByteBuffer.wrap(txHash.clone()));
  }

  /** Mark every transaction an EB references as seen. */
  public void markAllSeen(EndorserBlock eb) {
    for (EndorserBlock.TxRef ref : eb.references()) {
      markSeen(ref.txHash());
    }
  }

  /** Whether a transaction hash has already been seen (so its validation can be reused). */
  public boolean seen(byte[] txHash) {
    return seen.contains(ByteBuffer.wrap(txHash));
  }

  /** Number of distinct transaction hashes tracked. */
  public int size() {
    return seen.size();
  }
}
