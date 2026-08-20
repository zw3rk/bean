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

import com.zw3rk.bean.network.protocols.leios.EbTxSlotObserver;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * In-memory <b>store-and-forward</b> backing for bean as a Leios relay: it holds the EB bodies, EB
 * transaction bodies, and votes the node has acquired (e.g. while following), serves them by {@link
 * DemoPoint} to {@link DemoLeiosFetchServer}, and <b>fans out</b> notifications to each downstream
 * {@link DemoLeiosNotifyServer}. This is the bridge that turns a <em>follower</em> into a
 * <em>relay</em>: follow → store → serve.
 *
 * <p><b>Multi-peer pub/sub.</b> Each downstream peer calls {@link #notificationSource()} to get its
 * own subscription — seeded with a {@code BlockOffer} (and {@code BlockTxsOffer}) for every EB the
 * relay already holds, then fed every new offer/vote as it is stored. A single shared queue would
 * be wrong (peers would <em>split</em> the offers); per-subscriber queues give each peer the full
 * stream. Fetch ({@link #block}/{@link #txs}) is naturally multi-peer-safe (request/response over
 * the shared maps).
 *
 * <p>Transactions are kept in EB-reference order (index-aligned with {@link
 * DemoLeiosFetch.Block#references}), so a {@code TxBitmaps} request selects exactly the right
 * transactions (LSB-first within each chunk — the convention verified against the live relay).
 * Thread-safe: follower threads write while server threads read.
 */
public final class LeiosRelayStore implements DemoLeiosFetchServer.Store {

  private final Map<DemoPoint, DemoLeiosFetch.Block> ebs = new ConcurrentHashMap<>();
  private final Map<DemoPoint, List<byte[]>> ebTxs = new ConcurrentHashMap<>();

  /** EB points in arrival order — seeds a new subscriber with offers for everything held. */
  private final List<DemoPoint> ebOrder = new CopyOnWriteArrayList<>();

  private final java.util.Set<DemoPoint> haveTxs = ConcurrentHashMap.newKeySet();

  /** One queue per connected downstream peer; notifications fan out to all of them. */
  private final List<BlockingQueue<DemoLeiosNotify>> subscribers = new CopyOnWriteArrayList<>();

  /**
   * #193 (RCA #189): invoked with each stored EB's (announce slot, EB hash, tx bodies) so an owner can
   * persist them durably at observe-time — independent of RB-adoption fold timing (the demo EB
   * layer is fetched on a dedicated connection, so an EB can arrive after its RB was already
   * adopted RB-only). Volatile: set once at wiring time, read by follower threads that call {@link
   * #putTxs}. Defaults to the no-op.
   */
  private volatile EbTxSlotObserver ebTxObserver = EbTxSlotObserver.NONE;

  /**
   * Attach the durable EB-tx observer (#193). Called once at wiring time before the follow starts;
   * every subsequent {@link #putTxs} notifies it with the EB's announce slot + its tx bodies.
   */
  public void setEbTxObserver(EbTxSlotObserver observer) {
    this.ebTxObserver = observer == null ? EbTxSlotObserver.NONE : observer;
  }

  /** Store an EB body and offer it to downstream peers. */
  public synchronized void putEb(DemoPoint point, DemoLeiosFetch.Block eb) {
    if (ebs.put(point, eb) == null) {
      ebOrder.add(point);
    }
    broadcast(new DemoLeiosNotify.BlockOffer(point, eb.totalTxBytes()));
  }

  /**
   * Store an EB's transaction bodies in reference order (index 0 = {@code references().get(0)}),
   * and offer them ({@code BlockTxsOffer}) to downstream peers.
   */
  public synchronized void putTxs(DemoPoint point, List<byte[]> txsInReferenceOrder) {
    List<byte[]> copy = new ArrayList<>(txsInReferenceOrder.size());
    for (byte[] t : txsInReferenceOrder) {
      copy.add(t.clone());
    }
    List<byte[]> stored = List.copyOf(copy);
    ebTxs.put(point, stored);
    haveTxs.add(point);
    broadcast(new DemoLeiosNotify.BlockTxsOffer(point));
    // #193: persist this EB's tx bodies durably at observe-time (keyed by the EB's announce slot),
    // so a from-genesis restart's boot re-fold can replay its EB-carried certs — even though the EB
    // arrived on the dedicated fetch connection, decoupled from RB-adoption fold timing.
    ebTxObserver.onEbTxs(point.slot(), point.ebHash(), stored);
  }

  /**
   * Respin vote tap: invoked with every batch of committee votes deposited via {@link #putVotes} —
   * both votes received off the wire (the dedicated EB-layer follow forwards them here) and bean's
   * own cast votes (diffused through this store) — so the producer's per-announcing-RB tally
   * ({@code LeiosProducerService.onDemoVotes}) sees them at their single choke point. Volatile: set
   * once at wiring time, read by follower/forge threads. Defaults to the no-op.
   */
  private volatile java.util.function.Consumer<List<DemoLeiosNotify.Vote>> voteObserver =
      votes -> {};

  /**
   * Attach the respin vote observer. Called once at wiring time before the follow starts; every
   * subsequent {@link #putVotes} batch notifies it. {@code null} restores the no-op.
   */
  public void setVoteObserver(java.util.function.Consumer<List<DemoLeiosNotify.Vote>> observer) {
    this.voteObserver = observer == null ? votes -> {} : observer;
  }

  /**
   * Forward committee votes to all downstream peers (and the local vote observer).
   *
   * <p><b>The broadcast is under the monitor; the observer callback is NOT.</b> The monitor exists
   * to give every subscriber one agreed order of offers and votes, and that is all it is for.
   * Running the observer under it made the store monitor an edge in a lock graph it has no business
   * being in: the live wiring points {@code voteObserver} at {@code
   * LeiosProducerService.onDemoVotes}, which takes the producer's FAIR committee-lifecycle read
   * lock, so a follow thread inside this method held {store monitor} and waited for {lifecycle
   * read} behind a queued committee refresh, while the vote caster held {lifecycle read} and waited
   * for the store monitor. A permanent wedge of the whole vote path, and the reason the producer
   * used to publish its votes after releasing that read lock — which let a vote naming a SUPERSEDED
   * committee seat go out after a refresh.
   *
   * <p>{@code voteObserver} is {@code volatile}, so reading it off the monitor is safe; it is
   * installed once at wiring time, before any follow starts. Two concurrent batches may therefore
   * reach the observer in an order other than the broadcast order — the observer tallies votes
   * against a per-RB context and is order-independent by construction, while the ORDERED fan-out
   * every subscriber depends on is unchanged.
   */
  public void putVotes(List<DemoLeiosNotify.Vote> votes) {
    synchronized (this) {
      broadcast(new DemoLeiosNotify.Votes(votes));
    }
    voteObserver.accept(votes);
  }

  private void broadcast(DemoLeiosNotify notification) {
    for (BlockingQueue<DemoLeiosNotify> q : subscribers) {
      q.add(notification);
    }
  }

  @Override
  public Optional<DemoLeiosFetch.Block> block(DemoPoint point) {
    return Optional.ofNullable(ebs.get(point));
  }

  @Override
  public List<byte[]> txs(DemoPoint point, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
    List<byte[]> all = ebTxs.getOrDefault(point, List.of());
    List<byte[]> out = new ArrayList<>();
    for (int idx : DemoLeiosFetch.selectedIndices(bitmaps)) {
      if (idx >= 0 && idx < all.size()) {
        out.add(all.get(idx));
      }
    }
    return out;
  }

  /**
   * Whether this store already holds the full tx closure for {@code point} — the
   * proactive-closure-pull "skip EBs already complete" gate (WP4).
   */
  public boolean hasTxs(DemoPoint point) {
    return haveTxs.contains(point);
  }

  /**
   * B3.4b (lode/plan/leios-block-adoption-milestone.md): the stored transaction bodies of the EB
   * <b>{@code ebHash} announced at {@code slot}</b>, if held — the source an {@code
   * EbFoldingBlockSink} uses to fold a certified EB's spends into the UTxO at RB adoption. Returns
   * the bodies in EB reference order (all chunks), or empty when that exact EB's closure is not
   * held.
   *
   * <p><b>P1 — the identity is (slot, EB hash), never the slot alone</b> ({@code
   * lode/plan/leios-fork-recovery.md}). Two EBs can share an announce slot (a slot battle, an
   * equivocating announcer, two announcing RBs on competing branches). The previous slot-only
   * lookup returned whichever EB was stored first, so a CertRB could have the <em>wrong</em> EB's
   * transactions validated and folded — divergent state, or a phase-1 false-reject that PARKs a
   * good CertRB (the fork factory of {@code lode/research/leios/eb-park-cascade.md}). {@link
   * DemoPoint} already <em>is</em> the (slot, hash) pair the wire addresses an EB by, so this is an
   * exact map lookup.
   *
   * <p>The closure is additionally checked against the held EB body's <b>ordered references</b>
   * before it is served (count + per-index {@code Blake2b256(body) == reference}); a mismatch is
   * loud and resolves to empty, so the caller takes the WP9 body-only fallback rather than folding
   * a closure that is not the certified EB's. (The fetch path already verifies each body on
   * deposit — {@code LeiosEbFollower.pullClosure} — so this is defence in depth at the fold
   * boundary, and it also covers a closure deposited by any other route.)
   */
  public Optional<List<byte[]>> txsFor(long slot, byte[] ebHash) {
    if (ebHash == null) {
      return Optional.empty();
    }
    DemoPoint point = new DemoPoint(slot, ebHash);
    List<byte[]> txs = ebTxs.get(point);
    if (txs == null || txs.isEmpty()) {
      return Optional.empty();
    }
    DemoLeiosFetch.Block eb = ebs.get(point);
    if (eb != null && !referencesMatch(eb, txs)) {
      System.err.printf(
          "⚠️ LEIOS closure/EB reference mismatch for %s — refusing to serve it for the fold%n",
          point);
      return Optional.empty();
    }
    return Optional.of(txs);
  }

  /** Whether {@code txs} are exactly the EB's ordered references, by hash and position. */
  private static boolean referencesMatch(DemoLeiosFetch.Block eb, List<byte[]> txs) {
    List<DemoLeiosFetch.TxRef> refs = eb.references();
    if (refs.size() != txs.size()) {
      return false;
    }
    for (int i = 0; i < refs.size(); i++) {
      if (!java.util.Arrays.equals(
          com.zw3rk.bean.crypto.Blake2b.hash256(txs.get(i)), refs.get(i).txHash())) {
        return false;
      }
    }
    return true;
  }

  /**
   * Register a new downstream subscriber and return its notification {@link
   * DemoLeiosNotifyServer.Source}. The subscription is <b>seeded</b> with a {@code BlockOffer} (and
   * a {@code BlockTxsOffer} where the txs are held) for every EB the relay already has, so a peer
   * that connects late still learns the full set; thereafter it receives each new offer/vote in
   * order.
   */
  public synchronized DemoLeiosNotifyServer.Source notificationSource() {
    BlockingQueue<DemoLeiosNotify> queue = new LinkedBlockingQueue<>();
    for (DemoPoint p : ebOrder) {
      DemoLeiosFetch.Block eb = ebs.get(p);
      if (eb != null) {
        queue.add(new DemoLeiosNotify.BlockOffer(p, eb.totalTxBytes()));
        if (haveTxs.contains(p)) {
          queue.add(new DemoLeiosNotify.BlockTxsOffer(p));
        }
      }
    }
    subscribers.add(queue);
    return new Subscription(queue);
  }

  /**
   * A downstream peer's notification subscription. {@link DemoLeiosNotifyServer} closes it when the
   * connection ends, so a disconnected peer's queue is dropped from the broadcast set (no leak).
   */
  private final class Subscription implements DemoLeiosNotifyServer.Source, AutoCloseable {
    private final BlockingQueue<DemoLeiosNotify> queue;

    private Subscription(BlockingQueue<DemoLeiosNotify> queue) {
      this.queue = queue;
    }

    @Override
    public DemoLeiosNotify next() throws InterruptedException {
      return queue.take();
    }

    @Override
    public void close() {
      subscribers.remove(queue);
    }
  }

}
