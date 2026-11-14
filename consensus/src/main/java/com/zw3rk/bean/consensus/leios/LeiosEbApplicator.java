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
package com.zw3rk.bean.consensus.leios;

import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosRbFields;
import com.zw3rk.bean.network.protocols.leios.LeiosSeenTxSet;
import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Applies a certified Endorser Block's transactions to the ledger state, and chooses the base state
 * the next Ranking Block extends — the Linear Leios <b>dual ledger state</b> (CIP-0164 §9; M8.1
 * "apply certified EBs" + M8.2). It is generic over the ledger-state type {@code S} and a {@link
 * TxApplier}, so it composes with the real validator ({@code S} = the UTxO store, applier = the
 * Dijkstra phase-1 validator) once {@code ledger-dijkstra} lands — without a rewrite. The state
 * transition logic here is freeze-independent; only the concrete {@code S}/applier (the byte-exact
 * ledger) is gated.
 *
 * <p><b>Work reuse:</b> transactions a committed EB on this chain already applied ({@link
 * LeiosSeenTxSet}, the reuse set S) are not re-applied — the protocol's central cost-saver. The set
 * is chain-tied (DC27): the caller marks it after a commit and rolls it back with its chain.
 */
public final class LeiosEbApplicator {

  private LeiosEbApplicator() {}

  /** Applies one transaction's bytes to a ledger state, returning the new state. */
  @FunctionalInterface
  public interface TxApplier<S> {
    S apply(S state, byte[] txBytes);
  }

  /** The kind of Ranking Block: one that only carries transactions, or one that certifies an EB. */
  public enum RbKind {
    TX_RB,
    CERT_RB;

    /** A CertRB iff its header sets the {@code certified_eb} bit. */
    public static RbKind of(LeiosRbFields rbFields) {
      return rbFields.certifiedEb() ? CERT_RB : TX_RB;
    }
  }

  /**
   * The base ledger state the next RB extends: a CertRB extends the state produced by the certified
   * EB; a plain TxRB extends the predecessor RB's state (CIP-0164 §9). This is the per-RB pick the
   * consensus↔ledger interface makes.
   */
  public static <S> S baseStateFor(RbKind kind, S predecessorRbState, S certifiedEbState) {
    return switch (kind) {
      case CERT_RB -> certifiedEbState;
      case TX_RB -> predecessorRbState;
    };
  }

  /**
   * Apply a certified EB's referenced transactions, in EB order, over {@code base}, skipping any
   * the reuse set records as already applied on this chain (and any repeated within {@code eb}).
   * {@code txBytesByHash} must supply the wire bytes for every reference not already seen; a
   * missing one is a programming error (the fetch step must complete before application).
   *
   * <p><b>DC27 — this only reads {@code reuse}.</b> The apply used to mark each hash as it applied
   * it, before the caller had committed the returned state; a discarded apply (never committed, or
   * abandoned by a rollback) then made a later apply on the original base skip a transaction that
   * base never received, and drop it. The caller now marks once the state sticks — {@link
   * LeiosSeenTxSet#markAllSeen(long, EndorserBlock)} at the committing block's slot — and rolls the
   * set back with its chain ({@link LeiosSeenTxSet#rollbackTo(long)}), the lifecycle the live
   * fold's {@code LeiosEbReuseSet} follows ({@code markFolded} after the commit, {@code rollbackTo}
   * on a rollback).
   *
   * @return the ledger state after applying the EB's transactions
   */
  public static <S> S applyEb(
      S base,
      EndorserBlock eb,
      Map<String, byte[]> txBytesByHash,
      LeiosSeenTxSet reuse,
      TxApplier<S> applier) {
    S state = base;
    Set<ByteBuffer> withinThisEb = new HashSet<>();
    for (EndorserBlock.TxRef ref : eb.references()) {
      if (reuse.seen(ref.txHash())) {
        continue; // applied by a committed EB on this chain — reuse the work, don't re-apply
      }
      if (!withinThisEb.add(ByteBuffer.wrap(ref.txHash()))) {
        continue; // a repeated reference within this EB: applied once, at its first occurrence
      }
      String key = java.util.HexFormat.of().formatHex(ref.txHash());
      byte[] tx = txBytesByHash.get(key);
      if (tx == null) {
        throw new IllegalStateException(
            "EB references a transaction whose bytes were not fetched: " + key);
      }
      state = applier.apply(state, tx);
    }
    return state;
  }
}
