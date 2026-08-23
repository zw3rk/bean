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
import java.util.HexFormat;
import java.util.LinkedHashSet;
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

  private static final HexFormat HEX = HexFormat.of();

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
  // immune to snapshot re-indexing when the mempool drains. Iteration order = announce order.
  private final Set<String> announced = new LinkedHashSet<>();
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
    List<Mempool.Tx> snapshot = mempool.serveSnapshot();
    List<Entry> out = new ArrayList<>();
    // DIFF-7 (#PERF-10): the txids LIVE in this snapshot. We retain `announced` to exactly this set
    // at the end of the round, so the dedup memory stays O(mempool size) instead of accumulating
    // one 64-char String per tx EVER announced on a long-lived duplex (tens of MB/day at mainnet
    // rates — a slow OOM on the 256 MB fly tier). A drained tx drops out of `announced` because it
    // is gone from the snapshot and can never be re-served; the only consequence is that a tx which
    // drains and is later RE-ADMITTED (a rare rollback) is announced a second time — harmless.
    Set<String> live = new LinkedHashSet<>(Math.max(16, snapshot.size() * 2));
    int withheld = 0;
    for (Mempool.Tx tx : snapshot) {
      byte[] txId = tx.transaction().txId();
      String key = HEX.formatHex(txId);
      live.add(key);
      // Keep scanning past `max` (to complete `live` for the retain below), but do no more announce
      // work once this round is full, and never re-announce a txid already sent to this peer.
      if (out.size() >= max || announced.contains(key)) {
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
        // Advertise the size the tx occupies ON THE WIRE, not the bare inner CBOR length: it is
        // served under the tag-24 CBOR-in-CBOR wrapper `#6.24(bstr .cbor tx)` in ReplyTxs, so a
        // peer
        // re-derives the same `txWireSize` (inner length + 2 + {1|2|3|5} wrapper bytes) from the tx
        // it decodes and compares it against this announced size. Announcing `cbor.length` under-
        // counts by 3–7 bytes (#127) — within the peer's 32-byte tolerance, but still wrong.
        out.add(new Entry(txId, TxSubmission2.txWireSize(cbor.get().length), cbor.get()));
      }
    }
    // DIFF-7: drop every announced txid no longer in the live snapshot — this is what bounds the
    // set to the mempool size across a days-long connection (see the `live` comment above).
    announced.retainAll(live);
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
