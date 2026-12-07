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

import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.consensus.leios.EbForge;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TransactionRef;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.PhaseMarks;
import com.zw3rk.bean.node.forge.ForgePhaseTimers;
import com.zw3rk.bean.node.forge.ForgeTxFacts;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The producer-side Endorser-Block forge driver (CIP-0164 §2–3; ADR-0020, T2.1/T2.3). On each forge
 * tick (a slot the node is forging an RB for) it snapshots the mempool transactions, references
 * each as a Leios value, packs the references into an EB under the {@code S_EB-tx} byte budget
 * ({@link EbForge#forge}), and publishes the resulting EB — together with the referenced
 * transactions — into the shared {@link LeiosProducerStore}, which announces it over
 * LeiosBlockNotify and serves its body + txs over LeiosFetch (T2.3 diffusion). An empty mempool
 * yields no EB.
 *
 * <p>The mempool snapshot keeps references index-aligned with the transactions, so the EB's packed
 * prefix ({@link EbForge} preserves mempool order and never reorders) maps directly to the closure
 * the store serves. The transactions diffuse separately from the EB structure (the EB carries only
 * references), exactly as CIP-0164 prescribes.
 *
 * <p><b>A closure entry is the bytes LeiosFetch serves.</b> Below W42 that is the held
 * transaction's standalone CBOR ({@link Mempool.Tx#standaloneCbor()}, the bytes TxSubmission2
 * serves for it). Under W42 it is the block-inclusion splice of those same component bytes ({@link
 * TxEnvelope#blockInclusionOf}), {@code [body, witness_set, auxiliary_data/nil, is_valid]}. The
 * reference is the hash and the length of exactly the served bytes ({@link #closureReference}). The
 * reservation index still excludes by transaction id, so one transaction is packed once. A peer
 * decodes a W42 entry as a {@code block_transaction}, so a bare {@code transaction_body} map is not
 * one.
 *
 * <p><b>Bounded reservation state.</b> The notifier retains at most {@link
 * #MAX_ACTIVE_RESERVATIONS} live announcement reservations so construction is non-destructive but
 * the same transaction is not packed twice. Abort/deadline releases a reservation; certification
 * elsewhere is the only destructive mempool drain.
 */
public final class LeiosProducerNotifier {

  private static final System.Logger LOG = System.getLogger(LeiosProducerNotifier.class.getName());

  private final Mempool mempool;
  private final LeiosProducerStore store;
  private final long maxEbTxBytes;
  private final java.util.concurrent.atomic.AtomicBoolean warnedRelaxedMempool =
      new java.util.concurrent.atomic.AtomicBoolean(false);

  /**
   * The maximum tx references per EB — upstream {@code maxTxsPerEb} (the 500 KB {@code
   * maxMsgLeiosBlockBytesSize} EB-structure ceiling over the minimal 36-byte item; ≈13,888).
   */
  static final int MAX_TXS_PER_EB = LeiosResourceLimits.MAX_TXS_PER_EB;

  /** Bound concurrent, not-yet-expired announcements independently of mempool size. */
  private static final int MAX_ACTIVE_RESERVATIONS = 64;

  /** Conservative fallback for callers that do not provide the live reservation expiry slot. */
  private static final long DEFAULT_RESERVATION_SLOTS = 4_320;

  private record Reservation(Set<Key> txIds, long deadlineSlot, boolean committed) {
    Reservation {
      txIds = Set.copyOf(txIds);
    }

    Reservation commit() {
      return committed ? this : new Reservation(txIds, deadlineSlot, true);
    }
  }

  /**
   * PERF-BYTES-4-1: a binary tx/EB-id key (equality identical to the old hex-{@code String} keys).
   */
  private record Key(byte[] bytes, int hash) {
    static Key of(byte[] id) {
      byte[] copy = id.clone();
      return new Key(copy, Arrays.hashCode(copy));
    }

    /**
     * A lookup-only key over {@code id} without cloning it. For read-only map/set lookups only;
     * paths that retain keys ({@link #reserve}, {@link #commit}) keep using {@link #of}.
     */
    static Key wrap(byte[] id) {
      return new Key(id, Arrays.hashCode(id));
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Key k && Arrays.equals(bytes, k.bytes);
    }

    @Override
    public int hashCode() {
      return hash;
    }
  }

  /**
   * PERF-DS-4-3: the lock-free read view — the tx-id union plus the tightest deadline, so {@link
   * #isTransactionReserved} answers in O(1) when every reservation still covers {@code slot}.
   */
  private record PublishedReservations(
      Set<Key> allTxIds, long minDeadlineSlot, List<Reservation> reservations, Set<Key> ebIds) {}

  /** EB id → bounded reservation; live entries are never evicted to admit newer work. */
  private final LinkedHashMap<Key, Reservation> reservations = new LinkedHashMap<>();

  /** Union of transaction ids held by {@link #reservations}, for O(1) duplicate exclusion. */
  private final Set<Key> reservedTxIds = new HashSet<>();

  /**
   * Immutable, atomically-published reservation view for the forge thread. The synchronized writer
   * owns {@link #reservations}; readers traverse this bounded copy without taking its monitor.
   */
  private volatile PublishedReservations publishedReservations =
      new PublishedReservations(Set.of(), Long.MAX_VALUE, List.of(), Set.of());

  public LeiosProducerNotifier(Mempool mempool, LeiosProducerStore store, long maxEbTxBytes) {
    if (maxEbTxBytes < 0) {
      throw new IllegalArgumentException("maxEbTxBytes must be non-negative: " + maxEbTxBytes);
    }
    this.mempool = mempool;
    this.store = store;
    this.maxEbTxBytes = maxEbTxBytes;
  }

  /**
   * Forge and publish the EB for the RB being forged at {@code slot}. Returns the forged EB, or
   * empty when the mempool holds no forgeable transactions (no EB is announced in that case).
   *
   * @param slot the slot of the RB announcing this EB (rides the announcement)
   */
  public Optional<EndorserBlock> onForgeTick(long slot) {
    // Snapshot once so references and transactions stay index-aligned (the mempool is concurrent).
    return forgeFrom(slot, mempool.snapshot());
  }

  /**
   * Forge and publish the EB for the RB being forged at {@code slot}, from the given
   * <b>candidate</b> txs — on the respin packing rule the candidates are the mempool OVERFLOW the
   * RB-body packing left behind (disjoint from the body txs, same snapshot, mempool order;
   * NodeKernel.hs:885-931). No candidates ⇒ no EB ⇒ no announcement. Caps the EB at {@link
   * #MAX_TXS_PER_EB} references (the 500 KB EB-structure ceiling) on top of the byte budget.
   */
  public synchronized Optional<EndorserBlock> forgeFrom(long slot, List<Mempool.Tx> candidates) {
    long deadline =
        slot > Long.MAX_VALUE - DEFAULT_RESERVATION_SLOTS
            ? Long.MAX_VALUE
            : slot + DEFAULT_RESERVATION_SLOTS;
    return forgeFrom(slot, candidates, deadline);
  }

  /**
   * Reserve and publish an EB without removing any transaction from the mempool. A later
   * announcing-RB append calls {@link #commit}; a failed append calls {@link #abort}; and an
   * un-certified committed announcement releases automatically after {@code deadlineSlot} (the
   * reservation expiry slot, {@code LeiosParams.reservationExpirySlot}).
   */
  public synchronized Optional<EndorserBlock> forgeFrom(
      long slot, List<Mempool.Tx> candidates, long deadlineSlot) {
    return forgeFrom(slot, candidates, deadlineSlot, maxEbTxBytes);
  }

  /**
   * As {@link #forgeFrom(long, List, long)} under an explicit S_EB-tx budget — L-GOVPARAM: the
   * producer passes the {@code maxEndorserBlockTxsSize} in force in {@code slot}'s epoch, which an
   * enacted parameter change can move away from the boot value this notifier was built with.
   */
  public synchronized Optional<EndorserBlock> forgeFrom(
      long slot, List<Mempool.Tx> candidates, long deadlineSlot, long maxEbTxBytes) {
    return forgeFrom(slot, candidates, deadlineSlot, maxEbTxBytes, WireGeneration.W36, 0L);
  }

  /**
   * As {@link #forgeFrom(long, List, long, long)} under the Leios wire generation {@code wire}:
   * under {@link WireGeneration#W41} the EB's reference list also stays within the reference
   * capacity of {@code maxReferencesBytes}, the {@code maxEndorserBlockReferencesSize} in force in
   * {@code slot}'s epoch ({@link EbForge#forge(WireGeneration, List, long, long, boolean)}). Under
   * {@link WireGeneration#W36} {@code maxReferencesBytes} is not read.
   */
  public synchronized Optional<EndorserBlock> forgeFrom(
      long slot,
      List<Mempool.Tx> candidates,
      long deadlineSlot,
      long maxEbTxBytes,
      WireGeneration wire,
      long maxReferencesBytes) {
    return forgeFrom(
        slot,
        candidates,
        deadlineSlot,
        maxEbTxBytes,
        wire,
        maxReferencesBytes,
        Long.MAX_VALUE,
        Long.MAX_VALUE);
  }

  /**
   * LEI30-1: as above under the {@code maxEndorserBlockExecutionUnits} budgets (update key 47) in
   * force in {@code slot}'s epoch: a candidate whose inclusion would push the cumulative EB
   * execution units past {@code maxEbExUnitsMem} or {@code maxEbExUnitsSteps} is skipped, and
   * smaller subsequent candidates are still considered (matching {@code BlockPacker}). {@link
   * Long#MAX_VALUE} is no budget — the overloads above delegate with it so their behaviour is
   * unchanged.
   */
  public synchronized Optional<EndorserBlock> forgeFrom(
      long slot,
      List<Mempool.Tx> candidates,
      long deadlineSlot,
      long maxEbTxBytes,
      WireGeneration wire,
      long maxReferencesBytes,
      long maxEbExUnitsMem,
      long maxEbExUnitsSteps) {
    Optional<UnpublishedEb> forged =
        forgeUnpublished(
            slot,
            candidates,
            deadlineSlot,
            maxEbTxBytes,
            wire,
            maxReferencesBytes,
            maxEbExUnitsMem,
            maxEbExUnitsSteps);
    if (forged.isEmpty()) {
      return Optional.empty();
    }
    try {
      publish(slot, forged.get());
    } catch (RuntimeException | Error failedPublish) {
      release(Key.of(forged.get().eb().id()));
      throw failedPublish;
    }
    return Optional.of(forged.get().eb());
  }

  /** An EB that is built and whose transactions are reserved, but not yet published anywhere. */
  public record UnpublishedEb(EndorserBlock eb, List<byte[]> closure) {}

  /** Publish an EB from {@link #forgeUnpublished} into the producer store (offers it to peers). */
  public void publish(long slot, UnpublishedEb unpublished) {
    requireLiveReservation(unpublished);
    store.publishEb(slot, unpublished.eb(), unpublished.closure());
  }

  /**
   * AD48: an announce-to-append stall past the reservation TTL lets {@link #releaseExpired} free
   * the EB's txs, and a concurrent forge may re-pack them into a second EB. Publishing the first
   * EB then would announce two EBs over the same txs, so a released reservation refuses.
   */
  private void requireLiveReservation(UnpublishedEb unpublished) {
    // Lock-free (the published view): publish must not queue on the notifier monitor, which the
    // phase timers attribute to commit. The check-then-publish window left is microseconds.
    if (!publishedReservations.ebIds().contains(Key.of(unpublished.eb().id()))) {
      throw new IllegalStateException(
          "EB reservation expired or released before publish; refusing to publish");
    }
  }

  /** As {@link #publish}, reporting the store's sub-steps to the default-off phase timers. */
  public void publish(long slot, UnpublishedEb unpublished, PhaseMarks marks) {
    requireLiveReservation(unpublished);
    store.publishEb(slot, unpublished.eb(), unpublished.closure(), marks);
  }

  /**
   * Default-off diagnostic: the label and thread of the long synchronized section that currently
   * holds this notifier's monitor, or {@code null}. Only set while the phase timers are enabled; a
   * waiter samples it BEFORE blocking (a synchronized entry cannot read it while blocked), so it
   * names the holder at the moment the wait began.
   */
  public String currentHolder() {
    return holder;
  }

  private volatile String holder;

  /** Label the section about to run under the monitor; returns whether a label was set. */
  private boolean enterHolder(String label) {
    if (!ForgePhaseTimers.enabled()) {
      return false;
    }
    holder = label + "@" + Thread.currentThread().getName();
    return true;
  }

  /**
   * As the publishing overload, but only builds the EB and takes the reservation: nothing is
   * published to the store, so an {@link #abort} leaves no EB or offer behind. The caller {@link
   * #publish}es it once the announcing RB has appended.
   */
  public synchronized Optional<UnpublishedEb> forgeUnpublished(
      long slot,
      List<Mempool.Tx> candidates,
      long deadlineSlot,
      long maxEbTxBytes,
      WireGeneration wire,
      long maxReferencesBytes,
      long maxEbExUnitsMem,
      long maxEbExUnitsSteps) {
    final boolean labelled = enterHolder("forgeUnpublished");
    try {
      return forgeUnpublishedLocked(
          slot,
          candidates,
          deadlineSlot,
          maxEbTxBytes,
          wire,
          maxReferencesBytes,
          maxEbExUnitsMem,
          maxEbExUnitsSteps);
    } finally {
      if (labelled) {
        holder = null;
      }
    }
  }

  private Optional<UnpublishedEb> forgeUnpublishedLocked(
      long slot,
      List<Mempool.Tx> candidates,
      long deadlineSlot,
      long maxEbTxBytes,
      WireGeneration wire,
      long maxReferencesBytes,
      long maxEbExUnitsMem,
      long maxEbExUnitsSteps) {
    // Default-off phase timers: the time since the caller's last mark is the monitor wait.
    final ForgePhaseTimers.Phases ph = ForgePhaseTimers.current();
    ph.mark("lockWait");
    if (!mempool.isFullValidationEnabled()) {
      if (warnedRelaxedMempool.compareAndSet(false, true)) {
        LOG.log(
            System.Logger.Level.WARNING,
            "🌿 WARNING: Leios EB producer is ignoring a relaxed mempool; EB bodies remain empty"
                + " until live UTxO + pparams validation is armed");
      }
      return Optional.empty();
    }
    releaseExpired(slot);
    ph.mark("releaseExpired");
    Optional<Selected> selected =
        select(
            candidates,
            maxEbTxBytes,
            wire,
            maxReferencesBytes,
            maxEbExUnitsMem,
            maxEbExUnitsSteps,
            reservedTxIds::contains,
            ph);
    if (selected.isEmpty()) {
      return Optional.empty();
    }
    Selected s = selected.get();
    boolean reserved = reserve(s.ebId(), s.packedIds(), deadlineSlot);
    ph.mark("ebReserve");
    if (!reserved) {
      return Optional.empty(); // keep every older live reservation authoritative at the bound
    }
    noteProtocolTrim(slot, s, maxEbTxBytes, maxReferencesBytes);
    return Optional.of(new UnpublishedEb(s.eb(), s.closure()));
  }

  /**
   * The pure result of EB selection: the EB, its packed closure and the ids it would reserve, and
   * what {@link EbForge#forge} was offered ({@code offeredTxs} references of {@code offeredBytes}
   * served bytes), so a protocol-cap trim of the offer is visible.
   */
  private record Selected(
      EndorserBlock eb,
      List<byte[]> closure,
      Set<Key> packedIds,
      Key ebId,
      int offeredTxs,
      long offeredBytes) {}

  private static final java.util.concurrent.atomic.AtomicLong TRIMMED_EBS =
      new java.util.concurrent.atomic.AtomicLong();
  private static final java.util.concurrent.atomic.AtomicLong TRIMMED_TXS =
      new java.util.concurrent.atomic.AtomicLong();
  private static final java.util.concurrent.atomic.AtomicLong TRIMMED_BYTES =
      new java.util.concurrent.atomic.AtomicLong();
  private static final java.util.concurrent.atomic.AtomicBoolean TRIM_METRICS =
      new java.util.concurrent.atomic.AtomicBoolean();

  /** EBs whose offered references {@link EbForge#forge} cut at a protocol cap (since boot). */
  public static long protocolTrimmedEbs() {
    return TRIMMED_EBS.get();
  }

  /** Transactions those cuts left out of their EBs (since boot). */
  public static long protocolTrimmedTxs() {
    return TRIMMED_TXS.get();
  }

  /**
   * Count and log a reserved EB that {@link EbForge#forge} packed short of what it was offered: a
   * protocol cap (sizeEbTx, the references capacity, the per-EB tx ceiling) cut the offer, which
   * the EB caps upstream of the notifier did not foresee. Silent before; now one line per EB,
   * written off the reservation path.
   */
  private static void noteProtocolTrim(
      long slot, Selected s, long maxEbTxBytes, long maxReferencesBytes) {
    int packed = s.eb().referenceCount();
    if (packed >= s.offeredTxs()) {
      return;
    }
    long packedBytes = s.eb().totalTxBytes();
    TRIMMED_EBS.incrementAndGet();
    TRIMMED_TXS.addAndGet(s.offeredTxs() - packed);
    TRIMMED_BYTES.addAndGet(Math.max(0L, s.offeredBytes() - packedBytes));
    if (TRIM_METRICS.compareAndSet(false, true)) {
      com.zw3rk.bean.node.perf.MetricsSections.shared()
          .register(
              "forge-eb-protocol-trim",
              () ->
                  "# HELP bean_forge_eb_protocol_trimmed_total EBs the forge cut at a protocol"
                      + " cap\n# TYPE bean_forge_eb_protocol_trimmed_total counter\n"
                      + "bean_forge_eb_protocol_trimmed_total "
                      + TRIMMED_EBS.get()
                      + "\n# HELP bean_forge_eb_protocol_trimmed_txs_total Offered txs the forge"
                      + " cut at a protocol cap\n"
                      + "# TYPE bean_forge_eb_protocol_trimmed_txs_total counter\n"
                      + "bean_forge_eb_protocol_trimmed_txs_total "
                      + TRIMMED_TXS.get()
                      + "\n# HELP bean_forge_eb_protocol_trimmed_bytes_total Offered served bytes"
                      + " the forge cut at a protocol cap\n"
                      + "# TYPE bean_forge_eb_protocol_trimmed_bytes_total counter\n"
                      + "bean_forge_eb_protocol_trimmed_bytes_total "
                      + TRIMMED_BYTES.get()
                      + "\n");
    }
    // Called under this monitor on the reservation path: only the counters are bumped here; the
    // line is built from captured values and written off-thread by the forge telemetry drain.
    final int offered = s.offeredTxs();
    final long offeredBytes = s.offeredBytes();
    ForgePhaseTimers.asyncSink()
        .submit(
            () ->
                LOG.log(
                    System.Logger.Level.INFO,
                    String.format(
                        "✂️  eb-protocol-trim: slot=%d offered=%d/%dB packed=%d/%dB"
                            + " maxEbTxBytes=%d maxReferencesBytes=%d",
                        slot,
                        offered,
                        offeredBytes,
                        packed,
                        packedBytes,
                        maxEbTxBytes,
                        maxReferencesBytes)));
  }

  /**
   * Everything {@link #forgeUnpublished} computes before it takes the reservation: filter the
   * candidates against {@code reserved}, apply the execution-unit budget, build the closure and
   * references, forge the EB. Pure apart from reading {@code reserved}, so the slot-time path and
   * {@link #prepareUnreserved} share one implementation and cannot drift apart byte-wise.
   */
  private Optional<Selected> select(
      List<Mempool.Tx> candidates,
      long maxEbTxBytes,
      WireGeneration wire,
      long maxReferencesBytes,
      long maxEbExUnitsMem,
      long maxEbExUnitsSteps,
      java.util.function.Predicate<Key> reserved,
      ForgePhaseTimers.Phases ph) {
    // LEI30-1: the cumulative execution-unit budgets in force (Long.MAX_VALUE = ungoverned: the
    // check below is then bypassed entirely, so the MAX_VALUE-delegating overloads pack exactly as
    // before).
    boolean boundExUnits = maxEbExUnitsMem != Long.MAX_VALUE || maxEbExUnitsSteps != Long.MAX_VALUE;
    long usedMem = 0;
    long usedSteps = 0;
    // LEI44-1: ids of overflow candidates skipped above (reserved, unreadable, or over budget).
    // A later candidate spending, referencing, or collateral-consuming a skipped candidate's
    // output could never validate without its parent, so it is skipped too — cascading down the
    // overflow list — instead of being packed into an EB whose closure cannot resolve it.
    Set<Key> skippedTxIds = new HashSet<>();
    List<Mempool.Tx> snapshot = new ArrayList<>(Math.min(candidates.size(), MAX_TXS_PER_EB));
    for (Mempool.Tx tx : candidates) {
      Key id = Key.of(tx.transaction().txId());
      if (reserved.test(id) || dependsOnSkipped(tx, skippedTxIds)) {
        skippedTxIds.add(id);
        continue;
      }
      if (boundExUnits) {
        long[] units = exUnitsOf(tx);
        if (units == null) {
          // A held body the projection cannot read carries unbudgetable execution units: skip it
          // rather than pack past the governed budget (BlockPacker drops it the same way).
          skippedTxIds.add(id);
          continue;
        }
        long nextMem = saturatingAdd(usedMem, units[0]);
        long nextSteps = saturatingAdd(usedSteps, units[1]);
        // Unsigned: units are 64-bit words, so a huge declared total is past every governed
        // budget rather than a small wrapped one.
        if (Long.compareUnsigned(nextMem, maxEbExUnitsMem) > 0
            || Long.compareUnsigned(nextSteps, maxEbExUnitsSteps) > 0) {
          // over budget: skip, and keep considering smaller subsequent candidates
          skippedTxIds.add(id);
          continue;
        }
        usedMem = nextMem;
        usedSteps = nextSteps;
      }
      snapshot.add(tx);
      if (snapshot.size() == MAX_TXS_PER_EB) {
        break;
      }
    }
    ph.mark("ebLoop"); // reservation contains + dependsOnSkipped + exUnits, all candidates
    List<EndorserBlock.TxRef> refs = new ArrayList<>(snapshot.size());
    List<byte[]> closure = new ArrayList<>(snapshot.size());
    List<Key> ids = new ArrayList<>(snapshot.size()); // aligned with closure, for reservation
    final boolean txFacts = ForgeTxFacts.enabled();
    for (Mempool.Tx tx : snapshot) {
      if (txFacts) {
        // Plan item 1: the served bytes and their reference, computed once per (transaction,
        // wire generation). A validation-only tx (no standalone) yields no entry and is skipped.
        ClosureEntry entry = closureEntryOf(tx, wire);
        ph.mark("ebClosure");
        if (entry == null) {
          continue;
        }
        refs.add(entry.reference());
        closure.add(entry.served().clone()); // each EB gets its own array, as it always did
        ids.add(Key.of(tx.transaction().txId()));
        ph.mark("ebRefHash");
        continue;
      }
      // null for validation-only txs — skipped (not forgeable)
      byte[] standalone = tx.standaloneCbor().orElse(null);
      ph.mark("ebStandalone");
      if (standalone == null) {
        continue;
      }
      byte[] served = closureBytes(standalone, wire);
      ph.mark("ebClosure");
      refs.add(closureReference(served));
      closure.add(served);
      ids.add(Key.of(tx.transaction().txId()));
      ph.mark("ebRefHash");
    }
    if (refs.isEmpty()) {
      return Optional.empty(); // empty mempool ⇒ no EB this slot
    }

    EbForge.ForgeResult result =
        EbForge.forge(wire, refs, maxEbTxBytes, maxReferencesBytes, /* certifiesPrevious */ false);
    ph.mark("ebForge");
    EndorserBlock eb = result.eb();
    if (eb.referenceCount() == 0) {
      return Optional.empty(); // every candidate exceeded the budget
    }
    // EbForge packs a prefix in mempool order, so the first referenceCount() closure entries are
    // the packed ones, index-aligned with eb.references().
    Set<Key> packedIds = Set.copyOf(ids.subList(0, eb.referenceCount()));
    Key ebId = Key.of(eb.id());
    ph.mark("ebCopyId");
    long offeredBytes = 0;
    for (EndorserBlock.TxRef r : refs) {
      offeredBytes += r.txSize();
    }
    return Optional.of(
        new Selected(
            eb,
            List.copyOf(closure.subList(0, eb.referenceCount())),
            packedIds,
            ebId,
            refs.size(),
            offeredBytes));
  }

  /**
   * An EB selected and built against a reservation view, with nothing reserved (item 2 of the forge
   * precompute plan). It records every input the selection read, so {@link #reservePrepared} can
   * prove at the slot that a fresh {@link #forgeUnpublished} would select the identical EB.
   */
  public static final class PreparedCore {
    private final Selected selected;
    private final long slot;
    private final long deadlineSlot;
    private final long maxEbTxBytes;
    private final WireGeneration wire;
    private final long maxReferencesBytes;
    private final long maxEbExUnitsMem;
    private final long maxEbExUnitsSteps;

    /** Union of the tx ids reserved by every reservation live at {@code slot} when prepared. */
    private final Set<Key> reservedUnion;

    private PreparedCore(
        Selected selected,
        long slot,
        long deadlineSlot,
        long maxEbTxBytes,
        WireGeneration wire,
        long maxReferencesBytes,
        long maxEbExUnitsMem,
        long maxEbExUnitsSteps,
        Set<Key> reservedUnion) {
      this.selected = selected;
      this.slot = slot;
      this.deadlineSlot = deadlineSlot;
      this.maxEbTxBytes = maxEbTxBytes;
      this.wire = wire;
      this.maxReferencesBytes = maxReferencesBytes;
      this.maxEbExUnitsMem = maxEbExUnitsMem;
      this.maxEbExUnitsSteps = maxEbExUnitsSteps;
      this.reservedUnion = reservedUnion;
    }

    public EndorserBlock eb() {
      return selected.eb();
    }
  }

  /**
   * Build the EB for {@code slot} without reserving anything: the pure half of {@link
   * #forgeUnpublished}, run ahead of the slot. Takes no lock: it reads the immutable published
   * reservation view, treating a reservation whose deadline has passed at {@code slot} as released
   * (which is what {@link #releaseExpired} will do at the slot). Empty when {@link
   * #forgeUnpublished} would be empty under that view.
   */
  public Optional<PreparedCore> prepareUnreserved(
      long slot,
      List<Mempool.Tx> candidates,
      long deadlineSlot,
      long maxEbTxBytes,
      WireGeneration wire,
      long maxReferencesBytes,
      long maxEbExUnitsMem,
      long maxEbExUnitsSteps) {
    if (!mempool.isFullValidationEnabled()) {
      return Optional.empty();
    }
    Set<Key> union = liveUnion(publishedReservations, slot);
    Optional<Selected> selected =
        select(
            candidates,
            maxEbTxBytes,
            wire,
            maxReferencesBytes,
            maxEbExUnitsMem,
            maxEbExUnitsSteps,
            union::contains,
            ForgePhaseTimers.NOOP);
    return selected.map(
        s ->
            new PreparedCore(
                s,
                slot,
                deadlineSlot,
                maxEbTxBytes,
                wire,
                maxReferencesBytes,
                maxEbExUnitsMem,
                maxEbExUnitsSteps,
                union));
  }

  /** Tx ids of the reservations still live at {@code slot}; the view's own union when all are. */
  private static Set<Key> liveUnion(PublishedReservations view, long slot) {
    if (slot <= view.minDeadlineSlot()) {
      return view.allTxIds();
    }
    Set<Key> live = new HashSet<>();
    for (Reservation r : view.reservations()) {
      if (r.deadlineSlot() >= slot) {
        live.addAll(r.txIds());
      }
    }
    return Set.copyOf(live);
  }

  /** The outcome of {@link #reservePrepared}: the reserved EB, or the reason it was refused. */
  public record Reserved(Optional<UnpublishedEb> eb, String missReason) {}

  /**
   * Slot-time half: atomically (under this monitor) reserve exactly {@code prepared}, or refuse.
   * Reads only the parameters, the armed flag and the reservation state (ids and deadlines): no
   * mempool re-walk, no UTxO lookup, no packer. The EB is reserved iff a fresh {@link
   * #forgeUnpublished} with the same arguments would select the identical EB, which holds when the
   * parameters match and the set of reserved tx ids live at {@code slot} equals the one the
   * preparation read (the selection is a function of the candidates, the parameters and that set;
   * the candidate list is the caller's contract, checked there by identity). On any refusal nothing
   * is reserved and the caller builds fresh.
   *
   * <p>The plan's slot-time re-checks that every selected tx is still held and that the RB and EB
   * selections are disjoint are not repeated here. They are carried by the caller's identity check
   * of the candidate list plus the body pre-build key checked at take: the prepared EB is correct
   * only for the overflow list the body hit produced, and the wiring guarantees that by identity.
   */
  public synchronized Reserved reservePrepared(
      long slot,
      PreparedCore prepared,
      long deadlineSlot,
      long maxEbTxBytes,
      WireGeneration wire,
      long maxReferencesBytes,
      long maxEbExUnitsMem,
      long maxEbExUnitsSteps) {
    final ForgePhaseTimers.Phases ph = ForgePhaseTimers.current();
    ph.mark("lockWait");
    if (!mempool.isFullValidationEnabled()) {
      return new Reserved(Optional.empty(), "relaxed");
    }
    if (slot != prepared.slot) {
      return new Reserved(Optional.empty(), "slot");
    }
    if (deadlineSlot != prepared.deadlineSlot
        || maxEbTxBytes != prepared.maxEbTxBytes
        || wire != prepared.wire
        || maxReferencesBytes != prepared.maxReferencesBytes
        || maxEbExUnitsMem != prepared.maxEbExUnitsMem
        || maxEbExUnitsSteps != prepared.maxEbExUnitsSteps) {
      return new Reserved(Optional.empty(), "limits");
    }
    releaseExpired(slot);
    ph.mark("releaseExpired");
    Set<Key> now = publishedReservations.allTxIds();
    if (now != prepared.reservedUnion && !now.equals(prepared.reservedUnion)) {
      return new Reserved(Optional.empty(), "reservations");
    }
    Selected s = prepared.selected;
    if (!reserve(s.ebId(), s.packedIds(), deadlineSlot)) {
      return new Reserved(Optional.empty(), "capacity");
    }
    noteProtocolTrim(slot, s, maxEbTxBytes, maxReferencesBytes);
    ph.mark("ebReserve");
    return new Reserved(Optional.of(new UnpublishedEb(s.eb(), s.closure())), null);
  }

  /**
   * LEI30-1: the execution units {@code tx} would add to an EB — its redeemers' plus every
   * sub-transaction's (W42 {@code getTotalExUnits}), or {@code null} when the held body cannot be
   * read. Units are 64-bit unsigned words summed with {@link #saturatingAdd}, so an overflowing
   * total saturates past every governed budget instead of wrapping small.
   */
  private static long[] exUnitsOf(Mempool.Tx tx) {
    long mem = 0;
    long steps = 0;
    WitnessSet witnessSet = tx.witnessSet();
    if (witnessSet != null) {
      for (WitnessSet.Redeemer redeemer : witnessSet.redeemers()) {
        mem = saturatingAdd(mem, redeemer.exUnitsMem());
        steps = saturatingAdd(steps, redeemer.exUnitsSteps());
      }
    }
    List<WitnessSet.Redeemer> subs;
    try {
      subs = TxLevelProjection.active().subTransactionRedeemers(tx.rawBody());
    } catch (RuntimeException unreadable) {
      return null;
    }
    if (subs != null) {
      for (WitnessSet.Redeemer redeemer : subs) {
        mem = saturatingAdd(mem, redeemer.exUnitsMem());
        steps = saturatingAdd(steps, redeemer.exUnitsSteps());
      }
    }
    return new long[] {mem, steps};
  }

  /**
   * Whether {@code tx} spends, reads, or collateral-consumes an output of a transaction already
   * recorded in {@code skippedTxIds}. Inputs name the spent output's creating transaction by id, so
   * a match means the parent is absent from this EB and the child could never resolve.
   */
  private static boolean dependsOnSkipped(Mempool.Tx tx, Set<Key> skippedTxIds) {
    if (skippedTxIds.isEmpty()) {
      return false;
    }
    for (Transaction.Input in : tx.transaction().inputs()) {
      if (skippedTxIds.contains(Key.wrap(in.txId()))) {
        return true;
      }
    }
    for (Transaction.Input in : tx.transaction().referenceInputs()) {
      if (skippedTxIds.contains(Key.wrap(in.txId()))) {
        return true;
      }
    }
    Transaction.Collateral collateral = tx.transaction().collateral();
    if (collateral != null) {
      for (Transaction.Input in : collateral.inputs()) {
        if (skippedTxIds.contains(Key.wrap(in.txId()))) {
          return true;
        }
      }
    }
    return false;
  }

  /** Unsigned saturating addition over 64-bit words: a sum past {@code 2^64 - 1} stays there. */
  private static long saturatingAdd(long a, long b) {
    long sum = a + b;
    return Long.compareUnsigned(sum, a) < 0 ? -1L : sum;
  }

  /**
   * Mark an appended announcing RB's reservation committed; it remains until
   * certification/deadline.
   */
  public synchronized void commit(byte[] ebId) {
    // Default-off phase timers: the time since the caller's last mark is the monitor wait.
    final ForgePhaseTimers.Phases ph = ForgePhaseTimers.current();
    ph.mark("notifierWait");
    final boolean labelled = enterHolder("commit");
    try {
      Key key = Key.of(ebId);
      Reservation reservation = reservations.get(key);
      if (reservation != null) {
        reservations.put(key, reservation.commit());
        publishReservations();
      }
      ph.mark("notifierCommit");
    } finally {
      if (labelled) {
        holder = null;
      }
    }
  }

  /**
   * Release a pre-append reservation after body/signing/append failure. The txs never left mempool.
   */
  public synchronized void abort(byte[] ebId) {
    final boolean labelled = enterHolder("abort");
    try {
      release(Key.wrap(ebId));
    } finally {
      if (labelled) {
        holder = null;
      }
    }
  }

  /**
   * Release every reservation whose expiry slot ({@code LeiosParams.reservationExpirySlot}) has
   * passed. The expiry is a local TTL, not a protocol certificate deadline.
   */
  public synchronized void releaseExpired(long nowSlot) {
    // Re-entered from forgeUnpublished under the same monitor: restore the outer label after.
    final String outer = holder;
    final boolean labelled = enterHolder("releaseExpired");
    try {
      List<Key> expired = new ArrayList<>();
      for (Map.Entry<Key, Reservation> entry : reservations.entrySet()) {
        if (entry.getValue().deadlineSlot() < nowSlot) {
          expired.add(entry.getKey());
        }
      }
      expired.forEach(this::release);
    } finally {
      if (labelled) {
        holder = outer;
      }
    }
  }

  /** Whether {@code ebId} holds a committed (RB appended) reservation; for tests and diagnostics. */
  synchronized boolean isCommitted(byte[] ebId) {
    Reservation reservation = reservations.get(Key.of(ebId));
    return reservation != null && reservation.committed();
  }

  synchronized int reservationCount() {
    return reservations.size();
  }

  synchronized int reservedTransactionCount() {
    return reservedTxIds.size();
  }

  /**
   * An opaque token that changes identity whenever the published reservation view changes. A
   * pre-built forge body keys on it, so a reservation made after the pre-build forces a fresh pack.
   */
  public Object reservationViewToken() {
    return publishedReservations;
  }

  /**
   * Whether {@code txId} is held by a reservation whose deadline includes {@code slot}. This is a
   * lock-free read for the production forge supplier (T22); expiry is judged directly from the
   * requested slot, so an all-reserved mempool becomes eligible even before synchronized cleanup.
   */
  public boolean isTransactionReserved(byte[] txId, long slot) {
    // PERF-DS-4-3: O(1) when every live reservation still covers slot — the union plus the
    // tightest deadline decide it; past the tightest deadline fall back to the per-reservation
    // scan for the exact answer.
    PublishedReservations pub = publishedReservations;
    Key id = Key.wrap(txId);
    if (slot <= pub.minDeadlineSlot()) {
      return pub.allTxIds().contains(id);
    }
    for (Reservation reservation : pub.reservations()) {
      if (reservation.deadlineSlot() >= slot && reservation.txIds().contains(id)) {
        return true;
      }
    }
    return false;
  }

  private boolean reserve(Key ebId, Set<Key> ids, long deadlineSlot) {
    if (reservations.containsKey(ebId) || reservations.size() >= MAX_ACTIVE_RESERVATIONS) {
      return false;
    }
    reservations.put(ebId, new Reservation(ids, deadlineSlot, false));
    reservedTxIds.addAll(ids);
    publishReservations();
    return true;
  }

  private void release(Key ebId) {
    Reservation removed = reservations.remove(ebId);
    if (removed == null) {
      return;
    }
    // A transaction can belong to only one live reservation because forgeFrom excludes the union.
    reservedTxIds.removeAll(removed.txIds());
    publishReservations();
  }

  /** Publish one immutable reservation generation while holding this notifier's monitor. */
  private void publishReservations() {
    Set<Key> all = new HashSet<>();
    long min = Long.MAX_VALUE;
    List<Reservation> snap = new ArrayList<>(reservations.size());
    for (Reservation reservation : reservations.values()) {
      snap.add(reservation);
      all.addAll(reservation.txIds());
      if (reservation.deadlineSlot() < min) {
        min = reservation.deadlineSlot();
      }
    }
    publishedReservations =
        new PublishedReservations(
            Set.copyOf(all), min, List.copyOf(snap), Set.copyOf(reservations.keySet()));
  }

  /** The bytes an EB serves for one transaction under one wire generation, and their reference. */
  private record ClosureEntry(byte[] served, EndorserBlock.TxRef reference) {}

  /**
   * The closure entry of {@code tx} under {@code wire}, from the transaction's forge facts when one
   * was computed for this wire generation, else computed now and recorded. Null for a
   * validation-only transaction. The fact belongs to the exact {@code Tx} value, hence to its
   * standalone bytes; the wire generation is the only other input of {@link #closureBytes}, and W42
   * changes the representation, so it keys the entry. Nothing is recorded when the envelope is
   * malformed (the exception propagates, as without the cache).
   */
  private static ClosureEntry closureEntryOf(Mempool.Tx tx, WireGeneration wire) {
    ClosureEntry known = (ClosureEntry) tx.forgeFacts().closureEntry(wire);
    if (known != null) {
      return known;
    }
    byte[] standalone = tx.standaloneCbor().orElse(null);
    if (standalone == null) {
      return null;
    }
    byte[] served = closureBytes(standalone, wire);
    ClosureEntry entry = new ClosureEntry(served, closureReference(served));
    tx.forgeFacts().rememberClosureEntry(wire, entry);
    return entry;
  }

  /**
   * The bytes an EB closure entry serves. Under W42 they are the block-inclusion splice of the
   * mempool envelope's original components. Below W42 they are the envelope itself, so a W36 or W41
   * reference hash does not move. A malformed envelope throws here, before the EB is published.
   */
  static byte[] closureBytes(byte[] standaloneTx, WireGeneration wire) {
    if (wire.atLeast(WireGeneration.W42)) {
      return TxEnvelope.blockInclusionOf(standaloneTx);
    }
    return standaloneTx;
  }

  /**
   * The reference an EB carries for one closure entry: the Blake2b-256 hash and the length of
   * <b>the bytes LeiosFetch serves for it</b> — the standalone transaction, never its body alone.
   *
   * <p>This is the upstream forge rule (ouroboros-consensus {@code 7db3f7c0}, {@code
   * LeiosDemoTypes.hs:1011-1038} {@code forgeLeiosEb}: {@code bytes = serialize' tx}, referenced as
   * {@code (hash bytes, length bytes)} and served as the closure entry; {@code hashLeiosTx}, {@code
   * :985-987}, hashes the served bytes). A receiver holds what it fetched to both numbers ({@code
   * LeiosDemoLogic.hs:1218-1248}: {@code checkJobSize} refuses a byte-size mismatch, {@code
   * ingestJob} a hash mismatch) and then decodes each entry as a transaction ({@code
   * Shelley/Ledger/Leios.hs:130-140}), which is the 3- or 4-element record of cardano-ledger {@code
   * a8202cd7f3} {@code Dijkstra/Tx.hs:144-160} — a body map is refused. So the hash is <b>not</b>
   * the transaction id (the hash of the body); the reservation keeps its own transaction-id keys.
   */
  static EndorserBlock.TxRef closureReference(byte[] standaloneTx) {
    return new EndorserBlock.TxRef(Blake2b.hash256(standaloneTx), standaloneTx.length);
  }

  /**
   * Map the ledger-neutral reference to the current Leios wire value without changing semantics.
   *
   * <p>The forge does not build its references this way: a {@link TransactionRef} names the
   * transaction id, and an EB reference hashes the served standalone bytes ({@link
   * #closureReference}).
   */
  static EndorserBlock.TxRef toWireReference(TransactionRef reference) {
    return new EndorserBlock.TxRef(reference.txId(), reference.size());
  }
}
