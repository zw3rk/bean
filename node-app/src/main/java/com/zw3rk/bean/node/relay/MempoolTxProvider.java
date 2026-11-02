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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * The TxSubmission2 provider (initiator) source backed by the node's {@link Mempool}: announces and
 * serves our mempool's transactions to a peer in arrival order, so a transaction submitted to this
 * node (over N2C or N2N) diffuses to peers once admission is backed by full UTxO + pparams
 * validation. The mirror of {@link MempoolTxConsumer}; together they make the mempool the single
 * hub for both directions of N2N tx-submission.
 *
 * <p><b>Announce by txid, not by position.</b> The mempool snapshot RE-INDEXES whenever a tx drains
 * (lands in a block), so a positional cursor would skip a tx submitted <em>after</em> a drain: e.g.
 * announce txA (cursor→1), txA lands and the snapshot empties, then txB is submitted at index 0 —
 * but {@code entriesFrom(1,…)} on a 1-element snapshot returns nothing, so txB is never announced.
 * That is fatal for a tx that <b>originates here</b> (an N2C submission): it is never re-learned
 * from a block because it is never diffused in the first place — the exact bug that silently
 * dropped the 2nd of a run of pool-registration txs on the magic-164 testnet. So this provider
 * tracks the set of txids it has already announced and serves any snapshot entry not yet announced,
 * regardless of position. Instance state is per connection (a fresh provider per peer), so a
 * reconnect re-announces the whole mempool.
 *
 * <p><b>LF-7 (#186) — relaxed-mode local diffusion.</b> The production guard used to withhold the
 * <em>entire</em> mempool until full validation was wired ({@code requireFullValidation}). But the
 * from-genesis leios producer runs a <em>relaxed</em> (witness-only) mempool as its steady state
 * (it never loads a snapshot), so that blanket guard silently withheld even the operator's own
 * pool-registration tx — it was accepted and retained, yet never announced, so no network SPO could
 * pull and forge it (the {@code [txsub] … mempool empty} log was a false "empty"). Relaxed mode's
 * documented purpose is precisely "a local client can get its transactions accepted <em>and
 * diffused</em>" ({@code Mempool} javadoc). So while relaxed we now diffuse <em>local-origin</em>
 * (N2C-submitted) txs, keeping <em>relayed</em> (merely-witness-checked) txs gated on full
 * validation — the anti-spam intent, unchanged.
 */
public final class MempoolTxProvider implements TxProvider {

  private static final System.Logger LOG = System.getLogger(MempoolTxProvider.class.getName());

  // LF-7 (#186): one-shot diffusion trace, sharing the mempool trace toggle
  // (-Dcardano.bean.mempool.trace=false to silence). Logs once per provider (per peer connection)
  // when a relaxed mempool withholds relayed txs, so the [txsub] "mempool empty" is disambiguated.
  private static final boolean TRACE =
      !"false".equalsIgnoreCase(System.getProperty("cardano.bean.mempool.trace", "true"));

  private final Mempool mempool;
  private final boolean requireFullValidation;
  // #23 liveness shed: while this returns true the follow loop has detected a self-inflicted
  // consensus stall (tip frozen while the node is busy diffusing) and is SHEDDING best-effort
  // tx-diffusion — so entriesFrom announces NOTHING until it clears. Never mutates the mempool; the
  // shed is reversible (diffusion resumes the instant this returns false again). Default () ->
  // false
  // (a follow that wires no LivenessShedController never sheds — byte-identical to before).
  private final BooleanSupplier shedding;
  // Txids already announced to this peer (by this provider instance) — never re-announced, and
  // immune to snapshot re-indexing when the mempool drains.
  //
  // PERF-10: keyed by the raw 32 bytes, NOT by a hex String. Under a flood this set is consulted
  // once per mempool entry per peer per mutation; hex-formatting every txid into a fresh 64-char
  // String cost ~29% of application CPU and most of an 0.8 GB/s allocation rate on the magic-164
  // producer (2026-08-28 profile), to decide something a 32-byte compare answers directly.
  private final Set<TxKey> announced = new HashSet<>();
  // PERF-10: the mempool version at which this provider had announced EVERYTHING available to it.
  // While the version is unchanged there is provably nothing new to say, so the round returns
  // immediately instead of rescanning the whole snapshot. -1 = "rescan next round".
  private long fullyServedVersion = -1;
  // PERF-12: where this peer's scan stopped, valid only while the snapshot's INDEXING is unchanged
  // (mempool.publishGeneration()). Appends do not move published entries, so between drains the
  // scan can resume instead of re-walking the whole backlog — which is what made ingest throughput
  // fall as the pool grew. Correctness never rests on the cursor: `announced` is still the dedup.
  private long cursorGeneration = -1;
  private int cursorIndex;
  // A relaxed mempool withheld relayed txs last round, so they must be re-examined from the start:
  // full validation can turn on without any version bump.
  private boolean cursorUsable;
  // LF-7 (#186): whether this provider has already logged that it is withholding relayed txs from a
  // relaxed mempool (log once per connection, not per RequestTxIds round).
  private boolean warnedWithheld;

  public MempoolTxProvider(Mempool mempool) {
    this(mempool, true, () -> false);
  }

  /**
   * #23: full-validation diffusion gated by a {@link LivenessShedController}-backed {@code
   * shedding} check — while the follow loop is shedding, this provider announces nothing to its
   * peer.
   */
  public MempoolTxProvider(Mempool mempool, BooleanSupplier shedding) {
    this(mempool, true, shedding);
  }

  /** Test/dev-only opt-in for relaxed mempools; production diffusion must use the default. */
  public static MempoolTxProvider unsafeAllowRelaxed(Mempool mempool) {
    return new MempoolTxProvider(mempool, false, () -> false);
  }

  MempoolTxProvider(Mempool mempool, boolean requireFullValidation) {
    this(mempool, requireFullValidation, () -> false);
  }

  MempoolTxProvider(Mempool mempool, boolean requireFullValidation, BooleanSupplier shedding) {
    this.mempool = mempool;
    this.requireFullValidation = requireFullValidation;
    this.shedding = shedding == null ? () -> false : shedding;
  }

  /**
   * A txid by value. {@code byte[]} has identity equality, so the dedup set needs a wrapper; this
   * caches the hash because the same key is probed on every announce round.
   */
  private static final class TxKey {
    private final byte[] id;
    private final int hash;

    TxKey(byte[] id) {
      this.id = id;
      this.hash = Arrays.hashCode(id);
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof TxKey key && Arrays.equals(id, key.id);
    }

    @Override
    public int hashCode() {
      return hash;
    }
  }

  /**
   * I1: record that a peer actually took this transaction's body, so the mempool's shed policy can
   * prefer evicting an already-diffused local transaction over one the network has never seen.
   * Lock-free by contract ({@code Mempool.markDiffused} is a concurrent-set add) — the serve path
   * must never queue on the mempool monitor, which under load is held for seconds by the O(mempool)
   * revalidate.
   */
  @Override
  public void markServed(byte[] txId) {
    mempool.markDiffused(txId);
  }

  /**
   * NET29-1: withdraw an announcement the serve round could not fit in its reply. The id leaves the
   * announced set so a later round re-announces it, and the scan cursor is invalidated (with the
   * fast-path version reset) so that round rescans from the start instead of short-circuiting on a
   * version it had already claimed fully served.
   */
  @Override
  public synchronized void unannounce(byte[] txId) {
    announced.remove(new TxKey(txId));
    cursorUsable = false;
    fullyServedVersion = -1;
  }

  @Override
  public List<Entry> entriesFrom(int fromIndex, int max) {
    // #23 liveness shed: while the follow loop is shedding best-effort load (a self-inflicted
    // consensus stall — tip frozen while the node is busy), announce NOTHING to this peer. The
    // TxSubmission2Client treats an empty result exactly like an empty mempool (it holds the reply
    // open and re-checks), so the pause is protocol-clean and fully reversible: the instant the
    // shed releases, the next round announces the mempool again. The mempool itself is untouched.
    if (shedding.getAsBoolean()) {
      return List.of();
    }
    // LF-7 (#186): once full validation is on, diffuse everything (a snapshot-backed producer).
    // While
    // relaxed, diffuse only local-origin (N2C-submitted) txs; relayed txs stay gated on full
    // validation. unsafeAllowRelaxed (requireFullValidation=false) diffuses everything (tests/dev).
    boolean relaxedLocalOnly = requireFullValidation && !mempool.isFullValidationEnabled();
    // fromIndex (the consumer's positional cursor) is intentionally ignored — see the class doc: we
    // de-duplicate by txid so a drain cannot make us skip a freshly-submitted tx.
    //
    // Piece C (lode/plan/leios-adopt-throughput-under-load.md §"serve N2N TxSubmission2 from the
    // lock-free snapshot"): read the lock-free serveSnapshot() (Mempool's T22 copy-on-write view),
    // NOT the synchronized snapshot() — under a large mempool the adopt-path revalidate holds the
    // mempool monitor for an O(mempool) rescan (RCA §1.1/§1.2), and every serve round used to queue
    // behind it. serveSnapshot() is at most one committed mutation behind snapshot() — the same
    // harmless staleness contract forgeSnapshot() already documents for the block forge.
    // A peer that asked for nothing gets nothing. Answering an ack-only RequestTxIds(req=0) with a
    // txid is the "more txids than requested" violation peers disconnect for.
    if (max <= 0) {
      return List.of();
    }
    // PERF-13: read the snapshot, its version and its indexing generation as ONE published object.
    // Reading them separately let a round land between store()'s version bump and the republish,
    // record the new version against the OLD view, and then short-circuit that peer forever.
    Mempool.Served view = mempool.servedView();
    long version = view.version();
    // PERF-10: nothing has changed since we last told this peer everything we could, so there is
    // provably nothing new. Every INSERT wakes all ~26 peer loops; without this each one rescanned
    // the whole backlog only to discover it had no work.
    if (version == fullyServedVersion) {
      return List.of();
    }
    List<Mempool.Tx> snapshot = view.transactions();
    List<Entry> out = new ArrayList<>();
    boolean cappedOut = false;
    int withheld = 0;
    long generation = view.generation(); // same object as the snapshot — cannot skew
    int index =
        (generation == cursorGeneration && cursorUsable)
            ? Math.min(cursorIndex, snapshot.size())
            : 0;
    for (; index < snapshot.size(); index++) {
      Mempool.Tx tx = snapshot.get(index);
      byte[] txId = tx.transaction().txId();
      // PERF-10: stop at the round's quota. The pre-fix loop kept scanning the whole backlog to
      // finish building the retain set; that set is now built only when it is actually needed
      // (see the prune below), so there is nothing left to walk for.
      if (out.size() >= max) {
        cappedOut = true;
        break;
      }
      TxKey key = new TxKey(txId);
      if (announced.contains(key)) {
        continue;
      }
      // Piece C: the lock-free counterpart of isLocalOrigin(byte[]) — never blocks on the monitor.
      if (relaxedLocalOnly && !mempool.isLocalOriginLockFree(txId)) {
        withheld++; // relayed tx in a relaxed mempool — not safe to re-diffuse
        continue;
      }
      var cbor = tx.standaloneCbor();
      if (cbor.isPresent()) {
        announced.add(key);
        // Advertise byte-exact what cardano-node advertises and what a peer re-derives from the
        // body it decodes: the HardFork GenTx size, i.e. the inner length, the tag-24 wrapper
        // `#6.24(bstr .cbor tx)` (2 + {1|2|3|5} bytes) and the 2-byte era arm (w44, see
        // TxSubmission2.advertisedTxSize). The bare inner length under-counted by 5–9 bytes
        // (#127); the per-era txWireSize alone by 2. A V2 peer tolerates 32, bean's own V1 check
        // accepts both the per-era and this size.
        out.add(new Entry(txId, TxSubmission2.advertisedTxSize(cbor.get().length), cbor.get()));
      }
    }
    // PERF-12: everything below `index` has been considered this round. A capped round stops
    // early and resumes exactly there; a withheld relayed tx invalidates the cursor, because it
    // becomes announceable the moment full validation arrives and that does not bump the version.
    cursorIndex = index;
    cursorGeneration = generation;
    cursorUsable = withheld == 0;
    // DIFF-7 (#PERF-10): bound the dedup set to the live snapshot, so it cannot accumulate one
    // entry per tx EVER announced on a long-lived duplex (tens of MB/day at mainnet rates — a slow
    // OOM on the 256 MB fly tier). A drained tx can never be served again, so it must not linger.
    //
    // PERF-10: this can only be needed once the set has outgrown the snapshot, which happens when
    // a tx DRAINS (~3/min, one per adopted block) — never merely because one was submitted. The
    // pre-fix code rebuilt the whole live set on every round regardless, i.e. ~26 times per
    // submitted tx. The extra pass costs one O(n) walk on the rounds that genuinely follow a
    // drain. A tx that drains and is later RE-ADMITTED (a rare rollback) is announced a second
    // time — harmless, and unchanged from before.
    if (announced.size() > snapshot.size()) {
      Set<TxKey> live = new HashSet<>(Math.max(16, (snapshot.size() * 4) / 3 + 1));
      for (Mempool.Tx tx : snapshot) {
        live.add(new TxKey(tx.transaction().txId()));
      }
      announced.retainAll(live);
    }
    // Only claim the version as fully served when nothing held us back: a capped round still owes
    // this peer the remainder, and a relaxed mempool's withheld txs become announceable the moment
    // full validation arrives, which does not itself bump the version.
    fullyServedVersion = (cappedOut || withheld > 0) ? -1 : version;
    if (TRACE && out.isEmpty() && withheld > 0 && !warnedWithheld) {
      warnedWithheld = true;
      LOG.log(
          System.Logger.Level.WARNING,
          "[mempool-diffuse] withholding "
              + withheld
              + " relayed tx(s): relaxed mempool (no full validation) — only local-origin (N2C) txs"
              + " diffuse; a [txsub] \"mempool empty\" here means \"nothing diffusible\", not"
              + " empty");
    }
    return out;
  }

  /**
   * Visible for testing (DIFF-7): the current size of the announced-txid dedup set. A leak-guard
   * assertion reads this to prove the set stays bounded to the live snapshot rather than growing
   * one entry per tx ever announced.
   */
  int announcedCount() {
    return announced.size();
  }

  @Override
  public long changeVersion() {
    return mempool.changeVersion();
  }

  @Override
  public void awaitChange(long lastSeenVersion, java.time.Duration timeout) {
    mempool.awaitChange(lastSeenVersion, timeout);
  }
}
