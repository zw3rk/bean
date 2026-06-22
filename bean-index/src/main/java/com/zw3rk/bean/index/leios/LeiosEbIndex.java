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
package com.zw3rk.bean.index.leios;

import com.zw3rk.bean.ledger.conway.ConwayTx;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentNavigableMap;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * The off-chain <b>Leios endorser-block (EB) index</b> projection (plan §5 B.2): it accumulates the
 * EBs, committee votes, EB transaction references, and per-EB Conway-decode rate that the EB-layer
 * follower ({@link LeiosEbFollower}) observes, and answers the {@code queryLeios/*} questions —
 * which EBs at a slot, who voted for an EB, voter participation over a slot range, an EB's tx
 * references.
 *
 * <p><b>Not a {@code ChainEvent} projection.</b> The EB layer is off-chain and <em>not</em> coupled
 * to the {@code k}-bounded RB rollback (plan §7) — there is no {@code rollbackTo}/{@code
 * rollbackToOrigin} here, unlike the on-chain {@code InMemoryIndex}/{@code LedgerProjection}.
 * Retention (a later chunk, B.3) bounds growth by last-N-slots, not by chain rollback.
 *
 * <p><b>Idempotent.</b> Re-delivery is expected — the relay seeds a late subscriber with every EB
 * and vote it holds, so the same EB hash / {@code (ebHash, voterId)} arrives more than once. EBs
 * dedupe by {@code ebHash} (first observation wins — its {@code firstSeenSlot} is kept); votes
 * dedupe by {@code (ebHash, voterId)}.
 *
 * <p><b>Gated EB-tx decode.</b> {@link #onEbTxs} attempts {@link ConwayTx#decodeTransaction} per tx
 * body in a try/catch and records {@code decodedTxs/totalTxs} — never throwing on an undecodable
 * body. On the synthetic prototype this is {@code 0/N}; it auto-activates ({@code decodedTxs>0})
 * when real Conway txs arrive on the EB layer (plan §5, §7 synthetic-tx honesty).
 *
 * <p>Thread-safe by concurrent maps + immutable records: the follower's virtual thread writes while
 * query threads read.
 */
public final class LeiosEbIndex implements LeiosEbSink {

  /** EB hash (hex) → record. Dedupe key for EBs; first observation wins. */
  private final Map<String, EbRecord> ebsByHash = new ConcurrentHashMap<>();

  /** Slot → EB hashes (hex) seen at that slot, in arrival order. */
  private final ConcurrentNavigableMap<Long, List<String>> ebHashesBySlot =
      new ConcurrentSkipListMap<>();

  /** EB hash (hex) → its transaction references. */
  private final Map<String, EbTxRefs> txRefsByEb = new ConcurrentHashMap<>();

  /** EB hash (hex) → (voterId → vote). Dedupe key for votes is {@code (ebHash, voterId)}. */
  private final Map<String, Map<Integer, VoteRecord>> votesByEb = new ConcurrentHashMap<>();

  /** EB hash (hex) → the gated Conway-decode tally for its fetched tx bodies. */
  private final Map<String, DecodeRate> decodeByEb = new ConcurrentHashMap<>();

  /**
   * The per-EB gated EB-tx decode tally: how many of {@code totalTxs} fetched tx bodies parsed as a
   * Conway transaction ({@code decodedTxs}). {@code 0/N} on the synthetic prototype.
   */
  public record DecodeRate(int decodedTxs, int totalTxs) {
    public DecodeRate {
      if (decodedTxs < 0 || totalTxs < 0 || decodedTxs > totalTxs) {
        throw new IllegalArgumentException("invalid decode rate " + decodedTxs + "/" + totalTxs);
      }
    }
  }

  private static String key(byte[] hash) {
    return HexFormat.of().formatHex(hash);
  }

  // --- LeiosEbSink (write side) -------------------------------------------------------------

  /**
   * Record an EB and its tx references. First observation of an {@code ebHash} wins (idempotent
   * re-delivery): a later delivery of the same hash leaves the record (and its {@code
   * firstSeenSlot}) and the slot index unchanged.
   */
  @Override
  public void onEb(EbRecord eb, EbTxRefs refs) {
    String hex = key(eb.ebHash());
    // putIfAbsent: first-seen wins; a dupe does not move the EB or re-add it to the slot list.
    if (ebsByHash.putIfAbsent(hex, eb) == null) {
      ebHashesBySlot
          .computeIfAbsent(eb.slot(), s -> new java.util.concurrent.CopyOnWriteArrayList<>())
          .add(hex);
      if (refs != null) {
        txRefsByEb.put(hex, refs);
      }
    } else if (refs != null) {
      // Refs may arrive with a later (dupe) EB delivery if the first carried none — fill the gap,
      // but never overwrite refs we already have (keep the first observation authoritative).
      txRefsByEb.putIfAbsent(hex, refs);
    }
  }

  /** Record committee votes, deduped by {@code (ebHash, voterId)}. */
  @Override
  public void onVotes(List<VoteRecord> votes) {
    for (VoteRecord v : votes) {
      String hex = key(v.ebHash());
      votesByEb
          .computeIfAbsent(hex, h -> new ConcurrentHashMap<>())
          // first vote from a voter for this EB wins; a re-delivery is a no-op.
          .putIfAbsent(v.voterId(), v);
    }
  }

  /**
   * Attempt a gated Conway decode of each fetched EB tx body and record the {@code
   * decodedTxs/totalTxs} rate for the EB. Never throws on an undecodable body. Idempotent: a
   * re-delivery for the same EB recomputes the same rate (last write wins, same value).
   */
  @Override
  public void onEbTxs(byte[] ebHash, List<byte[]> txBodies) {
    int decoded = 0;
    for (byte[] body : txBodies) {
      try {
        ConwayTx.decodeTransaction(body);
        decoded++;
      } catch (RuntimeException notConway) {
        // Synthetic / non-Conway EB tx body — count it as undecodable, do not abort the batch
        // (plan §7 synthetic-tx honesty: surface the rate, never silently cap or fail).
      }
    }
    decodeByEb.put(key(ebHash), new DecodeRate(decoded, txBodies.size()));
  }

  // --- queries (read side) ------------------------------------------------------------------

  /** Total distinct EBs observed. */
  public int ebCount() {
    return ebsByHash.size();
  }

  /** The EB records first observed at {@code slot}, in arrival order (empty if none). */
  public List<EbRecord> endorserBlocksAt(long slot) {
    List<String> hexes = ebHashesBySlot.get(slot);
    if (hexes == null) {
      return List.of();
    }
    List<EbRecord> out = new ArrayList<>(hexes.size());
    for (String hex : hexes) {
      EbRecord r = ebsByHash.get(hex);
      if (r != null) {
        out.add(r);
      }
    }
    return List.copyOf(out);
  }

  /** The votes recorded for an EB hash (empty if none), deduped by voter. */
  public List<VoteRecord> votesFor(byte[] ebHash) {
    Map<Integer, VoteRecord> byVoter = votesByEb.get(key(ebHash));
    if (byVoter == null) {
      return List.of();
    }
    return List.copyOf(byVoter.values());
  }

  /**
   * Voter participation over {@code [fromSlot, toSlot]} (inclusive): {@code voterId → number of
   * distinct EBs that voter voted for} whose EB slot is in range. The slot is the EB's slot
   * ({@link EbRecord#slot}), so only votes for EBs the index has also seen are counted.
   */
  public Map<Integer, Long> voterParticipation(long fromSlot, long toSlot) {
    Map<Integer, Long> histogram = new TreeMap<>();
    // Walk only the EBs whose slot is in range, then their voters — so the histogram is keyed by
    // the EB slot (the voting round), independent of vote re-delivery order.
    for (Map.Entry<Long, List<String>> e :
        ebHashesBySlot.subMap(fromSlot, true, toSlot, true).entrySet()) {
      for (String hex : e.getValue()) {
        Map<Integer, VoteRecord> byVoter = votesByEb.get(hex);
        if (byVoter != null) {
          for (Integer voterId : byVoter.keySet()) {
            histogram.merge(voterId, 1L, Long::sum);
          }
        }
      }
    }
    return histogram;
  }

  /** An EB's transaction references, if observed. */
  public Optional<EbTxRefs> ebTxRefs(byte[] ebHash) {
    return Optional.ofNullable(txRefsByEb.get(key(ebHash)));
  }

  /** The gated Conway-decode rate for an EB's fetched tx bodies, if any were fetched. */
  public Optional<DecodeRate> decodeRate(byte[] ebHash) {
    return Optional.ofNullable(decodeByEb.get(key(ebHash)));
  }
}
