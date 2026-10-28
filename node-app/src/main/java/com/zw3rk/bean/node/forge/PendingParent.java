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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.ledger.conway.Mempool;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Supplier;

/**
 * A validated-but-not-yet-adopted candidate block H, one above our tip T: the block the pending
 * wait ({@link ForgePendingWait}) waits for (plan item 3). H is header-validated and its body is
 * fetched and hash-verified, but the body has not passed the ledger.
 *
 * <p>The transactions are decoded lazily: the follow thread offers the verified body and the shadow
 * worker calls {@link #txs()}, so the follow path never pays for the decode.
 *
 * @param hash H's identity hash
 * @param prevHash H's parent hash; the speculation applies only when it is our tip
 * @param slot H's slot
 * @param blockNo H's block number
 * @param epoch the epoch of H's slot, or -1 when unknown
 * @param leiosCertified whether H embeds a Leios certificate (adoption then applies an EB closure)
 * @param ownPool whether one of our own pools forged H (self-adoption is immediate)
 * @param txSource decodes H's transactions (called on the worker); null result = body not fetched
 */
public record PendingParent(
    byte[] hash,
    byte[] prevHash,
    long slot,
    long blockNo,
    long epoch,
    boolean leiosCertified,
    boolean ownPool,
    Supplier<List<Mempool.Tx>> txSource) {

  public PendingParent {
    hash = hash.clone();
    prevHash = prevHash.clone();
    txSource = txSource == null ? () -> null : txSource;
  }

  /** H with its transactions already decoded (null = body not fetched). */
  public PendingParent(
      byte[] hash,
      byte[] prevHash,
      long slot,
      long blockNo,
      long epoch,
      boolean leiosCertified,
      boolean ownPool,
      List<Mempool.Tx> txs) {
    this(
        hash,
        prevHash,
        slot,
        blockNo,
        epoch,
        leiosCertified,
        ownPool,
        txs == null ? null : (Supplier<List<Mempool.Tx>>) () -> List.copyOf(txs));
  }

  @Override
  public byte[] hash() {
    return hash.clone();
  }

  @Override
  public byte[] prevHash() {
    return prevHash.clone();
  }

  /** H's transactions; decodes on each call (the worker calls it once). Null: body not fetched. */
  public List<Mempool.Tx> txs() {
    return txSource.get();
  }

  public String hashHex() {
    return HexFormat.of().formatHex(hash);
  }

  public String prevHashHex() {
    return HexFormat.of().formatHex(prevHash);
  }
}
