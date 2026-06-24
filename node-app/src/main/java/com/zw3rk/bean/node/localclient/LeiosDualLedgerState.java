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

import com.zw3rk.bean.consensus.leios.LeiosEbApplicator;
import com.zw3rk.bean.consensus.leios.LeiosEbApplicator.RbKind;
import com.zw3rk.bean.network.protocols.leios.LeiosRbFields;
import com.zw3rk.bean.storage.MultiForkUtxo;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;

/**
 * The Linear Leios <b>dual ledger state</b> for {@code S = LedgerHandle} backed by a {@link
 * MultiForkUtxo} (the D2 task in {@code lode/plan/multi-fork-leios-handoff.md}). It binds the
 * abstract CIP-0164 §9 base-state selection ({@link LeiosEbApplicator#baseStateFor}) to real
 * forkable handles: it resolves which existing fork a new Ranking Block extends and {@link
 * MultiForkUtxo#fork forks} it into a fresh, independent speculative line.
 *
 * <p><b>CIP-0164 §9.</b> A Ranking Block's base state is one of two handles, by RB kind:
 *
 * <ul>
 *   <li>a <b>CertRB</b> (its header sets {@code certified_eb}) extends the handle produced by the
 *       <b>certified EB</b> — the EB whose hash the RB's {@code announced_eb} certifies. That EB's
 *       transactions are already applied on its own fork (D1's {@link LedgerHandleTxApplier} +
 *       {@link LeiosEbApplicator#applyEb}); the CertRB builds on top of it.
 *   <li>a plain <b>TxRB</b> (no {@code certified_eb}) extends its <b>predecessor RB's</b> handle.
 * </ul>
 *
 * <p>Both candidate handles descend from the one shared settled backing via {@link MultiForkUtxo},
 * so forking either is O(1) copy-on-write and the two speculative lines never interfere: applying
 * to one fork leaves the other (and their common parent) byte-for-byte unchanged. This is exactly
 * the abstract-{@code S} §9 pick made concrete — the existing {@link
 * LeiosEbApplicator#baseStateFor} selects between two already-resolved states; here we additionally
 * <i>resolve</i> the correct parent from the fork registry and <i>fork</i> it.
 *
 * <p><b>§9 error.</b> A CertRB that certifies an EB the node has not registered as a fork (an
 * unknown/missing EB, or a CertRB carrying no {@code announced_eb} hash to identify one) is a
 * protocol/wiring error — the certified EB must be applied (its fork built) before the CertRB that
 * extends it. {@link #baseFork} fails loudly rather than silently extending the predecessor.
 *
 * <p><b>Threading.</b> This mirrors {@link MultiForkUtxo}'s single-writer contract: the
 * follow/selection loop owns both the fork set and this EB registry, mutating them under its own
 * monitor. The registry holds only a small {@code EB id → fork id} map and never the (immutable)
 * handles themselves.
 */
public final class LeiosDualLedgerState {

  private final MultiForkUtxo forks;

  /**
   * EB hash (hex) → the fork id holding that EB's applied handle. A CertRB resolves its base
   * through this map. Mutable, but confined to this instance under the single-writer follow loop.
   */
  private final Map<String, Object> ebForkByHash = new HashMap<>();

  /** A dual ledger state over an existing multi-fork ledger (the candidate registry). */
  public LeiosDualLedgerState(MultiForkUtxo forks) {
    this.forks = forks;
  }

  /**
   * Register a certified EB's speculative line: {@link MultiForkUtxo#fork fork} a fresh handle for
   * the EB off {@code parentForkId} (the RB line the EB was announced on) and record {@code ebHash
   * →} that fork so a later CertRB can extend it. The EB's transactions are then applied to this
   * fork by D1's {@link LeiosEbApplicator#applyEb} over a {@link LedgerHandleTxApplier}.
   *
   * @return the EB's fork id (the key to apply the EB's txs to and that {@link #baseFork} resolves
   *     a CertRB onto)
   */
  public Object registerEb(byte[] ebHash, Object parentForkId) {
    String key = HexFormat.of().formatHex(ebHash);
    Object ebFork = "eb:" + key;
    forks.fork(parentForkId, ebFork); // O(1) CoW: the EB line starts as a copy of its announcer
    ebForkByHash.put(key, ebFork);
    return ebFork;
  }

  /**
   * Resolve the base handle the next Ranking Block extends (CIP-0164 §9) and fork it into a fresh
   * independent line {@code childForkId}:
   *
   * <ul>
   *   <li><b>CERT_RB</b> → fork the <b>certified EB's</b> handle (looked up by the RB's {@code
   *       announced_eb} hash). Errors if that EB was never registered, or the CertRB carries no
   *       hash.
   *   <li><b>TX_RB</b> → fork the <b>predecessor RB's</b> handle ({@code predecessorForkId}).
   * </ul>
   *
   * Forking is O(1) copy-on-write, so the new line shares its parent's chain until it diverges and
   * never perturbs the parent or any sibling fork.
   *
   * @return {@code childForkId} (now a live fork in the {@link MultiForkUtxo}); read its handle
   *     with {@link MultiForkUtxo#handle}.
   */
  public Object baseFork(LeiosRbFields rbFields, Object predecessorForkId, Object childForkId) {
    Object parent =
        switch (RbKind.of(rbFields)) {
          case CERT_RB -> certifiedEbFork(rbFields);
          case TX_RB -> predecessorForkId;
        };
    forks.fork(parent, childForkId);
    return childForkId;
  }

  /**
   * Resolve the fork holding the EB a CertRB certifies, from its {@code announced_eb} hash. A
   * CertRB with no hash, or one naming an EB the node never registered (§9: the certified EB must
   * be applied first), is a protocol/wiring error.
   */
  private Object certifiedEbFork(LeiosRbFields rbFields) {
    Optional<byte[]> announced = rbFields.announcedEb();
    if (announced.isEmpty()) {
      throw new IllegalStateException(
          "CertRB sets certified_eb but carries no announced_eb hash to identify the certified EB");
    }
    String key = HexFormat.of().formatHex(announced.get());
    Object ebFork = ebForkByHash.get(key);
    if (ebFork == null) {
      throw new IllegalStateException(
          "CertRB certifies an EB that has not been applied (no registered fork): " + key);
    }
    return ebFork;
  }

  /**
   * Whether a certified EB's fork has been registered (its handle is available to extend) — useful
   * for the fetch/apply ordering check before processing a CertRB.
   */
  public boolean hasEb(byte[] ebHash) {
    return ebForkByHash.containsKey(HexFormat.of().formatHex(ebHash));
  }
}
