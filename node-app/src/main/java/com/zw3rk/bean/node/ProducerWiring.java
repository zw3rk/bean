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
package com.zw3rk.bean.node;

import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.consensus.ForgeTrace;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.consensus.ledger.LiveLedger;
import com.zw3rk.bean.consensus.leios.DijkstraBlock;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.BytesKey;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertStateSource;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.forge.BlockProducer;
import com.zw3rk.bean.node.forge.ForgePhaseTimers;
import com.zw3rk.bean.node.forge.ForgeServeMain;
import com.zw3rk.bean.node.forge.ForgeTxFacts;
import com.zw3rk.bean.node.forge.LeadershipScheduleProvider;
import com.zw3rk.bean.node.forge.PoolKeys;
import com.zw3rk.bean.node.forge.ProducerService;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.observability.trace.TraceEvents;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Block-production wiring for {@link FullNodeMain}: starts one {@link ProducerService} per pool
 * (live η + per-pool σ + diffusion + latency) and the σ-drift monitor. Extracted to keep the
 * composition root small (rule 16 / tech-debt #64). Public for the forge package's schedule-skipped
 * trace seam ({@link #emitForgeSlotContext}) and the tip it renders.
 */
public final class ProducerWiring {

  private static final System.Logger LOG = System.getLogger(ProducerWiring.class.getName());

  /** NDC-B22: the empty-body counters are registered on {@code /metrics} once per process. */
  /** Hit/miss accounting of the pre-built forge bodies, shared by every pool. */
  private static final com.zw3rk.bean.node.forge.ForgeBodyPrebuild.Stats PREBUILD_STATS =
      new com.zw3rk.bean.node.forge.ForgeBodyPrebuild.Stats();

  private static final java.util.concurrent.atomic.AtomicBoolean SPECULATIVE_METRICS =
      new java.util.concurrent.atomic.AtomicBoolean();

  /** Item 3 shadow comparison counters, process-wide like {@link #PREBUILD_STATS}. */
  static final SpeculativeShadow.Stats SPECULATIVE_STATS = new SpeculativeShadow.Stats();

  /** Outcomes of the leader-slot wait for a known-but-unadopted block, shared by every pool. */
  private static final com.zw3rk.bean.node.forge.ForgePendingWait.Stats PENDING_WAIT_STATS =
      new com.zw3rk.bean.node.forge.ForgePendingWait.Stats();

  private static final java.util.concurrent.atomic.AtomicBoolean PENDING_WAIT_METRICS =
      new java.util.concurrent.atomic.AtomicBoolean();

  /** Outcomes of the E27 wait for the mempool to reconcile at the selected tip. */
  private static final com.zw3rk.bean.node.forge.ForgeReconcileWait.Stats RECONCILE_WAIT_STATS =
      new com.zw3rk.bean.node.forge.ForgeReconcileWait.Stats();

  private static final java.util.concurrent.atomic.AtomicBoolean EB_COMPOSITION_METRICS =
      new java.util.concurrent.atomic.AtomicBoolean();
  private static final java.util.concurrent.atomic.AtomicBoolean EB_SIZE_METRICS =
      new java.util.concurrent.atomic.AtomicBoolean();
  private static final com.zw3rk.bean.node.forge.ForgeEbCap.Stats EB_CAP_STATS =
      new com.zw3rk.bean.node.forge.ForgeEbCap.Stats();

  private static final java.util.concurrent.atomic.AtomicBoolean EB_CAP_METRICS =
      new java.util.concurrent.atomic.AtomicBoolean();

  private static final java.util.concurrent.atomic.AtomicBoolean RECONCILE_WAIT_METRICS =
      new java.util.concurrent.atomic.AtomicBoolean();

  /** Per-slot forge gate verdict counts, process-wide like {@link #PREBUILD_STATS}. */
  private static final ForgeGateVerdicts GATE_VERDICTS = new ForgeGateVerdicts();

  private static final java.util.concurrent.atomic.AtomicBoolean GATE_METRICS =
      new java.util.concurrent.atomic.AtomicBoolean();

  private static final java.util.concurrent.atomic.AtomicBoolean PREBUILD_METRICS =
      new java.util.concurrent.atomic.AtomicBoolean();

  private static final java.util.concurrent.atomic.AtomicBoolean EMPTY_BODY_METRICS =
      new java.util.concurrent.atomic.AtomicBoolean();

  @FunctionalInterface
  interface ReservedTxPredicate {
    boolean test(byte[] txId, long slot);
  }

  private ProducerWiring() {}

  /**
   * The producer-spine hard-fork refuse decision (T1.2 / #48): whether bean must <b>refuse</b> to
   * forge because the <em>enacted</em> protocol {@code major} has moved into an era bean cannot
   * produce blocks for. Era-aware and derived from the registry — bean forges every era up to and
   * including the highest {@link Era#forgeImplemented} one (today Dijkstra, major 12), so a
   * Dijkstra major is a forge era, not a refuse era. Only a major beyond that ceiling refuses.
   */
  static boolean refuseForgeForEnactedMajor(long enactedMajor) {
    return enactedMajor > Era.highestForgeableProtocolMajor();
  }

  /**
   * FORGE-4: enforce, <b>in code</b>, that the {@link LeadershipScheduleProvider} elects leadership
   * with the exact consensus parameters the forge signs with. The #129 optimization treats a
   * schedule cache HIT as proof of leadership and skips the live {@code isLeader} re-check, so if
   * the provider's f / epoch-schedule / stability-window diverge from the forge's, a HIT would
   * authorise a KES-signature over a block the pool did not actually lead (a network reject, a
   * burned slot). The ":MUST match exactly" contract used to be only a comment; this makes it a
   * startup assertion, so a future edit that reintroduces the per-magic divergence fails loudly
   * instead of silently mis-electing on a from-genesis devnet with {@code f != 1/20}.
   *
   * @throws IllegalStateException if any of f / stability-window / epoch-schedule differ
   */
  public static void assertLeadershipScheduleMatchesForge(
      LeadershipScheduleProvider provider,
      Ratio forgeActiveSlotCoeff,
      long forgeStabilityWindow,
      EpochSchedule forgeEpochs) {
    if (!provider.activeSlotCoeff().equals(forgeActiveSlotCoeff)
        || provider.stabilityWindow() != forgeStabilityWindow
        || !provider.epochs().equals(forgeEpochs)) {
      throw new IllegalStateException(
          "leadership-schedule / forge consensus-parameter mismatch — a cache HIT would KES-sign an"
              + " invalid-leadership block. schedule(f="
              + provider.activeSlotCoeff()
              + ", stabilityWindow="
              + provider.stabilityWindow()
              + ", epochs="
              + provider.epochs()
              + ") vs forge(f="
              + forgeActiveSlotCoeff
              + ", stabilityWindow="
              + forgeStabilityWindow
              + ", epochs="
              + forgeEpochs
              + ")");
    }
  }

  static void validateProtocolMajorOverride(
      int protocolMajorArg, boolean producerMode, long networkMagic, boolean allowPublicOverride) {
    if (protocolMajorArg < 0
        || !producerMode
        || !NetworkTarget.isPublicCardanoMagic(networkMagic)) {
      return;
    }
    if (allowPublicOverride) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚒️  WARNING: allowing explicit --protocol-major %d on public producer magic=%d"
                  + " because BEAN_ALLOW_PUBLIC_PRODUCER_PROTOCOL_MAJOR_OVERRIDE is set (dev/test"
                  + " only)",
              protocolMajorArg, networkMagic));
      return;
    }
    throw new IllegalStateException(
        "public-network producers must not use --protocol-major; the header protocol major is"
            + " resolved from live enacted pparams at forge time. Remove the flag, or set"
            + " BEAN_ALLOW_PUBLIC_PRODUCER_PROTOCOL_MAJOR_OVERRIDE=1 only for a deliberate dev/test"
            + " run.");
  }

  /**
   * The forge's startup protocol major — the same resolution {@link #startBlockProducer} starts
   * from, after the public-network override guard has run: an allowed explicit {@code
   * --protocol-major} override wins; else the snapshot's enacted pparams; else, on a snapshot-less
   * from-genesis boot, the shelley-genesis major (the chain's enacted ledger version, e.g. 8 on a
   * Conway-born workbench chain); else the devnet default. Extracted so the WP1 run-provenance row
   * can report the identical value without re-implementing the rule.
   *
   * <p>WB-11: this is the startup value only. The live forge follows {@link
   * #forgeProtocolMajorSupplier} — the served pparams when a snapshot query state exists, else this
   * startup value frozen (a from-genesis boot has no served source yet, so the major it starts with
   * is the major it stamps until one exists).
   */
  static int resolveForgeProtocolMajor(
      int protocolMajorArg,
      byte[] snapshotStateBytes,
      java.util.Optional<com.zw3rk.bean.node.genesis.ShelleyGenesis> shelleyGenesis) {
    if (protocolMajorArg >= 0) {
      return protocolMajorArg;
    }
    if (snapshotStateBytes != null) {
      return (int)
          Enact.protocolVersionOf(SnapshotLoader.rawProtocolParams(snapshotStateBytes)).major();
    }
    if (shelleyGenesis.isPresent()) {
      return shelleyGenesis.get().protocolMajor();
    }
    return ForgeServeMain.forgeProtocolMajor();
  }

  /**
   * The ledger's enacted protocol major for the forge-era decision: the highest of the parameter
   * follower's enacted major and the mempool's era-pinned major (12 on a Dijkstra tip). Never the
   * startup major nor an explicit {@code --protocol-major} (those are stamps, not ledger facts).
   * Returns 0 (unknown) when neither source exists.
   */
  static java.util.function.IntSupplier ledgerMajorForForgeEra(
      java.util.function.LongSupplier enactedMajor, Mempool mempool) {
    return () -> {
      int major = 0;
      if (enactedMajor != null) {
        try {
          major = Math.toIntExact(enactedMajor.getAsLong());
        } catch (RuntimeException unreadable) {
          // unknown enacted array: fall through to the mempool
        }
      }
      if (mempool != null) {
        major = Math.max(major, mempool.protocolMajor());
      }
      return major;
    };
  }

  static java.util.function.IntSupplier forgeProtocolMajorSupplier(
      int protocolMajorArg,
      java.util.function.Supplier<byte[]> servedPParams,
      int fallbackProtocolMajor,
      java.util.concurrent.atomic.AtomicBoolean warnedOverride) {
    if (protocolMajorArg >= 0) {
      return () -> {
        if (warnedOverride == null || warnedOverride.compareAndSet(false, true)) {
          LOG.log(
              System.Logger.Level.WARNING,
              String.format(
                  "⚒️  WARNING: explicit --protocol-major %d override is active; using it instead"
                      + " of live enacted pparams (devnet/test only)",
                  protocolMajorArg));
        }
        return protocolMajorArg;
      };
    }
    if (servedPParams == null) {
      return () -> fallbackProtocolMajor;
    }
    return new ForgeProtocolMajorSource(servedPParams);
  }

  /**
   * The forge major on a snapshot-less (from-genesis) boot, which has no served pparams. The
   * startup major (the shelley genesis' 11 on magic-164) must not stay frozen: a chain that
   * hard-forks by governance (HardForkInitiation, PV 11 to 12) would keep forging Conway blocks
   * every peer rejects as {@code HardForkEnvelopeErrWrongEra}. The forge follows the live enacted
   * major instead: the highest of the startup major, the parameter follower's enacted major, and
   * the mempool's major (pinned to 12 once the tip is Dijkstra). An explicit {@code
   * --protocol-major} override and a boot with served pparams are unchanged.
   */
  static java.util.function.IntSupplier forgeProtocolMajorSupplier(
      int protocolMajorArg,
      java.util.function.Supplier<byte[]> servedPParams,
      int fallbackProtocolMajor,
      java.util.concurrent.atomic.AtomicBoolean warnedOverride,
      java.util.function.LongSupplier enactedMajor,
      java.util.function.IntSupplier mempoolMajor) {
    if (protocolMajorArg >= 0 || servedPParams != null) {
      return forgeProtocolMajorSupplier(
          protocolMajorArg, servedPParams, fallbackProtocolMajor, warnedOverride);
    }
    return () -> {
      int major = fallbackProtocolMajor;
      if (enactedMajor != null) {
        try {
          major = Math.max(major, Math.toIntExact(enactedMajor.getAsLong()));
        } catch (RuntimeException unreadable) {
          // unknown enacted array: keep what the other sources say
        }
      }
      if (mempoolMajor != null) {
        major = Math.max(major, mempoolMajor.getAsInt());
      }
      return major;
    };
  }

  static BlockPacker.Limits blockPackingLimits(
      java.util.function.Supplier<byte[]> servedPParams,
      java.util.concurrent.atomic.AtomicBoolean warnedUnavailable) {
    return blockPackingLimits(servedPParams, null, warnedUnavailable);
  }

  /**
   * As above with a <b>genesis fallback</b> (WP6): a snapshot-less from-genesis producer has no
   * served-pparams CBOR, but its shelley-genesis scalars carry the deployed maxBlockBodySize —
   * without the fallback the packer fail-closed to empty bodies forever (the respin announcing RB
   * must carry a FULL normal body; only CertRBs are empty).
   */
  static BlockPacker.Limits blockPackingLimits(
      java.util.function.Supplier<byte[]> servedPParams,
      com.zw3rk.bean.ledger.conway.ProtocolParams genesisFallback,
      java.util.concurrent.atomic.AtomicBoolean warnedUnavailable) {
    if (servedPParams == null && genesisFallback != null) {
      return BlockPacker.Limits.from(genesisFallback);
    }
    if (servedPParams == null) {
      warnBlockPackingFailClosed(warnedUnavailable, "no live pparams supplier");
      return BlockPacker.Limits.emptyBlockOnly();
    }
    try {
      byte[] cbor = servedPParams.get();
      if (cbor == null || cbor.length == 0) {
        warnBlockPackingFailClosed(warnedUnavailable, "live pparams supplier returned no bytes");
        return BlockPacker.Limits.emptyBlockOnly();
      }
      return BlockPacker.Limits.from(SnapshotLoader.protocolParamsFromArray(cbor));
    } catch (RuntimeException e) {
      warnBlockPackingFailClosed(
          warnedUnavailable, "could not decode live pparams block limits: " + e.getMessage());
      return BlockPacker.Limits.emptyBlockOnly();
    }
  }

  /**
   * The from-genesis fallback of {@link #blockPackingLimits} and {@link #liveMaxBlockBodySize}: the
   * parameters the mempool's published forge view was judged under ({@link
   * Mempool#publishedProtocolParams}), so the body is packed against the same maxBlockBodySize and
   * block execution-unit budget the network enacted and admission uses; the shelley-genesis scalars
   * only before the mempool is armed. Supplies {@code null} without a shelley genesis (the snapshot
   * path, which has served pparams).
   */
  static java.util.function.Supplier<com.zw3rk.bean.ledger.conway.ProtocolParams>
      fromGenesisForgeParams(
          java.util.Optional<com.zw3rk.bean.node.genesis.ShelleyGenesis> shelleyGenesis,
          Mempool mempool) {
    com.zw3rk.bean.ledger.conway.ProtocolParams scalars =
        shelleyGenesis.map(com.zw3rk.bean.node.genesis.ShelleyGenesis::protocolParams).orElse(null);
    if (scalars == null) {
      return () -> null;
    }
    return () -> {
      com.zw3rk.bean.ledger.conway.ProtocolParams p =
          mempool == null ? null : mempool.publishedProtocolParams();
      return p != null ? p : scalars;
    };
  }

  /** H1: the opt-in for script-bearing transactions in a from-genesis ranking block. */
  static final String FROM_GENESIS_RB_PLUTUS_PROPERTY = "cardano.bean.fromgenesis.rbPlutus";

  /** Default OFF until bean's phase-2 verdicts are counted against Haskell's (USAGE.md). */
  static boolean fromGenesisRbPlutusAllowed() {
    return Boolean.getBoolean(FROM_GENESIS_RB_PLUTUS_PROPERTY);
  }

  /**
   * H1 (count first, then flip): on the from-genesis path the ranking-block execution-unit budget
   * stays 0 (no redeemer-bearing tx in an RB, the posture of the shelley-genesis scalars) unless
   * {@code rbPlutus}: the producer has no block validator, and a phase-2 verdict that differs from
   * Haskell's would sign an invalid RB and lock bean onto a private fork. Such txs go to the EB
   * overflow, which the network's voters judge before certifying. The body-size cap stays the
   * network's. Every other path keeps {@code limits}.
   */
  static BlockPacker.Limits fromGenesisRbLimits(
      BlockPacker.Limits limits, boolean fromGenesis, boolean rbPlutus) {
    if (!fromGenesis || rbPlutus || limits == null) {
      return limits;
    }
    return new BlockPacker.Limits(limits.maxBlockBodySize(), 0L, 0L);
  }

  /**
   * The forge's live packing limits: the served pparams (snapshot path), else the from-genesis
   * mempool's parameters ({@link #fromGenesisForgeParams}) with the H1 ranking-block execution
   * budget ({@link #fromGenesisRbLimits}). One supplier, read at every forge.
   */
  static java.util.function.Supplier<BlockPacker.Limits> forgePackingLimits(
      java.util.function.Supplier<byte[]> servedPParams,
      java.util.function.Supplier<com.zw3rk.bean.ledger.conway.ProtocolParams> fromGenesis,
      boolean rbPlutus,
      java.util.concurrent.atomic.AtomicBoolean warnedUnavailable) {
    return () -> {
      com.zw3rk.bean.ledger.conway.ProtocolParams g = fromGenesis.get();
      return fromGenesisRbLimits(
          blockPackingLimits(servedPParams, g, warnedUnavailable),
          servedPParams == null && g != null,
          rbPlutus);
    };
  }

  static String fromGenesisRbPlutusLine(boolean rbPlutus) {
    return rbPlutus
        ? "⚒️  from-genesis RB packing: script-bearing txs ALLOWED in ranking blocks (-D"
            + FROM_GENESIS_RB_PLUTUS_PROPERTY
            + "=true): the network's maxBlockExUnits budget"
        : "⚒️  from-genesis RB packing: script-bearing txs kept OUT of ranking blocks (execution"
            + " budget 0; they go to the EB overflow) until phase-2 agreement is counted; -D"
            + FROM_GENESIS_RB_PLUTUS_PROPERTY
            + "=true allows them";
  }

  static BlockPacker.Packed<Mempool.Tx> packMempoolSnapshotForForge(
      List<Mempool.Tx> snapshot, BlockPacker.Limits limits) {
    return packMempoolSnapshotForForge(snapshot, limits, 0);
  }

  /**
   * WP6 — <b>THE tx-packing split seam</b> for an announcing ({@code --leios-produce}) forge: given
   * one mempool snapshot and the body txs the packer selected, the EB share is the DISJOINT
   * OVERFLOW — every snapshot tx the body did NOT take, in mempool order (research pin,
   * NodeKernel.hs:885-931 at e013c2003: {@code rbTxs = take rbCap; ebTxs = drop (len rbTxs) (take
   * (rbCap⊕ebCap))} — the announcing RB carries a full normal body; the EB carries only the
   * overflow; the EB-side caps (12 MB closure / 13,888 refs) are applied by the EB forge itself).
   * The single decision point: change THIS method if the upstream split ever moves again.
   */
  static List<Mempool.Tx> ebOverflowShare(
      List<Mempool.Tx> snapshot, List<Mempool.Tx> bodySelected) {
    if (bodySelected.isEmpty()) {
      return snapshot; // nothing body-packed ⇒ everything overflows to the EB
    }
    java.util.Set<BytesKey> taken = new java.util.HashSet<>(bodySelected.size() * 2);
    for (Mempool.Tx tx : bodySelected) {
      taken.add(BytesKey.of(tx.transaction().txId()));
    }
    List<Mempool.Tx> overflow = new java.util.ArrayList<>();
    for (Mempool.Tx tx : snapshot) {
      if (!taken.contains(BytesKey.of(tx.transaction().txId()))) {
        overflow.add(tx);
      }
    }
    return overflow;
  }

  /**
   * E15 (e): the sink that feeds the pending wait's build reserve from the forge loop's measured
   * build+append time. A forge that reused a pre-built body took only the sign+append part, so its
   * time says nothing about what a cache-miss build costs; feeding it would pull the reserve down
   * to the 150 ms floor just before a miss needs more. Only builds the pre-build did not serve (any
   * status but {@code hit}) update the reserve.
   */
  static java.util.function.LongConsumer buildReserveSink(
      java.util.concurrent.atomic.AtomicLong reserveNanos,
      java.util.function.Supplier<String> prebuildStatus) {
    return nanos -> {
      if (!"hit".equals(prebuildStatus.get())) {
        reserveNanos.set(nanos);
      }
    };
  }

  /**
   * #204: wrap {@code inner} so a led slot is forged only when the mempool has been reconciled with
   * the exact tip the gate chose to build on.
   *
   * <p>{@code NodeFollower.persistFollowedBlock} links a followed block into the chain store before
   * applying the ledger sinks, so the gate can legitimately select a tip whose spends and reward
   * changes the mempool has not seen yet — and the body built from that held set is invalid on the
   * very tip it extends. {@link Mempool#revalidatedAtMatches} is the readiness signal; the gate is
   * where it belongs, because this is the one place that knows which tip was actually selected.
   *
   * <p><b>Checked unconditionally while the mempool is armed</b>, never conditioned on the snapshot
   * looking empty at gate time. The body is drawn lazily, after the gate — an admission landing in
   * between would turn an observed-empty pool into a body built from stale state, so sampling
   * emptiness here would be a TOCTOU with a wrong answer. An unarmed mempool forges empty bodies by
   * construction ({@link #forgeableMempoolSnapshot}) and has no state to be stale.
   *
   * <p>The cost of a mismatch is a skipped slot, not an invalid block. That is the right trade: an
   * invalid block loses the slot too, and additionally publishes a fault to every peer.
   *
   * <p>Following a peer's block clears readiness within the sink fan-out. A self-forge does the
   * same through {@link #selfAdoptForged}: production wires the existing adoption sink, so the
   * forged block advances UTxO, rewards, governance and mempool reconciliation before a later led
   * slot can pass this exact-tip gate. Merely publishing the point remains forbidden; the point is
   * published by the prune sink only after the full state fan-out succeeds.
   */
  static ForgeLoop.ForgeableGate composeMempoolReadiness(
      ForgeLoop.ForgeableGate inner, Mempool mempool) {
    return composeMempoolReadiness(inner, mempool, false);
  }

  /**
   * Opt in to taking the slot with an empty body when the mempool is behind but the chain is not.
   * {@code -Dcardano.bean.forge.emptyOnUnreconciled=true}.
   *
   * <p>Default OFF. The #204 behaviour — skip the slot — is the conservative one and stays the
   * default until the empty-body trade has been demonstrated under sustained load on a testnet. The
   * regression suite for #204 pins the default, unchanged.
   */
  static final String EMPTY_ON_UNRECONCILED = "cardano.bean.forge.emptyOnUnreconciled";

  static boolean emptyOnUnreconciledEnabled() {
    return Boolean.parseBoolean(System.getProperty(EMPTY_ON_UNRECONCILED, "false"));
  }

  /**
   * As above, but told whether a REORG bracket is open.
   *
   * <p>The distinction decides what an unreconciled mempool costs. Under the 2026-08-28 flood
   * reconciliation after each applied block was measured at O(mempool) — 2,189 ms at 9,793
   * transactions, 9,022 ms at 29,949 — and the windows ran back to back, so at that depth the
   * producer was blind more than half the time and lost won leader slots on a network that hands
   * out one every second. Almost none of those windows were reorgs: the chain was settled and only
   * the mempool lagged.
   *
   * <p>When the chain is settled, forfeiting the slot is the wrong trade. An empty body is valid
   * against any tip, so the block is taken and only its fees are lost — and skipping loses those
   * too. When a reorg bracket IS open the chain itself is mid-change and the branch may be about to
   * lose, so there we still skip — unless the bracket is a forward-only adoption ({@link
   * Mempool#forwardAdoptionInFlight()}): every multi-peer adoption opens the bracket, a pure
   * extension included, and there the selected tip is the branch the store already switched to.
   */
  static ForgeLoop.ForgeableGate composeMempoolReadiness(
      ForgeLoop.ForgeableGate inner, Mempool mempool, boolean emptyOnUnreconciled) {
    return composeMempoolReadiness(inner, mempool, emptyOnUnreconciled, null);
  }

  /**
   * As above, with the optional E27 reconcile wait ({@code
   * -Dcardano.bean.forge.reconcileWait=<ms>}, {@code null} = off, behaviour unchanged). When the
   * gate would otherwise veto ONLY because the mempool's reconciled point lags the selected tip, it
   * first waits (bounded, from slot start) for the mempool's reconcile signal, then re-runs the
   * whole check once: inner gate, then the exact-tip comparison. The block is therefore still built
   * only from a mempool reconciled at the very tip it extends (#204), and a timed-out wait falls
   * through to today's empty-body / skip logic. A veto by the inner gate returns before any wait.
   */
  static ForgeLoop.ForgeableGate composeMempoolReadiness(
      ForgeLoop.ForgeableGate inner,
      Mempool mempool,
      boolean emptyOnUnreconciled,
      com.zw3rk.bean.node.forge.ForgeReconcileWait.Config reconcileWait) {
    if (mempool == null) {
      return inner;
    }
    java.util.concurrent.atomic.AtomicBoolean warned =
        new java.util.concurrent.atomic.AtomicBoolean();
    // The wait, its counters and its log run once per SLOT, not per pool or per consult: the gate
    // is shared by every pool and ForgeLoop consults it again on a TIP_MOVED re-forge. The budget
    // is measured from slot start, so a later pool or a retry has only what is left of it anyway.
    final java.util.concurrent.atomic.AtomicLong lastConsultedSlot =
        new java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE);
    return new ForgeLoop.ForgeableGate() {
      @Override
      public ForgeLoop.Verdict decide(long slot, Optional<StoredBlock> tip) {
        boolean first = reconcileWait != null && lastConsultedSlot.getAndSet(slot) != slot;
        return decide(slot, tip, first, null);
      }

      /**
       * @param known the inner verdict for exactly this tip when the caller already has it (the
       *     re-run after a wait that left the tip unchanged), so the inner gate and its telemetry
       *     run once per tip rather than once per pass
       */
      private ForgeLoop.Verdict decide(
          long slot, Optional<StoredBlock> tip, boolean mayWait, ForgeLoop.Verdict known) {
        // The inner gate is optional — with the partition veto off and no caught-up gate wired
        // there may be none at all, and "no gate" means forge on the tip that was read.
        ForgeLoop.Verdict verdict =
            known != null
                ? known
                : inner == null ? ForgeLoop.Verdict.forgeOn(tip) : inner.decide(slot, tip);
        if (!verdict.forge() || !mempool.isFullValidationEnabled()) {
          if (mayWait) {
            reconcileWait.stats().countNotApplicable(); // vetoed for another reason: never waits
          }
          return verdict;
        }
        // An absent tip is the empty chain, not an unknown one: Mempool.ORIGIN says so
        // explicitly, so a genesis producer stays forgeable while a genuinely unreconciled
        // mempool (null) does not.
        LedgerPoint selected =
            verdict.tip().map(t -> new LedgerPoint(t.slotNo(), t.hash())).orElse(Mempool.ORIGIN);
        if (mempool.revalidatedAtMatches(selected)) {
          // Recovered: re-arm the log latch so a later, distinct stall is reported rather than
          // swallowed because an unrelated one happened hours ago.
          warned.set(false);
          if (mayWait) {
            reconcileWait.stats().countNotApplicable();
          }
          return verdict;
        }
        if (mayWait) {
          if (mempool.reorgInFlight() || mempool.revalidatedAt() != null) {
            // E27: the only thing wrong is that the reconcile has not finished, and something will
            // publish it (a bracket is open, or a point was reconciled and is moving). Wait for it
            // (bounded), then re-judge ONCE, without waiting again. Re-judge against the tip as it
            // is now: if it moved during the wait the verdict for the old tip is stale, and the
            // #133 contract lets the gate hand ForgeLoop a fresher tip to build on.
            com.zw3rk.bean.node.forge.ForgeReconcileWait.await(reconcileWait, slot, verdict.tip());
            Optional<StoredBlock> fresh = reconcileWait.tip().get();
            if (sameBlock(fresh, verdict.tip())) {
              return decide(slot, tip, false, verdict);
            }
            return decide(slot, fresh, false, null);
          }
          // Nothing will publish (never seeded, or a failed flush/rollback left it null with no
          // bracket open): waiting would burn the budget every slot. Fall through to today's
          // empty-body / skip logic.
          reconcileWait.stats().countNotApplicable();
        }
        // A forward-only adoption is not a reorg for this decision: every adoption opens the same
        // bracket, but one whose rollback was a no-op at the reconciled point only extends the
        // chain, and the selected tip is already the branch the store switched to.
        if (emptyOnUnreconciled
            && (!mempool.reorgInFlight() || mempool.forwardAdoptionInFlight())) {
          // The chain is settled (or only moving forward); only the mempool lags. Take the block
          // with an empty body rather than forfeit a won slot — see the class of windows this was
          // measured against.
          if (warned.compareAndSet(false, true)) {
            LOG.log(
                System.Logger.Level.WARNING,
                "⚒️  led slot "
                    + slot
                    + ": the mempool was last reconciled at "
                    + mempool.revalidatedAt()
                    + " but the forge would build on "
                    + selected
                    + " — forging an EMPTY body rather than forfeiting the slot (#204: a body drawn"
                    + " from state that predates the tip would be invalid; an empty one is not)."
                    + " Logged once until readiness recovers.");
          }
          return ForgeLoop.Verdict.forgeEmptyOn(verdict.tip());
        }
        if (warned.compareAndSet(false, true)) {
          LOG.log(
              System.Logger.Level.WARNING,
              "⚒️  skipping led slot "
                  + slot
                  + ": the mempool was last reconciled at "
                  + mempool.revalidatedAt()
                  + " but the forge would build on "
                  + selected
                  + " — building from state that predates the selected tip forges an invalid block"
                  + " (#204). Logged once until readiness recovers. Following a peer's block clears"
                  + " this within the sink fan-out; after bean forges its OWN block it clears only"
                  + " when that block reaches the sinks (see composeMempoolReadiness).");
        }
        return ForgeLoop.Verdict.skip();
      }
    };
  }

  private static boolean sameBlock(Optional<StoredBlock> a, Optional<StoredBlock> b) {
    if (a.isEmpty() || b.isEmpty()) {
      return a.isEmpty() && b.isEmpty();
    }
    return java.util.Arrays.equals(a.get().hash(), b.get().hash());
  }

  /**
   * The chain tip supplier for {@code Forge.Loop.BlockContext}: the live {@link
   * com.zw3rk.bean.storage.ChainDb#tip()} read at tick time. Set once where the forge trace is
   * installed (the producer wiring owns the chain handle); null until then, and a null supplier
   * emits no {@code BlockContext} — uninstalled paths (pure relay, tests without a chain) stay
   * silent while an installed-but-empty chain renders the upstream genesis form.
   */
  private static volatile java.util.function.Supplier<Optional<StoredBlock>> blockContextTip;

  /**
   * Production/test seam: the tip {@link #blockContextTip} reads (null clears it). Public so the
   * forge-package schedule tests can pin the tip the skipped-slot trio renders.
   */
  public static void setBlockContextTip(java.util.function.Supplier<Optional<StoredBlock>> tip) {
    blockContextTip = tip;
  }

  /**
   * F2: the per-slot forge context trio — {@code BlockContext} (the live chain tip, rendered {@code
   * "<hex>@<slot>"} with {@code tipBlockNo} one past the header block number, {@code "genesis
   * (origin)"}/0 on the empty chain), then {@code LedgerState}, then {@code LedgerView} — in
   * upstream's order, with the same factories the {@code ForgeLoop} leadership callback uses, so
   * both paths render byte-identical lines. The tip read is the lock-free {@code chainDb::tip}
   * installed where the forge trace is; with the trace off the whole trio costs four volatile reads
   * (the hookup's emit guards) and builds nothing.
   */
  public static void emitForgeSlotContext(long slot) {
    java.util.function.Supplier<Optional<StoredBlock>> tipOf = blockContextTip;
    if (tipOf != null) {
      LocliTraceHookup.emit(
          () -> {
            Optional<StoredBlock> tip = tipOf.get();
            if (tip.isEmpty()) {
              return TraceEvents.forgeBlockContext(slot, "genesis (origin)", 0L);
            }
            StoredBlock t = tip.get();
            return TraceEvents.forgeBlockContext(
                slot, LocliTraceHookup.hex(t.hash()) + "@" + t.slotNo(), t.blockNo() + 1L);
          });
    }
    LocliTraceHookup.emit(() -> TraceEvents.forgeLedgerState(slot));
    LocliTraceHookup.emit(() -> TraceEvents.forgeLedgerView(slot));
  }

  /**
   * One forge clock for every pool. The payload is built inside {@link LocliTraceHookup#emit}, so a
   * trace-off process pays a volatile read and does not allocate the event. Slot-only leadership
   * check: the utxo/density overload would overwrite MachPerf. The per-slot context trio follows
   * the upstream order (check, context, ledger state, ledger view, verdict); {@code BlockContext}
   * renders the live tip exactly like the reference ({@code "<hex>@<slot>"}, {@code tipBlockNo} one
   * past the header block number, {@code "genesis (origin)"}/0 on the empty chain).
   */
  private static final ForgeTrace LOCLI_FORGE_TRACE =
      new ForgeTrace() {
        @Override
        public void leadershipCheckStarted(long slot) {
          LocliTraceHookup.emit(() -> TraceEvents.forgeStartLeadershipCheck(slot));
          emitForgeSlotContext(slot);
        }

        @Override
        public void leadershipDecided(long slot, boolean led) {
          LocliTraceHookup.emit(
              () ->
                  led ? TraceEvents.forgeNodeIsLeader(slot) : TraceEvents.forgeNodeNotLeader(slot));
        }

        @Override
        public void cannotForge(long slot, String reason) {
          LocliTraceHookup.emit(() -> TraceEvents.nodeCannotForge(slot, reason));
        }

        @Override
        public void blockForged(long slot, byte[] hash, long blockNo, byte[] prevHashOrNull) {
          LocliTraceHookup.emit(
              () -> {
                // Only traced forges need suppression in later BlockFetch trace events.
                LocliForgedHashes.note(hash);
                return TraceEvents.forgedBlock(
                    slot, LocliTraceHookup.hex(hash), blockNo, prevHashHex(prevHashOrNull));
              });
        }

        @Override
        public void blockAdopted(long slot, byte[] hash, long blockSize) {
          LocliTraceHookup.emit(
              () -> TraceEvents.adoptedBlock(slot, LocliTraceHookup.hex(hash), blockSize));
        }

        @Override
        public void didntAdopt(long slot, byte[] hash) {
          LocliTraceHookup.emit(() -> TraceEvents.didntAdoptBlock(slot));
        }

        @Override
        public void tickedLedgerState(long slot, Optional<StoredBlock> prevTip) {
          LocliTraceHookup.emit(() -> TraceEvents.forgeTickedLedgerState(slot, prevPoint(prevTip)));
        }

        @Override
        public void mempoolSnapshot(
            long slot, Optional<StoredBlock> prevTip, ForgeTrace.MempoolSyncPoint sync) {
          LocliTraceHookup.emit(
              () ->
                  TraceEvents.forgingMempoolSnapshot(
                      slot,
                      prevPoint(prevTip),
                      sync.tipHash().length == 0 ? "genesis" : LocliTraceHookup.hex(sync.tipHash()),
                      sync.judgedSlot()));
        }
      };

  /** The listener installed on every pool loop. */
  static ForgeTrace locliForgeTrace() {
    return LOCLI_FORGE_TRACE;
  }

  /**
   * The forge predecessor point in upstream's {@code renderPointForDetails} form: {@code
   * "<hex>@<slot>"} on a real parent, {@code "genesis (origin)"} on a genesis child — the same form
   * the {@code BlockContext} tip uses.
   */
  static String prevPoint(Optional<StoredBlock> prevTip) {
    if (prevTip.isEmpty()) {
      return "genesis (origin)";
    }
    StoredBlock t = prevTip.get();
    return LocliTraceHookup.hex(t.hash()) + "@" + t.slotNo();
  }

  /**
   * The live mempool sync point for the {@code ForgingMempoolSnapshot} trace: the point the held
   * set was reconciled with and the slot it was judged for (the ticked successor of that tip,
   * {@code 0} at origin — upstream's {@code isTip}/{@code isSlotNo}). Empty when the point is
   * unknown (an adopt is racing the forge); the forge then traces neither this nor the
   * ticked-ledger line for the attempt.
   */
  static Optional<ForgeTrace.MempoolSyncPoint> mempoolSyncPoint(Mempool mempool) {
    if (mempool == null) {
      return Optional.empty();
    }
    LedgerPoint at = mempool.revalidatedAt();
    if (at == null) {
      return Optional.empty();
    }
    byte[] hash = at.hash();
    if (hash == null || hash.length == 0) {
      return Optional.of(ForgeTrace.MempoolSyncPoint.origin());
    }
    return Optional.of(new ForgeTrace.MempoolSyncPoint(hash, at.slot(), at.slot() + 1));
  }

  /**
   * The trace form of a forged block's parent hash. Null on a genesis child (ForgeLoop passes
   * {@code null} when there is no parent tip) becomes the locli {@code "GenesisHash"} sentinel —
   * and crucially never throws: this runs inside the forge's bookkeeping pass, where a throw aborts
   * the remaining adoption work and wedges the chain (live: virgin-chain deadlock).
   */
  static String prevHashHex(byte[] prevHash) {
    return prevHash == null ? "GenesisHash" : com.zw3rk.bean.node.LocliTraceHookup.hex(prevHash);
  }

  /**
   * ZD73: a factory of pending-wait gates, one fresh wrap per call. The wait's once-per-slot latch
   * lives in each {@code wrap} instance, so every pool's ForgeLoop must take its own gate from this
   * factory; one instance shared by two pools lets the second elected pool's only consult for a
   * slot skip the wait and forge a sibling on the pre-adoption tip.
   */
  static java.util.function.Supplier<ForgeLoop.ForgeableGate> pendingWaitGatePerPool(
      ForgeLoop.ForgeableGate inner,
      ChainDb chainDb,
      java.util.function.Supplier<ForgeSyncGate.BestCandidateTip> candidate,
      java.util.function.LongUnaryOperator slotRemainingNanos,
      java.util.function.LongSupplier buildNanos,
      com.zw3rk.bean.node.forge.ForgePendingWait.Readiness readiness,
      long waitMs,
      com.zw3rk.bean.node.forge.ForgePendingWait.Stats stats) {
    // Legacy candidate-only seam: adapt to the atomic snapshot form (INACTIVE boosts).
    return pendingWaitGatePerPool(
        inner,
        chainDb,
        () ->
            new ForgeSyncGate.ForgeGateSnapshot(
                candidate == null ? null : candidate.get(),
                ForgeSyncGate.WeightedBoosts.INACTIVE,
                null),
        slotRemainingNanos,
        buildNanos,
        readiness,
        waitMs,
        stats,
        false);
  }

  static java.util.function.Supplier<ForgeLoop.ForgeableGate> pendingWaitGatePerPool(
      ForgeLoop.ForgeableGate inner,
      ChainDb chainDb,
      java.util.function.Supplier<ForgeSyncGate.BestCandidateTip> candidate,
      java.util.function.LongUnaryOperator slotRemainingNanos,
      java.util.function.LongSupplier buildNanos,
      com.zw3rk.bean.node.forge.ForgePendingWait.Readiness readiness,
      long waitMs,
      com.zw3rk.bean.node.forge.ForgePendingWait.Stats stats,
      boolean innerWaitsForGap,
      java.util.function.Supplier<ForgeSyncGate.WeightedBoosts> weightedBoosts) {
    // Legacy separate-supplier seam (tests): adapt both reads into one atomic snapshot supplier.
    return pendingWaitGatePerPool(
        inner,
        chainDb,
        () -> {
          ForgeSyncGate.WeightedBoosts b = weightedBoosts == null ? null : weightedBoosts.get();
          return new ForgeSyncGate.ForgeGateSnapshot(
              candidate == null ? null : candidate.get(),
              b == null ? ForgeSyncGate.WeightedBoosts.INACTIVE : b,
              null);
        },
        slotRemainingNanos,
        buildNanos,
        readiness,
        waitMs,
        stats,
        innerWaitsForGap);
  }

  /** BLOCKER-3 production form: ONE atomic {@link ForgeSyncGate.ForgeGateSnapshot} supplier. */
  static java.util.function.Supplier<ForgeLoop.ForgeableGate> pendingWaitGatePerPool(
      ForgeLoop.ForgeableGate inner,
      ChainDb chainDb,
      java.util.function.Supplier<ForgeSyncGate.ForgeGateSnapshot> forgeGateSnapshot,
      java.util.function.LongUnaryOperator slotRemainingNanos,
      java.util.function.LongSupplier buildNanos,
      com.zw3rk.bean.node.forge.ForgePendingWait.Readiness readiness,
      long waitMs,
      com.zw3rk.bean.node.forge.ForgePendingWait.Stats stats,
      boolean innerWaitsForGap) {
    return () ->
        com.zw3rk.bean.node.forge.ForgePendingWait.wrap(
            inner,
            chainDb,
            forgeGateSnapshot,
            slotRemainingNanos,
            buildNanos,
            readiness,
            waitMs,
            stats,
            innerWaitsForGap);
  }

  /**
   * The readiness {@link #composeMempoolReadiness} demands of a tip, as the pending-block wait's
   * view of it: the mempool reconciled at exactly that tip, woken by the mempool's publish signal.
   * Null (nothing to wait for) without a mempool; a mempool without full validation is always
   * ready, matching the gate.
   */
  static com.zw3rk.bean.node.forge.ForgePendingWait.Readiness mempoolReadiness(Mempool mempool) {
    if (mempool == null) {
      return null;
    }
    return new com.zw3rk.bean.node.forge.ForgePendingWait.Readiness() {
      @Override
      public boolean ready(Optional<com.zw3rk.bean.storage.ImmutableDb.StoredBlock> tip) {
        if (!mempool.isFullValidationEnabled()) {
          return true;
        }
        return mempool.revalidatedAtMatches(
            tip.map(t -> new LedgerPoint(t.slotNo(), t.hash())).orElse(Mempool.ORIGIN));
      }

      @Override
      public long version() {
        return mempool.revalidatedVersion();
      }

      @Override
      public void await(long lastSeen, Duration timeout) {
        mempool.awaitRevalidatedChange(lastSeen, timeout);
      }
    };
  }

  /**
   * Apply a just-forged block through the same state sink used by network adoption, with <b>no</b>
   * canonical check. Production uses {@link #selfAdoptForged(BlockSink, ForgeLoop.Forged, ChainDb,
   * Runnable)}, which refuses a block a reorg has displaced (L-A3).
   */
  static void selfAdoptForged(BlockSink adoptionSink, ForgeLoop.Forged forged) {
    if (adoptionSink == null) {
      return;
    }
    adoptionSink.applyBlock(new LedgerPoint(forged.slot(), forged.hash()), forged.cardanoBlock());
  }

  /**
   * WP14 — register a just-forged RB's Leios announcement at forge time. Passes {@link
   * ForgeLoop.Forged#cardanoBlock()} (the era-wrapped union arm, as {@link #selfAdoptForged} does),
   * never {@code block()}: for a Conway forge {@code block()} is the bare 5-element era block,
   * which {@code BlockView} refuses ("era wrapper: unexpected array length 5") — the failure seen
   * on every self-forged RB on the live Musashi. For Dijkstra the two are the same bytes.
   *
   * @return whether the block decoded
   */
  static boolean observeSelfForged(
      com.zw3rk.bean.node.leios.LeiosProducerService leios, ForgeLoop.Forged forged) {
    return LeiosAnnouncementBlockSink.observeForged(
        leios, forged.slot(), forged.hash(), forged.cardanoBlock());
  }

  /**
   * L-A3 — adopt a just-forged block locally only while it is still on {@code chainDb}'s selected
   * chain, and run {@code afterApply} (the mempool drain of its transactions) only if it was.
   *
   * <p>{@code ForgeLoop} links the block into the chain store and this runs later, from {@code
   * onForged}. A reorg can land in between: chain selection switches to a competing block and rolls
   * the sinks back. Applying the forged block after that folds an orphan — ledger, rewards,
   * governance and nonce state advanced by a block the network will never adopt — and draining its
   * transactions strands them. Slot-based idempotency guards cannot catch it when the competitor
   * has the lower slot.
   *
   * <p>"Still selected" means the selected chain holds this exact hash at this block number. With
   * the production {@link AdoptionSinkCoordinator} the check, the apply and the drain run under its
   * adoption lock, which every reorg's sink phase also needs — see {@link
   * AdoptionSinkCoordinator#adoptLocal} for why that closes the race in both orders. With any other
   * sink (or none) there is nothing to serialize against, so it is checked and applied in turn.
   *
   * <p>Lock order (E21): the adoption lock, then the chainDb monitor (briefly, inside {@code
   * selected}). The caller holds no chainDb monitor. A reorg holds the same adoption lock from
   * before its store switch to after its batch close, so a self-adopt is wholly before or wholly
   * after it and never interleaves with the heal, rollback or branch apply.
   *
   * @return whether the block was adopted; {@code false} means a reorg displaced it
   */
  static boolean selfAdoptForged(
      BlockSink adoptionSink, ForgeLoop.Forged forged, ChainDb chainDb, Runnable afterApply) {
    java.util.Objects.requireNonNull(chainDb, "chainDb");
    LedgerPoint point = new LedgerPoint(forged.slot(), forged.hash());
    java.util.function.BooleanSupplier selected =
        () ->
            chainDb
                .atNumber(forged.blockNo())
                .map(b -> java.util.Arrays.equals(b.hash(), forged.hash()))
                .orElse(false);
    boolean adopted;
    if (adoptionSink instanceof AdoptionSinkCoordinator coordinator) {
      // Lock order (E21): coordinator.lock -> chainDb monitor. adoptLocal takes the lock and then
      // reads the store briefly (stillSelected). Never hold the chainDb monitor around it: the
      // reorg's sinks read the store while holding the lock, so S -> L would deadlock.
      adopted = coordinator.adoptLocal(point, forged.cardanoBlock(), selected, afterApply);
    } else if (selected.getAsBoolean()) {
      if (adoptionSink != null) {
        adoptionSink.applyBlock(point, forged.cardanoBlock());
      }
      afterApply.run();
      adopted = true;
    } else {
      adopted = false;
    }
    if (!adopted) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚒️  forged block %d at slot %d was displaced by a reorg before local adoption —"
                  + " NOT applied to the ledger and its transactions stay in the mempool (L-A3)",
              forged.blockNo(), forged.slot()));
    }
    return adopted;
  }

  static BlockPacker.Packed<Mempool.Tx> packMempoolSnapshotForForge(
      List<Mempool.Tx> snapshot, BlockPacker.Limits limits, long extraBodyBytes) {
    return packMempoolSnapshotForForge(
        snapshot, limits, extraBodyBytes, BlockPacker.BodyFormat.SEGWIT);
  }

  static BlockPacker.Packed<Mempool.Tx> packMempoolSnapshotForForge(
      List<Mempool.Tx> snapshot,
      BlockPacker.Limits limits,
      long extraBodyBytes,
      BlockPacker.BodyFormat format) {
    return BlockPacker.pack(
        snapshot, tx -> tx.toRawTx().orElse(null), limits, extraBodyBytes, format);
  }

  /**
   * The body encoding the forge will write for {@code protocolMajor}: the respin v2 W42
   * non-segregated body on a Dijkstra forge under {@link LeiosPrototype#W42} (the same decision
   * {@code ForgeLoop} makes — under W42 the era alone selects the 12-field header and the body),
   * else the segwit body. The packer must budget for the bytes actually written, or the forge's
   * {@code maxBlockBodySize} guard refuses the block and the leader slot is lost.
   */
  static BlockPacker.BodyFormat bodyFormatForForge(int protocolMajor) {
    boolean dijkstra =
        Era.forProtocolMajor(protocolMajor).map(e -> e == Era.DIJKSTRA).orElse(false);
    return dijkstra && LeiosPrototype.active().atLeast(LeiosPrototype.W42)
        ? BlockPacker.BodyFormat.NON_SEGREGATED_W42
        : BlockPacker.BodyFormat.SEGWIT;
  }

  /**
   * One-shot probe invoked at the start of {@link #packForForgeRechecked}. Production leaves it
   * null. A test arms a protocol-parameter rebuild here to show the body supplier must not return a
   * snapshot copied before that rebuild.
   */
  static Runnable forgePackProbe;

  /**
   * Pack the body, then re-judge the packed <b>subset</b> before it is signed — see {@link
   * Mempool#retainForgeable} for what can go wrong and why the held set's own invariants do not
   * carry over to a subset of it.
   *
   * <p>The surviving set is re-packed so {@code rawTxs}/{@code bodySize}/exec-units describe what
   * will actually be signed. A subset of a set that already fit cannot exceed a limit, so that
   * second pass drops nothing further.
   *
   * <p>{@code snapshot} doubles as the recheck's view of "the mempool", so it must hold every held
   * ancestor of every candidate. A pre-filtered list must first pass {@link
   * #withholdDescendantsOfWithheld} (M-FORGEDEP).
   */
  static BlockPacker.Packed<Mempool.Tx> packForForgeRechecked(
      List<Mempool.Tx> snapshot,
      BlockPacker.Limits limits,
      long extraBodyBytes,
      RewardAccountView rewardAccounts,
      Mempool.ForgeValidationState parentState) {
    return packForForgeRechecked(
        snapshot, snapshot, limits, extraBodyBytes, rewardAccounts, parentState);
  }

  static BlockPacker.Packed<Mempool.Tx> packForForgeRechecked(
      List<Mempool.Tx> heldSnapshot,
      List<Mempool.Tx> snapshot,
      BlockPacker.Limits limits,
      long extraBodyBytes,
      RewardAccountView rewardAccounts,
      Mempool.ForgeValidationState parentState) {
    return packForForgeRecheckedReporting(
            heldSnapshot, snapshot, limits, extraBodyBytes, rewardAccounts, parentState)
        .packed();
  }

  /**
   * NDC fix5 (L4/R6): {@link #packForForgeRechecked} that also reports what the pre-sign re-check
   * took out of the packed body.
   *
   * @param packed the body to sign
   * @param droppedByRecheck the ids (top-level and sub-level) of the transactions the packer
   *     selected and {@link Mempool#retainForgeable} then dropped. They are not in {@code packed},
   *     and the EB overflow share is "everything the body did not take", so unless the caller
   *     excludes them (and their descendants) they ride bean's own EB: a certified EB that stock
   *     voters, judging it against the same post-boundary state, refuse.
   */
  record Rechecked(
      BlockPacker.Packed<Mempool.Tx> packed, java.util.Set<BytesKey> droppedByRecheck) {}

  static Rechecked packForForgeRecheckedReporting(
      List<Mempool.Tx> heldSnapshot,
      List<Mempool.Tx> snapshot,
      BlockPacker.Limits limits,
      long extraBodyBytes,
      RewardAccountView rewardAccounts,
      Mempool.ForgeValidationState parentState) {
    return packForForgeRecheckedReporting(
        heldSnapshot,
        snapshot,
        limits,
        extraBodyBytes,
        BlockPacker.BodyFormat.SEGWIT,
        rewardAccounts,
        parentState);
  }

  static Rechecked packForForgeRecheckedReporting(
      List<Mempool.Tx> heldSnapshot,
      List<Mempool.Tx> snapshot,
      BlockPacker.Limits limits,
      long extraBodyBytes,
      BlockPacker.BodyFormat format,
      RewardAccountView rewardAccounts,
      Mempool.ForgeValidationState parentState) {
    return packForForgeRecheckedReporting(
        heldSnapshot, snapshot, limits, extraBodyBytes, format, rewardAccounts, parentState, null);
  }

  /**
   * As above; {@code log} (null = straight to the logger) takes the re-judge's log lines, so a
   * pre-build can record them for the slot instead of emitting them early (E15 a).
   */
  static Rechecked packForForgeRecheckedReporting(
      List<Mempool.Tx> heldSnapshot,
      List<Mempool.Tx> snapshot,
      BlockPacker.Limits limits,
      long extraBodyBytes,
      BlockPacker.BodyFormat format,
      RewardAccountView rewardAccounts,
      Mempool.ForgeValidationState parentState,
      java.util.function.BiConsumer<System.Logger.Level, String> log) {
    Runnable probe = forgePackProbe;
    forgePackProbe = null;
    if (probe != null) {
      probe.run();
    }
    final ForgePhaseTimers.Phases ph = ForgePhaseTimers.current();
    ph.mark("packPre"); // the probe and argument setup
    BlockPacker.Packed<Mempool.Tx> packed =
        packMempoolSnapshotForForge(snapshot, limits, extraBodyBytes, format);
    ph.mark("pack");
    List<Mempool.Tx> forgeable =
        log == null
            ? Mempool.retainForgeable(heldSnapshot, packed.selected(), rewardAccounts, parentState)
            : com.zw3rk.bean.ledger.conway.ForgeRetention.retainForgeable(
                heldSnapshot, packed.selected(), rewardAccounts, parentState, log);
    ph.mark("retainForgeable");
    if (forgeable.size() == packed.selected().size()) {
      return new Rechecked(packed, java.util.Set.of());
    }
    java.util.Set<BytesKey> kept = new java.util.HashSet<>();
    for (Mempool.Tx tx : forgeable) {
      kept.add(BytesKey.of(tx.transaction().txId()));
    }
    java.util.Set<BytesKey> dropped = new java.util.HashSet<>();
    for (Mempool.Tx tx : packed.selected()) {
      if (!kept.contains(BytesKey.of(tx.transaction().txId()))) {
        dropped.add(BytesKey.of(tx.transaction().txId()));
        for (TxLevelProjection.TxLevel level : tx.levels()) {
          dropped.add(BytesKey.of(level.txId()));
        }
      }
    }
    BlockPacker.Packed<Mempool.Tx> repacked =
        packMempoolSnapshotForForge(forgeable, limits, extraBodyBytes, format);
    ph.mark("repack");
    return new Rechecked(repacked, dropped);
  }

  /**
   * NDC fix5 (L4/R6): {@code snapshot} without the transactions whose top-level id is in {@code
   * ids}, order preserved. The same list when {@code ids} is empty.
   */
  static List<Mempool.Tx> excluding(List<Mempool.Tx> snapshot, java.util.Set<BytesKey> ids) {
    if (ids.isEmpty()) {
      return snapshot;
    }
    List<Mempool.Tx> kept = new java.util.ArrayList<>(snapshot.size());
    for (Mempool.Tx tx : snapshot) {
      if (!ids.contains(BytesKey.of(tx.transaction().txId()))) {
        kept.add(tx);
      }
    }
    return kept;
  }

  /**
   * BEAN-AR-20260818-04 — retain only the candidates whose validity interval <b>contains the
   * forging slot</b>.
   *
   * <p>The rule is upstream's {@code inInterval} verbatim (cardano-ledger 9edd1c66, {@code
   * eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:504-509}: {@code bottom <= slot && slot
   * < top}, an absent bound unconstrained), applied at the block's own slot by {@code
   * validateOutsideValidityIntervalUTxO} ({@code
   * eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:175,235-237}), which Conway
   * inherits. It is the same predicate {@code LedgerValidator.requireValidityInterval} enforces on
   * the follow path — so a packed transaction failing it is a block <b>every stock node
   * rejects</b>.
   *
   * <p>Nothing else re-checked it at forge time. The mempool checks the interval at admission and
   * in {@code revalidate}, whose only production callers are block-adoption events: across a quiet
   * window (no block adopted between admission and expiry) nothing prunes, and {@code
   * setCurrentSlot} advances the clock without pruning. A transaction admitted with a short
   * remaining TTL therefore survived into a body signed at a slot past its {@code
   * invalid_hereafter}. bean folds its own block byte-exact (no self phase-1 validation), so the
   * divergence lands silently.
   *
   * <p>Applied to the <b>snapshot before packing</b> rather than to the packed subset, so the
   * packer fills the body with the transactions that are actually forgeable instead of leaving the
   * dropped one's bytes unused; the EB overflow share of the same snapshot is filtered by
   * construction. Drops are logged through the caller's telemetry sink (never inline — T22).
   */
  static List<Mempool.Tx> retainValidAtForgeSlot(
      List<Mempool.Tx> candidates, long slot, ForgeTelemetrySink sink) {
    List<Mempool.Tx> kept = new java.util.ArrayList<>(candidates.size());
    for (Mempool.Tx tx : candidates) {
      Transaction.ValidityInterval violated = null;
      boolean expired = false;
      for (TxLevelProjection.TxLevel level : tx.levels()) {
        Transaction.ValidityInterval interval = level.conway().validityInterval();
        boolean levelTooEarly = interval.start().isPresent() && slot < interval.start().getAsLong();
        boolean levelExpired = interval.end().isPresent() && slot >= interval.end().getAsLong();
        if (levelTooEarly || levelExpired) {
          violated = interval;
          expired = levelExpired;
          break;
        }
      }
      if (violated == null) {
        kept.add(tx);
        continue;
      }
      if (sink != null) {
        String id = HexFormat.of().formatHex(tx.transaction().txId());
        String why =
            expired
                ? "slot " + slot + " >= invalid_hereafter " + violated.end().getAsLong()
                : "slot " + slot + " < invalid_before " + violated.start().getAsLong();
        sink.submit(
            () ->
                LOG.log(
                    System.Logger.Level.WARNING,
                    "⚒️  dropping tx "
                        + id.substring(0, Math.min(12, id.length()))
                        + " before packing: outside its validity interval at the forging slot ("
                        + why
                        + ") — forging it would build a block every node rejects"
                        + " (BEAN-AR-20260818-04)"));
      }
    }
    return kept;
  }

  /**
   * M-FORGEDEP — drop every candidate that spends (or references) an output of a held transaction
   * that is not a candidate, transitively.
   *
   * <p>{@code candidates} is {@code held} after the pre-pack filters (EB reservation, poison bench,
   * {@link #retainValidAtForgeSlot}). Each filter judges one transaction alone, so it can withhold
   * a parent and keep the child that depends on it. The child was admitted against the overlay that
   * <em>included</em> the parent's outputs; without the parent in the body that output exists
   * nowhere, and the block fails {@code BadInputsUTxO} on every stock node. Upstream's input set is
   * {@code spendInputs ∪ collInputs ∪ refInputs} (cardano-ledger {@code a8202cd7f3}, {@code
   * Babbage/Rules/Utxo.hs:388-390}), so a collateral input is the same edge as a spend. {@link
   * Mempool#retainForgeable} cannot see a parent removed before it is called: it tells
   * mempool-produced inputs from chain ones by the list it is given, and a withheld parent is
   * absent from that list. So the withholding is closed here, against the <b>unfiltered</b> held
   * set, before packing and before the EB overflow split.
   *
   * <p>Iterates to a fixpoint, so the result does not depend on arrival order (a re-admitted parent
   * can sit after its child). Order of the survivors is preserved.
   */
  static List<Mempool.Tx> withholdDescendantsOfWithheld(
      List<Mempool.Tx> held, List<Mempool.Tx> candidates, long slot, ForgeTelemetrySink sink) {
    if (candidates.size() == held.size()) {
      return candidates; // a filter of held that dropped nothing withholds nothing
    }
    java.util.Set<BytesKey> withheld = new java.util.HashSet<>();
    for (Mempool.Tx tx : held) {
      withheld.add(BytesKey.of(tx.transaction().txId()));
      for (TxLevelProjection.TxLevel level : tx.levels()) {
        withheld.add(BytesKey.of(level.txId()));
      }
    }
    for (Mempool.Tx tx : candidates) {
      withheld.remove(BytesKey.of(tx.transaction().txId()));
      for (TxLevelProjection.TxLevel level : tx.levels()) {
        withheld.remove(BytesKey.of(level.txId()));
      }
    }
    return withholdDescendantsOf(withheld, candidates, slot, sink);
  }

  /**
   * The fixpoint of {@link #withholdDescendantsOfWithheld}, from an explicit set of withheld ids
   * (top-level and sub-level): drop every candidate that spends, references, or pledges as
   * collateral an output of a withheld id, transitively. NDC fix5 (L4/R6) uses it for the EB
   * overflow, where the withheld set is what the pre-sign re-check took out of the body and NOT
   * "held minus candidates" (the body's own transactions are not in the overflow, and the overflow
   * may spend their outputs). {@code withheld} is consumed.
   */
  static List<Mempool.Tx> withholdDescendantsOf(
      java.util.Set<BytesKey> withheld,
      List<Mempool.Tx> candidates,
      long slot,
      ForgeTelemetrySink sink) {
    if (withheld.isEmpty()) {
      return candidates;
    }
    // Each candidate's dependency input keys (top-level and sub-level spend, reference, and
    // collateral inputs, in traversal order) are captured once up front, so every fixpoint pass
    // probes the live `withheld` set without re-encoding. The set only grows during the fixpoint,
    // so scanning the precomputed keys in order selects the same first withheld parent. Drops are
    // recorded in a parallel boolean array; survivors keep candidate order.
    List<java.util.List<BytesKey>> producers = new java.util.ArrayList<>(candidates.size());
    for (Mempool.Tx tx : candidates) {
      producers.add(dependencyInputKeys(tx));
    }
    boolean[] dropped = new boolean[candidates.size()];
    boolean changed = true;
    while (changed) {
      changed = false;
      for (int i = 0, n = candidates.size(); i < n; i++) {
        if (dropped[i]) {
          continue;
        }
        Mempool.Tx tx = candidates.get(i);
        BytesKey parent = firstWithheldProducer(producers.get(i), withheld);
        if (parent == null) {
          continue;
        }
        dropped[i] = true;
        withheld.add(BytesKey.of(tx.transaction().txId()));
        for (TxLevelProjection.TxLevel level : tx.levels()) {
          withheld.add(BytesKey.of(level.txId()));
        }
        changed = true;
        if (sink != null) {
          String id = HexFormat.of().formatHex(tx.transaction().txId());
          String parentId = parent.toHex();
          sink.submit(
              () ->
                  LOG.log(
                      System.Logger.Level.WARNING,
                      "⚒️  withholding tx "
                          + id.substring(0, 12)
                          + " at slot "
                          + slot
                          + ": it depends on an output of "
                          + parentId.substring(0, 12)
                          + ", which this forge withholds — packing it alone is BadInputsUTxO"
                          + " (M-FORGEDEP)"));
        }
      }
    }
    List<Mempool.Tx> kept = new java.util.ArrayList<>(candidates.size());
    for (int i = 0, n = candidates.size(); i < n; i++) {
      if (!dropped[i]) {
        kept.add(candidates.get(i));
      }
    }
    return kept;
  }

  /**
   * The dependency input keys of {@code tx} (top-level and sub-level spend, reference, and
   * collateral inputs: sub-levels first, then the top-level transaction; spend/reference inputs
   * before collateral inputs), formatted once so fixpoint passes probe the withheld set without
   * re-encoding hex.
   */
  static java.util.List<BytesKey> dependencyInputKeys(Mempool.Tx tx) {
    java.util.List<BytesKey> keys = new java.util.ArrayList<>();
    for (TxLevelProjection.TxLevel level : tx.levels()) {
      collectInputKeys(level.conway(), keys);
    }
    collectInputKeys(tx.transaction(), keys);
    return keys;
  }

  private static String inputRef(Transaction.Input in) {
    return java.util.HexFormat.of().formatHex(in.txIdReadOnly()) + "#" + in.index();
  }

  /** The exact inputs {@code tx} spends at every level (txid#index). */
  static java.util.List<String> spentInputRefs(Mempool.Tx tx) {
    java.util.List<String> refs = new java.util.ArrayList<>();
    for (TxLevelProjection.TxLevel level : tx.levels()) {
      for (Transaction.Input in : level.conway().inputs()) {
        refs.add(inputRef(in));
      }
    }
    for (Transaction.Input in : tx.transaction().inputs()) {
      refs.add(inputRef(in));
    }
    return refs;
  }

  /** The exact inputs {@code tx} only reads at every level: reference inputs and collateral. */
  static java.util.List<String> readOnlyInputRefs(Mempool.Tx tx) {
    java.util.List<String> refs = new java.util.ArrayList<>();
    for (TxLevelProjection.TxLevel level : tx.levels()) {
      collectReadOnlyRefs(level.conway(), refs);
    }
    collectReadOnlyRefs(tx.transaction(), refs);
    return refs;
  }

  private static void collectReadOnlyRefs(Transaction t, java.util.List<String> refs) {
    for (Transaction.Input in : t.referenceInputs()) {
      refs.add(inputRef(in));
    }
    Transaction.Collateral collateral = t.collateral();
    if (collateral != null) {
      for (Transaction.Input in : collateral.inputs()) {
        refs.add(inputRef(in));
      }
    }
  }

  /** The ids a candidate creates: its top-level tx id and its sub-level ids. */
  static java.util.List<BytesKey> producedKeys(Mempool.Tx tx) {
    java.util.List<BytesKey> keys = new java.util.ArrayList<>(1 + tx.levels().size());
    keys.add(BytesKey.of(tx.transaction().txId()));
    for (TxLevelProjection.TxLevel level : tx.levels()) {
      keys.add(BytesKey.of(level.txId()));
    }
    return keys;
  }

  private static void collectInputKeys(Transaction tx, java.util.List<BytesKey> keys) {
    for (Transaction.Input in : tx.readInputs()) {
      keys.add(BytesKey.of(in.txId()));
    }
    Transaction.Collateral collateral = tx.collateral();
    if (collateral != null) {
      for (Transaction.Input in : collateral.inputs()) {
        keys.add(BytesKey.of(in.txId()));
      }
    }
  }

  /** The first of {@code producers} present in {@code withheld}, or {@code null} if none is. */
  private static BytesKey firstWithheldProducer(
      java.util.List<BytesKey> producers, java.util.Set<BytesKey> withheld) {
    for (BytesKey producer : producers) {
      if (withheld.contains(producer)) {
        return producer;
      }
    }
    return null;
  }

  /**
   * FORGE-REFSCRIPT-BUDGET — keep the longest prefix of {@code candidates} whose reference scripts
   * fit the per-block cap, stopping at the first transaction that would exceed it.
   *
   * <p>Upstream's BBODY rejects a block whose transactions resolve more than {@code
   * maxRefScriptSizePerBlock} bytes of reference scripts (cardano-ledger {@code a8202cd7f3}, {@code
   * Conway/Rules/Bbody.hs:323, 339-379}): 1 MiB in Conway, the governed pparam 34 in Dijkstra. The
   * running total is {@link LedgerValidator.BlockRefScriptTally}, the same computation the block
   * rule uses, over the parent UTxO the forge re-checks against: every transaction counts, invalid
   * ones included, and from protocol version 11 an earlier transaction's outputs (or collateral
   * return) resolve for the later ones. Upstream's mempool snapshot also takes a prefix that fits
   * the block's ref-script measure, so a transaction past the cap is left for a later block, not
   * skipped over.
   *
   * <p>Dropping transactions from a candidate list can only lower this total, so the packer and the
   * forge recheck, which select a subset, keep the body within the cap. With no parent UTxO (an
   * unarmed or test mempool) the scripts cannot be resolved and the list is returned unchanged, the
   * posture {@code ForgeRetention} takes for its own parent-state checks.
   */
  static List<Mempool.Tx> retainWithinRefScriptBudget(
      List<Mempool.Tx> candidates,
      int protocolMajor,
      Mempool.ForgeValidationState parentState,
      long slot,
      ForgeTelemetrySink sink) {
    return retainWithinRefScriptBudget(
        candidates, protocolMajor, parentState, slot, sink, new java.util.HashMap<>());
  }

  /**
   * As above, sharing {@code parentOnlyMemo} (sizes of transactions whose inputs all resolve in the
   * parent UTxO, see {@link LedgerValidator.BlockRefScriptTally#sizeOf(Transaction, Map)}) with
   * {@link #retainWithinEbRefScriptBudget} so a build resolves each input once. One memo per body
   * build, one parent state.
   */
  static List<Mempool.Tx> retainWithinRefScriptBudget(
      List<Mempool.Tx> candidates,
      int protocolMajor,
      Mempool.ForgeValidationState parentState,
      long slot,
      ForgeTelemetrySink sink,
      Map<LedgerValidator.BlockRefScriptTally.TxIdKey, Long> parentOnlyMemo) {
    return retainWithinRefScriptBudget(
        candidates, protocolMajor, parentState, slot, sink, parentOnlyMemo, null);
  }

  /**
   * The base a build's per-transaction reference-script facts are measured on, and the {@linkplain
   * Mempool#forgeFactsGeneration() facts generation} read before the build began (plan item 1). A
   * null scope is the flag-off path: every size is measured by this build alone.
   */
  record RefScriptFacts(Object base, long generation) {}

  /** The scope for one build, or null when the flag is off or there is no parent UTxO. */
  private static RefScriptFacts refScriptFacts(
      Mempool mempool, Mempool.ForgeValidationState parentState, long generation) {
    return mempool == null
            || parentState == null
            || parentState.base() == null
            || !ForgeTxFacts.enabled()
        ? null
        : new RefScriptFacts(parentState.base(), generation);
  }

  /** What {@code tx} adds to {@code tally}, from its cached fact when {@code facts} says it may. */
  private static long measureRefScripts(
      LedgerValidator.BlockRefScriptTally tally,
      Mempool.Tx tx,
      Map<LedgerValidator.BlockRefScriptTally.TxIdKey, Long> parentOnlyMemo,
      RefScriptFacts facts) {
    return facts == null
        ? tally.sizeOf(tx.transaction(), parentOnlyMemo)
        : tally.sizeOf(
            tx.transaction(), parentOnlyMemo, tx.forgeFacts(), facts.base(), facts.generation());
  }

  /** As above, with the build's per-transaction facts scope (null = measure afresh). */
  static List<Mempool.Tx> retainWithinRefScriptBudget(
      List<Mempool.Tx> candidates,
      int protocolMajor,
      Mempool.ForgeValidationState parentState,
      long slot,
      ForgeTelemetrySink sink,
      Map<LedgerValidator.BlockRefScriptTally.TxIdKey, Long> parentOnlyMemo,
      RefScriptFacts facts) {
    if (parentState == null || parentState.base() == null) {
      return candidates;
    }
    long cap = LedgerValidator.refScriptSizeCapPerBlock(protocolMajor, parentState.pparams());
    final ForgePhaseTimers.Phases ph = ForgePhaseTimers.current();
    LedgerValidator.BlockRefScriptTally tally =
        new LedgerValidator.BlockRefScriptTally(
            protocolMajor, ph.countingLookup("rb", parentState.base()::get));
    for (int i = 0; i < candidates.size(); i++) {
      Mempool.Tx tx = candidates.get(i);
      ph.walkTx("rb");
      long size = measureRefScripts(tally, tx, parentOnlyMemo, facts);
      if (tally.total() + size > cap) {
        if (sink != null) {
          long total = tally.total();
          int left = candidates.size() - i;
          sink.submit(
              () ->
                  LOG.log(
                      System.Logger.Level.INFO,
                      String.format(
                          "⚒️  slot %d: reference-script budget reached (%d + %d > %d bytes);"
                              + " leaving %d tx(s) for a later block (FORGE-REFSCRIPT-BUDGET)",
                          slot, total, size, cap, left)));
        }
        return candidates.subList(0, i);
      }
      tally.add(tx.transaction(), tx.valid(), size);
    }
    return candidates;
  }

  /**
   * DIJKSTRA-REFSCRIPT-CAPS — keep the longest prefix of the EB overflow share whose reference
   * scripts fit the endorser block's own cap, {@code maxRefScriptSizePerEndorserBlock} (Dijkstra
   * update key 48), and withhold any kept transaction whose parent fell past it (M-FORGEDEP).
   *
   * <p>Upstream's Leios forge partitions one mempool snapshot ({@code partitionMempool}, {@code
   * NodeKernel/Forge.hs:739-751} at ouroboros-consensus {@code 27fa649f}, the {@code
   * prototype-2026w38a} pin): the RB takes the longest prefix within the block capacity, and the EB
   * the longest run of the following transactions within {@code ebCapacityTxMeasure} ({@code
   * Mempool/Impl/Common.hs:597-600}, {@code splitAfterTxSizeOn}). Its reference-script component is
   * {@code ppMaxRefScriptSizePerEndorserBlockL} ({@code Shelley/Ledger/Mempool.hs:858-874}), and a
   * transaction costs its {@code txNonDistinctRefScriptsSize} against the mempool's ledger state,
   * where the earlier transactions' outputs already exist. So the count here starts from the parent
   * UTxO with the RB body applied (its outputs resolve, its bytes do not count) and adds each EB
   * transaction in turn, as {@link LedgerValidator.BlockRefScriptTally} does for a block.
   *
   * <p>{@code cap == Long.MAX_VALUE} (no governed EB cap) or no parent UTxO returns the share
   * unchanged, as {@link #retainWithinRefScriptBudget} does.
   */
  static List<Mempool.Tx> retainWithinEbRefScriptBudget(
      List<Mempool.Tx> overflow,
      List<Mempool.Tx> bodySelected,
      int protocolMajor,
      Mempool.ForgeValidationState parentState,
      long cap,
      long slot,
      ForgeTelemetrySink sink) {
    return retainWithinEbRefScriptBudget(
        overflow,
        bodySelected,
        protocolMajor,
        parentState,
        cap,
        slot,
        sink,
        new java.util.HashMap<>());
  }

  /** As above, sharing the build's {@code parentOnlyMemo} with the RB walk. */
  static List<Mempool.Tx> retainWithinEbRefScriptBudget(
      List<Mempool.Tx> overflow,
      List<Mempool.Tx> bodySelected,
      int protocolMajor,
      Mempool.ForgeValidationState parentState,
      long cap,
      long slot,
      ForgeTelemetrySink sink,
      Map<LedgerValidator.BlockRefScriptTally.TxIdKey, Long> parentOnlyMemo) {
    return retainWithinEbRefScriptBudget(
        overflow, bodySelected, protocolMajor, parentState, cap, slot, sink, parentOnlyMemo, null);
  }

  /** As above, with the build's per-transaction facts scope (null = measure afresh). */
  static List<Mempool.Tx> retainWithinEbRefScriptBudget(
      List<Mempool.Tx> overflow,
      List<Mempool.Tx> bodySelected,
      int protocolMajor,
      Mempool.ForgeValidationState parentState,
      long cap,
      long slot,
      ForgeTelemetrySink sink,
      Map<LedgerValidator.BlockRefScriptTally.TxIdKey, Long> parentOnlyMemo,
      RefScriptFacts facts) {
    if (cap == Long.MAX_VALUE
        || overflow.isEmpty()
        || parentState == null
        || parentState.base() == null) {
      return overflow;
    }
    final ForgePhaseTimers.Phases ph = ForgePhaseTimers.current();
    LedgerValidator.BlockRefScriptTally tally =
        new LedgerValidator.BlockRefScriptTally(
            protocolMajor, ph.countingLookup("eb", parentState.base()::get));
    for (Mempool.Tx tx : bodySelected) {
      ph.walkTx("eb");
      tally.add(tx.transaction(), tx.valid(), measureRefScripts(tally, tx, parentOnlyMemo, facts));
    }
    long used = 0;
    for (int i = 0; i < overflow.size(); i++) {
      Mempool.Tx tx = overflow.get(i);
      ph.walkTx("eb");
      long size = measureRefScripts(tally, tx, parentOnlyMemo, facts);
      if (used + size > cap) {
        if (sink != null) {
          long total = used;
          int left = overflow.size() - i;
          sink.submit(
              () ->
                  LOG.log(
                      System.Logger.Level.INFO,
                      String.format(
                          "🌿 slot %d: EB reference-script budget reached (%d + %d > %d bytes);"
                              + " leaving %d tx(s) for a later EB (DIJKSTRA-REFSCRIPT-CAPS)",
                          slot, total, size, cap, left)));
        }
        return withholdDescendantsOfWithheld(overflow, overflow.subList(0, i), slot, sink);
      }
      used += size;
      tally.add(tx.transaction(), tx.valid(), size);
    }
    return overflow;
  }

  static List<Mempool.Tx> forgeableMempoolSnapshot(
      Mempool mempool, java.util.concurrent.atomic.AtomicBoolean warnedRelaxed) {
    if (mempool == null) {
      return List.of();
    }
    // T22: read the mempool LOCK-FREE for block/EB building. Both the forge-safety gate
    // (isFullValidationEnabled) and the tx-set read (forgeSnapshot) are lock-free volatile reads,
    // so this build-read never takes the mempool monitor and can never starve behind an
    // ingest/diffusion writer holding it for per-tx Ed25519/phase-2 validation — the ~50 tx/s
    // flood that previously wedged the forge. The returned list is an immutable point-in-time
    // snapshot; see Mempool#forgeSnapshot.
    if (!mempool.isFullValidationEnabled()) {
      if (warnedRelaxed == null || warnedRelaxed.compareAndSet(false, true)) {
        LOG.log(
            System.Logger.Level.WARNING,
            "⚒️  WARNING: mempool is not full-validation backed; forging empty block/EB bodies"
                + " until live UTxO + pparams validation is armed");
      }
      return List.of();
    }
    return mempool.forgeSnapshot();
  }

  /**
   * The production forge-body supplier. Its mempool count and body come from one immutable,
   * lock-free snapshot; every log write is submitted to the shared non-blocking telemetry drain.
   */
  static java.util.function.LongFunction<List<RawTx>> productionForgeBodySupplier(
      Mempool mempool,
      java.util.concurrent.atomic.AtomicBoolean warnedRelaxed,
      java.util.function.Supplier<BlockPacker.Limits> liveLimits,
      java.util.function.IntSupplier protocolMajor,
      java.util.function.LongFunction<java.util.Optional<byte[]>> leiosCertSource,
      ReservedTxPredicate reservedTx,
      java.util.concurrent.atomic.AtomicReference<List<Mempool.Tx>> capturedEbOverflow,
      java.util.concurrent.atomic.AtomicReference<ForgeTelemetrySink> telemetry) {
    return productionForgeBodySupplier(
        mempool,
        warnedRelaxed,
        liveLimits,
        protocolMajor,
        leiosCertSource,
        reservedTx,
        capturedEbOverflow,
        telemetry,
        null);
  }

  /**
   * WS76 F5: the members of {@code candidates} the ticked re-judge kept, as it re-judged them
   * (re-decoded and re-shaped for the new epoch), in {@code candidates} order. A dropped
   * transaction stays in the mempool; the next adopted block rebuilds it under the new rules.
   */
  static List<Mempool.Tx> retainRejudged(
      List<Mempool.Tx> candidates,
      List<Mempool.Tx> rejudged,
      long slot,
      int major,
      ForgeTelemetrySink sink) {
    java.util.Map<BytesKey, Mempool.Tx> kept = new java.util.HashMap<>();
    for (Mempool.Tx tx : rejudged) {
      kept.put(BytesKey.of(tx.transaction().txId()), tx);
    }
    List<Mempool.Tx> out = new java.util.ArrayList<>(candidates.size());
    for (Mempool.Tx tx : candidates) {
      Mempool.Tx again = kept.get(BytesKey.of(tx.transaction().txId()));
      if (again != null) {
        out.add(again);
      }
    }
    int dropped = candidates.size() - out.size();
    if (dropped > 0) {
      sink.submit(
          () ->
              LOG.log(
                  System.Logger.Level.INFO,
                  String.format(
                      "⚒️  slot %d opens an epoch under protocol %d: %d held tx(s) the new rules"
                          + " reject are not packed (WS76)",
                      slot, major, dropped)));
    }
    return out;
  }

  /**
   * Opt in to excluding {@link ForgePoisonBench}-benched transactions from forged bodies (and from
   * the EB overflow share, which is carved from the same snapshot). {@code
   * -Dcardano.bean.forge.poisonBench=true}.
   *
   * <p>Default OFF — body selection is byte-for-byte unchanged, the {@code emptyOnUnreconciled}
   * landing pattern. Bench <b>detection</b> (the {@code [forge-poison]} orphan-run alarm and the
   * strike ledger) is always on for a producer; only this forge-side filter is gated. See the
   * 2026-08-28 magic-164 orphan-run RCA: a mempool residue the network refuses re-forged into every
   * non-empty body for 8.5 h with no containment and no alarm.
   */
  static final String POISON_BENCH = "cardano.bean.forge.poisonBench";

  static boolean poisonBenchEnabled() {
    return Boolean.parseBoolean(System.getProperty(POISON_BENCH, "false"));
  }

  /**
   * As above, with the opt-in poison bench consulted per candidate ({@code null} ⇒ no filtering —
   * the default path, byte-for-byte the pre-bench behaviour).
   */
  static java.util.function.LongFunction<List<RawTx>> productionForgeBodySupplier(
      Mempool mempool,
      java.util.concurrent.atomic.AtomicBoolean warnedRelaxed,
      java.util.function.Supplier<BlockPacker.Limits> liveLimits,
      java.util.function.IntSupplier protocolMajor,
      java.util.function.LongFunction<java.util.Optional<byte[]>> leiosCertSource,
      ReservedTxPredicate reservedTx,
      java.util.concurrent.atomic.AtomicReference<List<Mempool.Tx>> capturedEbOverflow,
      java.util.concurrent.atomic.AtomicReference<ForgeTelemetrySink> telemetry,
      ForgePoisonBench poisonBench) {
    return productionForgeBodySupplier(
        mempool,
        warnedRelaxed,
        liveLimits,
        protocolMajor,
        leiosCertSource,
        reservedTx,
        capturedEbOverflow,
        telemetry,
        poisonBench,
        null);
  }

  /**
   * As above, with the EB's reference-script cap in force at a slot ({@code
   * maxRefScriptSizePerEndorserBlock}, {@link #retainWithinEbRefScriptBudget}); {@code null} (no
   * Leios producer) leaves the EB overflow share uncapped.
   */
  static java.util.function.LongFunction<List<RawTx>> productionForgeBodySupplier(
      Mempool mempool,
      java.util.concurrent.atomic.AtomicBoolean warnedRelaxed,
      java.util.function.Supplier<BlockPacker.Limits> liveLimits,
      java.util.function.IntSupplier protocolMajor,
      java.util.function.LongFunction<java.util.Optional<byte[]>> leiosCertSource,
      ReservedTxPredicate reservedTx,
      java.util.concurrent.atomic.AtomicReference<List<Mempool.Tx>> capturedEbOverflow,
      java.util.concurrent.atomic.AtomicReference<ForgeTelemetrySink> telemetry,
      ForgePoisonBench poisonBench,
      java.util.function.LongUnaryOperator ebRefScriptCap) {
    return productionForgeBodySupplier(
        mempool,
        warnedRelaxed,
        liveLimits,
        protocolMajor,
        leiosCertSource,
        reservedTx,
        capturedEbOverflow,
        telemetry,
        poisonBench,
        ebRefScriptCap,
        null);
  }

  /**
   * WS76 F5: as above, with the rules (parameters and protocol major) in force for the epoch of a
   * forging slot ({@link BlockValidator#rulesForSlot}). When they differ from the held set's, the
   * held set is re-judged under them before packing ({@link Mempool#forgeSnapshotUnder}); {@code
   * null} keeps the held set's own rules.
   */
  static java.util.function.LongFunction<List<RawTx>> productionForgeBodySupplier(
      Mempool mempool,
      java.util.concurrent.atomic.AtomicBoolean warnedRelaxed,
      java.util.function.Supplier<BlockPacker.Limits> liveLimits,
      java.util.function.IntSupplier protocolMajor,
      java.util.function.LongFunction<java.util.Optional<byte[]>> leiosCertSource,
      ReservedTxPredicate reservedTx,
      java.util.concurrent.atomic.AtomicReference<List<Mempool.Tx>> capturedEbOverflow,
      java.util.concurrent.atomic.AtomicReference<ForgeTelemetrySink> telemetry,
      ForgePoisonBench poisonBench,
      java.util.function.LongUnaryOperator ebRefScriptCap,
      java.util.function.LongFunction<BlockValidator.Rules> rulesForSlot) {
    return productionForgeBodySupplier(
        mempool,
        warnedRelaxed,
        liveLimits,
        protocolMajor,
        leiosCertSource,
        reservedTx,
        capturedEbOverflow,
        telemetry,
        poisonBench,
        ebRefScriptCap,
        rulesForSlot,
        null);
  }

  /**
   * P2-B: as above, with an optional {@link TickedLedgerView.Source} for speculative {@code TICK}
   * at an epoch boundary. Null keeps the NDC-B22 empty-body rule exactly as before.
   */
  static java.util.function.LongFunction<List<RawTx>> productionForgeBodySupplier(
      Mempool mempool,
      java.util.concurrent.atomic.AtomicBoolean warnedRelaxed,
      java.util.function.Supplier<BlockPacker.Limits> liveLimits,
      java.util.function.IntSupplier protocolMajor,
      java.util.function.LongFunction<java.util.Optional<byte[]>> leiosCertSource,
      ReservedTxPredicate reservedTx,
      java.util.concurrent.atomic.AtomicReference<List<Mempool.Tx>> capturedEbOverflow,
      java.util.concurrent.atomic.AtomicReference<ForgeTelemetrySink> telemetry,
      ForgePoisonBench poisonBench,
      java.util.function.LongUnaryOperator ebRefScriptCap,
      java.util.function.LongFunction<BlockValidator.Rules> rulesForSlot,
      TickedLedgerView.Source tickedSource) {
    BodyBuilder builder =
        forgeBodyBuilder(
            mempool,
            warnedRelaxed,
            liveLimits,
            protocolMajor,
            leiosCertSource,
            reservedTx,
            poisonBench,
            ebRefScriptCap,
            rulesForSlot,
            tickedSource);
    return slot -> builder.build(slot, liveBodyCtx(capturedEbOverflow, telemetry, null));
  }

  /**
   * The collaborators of ONE body computation: where the EB overflow goes, where the telemetry
   * goes, and the {@code prebuilt=} tag of the forge tick line ({@code null} omits the field, which
   * keeps the line byte-for-byte what it was before pre-building existed). A pre-build runs the
   * same computation against a private context and replays it at the slot.
   */
  static final class BodyCtx {
    private final java.util.concurrent.atomic.AtomicReference<List<Mempool.Tx>> ebOut;
    private final ForgeTelemetrySink sink;
    // Not final: a slot-time certifying build is told its pre-build's miss status after creation.
    private java.util.function.Supplier<String> prebuilt;
    // Null for a live (slot-time) build. A pre-build records its effects here instead of having
    // them, and counts refusals into a scratch instance; a hit replays both at the slot.
    private final List<java.util.function.Consumer<ForgeTelemetrySink>> deferred;
    private final Mempool.RegistrationRefusals scratch;
    private boolean aborted;
    // Plan item 3: set only for a speculative build on a pending parent H (null otherwise).
    private com.zw3rk.bean.node.forge.OptimisticSet.Result speculative;
    // Set only for the EB of a certifying RB: the certified closure its candidates are rebased
    // onto (OptimisticSet.rebaseOnto). Such a build packs no RB body; its EB share is the whole
    // rebased snapshot (null otherwise).
    private List<Mempool.Tx> certifiedClosure;
    // Set only with certifiedClosure: that build's budget (ForgeCertifyingEbBudget; 0 = none), the
    // clock reading past which it gives up its EB, the clock, and whether it did.
    private long certifyingBudgetMs;
    private long certifyingDeadlineNanos;
    private java.util.function.LongSupplier nanoClock;
    private boolean overBudget;
    // The transactions the body build selected (set at its end; null if it returned early).
    private List<Mempool.Tx> selected;
    // Set by another thread to make a speculative build stop at its next checkpoint.
    private volatile boolean cancelled;

    void cancel() {
      cancelled = true;
    }

    // A certifying pre-build's cancel signal (its slot was taken meanwhile); null otherwise.
    private java.util.function.BooleanSupplier cancelSignal;

    /**
     * A speculative build that was told to stop, or a certifying pre-build whose slot was taken: it
     * declines at this checkpoint (nothing is cached).
     */
    boolean stopSpeculation() {
      if ((speculative != null && cancelled)
          || (cancelSignal != null && cancelSignal.getAsBoolean())) {
        aborted = true;
        return true;
      }
      return false;
    }

    private BodyCtx(
        java.util.concurrent.atomic.AtomicReference<List<Mempool.Tx>> ebOut,
        ForgeTelemetrySink sink,
        java.util.function.Supplier<String> prebuilt,
        List<java.util.function.Consumer<ForgeTelemetrySink>> deferred,
        Mempool.RegistrationRefusals scratch) {
      this.ebOut = ebOut;
      this.sink = sink;
      this.prebuilt = prebuilt;
      this.deferred = deferred;
      this.scratch = scratch;
    }

    static BodyCtx live(
        java.util.concurrent.atomic.AtomicReference<List<Mempool.Tx>> ebOut,
        ForgeTelemetrySink sink,
        java.util.function.Supplier<String> prebuilt) {
      return new BodyCtx(ebOut, sink, prebuilt, null, null);
    }

    /**
     * A pre-build of the EB a certifying RB announces (the certifying variant): the held set
     * rebased onto {@code closure}, no RB body, every effect deferred to the slot like any
     * pre-build. No budget: it runs off the slot; a build still running at the slot is a miss and
     * the slot builds fresh under the budget.
     */
    static BodyCtx prebuildCertifying(List<Mempool.Tx> closure) {
      return prebuildCertifying(closure, null);
    }

    /** As above, stopping at the next checkpoint once {@code cancelled} says so (may be null). */
    static BodyCtx prebuildCertifying(
        List<Mempool.Tx> closure, java.util.function.BooleanSupplier cancelled) {
      BodyCtx ctx = prebuild();
      ctx.certifiedClosure = List.copyOf(closure);
      ctx.cancelSignal = cancelled;
      return ctx;
    }

    /** Tag this build's tick line with {@code status} (a slot build after a pre-build miss). */
    BodyCtx withPrebuiltStatus(String status) {
      if (status != null) {
        this.prebuilt = () -> status;
      }
      return this;
    }

    static BodyCtx prebuild() {
      java.util.concurrent.atomic.AtomicReference<List<Mempool.Tx>> out =
          new java.util.concurrent.atomic.AtomicReference<>(List.of());
      List<java.util.function.Consumer<ForgeTelemetrySink>> effects = new java.util.ArrayList<>();
      // Replayed only on a hit, so its tick line says so.
      return new BodyCtx(
          out,
          task -> effects.add(s -> s.submit(task)),
          () -> "hit",
          effects,
          new Mempool.RegistrationRefusals());
    }

    /**
     * A live build of the EB a CERTIFYING RB announces: the held set rebased onto {@code closure},
     * no RB body (a certifying RB carries no transactions), so every candidate is the EB's. Its
     * overflow lands in a private holder, never the announce source's per-tick capture.
     */
    static BodyCtx liveCertifying(ForgeTelemetrySink sink, List<Mempool.Tx> closure) {
      return liveCertifying(
          sink, closure, com.zw3rk.bean.node.forge.ForgeCertifyingEbBudget.configuredMs());
    }

    /** As above, giving up the EB once {@code budgetMs} have passed ({@code <= 0}: never). */
    static BodyCtx liveCertifying(
        ForgeTelemetrySink sink, List<Mempool.Tx> closure, long budgetMs) {
      return liveCertifying(sink, closure, budgetMs, System::nanoTime);
    }

    /** As above, reading time from {@code nanoClock} (tests step it). */
    static BodyCtx liveCertifying(
        ForgeTelemetrySink sink,
        List<Mempool.Tx> closure,
        long budgetMs,
        java.util.function.LongSupplier nanoClock) {
      return liveCertifying(sink, closure, budgetMs, nanoClock, 0L);
    }

    /**
     * As above, with {@code spentNanos} of the budget already used before this context exists (the
     * time since the slot start: the certify decision and the closure decode).
     */
    static BodyCtx liveCertifying(
        ForgeTelemetrySink sink,
        List<Mempool.Tx> closure,
        long budgetMs,
        java.util.function.LongSupplier nanoClock,
        long spentNanos) {
      BodyCtx ctx =
          new BodyCtx(
              new java.util.concurrent.atomic.AtomicReference<>(List.of()), sink, null, null, null);
      ctx.certifiedClosure = List.copyOf(closure);
      long budget = com.zw3rk.bean.node.forge.ForgeCertifyingEbBudget.saturate(budgetMs);
      if (budget > 0) {
        // Both terms are below Long.MAX_VALUE / 4: the overflow-tolerant comparison in
        // certifyingOverBudget stays exact.
        long spent = Math.max(0L, Math.min(spentNanos, Long.MAX_VALUE / 4));
        ctx.certifyingBudgetMs = budget;
        ctx.nanoClock = nanoClock;
        ctx.certifyingDeadlineNanos = nanoClock.getAsLong() - spent + budget * 1_000_000L;
      }
      return ctx;
    }

    /**
     * Whether this is a certifying RB's EB build whose budget is spent: it then announces no EB and
     * the RB forges cert-only. Sticky, so every later checkpoint agrees.
     */
    boolean certifyingOverBudget() {
      if (!overBudget
          && certifyingBudgetMs > 0
          && nanoClock.getAsLong() - certifyingDeadlineNanos > 0) {
        overBudget = true;
      }
      return overBudget;
    }

    /** Whether this build packs no RB body (the EB of a certifying RB). */
    boolean ebOnly() {
      return certifiedClosure != null;
    }

    /**
     * {@link #defer} for the NDC-B22 empty-body run state, which describes RB bodies: an EB-only
     * build leaves it alone.
     */
    void deferEmptyBodyState(java.util.function.Consumer<ForgeTelemetrySink> effect) {
      if (!ebOnly()) {
        defer(effect);
      }
    }

    /** A pre-build whose candidates are the optimistic set of the pending parent H (item 3). */
    static BodyCtx prebuildSpeculative(com.zw3rk.bean.node.forge.OptimisticSet.Result optimistic) {
      BodyCtx ctx = prebuild();
      ctx.speculative = optimistic;
      return ctx;
    }

    List<Mempool.Tx> selected() {
      return selected;
    }

    boolean aborted() {
      return aborted;
    }

    boolean live() {
      return deferred == null;
    }

    /** Run {@code effect} now (live) or record it for the slot (pre-build). */
    void defer(java.util.function.Consumer<ForgeTelemetrySink> effect) {
      if (deferred == null) {
        effect.accept(sink);
      } else {
        deferred.add(effect);
      }
    }

    /** A pre-build reached a path with irreversible slot-time effects: cache nothing. */
    void abort() {
      aborted = true;
    }

    java.util.concurrent.atomic.AtomicReference<List<Mempool.Tx>> ebOut() {
      return ebOut;
    }

    ForgeTelemetrySink sink() {
      return sink;
    }

    java.util.function.Supplier<String> prebuilt() {
      return prebuilt;
    }
  }

  /** The body computation, parameterised by its per-call context. */
  @FunctionalInterface
  interface BodyBuilder {
    List<RawTx> build(long slot, BodyCtx ctx);
  }

  private static BodyCtx liveBodyCtx(
      java.util.concurrent.atomic.AtomicReference<List<Mempool.Tx>> capturedEbOverflow,
      java.util.concurrent.atomic.AtomicReference<ForgeTelemetrySink> telemetry,
      java.util.function.Supplier<String> prebuilt) {
    ForgeTelemetrySink configured = telemetry == null ? null : telemetry.get();
    return BodyCtx.live(
        capturedEbOverflow, configured == null ? ForgeTelemetrySink.DIRECT : configured, prebuilt);
  }

  /**
   * The EB share of a CERTIFYING RB at a slot: the held set rebased onto the certified closure
   * (decoded), with no RB body. Same filters and EB caps as any other body build.
   */
  interface CertifyingEb {
    /**
     * The share, its {@link com.zw3rk.bean.node.forge.ForgeCertifyingEbBudget budget} counted from
     * {@code budgetFrom} (null: from now); {@code prebuiltStatus} (may be null) tags the tick line
     * with why the certifying pre-build was not used.
     */
    CertifyingShare share(
        long slot,
        List<Mempool.Tx> certifiedClosure,
        java.time.Instant budgetFrom,
        String prebuiltStatus);

    /** As above, without a pre-build status. */
    default CertifyingShare share(
        long slot, List<Mempool.Tx> certifiedClosure, java.time.Instant budgetFrom) {
      return share(slot, certifiedClosure, budgetFrom, null);
    }

    /** The share's candidates, the budget counted from now. */
    default List<Mempool.Tx> overflowOnto(long slot, List<Mempool.Tx> certifiedClosure) {
      return share(slot, certifiedClosure, null).overflow();
    }

    /**
     * The certifying variant's pre-build: the same build, off the slot, with every effect deferred;
     * null when the slot is not one the builder would pack for (see {@code prebuildCompute}).
     */
    CertifyingPrebuilt prebuild(
        long slot, List<Mempool.Tx> certifiedClosure, java.util.function.BooleanSupplier cancelled);

    /** As above, never cancelled. */
    default CertifyingPrebuilt prebuild(long slot, List<Mempool.Tx> certifiedClosure) {
      return prebuild(slot, certifiedClosure, null);
    }

    /** Apply a used pre-build's deferred effects (refusal counts, then the logged lines) once. */
    void replay(CertifyingPrebuilt built);

    /** The dependency key of the certifying variant at {@code slot}; null when none is trusted. */
    com.zw3rk.bean.node.forge.ForgeBodyKey keyAt(long slot);
  }

  /**
   * A pre-built certifying share: the EB candidates, the effects the build deferred and the
   * refusals it counted. It reserves nothing; the EB is reserved at the slot.
   */
  record CertifyingPrebuilt(
      List<Mempool.Tx> overflow,
      List<java.util.function.Consumer<ForgeTelemetrySink>> effects,
      Mempool.RegistrationRefusals refusals) {}

  /**
   * A certifying RB's EB candidates, and whether the build gave its EB up because the budget was
   * spent (then {@code overflow} is empty).
   */
  record CertifyingShare(List<Mempool.Tx> overflow, boolean budgetCut) {}

  /**
   * The body supplier plus its pre-build cache (the cache is disabled when prebuildMs is 0), and
   * the EB share of a certifying RB ({@code null} when the body has no builder).
   */
  record ForgeBody(
      java.util.function.LongFunction<List<RawTx>> supplier,
      com.zw3rk.bean.node.forge.ForgeBodyPrebuild prebuild,
      com.zw3rk.bean.node.forge.ForgeBodyPrebuild.EbPrebuilder ebPrebuild,
      SpeculativeShadow speculative,
      com.zw3rk.bean.node.forge.PendingParentFeed feed,
      CertifyingEb certifyingEb) {
    ForgeBody(
        java.util.function.LongFunction<List<RawTx>> supplier,
        com.zw3rk.bean.node.forge.ForgeBodyPrebuild prebuild) {
      this(supplier, prebuild, null, null, null, null);
    }

    ForgeBody(
        java.util.function.LongFunction<List<RawTx>> supplier,
        com.zw3rk.bean.node.forge.ForgeBodyPrebuild prebuild,
        com.zw3rk.bean.node.forge.ForgeBodyPrebuild.EbPrebuilder ebPrebuild) {
      this(supplier, prebuild, ebPrebuild, null, null, null);
    }
  }

  /**
   * One live EB-only build for a certifying RB at {@code slot} ({@link BodyCtx#liveCertifying}):
   * the overflow it computed, or empty. The per-tick overflow capture is not touched.
   */
  static List<Mempool.Tx> certifyingEbOverflow(
      BodyBuilder builder,
      long slot,
      List<Mempool.Tx> certifiedClosure,
      java.util.concurrent.atomic.AtomicReference<ForgeTelemetrySink> telemetry) {
    ForgeTelemetrySink configured = telemetry == null ? null : telemetry.get();
    return certifyingEbOverflow(
        builder,
        slot,
        BodyCtx.liveCertifying(
            configured == null ? ForgeTelemetrySink.DIRECT : configured, certifiedClosure));
  }

  /** As above, in a caller-made {@link BodyCtx#liveCertifying} context (tests set its budget). */
  static List<Mempool.Tx> certifyingEbOverflow(BodyBuilder builder, long slot, BodyCtx ctx) {
    return certifyingEbShare(builder, slot, ctx).overflow();
  }

  /** The share built in {@code ctx}, with whether its budget cut it. */
  static CertifyingShare certifyingEbShare(BodyBuilder builder, long slot, BodyCtx ctx) {
    builder.build(slot, ctx);
    List<Mempool.Tx> overflow = ctx.ebOut().get();
    return new CertifyingShare(overflow == null ? List.of() : overflow, ctx.overBudget);
  }

  /**
   * The production certifying share: the configured budget, counted from {@code budgetFrom} (the
   * slot start) on the wall clock, so the certify decision and the closure decode before this
   * build, and a re-forge of the same slot, spend it too. Null counts from now.
   */
  static CertifyingShare certifyingEbShare(
      BodyBuilder builder,
      long slot,
      List<Mempool.Tx> certifiedClosure,
      java.util.concurrent.atomic.AtomicReference<ForgeTelemetrySink> telemetry,
      java.time.Instant budgetFrom) {
    return certifyingEbShare(builder, slot, certifiedClosure, telemetry, budgetFrom, null);
  }

  /** As above, tagging the tick line with {@code prebuiltStatus} (may be null). */
  static CertifyingShare certifyingEbShare(
      BodyBuilder builder,
      long slot,
      List<Mempool.Tx> certifiedClosure,
      java.util.concurrent.atomic.AtomicReference<ForgeTelemetrySink> telemetry,
      java.time.Instant budgetFrom,
      String prebuiltStatus) {
    ForgeTelemetrySink configured = telemetry == null ? null : telemetry.get();
    long spent =
        budgetFrom == null ? 0L : Duration.between(budgetFrom, java.time.Instant.now()).toNanos();
    return certifyingEbShare(
        builder,
        slot,
        BodyCtx.liveCertifying(
                configured == null ? ForgeTelemetrySink.DIRECT : configured,
                certifiedClosure,
                com.zw3rk.bean.node.forge.ForgeCertifyingEbBudget.configuredMs(),
                System::nanoTime,
                spent)
            .withPrebuiltStatus(prebuiltStatus));
  }

  /**
   * The certifying variant's pre-build of {@code slot}: the same gates as {@link #prebuildCompute}
   * (never run early what has slot-time effects), then the EB-only build in a deferring context.
   */
  static CertifyingPrebuilt prebuildCertifyingCompute(
      Mempool mempool,
      BodyBuilder builder,
      long slot,
      List<Mempool.Tx> certifiedClosure,
      java.util.function.BooleanSupplier cancelled) {
    if (mempool == null || !mempool.isFullValidationEnabled() || mempool.forgeRebuildPending()) {
      return null;
    }
    Mempool.ForgeValidationState state = mempool.forgeValidationState(slot);
    if (state != null
        && (Mempool.ledgerBoundaryAhead(state) || Mempool.epochUnknownOnWiredSource(state))) {
      return null;
    }
    BodyCtx ctx = BodyCtx.prebuildCertifying(certifiedClosure, cancelled);
    builder.build(slot, ctx);
    if (ctx.aborted) {
      return null;
    }
    List<Mempool.Tx> overflow = ctx.ebOut().get();
    return new CertifyingPrebuilt(
        overflow == null ? List.of() : overflow, List.copyOf(ctx.deferred), ctx.scratch);
  }

  /**
   * The certifying announce path at {@code slot} (the transactional announce source's certifying
   * half): take the certifying pre-build (may be null), let the Leios service reserve the EB of the
   * share, from the pre-built variant when it is still valid, else built now under the certifying
   * EB budget, and count what was used.
   *
   * <p>The budget counts from {@code slotStart} less what the pending-block and reconcile gates
   * waited in this slot ({@code pendingWait}, {@code reconcileWait}; either may be null): the
   * forge's own work since the slot start, not a gate's deliberate wait.
   */
  static Optional<ForgeLoop.LeiosAnnouncement> reserveCertifyingWithPrebuild(
      long slot,
      byte[] parentHash,
      com.zw3rk.bean.node.leios.LeiosProducerService leios,
      CertifyingEb certifyingEb,
      CertifyingPrebuild certifyingPrebuild,
      Instant slotStart,
      com.zw3rk.bean.node.forge.ForgeSlotWait pendingWait,
      com.zw3rk.bean.node.forge.ForgeSlotWait reconcileWait) {
    final Instant budgetFrom =
        slotStart.plusNanos(
            (pendingWait == null ? 0L : pendingWait.nanosFor(slot))
                + (reconcileWait == null ? 0L : reconcileWait.nanosFor(slot)));
    final CertifyingPrebuild.Take take =
        certifyingPrebuild == null ? null : certifyingPrebuild.take(slot, parentHash);
    final CertifyingPrebuild.Hit hit = take == null ? null : take.hit();
    final boolean[] budgetCut = new boolean[1];
    final boolean[] used = new boolean[1];
    Optional<ForgeLoop.LeiosAnnouncement> reserved =
        leios.reserveCertifyingAnnouncement(
            slot,
            parentHash,
            hit == null ? null : hit.closure(),
            closure -> {
              if (hit != null && closure == hit.closure().decoded()) {
                // The pre-built variant: same key, parent and closure bytes.
                used[0] = true;
                certifyingEb.replay(hit.built());
                return hit.built().overflow();
              }
              CertifyingShare share =
                  certifyingEb.share(
                      slot,
                      closure,
                      budgetFrom,
                      take == null ? null : hit != null ? "miss(closure)" : take.status());
              budgetCut[0] = share.budgetCut();
              return share.overflow();
            },
            () -> budgetCut[0]);
    if (certifyingPrebuild != null) {
      certifyingPrebuild.noteOutcome(
          used[0] ? "hit" : hit != null ? "miss(closure)" : take.status());
    }
    return reserved;
  }

  /** Apply {@code built}'s deferred effects through {@code telemetry}, refusals first. */
  static void replayCertifying(
      Mempool mempool,
      CertifyingPrebuilt built,
      java.util.concurrent.atomic.AtomicReference<ForgeTelemetrySink> telemetry) {
    ForgeTelemetrySink configured = telemetry == null ? null : telemetry.get();
    ForgeTelemetrySink sink = configured == null ? ForgeTelemetrySink.DIRECT : configured;
    if (mempool != null) {
      mempool.registrationRefusals().addAll(built.refusals());
    }
    for (java.util.function.Consumer<ForgeTelemetrySink> effect : built.effects()) {
      effect.accept(sink);
    }
  }

  /**
   * The production forge-body supplier with pre-building. {@code prebuild().prebuild(slot)} runs
   * the body computation for a known upcoming leader slot ahead of its boundary; {@code supplier}
   * then returns that body at the slot when {@link com.zw3rk.bean.node.forge.ForgeBodyKey} still
   * matches and otherwise computes fresh, exactly as {@link #productionForgeBodySupplier}. With
   * {@code prebuildMs <= 0} it IS that supplier. A poison bench does not disable the pre-build:
   * {@code isBenched} is judged at the target slot the pre-build already receives, and the bench's
   * mutation generation is part of the key, so a verdict that landed since is a {@code
   * miss(bench)}.
   */
  static ForgeBody productionForgeBody(
      Mempool mempool,
      java.util.concurrent.atomic.AtomicBoolean warnedRelaxed,
      java.util.function.Supplier<BlockPacker.Limits> liveLimits,
      java.util.function.IntSupplier protocolMajor,
      java.util.function.LongFunction<java.util.Optional<byte[]>> leiosCertSource,
      ReservedTxPredicate reservedTx,
      java.util.concurrent.atomic.AtomicReference<List<Mempool.Tx>> capturedEbOverflow,
      java.util.concurrent.atomic.AtomicReference<ForgeTelemetrySink> telemetry,
      ForgePoisonBench poisonBench,
      java.util.function.LongUnaryOperator ebRefScriptCap,
      java.util.function.LongFunction<BlockValidator.Rules> rulesForSlot,
      java.util.function.Supplier<String> tipId,
      java.util.function.Supplier<Object> reservationToken,
      long prebuildMs,
      com.zw3rk.bean.node.forge.ForgeBodyPrebuild.Stats stats) {
    return productionForgeBody(
        mempool,
        warnedRelaxed,
        liveLimits,
        protocolMajor,
        leiosCertSource,
        reservedTx,
        capturedEbOverflow,
        telemetry,
        poisonBench,
        ebRefScriptCap,
        rulesForSlot,
        tipId,
        reservationToken,
        prebuildMs,
        stats,
        null);
  }

  /**
   * As above, additionally pre-building the Endorser Block when {@code ebPrebuilder} is non-null
   * (plan item 2, {@code -Dcardano.bean.forge.prebuildEb}). The prepared EB rides in the cached
   * {@link com.zw3rk.bean.node.forge.ForgeBodyPrebuild.Built}; on a hit it is delivered to the
   * announce path, which still re-proves it under the notifier monitor. A null builder is today's
   * path exactly.
   */
  static ForgeBody productionForgeBody(
      Mempool mempool,
      java.util.concurrent.atomic.AtomicBoolean warnedRelaxed,
      java.util.function.Supplier<BlockPacker.Limits> liveLimits,
      java.util.function.IntSupplier protocolMajor,
      java.util.function.LongFunction<java.util.Optional<byte[]>> leiosCertSource,
      ReservedTxPredicate reservedTx,
      java.util.concurrent.atomic.AtomicReference<List<Mempool.Tx>> capturedEbOverflow,
      java.util.concurrent.atomic.AtomicReference<ForgeTelemetrySink> telemetry,
      ForgePoisonBench poisonBench,
      java.util.function.LongUnaryOperator ebRefScriptCap,
      java.util.function.LongFunction<BlockValidator.Rules> rulesForSlot,
      java.util.function.Supplier<String> tipId,
      java.util.function.Supplier<Object> reservationToken,
      long prebuildMs,
      com.zw3rk.bean.node.forge.ForgeBodyPrebuild.Stats stats,
      com.zw3rk.bean.node.forge.ForgeBodyPrebuild.EbPrebuilder ebPrebuilder) {
    return productionForgeBody(
        mempool,
        warnedRelaxed,
        liveLimits,
        protocolMajor,
        leiosCertSource,
        reservedTx,
        capturedEbOverflow,
        telemetry,
        poisonBench,
        ebRefScriptCap,
        rulesForSlot,
        tipId,
        reservationToken,
        prebuildMs,
        stats,
        ebPrebuilder,
        null);
  }

  /**
   * As above, running the pre-build on {@code prebuildRunner} instead of the worker thread (tests
   * pass a same-thread executor so the trigger instant is deterministic; null keeps the worker).
   * With a runner the re-arm has no watcher thread: the test drives it with {@code pumpRearm()}.
   */
  static ForgeBody productionForgeBody(
      Mempool mempool,
      java.util.concurrent.atomic.AtomicBoolean warnedRelaxed,
      java.util.function.Supplier<BlockPacker.Limits> liveLimits,
      java.util.function.IntSupplier protocolMajor,
      java.util.function.LongFunction<java.util.Optional<byte[]>> leiosCertSource,
      ReservedTxPredicate reservedTx,
      java.util.concurrent.atomic.AtomicReference<List<Mempool.Tx>> capturedEbOverflow,
      java.util.concurrent.atomic.AtomicReference<ForgeTelemetrySink> telemetry,
      ForgePoisonBench poisonBench,
      java.util.function.LongUnaryOperator ebRefScriptCap,
      java.util.function.LongFunction<BlockValidator.Rules> rulesForSlot,
      java.util.function.Supplier<String> tipId,
      java.util.function.Supplier<Object> reservationToken,
      long prebuildMs,
      com.zw3rk.bean.node.forge.ForgeBodyPrebuild.Stats stats,
      com.zw3rk.bean.node.forge.ForgeBodyPrebuild.EbPrebuilder ebPrebuilder,
      java.util.concurrent.Executor prebuildRunner) {
    return productionForgeBody(
        mempool,
        warnedRelaxed,
        liveLimits,
        protocolMajor,
        leiosCertSource,
        reservedTx,
        capturedEbOverflow,
        telemetry,
        poisonBench,
        ebRefScriptCap,
        rulesForSlot,
        tipId,
        reservationToken,
        prebuildMs,
        stats,
        ebPrebuilder,
        prebuildRunner,
        null,
        null);
  }

  /**
   * As above, with {@code sharedPrebuild} (ZD180): the pre-build another pool of this producer
   * already owns. The pre-build trigger arms only the first elected pool, but the forger is the
   * first pool that SUCCEEDS; a body is pool-independent (only the header differs), so every pool
   * of a producer reads one cache, keyed by {@link com.zw3rk.bean.node.forge.ForgeBodyKey} (slot,
   * tip, mempool point, ...), and a failure of the first pool no longer forfeits the pre-build.
   * This pool still has its own supplier, EB holder and telemetry; it adds no re-arm watcher and no
   * speculative shadow (the owner has them). Null builds a private pre-build, exactly as before.
   */
  static ForgeBody productionForgeBody(
      Mempool mempool,
      java.util.concurrent.atomic.AtomicBoolean warnedRelaxed,
      java.util.function.Supplier<BlockPacker.Limits> liveLimits,
      java.util.function.IntSupplier protocolMajor,
      java.util.function.LongFunction<java.util.Optional<byte[]>> leiosCertSource,
      ReservedTxPredicate reservedTx,
      java.util.concurrent.atomic.AtomicReference<List<Mempool.Tx>> capturedEbOverflow,
      java.util.concurrent.atomic.AtomicReference<ForgeTelemetrySink> telemetry,
      ForgePoisonBench poisonBench,
      java.util.function.LongUnaryOperator ebRefScriptCap,
      java.util.function.LongFunction<BlockValidator.Rules> rulesForSlot,
      java.util.function.Supplier<String> tipId,
      java.util.function.Supplier<Object> reservationToken,
      long prebuildMs,
      com.zw3rk.bean.node.forge.ForgeBodyPrebuild.Stats stats,
      com.zw3rk.bean.node.forge.ForgeBodyPrebuild.EbPrebuilder ebPrebuilder,
      java.util.concurrent.Executor prebuildRunner,
      com.zw3rk.bean.node.forge.ForgeBodyPrebuild sharedPrebuild) {
    return productionForgeBody(
        mempool,
        warnedRelaxed,
        liveLimits,
        protocolMajor,
        leiosCertSource,
        reservedTx,
        capturedEbOverflow,
        telemetry,
        poisonBench,
        ebRefScriptCap,
        rulesForSlot,
        tipId,
        reservationToken,
        prebuildMs,
        stats,
        ebPrebuilder,
        prebuildRunner,
        sharedPrebuild,
        null);
  }

  /**
   * As above, with {@code sharedShadow}: the speculative shadow the first pool owns. The shadow is
   * armed by the shared pre-build for EVERY pool's leader slot, so it must be resolved by the pool
   * that forges that slot: this pool wraps its supplier with {@code cancel()} and {@code
   * atSlot(...)} on the shared shadow, over its own EB overflow, and builds no second shadow.
   */
  static ForgeBody productionForgeBody(
      Mempool mempool,
      java.util.concurrent.atomic.AtomicBoolean warnedRelaxed,
      java.util.function.Supplier<BlockPacker.Limits> liveLimits,
      java.util.function.IntSupplier protocolMajor,
      java.util.function.LongFunction<java.util.Optional<byte[]>> leiosCertSource,
      ReservedTxPredicate reservedTx,
      java.util.concurrent.atomic.AtomicReference<List<Mempool.Tx>> capturedEbOverflow,
      java.util.concurrent.atomic.AtomicReference<ForgeTelemetrySink> telemetry,
      ForgePoisonBench poisonBench,
      java.util.function.LongUnaryOperator ebRefScriptCap,
      java.util.function.LongFunction<BlockValidator.Rules> rulesForSlot,
      java.util.function.Supplier<String> tipId,
      java.util.function.Supplier<Object> reservationToken,
      long prebuildMs,
      com.zw3rk.bean.node.forge.ForgeBodyPrebuild.Stats stats,
      com.zw3rk.bean.node.forge.ForgeBodyPrebuild.EbPrebuilder ebPrebuilder,
      java.util.concurrent.Executor prebuildRunner,
      com.zw3rk.bean.node.forge.ForgeBodyPrebuild sharedPrebuild,
      SpeculativeShadow sharedShadow) {
    return productionForgeBody(
        mempool,
        warnedRelaxed,
        liveLimits,
        protocolMajor,
        leiosCertSource,
        reservedTx,
        capturedEbOverflow,
        telemetry,
        poisonBench,
        ebRefScriptCap,
        rulesForSlot,
        tipId,
        reservationToken,
        prebuildMs,
        stats,
        ebPrebuilder,
        prebuildRunner,
        sharedPrebuild,
        sharedShadow,
        null);
  }

  /**
   * P2-B: as above, with an optional {@link TickedLedgerView.Source} for speculative {@code TICK}
   * at an epoch boundary.
   */
  static ForgeBody productionForgeBody(
      Mempool mempool,
      java.util.concurrent.atomic.AtomicBoolean warnedRelaxed,
      java.util.function.Supplier<BlockPacker.Limits> liveLimits,
      java.util.function.IntSupplier protocolMajor,
      java.util.function.LongFunction<java.util.Optional<byte[]>> leiosCertSource,
      ReservedTxPredicate reservedTx,
      java.util.concurrent.atomic.AtomicReference<List<Mempool.Tx>> capturedEbOverflow,
      java.util.concurrent.atomic.AtomicReference<ForgeTelemetrySink> telemetry,
      ForgePoisonBench poisonBench,
      java.util.function.LongUnaryOperator ebRefScriptCap,
      java.util.function.LongFunction<BlockValidator.Rules> rulesForSlot,
      java.util.function.Supplier<String> tipId,
      java.util.function.Supplier<Object> reservationToken,
      long prebuildMs,
      com.zw3rk.bean.node.forge.ForgeBodyPrebuild.Stats stats,
      com.zw3rk.bean.node.forge.ForgeBodyPrebuild.EbPrebuilder ebPrebuilder,
      java.util.concurrent.Executor prebuildRunner,
      com.zw3rk.bean.node.forge.ForgeBodyPrebuild sharedPrebuild,
      SpeculativeShadow sharedShadow,
      TickedLedgerView.Source tickedSource) {
    BodyBuilder builder =
        forgeBodyBuilder(
            mempool,
            warnedRelaxed,
            liveLimits,
            protocolMajor,
            leiosCertSource,
            reservedTx,
            poisonBench,
            ebRefScriptCap,
            rulesForSlot,
            tickedSource);
    final boolean shared = sharedPrebuild != null;
    boolean on = prebuildMs > 0 && mempool != null;
    com.zw3rk.bean.node.forge.ForgeBodyPrebuild prebuild =
        shared
            ? sharedPrebuild
            : new com.zw3rk.bean.node.forge.ForgeBodyPrebuild(
                on ? prebuildMs : 0L,
                slot ->
                    forgeBodyKey(
                        mempool,
                        liveLimits,
                        protocolMajor,
                        leiosCertSource,
                        ebRefScriptCap,
                        tipId,
                        reservationToken,
                        poisonBench,
                        slot),
                slot -> prebuildCompute(mempool, builder, slot, ebPrebuilder),
                stats,
                prebuildRunner);
    if (on && !shared) {
      // Item 4a: the re-arm blocks on the same reconcile signal the pending-block wait uses.
      prebuild.armRearm(
          new com.zw3rk.bean.node.forge.ForgeBodyPrebuild.RearmSignal() {
            @Override
            public long version() {
              return mempool.revalidatedVersion();
            }

            @Override
            public void await(long lastSeen, Duration timeout) {
              mempool.awaitRevalidatedChange(lastSeen, timeout);
            }
          });
    }
    // Item 3, shadow only: the speculative build on the pending parent. Off unless the property
    // says shadow (or on, which is not wired to forge and so also only compares).
    final SpeculativeShadow.Mode specMode =
        mempool == null || shared ? SpeculativeShadow.Mode.OFF : SpeculativeShadow.configuredMode();
    final boolean ownsShadow = sharedShadow == null && specMode != SpeculativeShadow.Mode.OFF;
    final SpeculativeShadow shadow =
        sharedShadow != null
            ? sharedShadow
            : specMode == SpeculativeShadow.Mode.OFF
                ? null
                : new SpeculativeShadow(
                    specMode,
                    mempool,
                    builder,
                    slot ->
                        forgeBodyKey(
                            mempool,
                            liveLimits,
                            protocolMajor,
                            leiosCertSource,
                            ebRefScriptCap,
                            tipId,
                            reservationToken,
                            poisonBench,
                            slot),
                    tipId,
                    ebPrebuilder,
                    SPECULATIVE_STATS,
                    prebuild::submitSpeculative, // M1: the pool's shared pre-build executor
                    null,
                    com.zw3rk.bean.node.forge.PendingParentFeed.shared());
    final com.zw3rk.bean.node.forge.PendingParentFeed feed =
        !ownsShadow ? null : com.zw3rk.bean.node.forge.PendingParentFeed.shared();
    if (ownsShadow) {
      // The follow paths offer into the shared feed; the pre-build arms the slot, after the plain
      // pre-build was requested.
      feed.attachProducer();
      prebuild.onArm(shadow::arm);
      prebuild.onPlainRequest(shadow::cancel);
      prebuild.onClose(shadow::close);
    }
    java.util.function.LongFunction<List<RawTx>> realSupplier =
        slot -> {
          if (!prebuild.enabled()) {
            return builder.build(slot, liveBodyCtx(capturedEbOverflow, telemetry, null));
          }
          com.zw3rk.bean.node.forge.ForgeBodyPrebuild.Take take = prebuild.take(slot);
          com.zw3rk.bean.node.forge.ForgeBodyPrebuild.Built built = take.built();
          if (ebPrebuilder != null) {
            // Only a hit carries a prepared EB; any other forge clears a stale one.
            ebPrebuilder.deliver(built == null ? null : built.preparedEb());
          }
          if (built == null) {
            return builder.build(slot, liveBodyCtx(capturedEbOverflow, telemetry, take::status));
          }
          // Hit: the body was packed for exactly this slot, tip and mempool point. Publish its EB
          // overflow for the announce source and replay the telemetry it deferred (the tick line
          // carries prebuilt=hit).
          capturedEbOverflow.set(built.ebOverflow());
          ForgeTelemetrySink configured = telemetry == null ? null : telemetry.get();
          ForgeTelemetrySink sink = configured == null ? ForgeTelemetrySink.DIRECT : configured;
          // The effects the computation would have had at the slot, once: the refusal counts first
          // (the tick line reads them), then the logs, flags and tick line in their original order.
          mempool.registrationRefusals().addAll(built.refusalsDelta());
          for (java.util.function.Consumer<ForgeTelemetrySink> effect : built.effects()) {
            effect.accept(sink);
          }
          return built.txs();
        };
    java.util.function.LongFunction<List<RawTx>> supplier =
        shadow == null
            ? realSupplier
            : slot -> {
              // The real body is computed and returned untouched; the shadow only observes it.
              shadow.cancel(); // the slot is here: a speculative build in flight yields
              List<RawTx> real = realSupplier.apply(slot);
              shadow.atSlot(
                  slot, tipId == null ? null : tipId.get(), real, capturedEbOverflow.get());
              return real;
            };
    final java.util.function.LongFunction<com.zw3rk.bean.node.forge.ForgeBodyKey> keyOf =
        slot ->
            forgeBodyKey(
                mempool,
                liveLimits,
                protocolMajor,
                leiosCertSource,
                ebRefScriptCap,
                tipId,
                reservationToken,
                poisonBench,
                slot);
    final CertifyingEb certifying =
        new CertifyingEb() {
          @Override
          public CertifyingShare share(
              long slot,
              List<Mempool.Tx> closure,
              java.time.Instant budgetFrom,
              String prebuiltStatus) {
            return certifyingEbShare(builder, slot, closure, telemetry, budgetFrom, prebuiltStatus);
          }

          @Override
          public CertifyingPrebuilt prebuild(
              long slot, List<Mempool.Tx> closure, java.util.function.BooleanSupplier cancelled) {
            return prebuildCertifyingCompute(mempool, builder, slot, closure, cancelled);
          }

          @Override
          public void replay(CertifyingPrebuilt built) {
            replayCertifying(mempool, built, telemetry);
          }

          @Override
          public com.zw3rk.bean.node.forge.ForgeBodyKey keyAt(long slot) {
            com.zw3rk.bean.node.forge.ForgeBodyKey key = mempool == null ? null : keyOf.apply(slot);
            return key == null ? null : key.forEbOnly();
          }
        };
    return new ForgeBody(supplier, prebuild, ebPrebuilder, shadow, feed, certifying);
  }

  /**
   * The certifying variant's low-priority pre-build worker for a producer, or null when the plain
   * pre-build is off, no EB builder is wired, or it is not configured.
   */
  private static CertifyingPrebuild newCertifyingPrebuild(
      CertifyingEb certifyingEb,
      com.zw3rk.bean.node.forge.ForgeBodyPrebuild prebuild,
      ChainDb chainDb,
      com.zw3rk.bean.node.leios.LeiosProducerService leiosService) {
    if (certifyingEb == null || !prebuild.enabled() || !CertifyingPrebuild.configured()) {
      return null;
    }
    return new CertifyingPrebuild(
        certifyingEb,
        new CertifyingPrebuild.Source() {
          @Override
          public CertifyingPrebuild.Candidate candidate(long slot) {
            Optional<StoredBlock> tip = chainDb.tip();
            if (tip.isEmpty()) {
              return CertifyingPrebuild.Candidate.skip("no tip");
            }
            byte[] parent = tip.get().hash();
            String why = leiosService.certifyAheadReason(slot, parent, tip.get().slotNo());
            return why == null
                ? new CertifyingPrebuild.Candidate(parent, null)
                : CertifyingPrebuild.Candidate.skip(why);
          }

          @Override
          public com.zw3rk.bean.node.leios.LeiosProducerService.PreparedClosure decode(
              byte[] parentHash) {
            return leiosService.prepareCertifyingClosure(parentHash);
          }
        },
        prebuild.prebuildMs(),
        null,
        CertifyingPrebuild.STATS);
  }

  /**
   * The pre-build of {@code slot}: the same builder, against a private overflow holder and a
   * buffering sink, or null when the slot is one the builder would not pack an ordinary body for
   * (unarmed, rebuild owed, epoch-boundary or unknown-epoch empty body). Those paths touch counters
   * and one-shot warnings that belong to the slot-time decision, so they are never run early.
   */
  private static com.zw3rk.bean.node.forge.ForgeBodyPrebuild.Built prebuildCompute(
      Mempool mempool,
      BodyBuilder builder,
      long slot,
      com.zw3rk.bean.node.forge.ForgeBodyPrebuild.EbPrebuilder ebPrebuilder) {
    if (!mempool.isFullValidationEnabled() || mempool.forgeRebuildPending()) {
      return null;
    }
    Mempool.ForgeValidationState state = mempool.forgeValidationState(slot);
    if (state != null
        && (Mempool.ledgerBoundaryAhead(state) || Mempool.epochUnknownOnWiredSource(state))) {
      return null;
    }
    if (mempool.forgeSnapshot().isEmpty()) {
      return null; // E15 (b): nothing held, so nothing worth caching; the slot builds its own
    }
    BodyCtx ctx = BodyCtx.prebuild();
    List<RawTx> txs = builder.build(slot, ctx);
    if (ctx.aborted) {
      return null;
    }
    List<Mempool.Tx> ebOverflow = ctx.ebOut().get();
    // Item 2: the EB is a pure function of the overflow just computed, so build it now, unreserved.
    Object preparedEb =
        ebPrebuilder == null || ebOverflow == null || ebOverflow.isEmpty()
            ? null
            : ebPrebuilder.prepare(slot, ebOverflow);
    return new com.zw3rk.bean.node.forge.ForgeBodyPrebuild.Built(
        txs, ebOverflow, List.copyOf(ctx.deferred), ctx.scratch, preparedEb);
  }

  /** The dependency key of a body for {@code slot} as of now; null while no key can be trusted. */
  private static com.zw3rk.bean.node.forge.ForgeBodyKey forgeBodyKey(
      Mempool mempool,
      java.util.function.Supplier<BlockPacker.Limits> liveLimits,
      java.util.function.IntSupplier protocolMajor,
      java.util.function.LongFunction<java.util.Optional<byte[]>> leiosCertSource,
      java.util.function.LongUnaryOperator ebRefScriptCap,
      java.util.function.Supplier<String> tipId,
      java.util.function.Supplier<Object> reservationToken,
      ForgePoisonBench poisonBench,
      long slot) {
    if (mempool.forgeRebuildPending()) {
      return null;
    }
    String tip = tipId == null ? null : tipId.get();
    if (tip == null) {
      return null;
    }
    int major = protocolMajor.getAsInt();
    if (major == ForgeProtocolMajorSource.UNAVAILABLE) {
      // T3: no protocol major was ever read, so no body can be keyed (the forge refuses).
      return null;
    }
    LedgerPoint reconciled = mempool.revalidatedAt();
    Mempool.ForgeValidationState state = mempool.forgeValidationState(slot);
    return new com.zw3rk.bean.node.forge.ForgeBodyKey(
        slot,
        tip,
        reconciled == null
            ? "none"
            : reconciled.slot() + ":" + HexFormat.of().formatHex(reconciled.hash()),
        mempool.publishGeneration(),
        mempool.forgeViewEpoch(),
        mempool.forgeSourcesGeneration(),
        state == null ? -1L : state.ledgerEpoch(),
        state == null ? -1L : state.ratifyEnteredEpoch(),
        major,
        state == null ? null : state.pparams(),
        liveLimits.get(),
        extraBodyBytesForForge(forgeEraMajor(major, state), leiosCertSource, slot),
        ebRefScriptCap == null ? -1L : ebRefScriptCap.applyAsLong(slot),
        new com.zw3rk.bean.node.forge.ForgeBodyKey.Ident(
            reservationToken == null ? null : reservationToken.get()),
        poisonBench == null ? 0L : poisonBench.generation());
  }

  /**
   * P2-B: the outcome of a successful speculative {@code TICK}: the parent state ticked across the
   * boundary, the candidates with governance transactions (and their descendants) withheld, and the
   * reward-account view the re-check packs against.
   */
  record SpeculativeTickOutcome(
      Mempool.ForgeValidationState parentState,
      List<Mempool.Tx> forgeSnapshot,
      RewardAccountView rewardAccounts) {}

  /**
   * P2-B: attempt a speculative {@code TICK} for {@code slot}. Returns null when any check fails
   * (the caller falls through to the exact NDC-B22 empty-body path): the source is empty, the view
   * is for another epoch, or the boundary carries governance inputs without an outcome. Never
   * weakens a ledger check: governance proposals, votes and governance/DRep/committee certificates
   * are withheld (the view carries no ticked {@code GovState}), with their UTxO descendants.
   */
  static SpeculativeTickOutcome trySpeculativeTick(
      long slot,
      List<Mempool.Tx> forgeSnapshot,
      Mempool.ForgeValidationState parentState,
      TickedLedgerView.Source tickedSource,
      java.util.function.LongFunction<BlockValidator.Rules> rulesForSlot,
      int major) {
    try {
      java.util.List<Transaction> txs = new java.util.ArrayList<>(forgeSnapshot.size());
      java.util.Set<String> seenIds = new java.util.HashSet<>();
      for (Mempool.Tx mt : forgeSnapshot) {
        for (com.zw3rk.bean.ledger.conway.TxLevelProjection.TxLevel level : mt.levels()) {
          Transaction levelTx = level.conway();
          String id = HexFormat.of().formatHex(levelTx.txId());
          if (seenIds.add(id)) {
            txs.add(levelTx);
          }
        }
        Transaction top = mt.transaction();
        String topId = HexFormat.of().formatHex(top.txId());
        if (seenIds.add(topId)) {
          txs.add(top);
        }
      }
      java.util.Set<Credential> withdrawing = new java.util.LinkedHashSet<>();
      java.util.List<TickedLedgerView.VrfQuery> vrfQueries = new java.util.ArrayList<>();
      java.util.List<TickedLedgerView.BlsQuery> blsQueries = new java.util.ArrayList<>();
      for (Transaction tx : txs) {
        for (Transaction.Withdrawal w : tx.withdrawalEntries()) {
          Credential c = Addresses.rewardAccountCredential(w.rewardAccount());
          if (c != null) {
            withdrawing.add(c);
          }
        }
        for (Transaction.DirectDeposit deposit : tx.directDeposits()) {
          Credential c = Addresses.rewardAccountCredential(deposit.rewardAccount());
          if (c != null) {
            withdrawing.add(c);
          }
        }
        withdrawing.addAll(tx.accountReads());
        for (Cert cert : tx.certificates().certs()) {
          if (cert instanceof Cert.PoolRegister registration) {
            vrfQueries.add(
                new TickedLedgerView.VrfQuery(
                    HexFormat.of().formatHex(registration.vrfKeyHash()),
                    HexFormat.of().formatHex(registration.poolId())));
            TickedLedgerView.blsQueryFor(registration).ifPresent(blsQueries::add);
          }
        }
      }
      java.util.Set<Credential> certCredentials = CertStateSource.credentialsFor(txs);
      java.util.Set<String> poolIds = CertStateSource.poolIdsFor(txs);
      BlockValidator.Rules tickedRules = rulesForSlot == null ? null : rulesForSlot.apply(slot);
      int effectiveMajor = tickedRules != null ? tickedRules.major() : major;
      boolean dijkstraBlock = effectiveMajor >= 12;
      java.util.Optional<TickedLedgerView> opt =
          tickedSource.tickedView(
              new TickedLedgerView.Request(
                  slot,
                  dijkstraBlock,
                  withdrawing,
                  certCredentials,
                  poolIds,
                  vrfQueries,
                  blsQueries,
                  List.of()));
      if (opt.isEmpty()) {
        return null;
      }
      TickedLedgerView view = opt.get();
      if (view.epoch() != parentState.forgeEpoch()
          || (view.governanceInputs() && !view.governanceOutcome())) {
        return null;
      }
      Mempool.ForgeValidationState tickedState = parentState.atTickedBoundary(view);
      java.util.List<Mempool.Tx> withheld = new java.util.ArrayList<>();
      java.util.List<Mempool.Tx> safe = new java.util.ArrayList<>(forgeSnapshot.size());
      for (Mempool.Tx mt : forgeSnapshot) {
        if (carriesGovernanceForSpeculativeTick(mt)) {
          withheld.add(mt);
        } else {
          safe.add(mt);
        }
      }
      java.util.List<Mempool.Tx> filtered =
          withheld.isEmpty()
              ? safe
              : withholdDescendantsOfWithheld(withheld, safe, slot, ForgeTelemetrySink.DIRECT);
      return new SpeculativeTickOutcome(
          tickedState, List.copyOf(filtered), fixedRewardAccounts(view.accounts()));
    } catch (RuntimeException failed) {
      return null;
    }
  }

  /**
   * P2-B: whether {@code mt} carries anything the ticked view cannot judge: a governance vote or
   * proposal, or a governance/DRep/committee certificate. The view carries no ticked {@code
   * GovState}, so these are conservatively withheld (never weakened). Transfers, withdrawals, stake
   * registration/de-registration/delegation and pool registration/retirement all pack.
   */
  static boolean carriesGovernanceForSpeculativeTick(Mempool.Tx mt) {
    for (com.zw3rk.bean.ledger.conway.TxLevelProjection.TxLevel level : mt.levels()) {
      Transaction tx = level.conway();
      if (!tx.governance().votes().isEmpty() || !tx.governance().proposals().isEmpty()) {
        return true;
      }
      for (Cert cert : tx.certificates().certs()) {
        if (cert instanceof Cert.RegDRep
            || cert instanceof Cert.UnRegDRep
            || cert instanceof Cert.UpdateDRep
            || cert instanceof Cert.AuthHotCommittee
            || cert instanceof Cert.ResignColdCommittee
            || cert instanceof Cert.GenesisDelegCert
            || cert instanceof Cert.MirCert) {
          return true;
        }
      }
    }
    Transaction top = mt.transaction();
    if (!top.governance().votes().isEmpty() || !top.governance().proposals().isEmpty()) {
      return true;
    }
    for (Cert cert : top.certificates().certs()) {
      if (cert instanceof Cert.RegDRep
          || cert instanceof Cert.UnRegDRep
          || cert instanceof Cert.UpdateDRep
          || cert instanceof Cert.AuthHotCommittee
          || cert instanceof Cert.ResignColdCommittee
          || cert instanceof Cert.GenesisDelegCert
          || cert instanceof Cert.MirCert) {
        return true;
      }
    }
    return !mt.transaction().governanceProposals().isEmpty();
  }

  /**
   * P2-B: a {@link RewardAccountView} answering from one ticked batch, mirroring {@code
   * BlockValidator.fixedAccounts}: a credential outside the batch is not covered, which the
   * withdrawal rule reports loudly rather than reading as unregistered.
   */
  static RewardAccountView fixedRewardAccounts(RewardAccountView.Accounts resolved) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(java.util.Collection<Credential> credentials) {
        java.util.Set<Credential> queried = new java.util.LinkedHashSet<>();
        java.util.Map<Credential, Long> registered = new java.util.HashMap<>();
        java.util.Set<Credential> unknown = new java.util.LinkedHashSet<>();
        for (Credential c : credentials) {
          if (c != null && resolved.covers(c)) {
            queried.add(c);
            if (resolved.isRegistered(c)) {
              registered.put(c, resolved.balanceOf(c));
            }
            if (!resolved.balanceKnown(c)) {
              unknown.add(c);
            }
          }
        }
        return new Accounts(queried, registered, resolved.version(), unknown);
      }

      @Override
      public long accountsVersion() {
        return resolved.version();
      }
    };
  }

  /** The body computation itself; see {@link #productionForgeBodySupplier}. */
  static BodyBuilder forgeBodyBuilder(
      Mempool mempool,
      java.util.concurrent.atomic.AtomicBoolean warnedRelaxed,
      java.util.function.Supplier<BlockPacker.Limits> liveLimits,
      java.util.function.IntSupplier protocolMajor,
      java.util.function.LongFunction<java.util.Optional<byte[]>> leiosCertSource,
      ReservedTxPredicate reservedTx,
      ForgePoisonBench poisonBench,
      java.util.function.LongUnaryOperator ebRefScriptCap,
      java.util.function.LongFunction<BlockValidator.Rules> rulesForSlot) {
    return forgeBodyBuilder(
        mempool,
        warnedRelaxed,
        liveLimits,
        protocolMajor,
        leiosCertSource,
        reservedTx,
        poisonBench,
        ebRefScriptCap,
        rulesForSlot,
        null);
  }

  /**
   * P2-B: as above, with an optional {@link TickedLedgerView.Source} for speculative {@code TICK}
   * at an epoch boundary. Null keeps the NDC-B22 empty-body rule exactly as before, so every
   * existing test compiles and passes untouched.
   */
  static BodyBuilder forgeBodyBuilder(
      Mempool mempool,
      java.util.concurrent.atomic.AtomicBoolean warnedRelaxed,
      java.util.function.Supplier<BlockPacker.Limits> liveLimits,
      java.util.function.IntSupplier protocolMajor,
      java.util.function.LongFunction<java.util.Optional<byte[]>> leiosCertSource,
      ReservedTxPredicate reservedTx,
      ForgePoisonBench poisonBench,
      java.util.function.LongUnaryOperator ebRefScriptCap,
      java.util.function.LongFunction<BlockValidator.Rules> rulesForSlot,
      TickedLedgerView.Source tickedSource) {
    // NDC-B22: the ledger epoch of the last body this supplier signed empty at an epoch boundary
    // (-1 = none, or a body since packed), so a second consecutive empty body for the same ledger
    // epoch is a WARNING. One per pool, like capturedEbOverflow; a
    // cached hit on the shared pre-build resets only the builder that computed it (the first
    // pool's), so a repeat is detected per computing pool, not per producer.
    final java.util.concurrent.atomic.AtomicLong lastBoundaryEmpty =
        new java.util.concurrent.atomic.AtomicLong(-1L);
    // NDC-B22 fail closed: the WARNING that an empty body was signed because a wired epoch source
    // reported an unknown epoch: the first of a consecutive run, then every 10th (the counter and
    // the forge tick line keep counting).
    // Second guard: the consecutive epoch-unknown empty bodies of this supplier (reset by any other
    // outcome), so the WARNING repeats at the first and every 10th of a run, not once ever.
    final java.util.concurrent.atomic.AtomicLong consecutiveEpochUnknown =
        new java.util.concurrent.atomic.AtomicLong();
    // NDC-B22: once per supplier, the loud signal that the empty-body rule is inert on an armed
    // mempool because a source is not wired (no map, or no ledger-epoch source). Unreachable on a
    // production producer (the boot refuses to start without the map and wires the ledger-epoch
    // source with the tracker), so a hit is a wiring bug.
    final java.util.concurrent.atomic.AtomicBoolean warnedEpochUnknown =
        new java.util.concurrent.atomic.AtomicBoolean();

    final BodyBuilder core =
        (slot, ctx) -> {
          final ForgePhaseTimers.Phases ph = ForgePhaseTimers.current();
          boolean armed = mempool != null && mempool.isFullValidationEnabled();
          // Copied with the epoch. A later bump means a pparams rebuild armed or committed, and
          // this
          // list was validated under the previous parameters — packing it would sign a stale tx.
          long forgeEpoch = mempool == null ? 0L : mempool.forgeViewEpoch();
          // Plan item 1: the facts generation, read BEFORE the snapshot and any lookup, so a fact
          // this
          // build records under it can never outlive a rollback, rebuild or tip change that
          // follows.
          final long factsGeneration = mempool == null ? 0L : mempool.forgeFactsGeneration();
          List<Mempool.Tx> heldSnapshot = mempool == null ? List.of() : mempool.forgeSnapshot();
          ph.mark("snapshot");
          int held = heldSnapshot.size();
          if (ctx.certifyingOverBudget()) {
            // The certify decision and the closure decode before this build may have spent it.
            return certifyingEbOverBudget(ctx, slot, held, mempool, "snapshot");
          }
          ForgeTelemetrySink sink = ctx.sink();
          if (!armed) {
            if (!ctx.live()) {
              ctx.abort();
              return List.of();
            }
            if (mempool != null
                && (warnedRelaxed == null || warnedRelaxed.compareAndSet(false, true))) {
              sink.submit(
                  () ->
                      LOG.log(
                          System.Logger.Level.WARNING,
                          "⚒️  WARNING: mempool is not full-validation backed; forging empty"
                              + " block/EB bodies until live UTxO + pparams validation is armed"));
            }
            ctx.ebOut().set(List.of());
            submitForgeBodyTelemetry(ctx, slot, false, held, 0, 0, 0, held > 0, mempool);
            return List.of();
          }
          if (heldSnapshot.isEmpty()) {
            ctx.deferEmptyBodyState(s -> lastBoundaryEmpty.set(-1L));
            ctx.deferEmptyBodyState(s -> consecutiveEpochUnknown.set(0L));
            ctx.ebOut().set(List.of());
            submitForgeBodyTelemetry(ctx, slot, true, 0, 0, 0, 0, false, mempool);
            return List.of();
          }
          // H-10: an EB reservation is non-destructive, so its transactions remain in the mempool
          // snapshot. Exclude them from the ordinary RB candidate list before packing; otherwise
          // the
          // same tx is both referenced by the EB and confirmed directly by its announcing RB. The
          // predicate reads the notifier's immutable published reservation view and never takes its
          // monitor (T22). Stream-to-list preserves the immutable mempool arrival order.
          List<Mempool.Tx> forgeSnapshot = heldSnapshot;
          if (reservedTx != null) {
            forgeSnapshot =
                heldSnapshot.stream()
                    .filter(tx -> !reservedTx.test(tx.transaction().txId(), slot))
                    .toList();
          }
          ph.mark("reservedFilter");
          // Item 3: a speculative build packs the optimistic set of the pending parent H. The
          // ancestor
          // view for the withholding fixpoint drops the transactions H itself includes, so their
          // descendants (whose parents' outputs exist once H is adopted) are not withheld with
          // them.
          // A certifying RB's EB rebases the same way onto the certified closure, which the RB
          // applies
          // before this EB: its own transactions leave, and their descendants stay.
          List<Mempool.Tx> withholdBase = heldSnapshot;
          final com.zw3rk.bean.node.forge.OptimisticSet.Result spec =
              ctx.speculative != null
                  ? ctx.speculative
                  : ctx.certifiedClosure != null
                      ? com.zw3rk.bean.node.forge.OptimisticSet.rebaseOnto(
                          heldSnapshot, ctx.certifiedClosure)
                      : null;
          if (spec != null) {
            final HexFormat hex = HexFormat.of();
            forgeSnapshot =
                forgeSnapshot.stream()
                    .filter(tx -> !spec.excluded().contains(hex.formatHex(tx.transaction().txId())))
                    .toList();
            withholdBase =
                heldSnapshot.stream()
                    .filter(tx -> !spec.included().contains(hex.formatHex(tx.transaction().txId())))
                    .toList();
          }
          ph.mark("rebase"); // the speculative or certifying rebase and its two filters (else ~0)
          if (ctx.certifyingOverBudget()) {
            return certifyingEbOverBudget(ctx, slot, held, mempool, "rebase");
          }
          // Poison bench (opt-in, the 2026-08-28 orphan-run containment): exclude riders the
          // network
          // has repeatedly refused. Before the packer AND before the EB overflow split, so a
          // benched
          // tx leaves neither via the RB body nor via bean's own announced EB. Benched txs remain
          // in
          // the mempool (still relayed, still revalidated) and every bench expires — see
          // ForgePoisonBench.
          if (poisonBench != null) {
            List<Mempool.Tx> unbenched =
                forgeSnapshot.stream()
                    .filter(tx -> !poisonBench.isBenched(tx.transaction().txId(), slot))
                    .toList();
            int excluded = forgeSnapshot.size() - unbenched.size();
            if (excluded > 0) {
              sink.submit(
                  () ->
                      LOG.log(
                          System.Logger.Level.INFO,
                          String.format(
                              "⛔ [forge-poison] slot %d: excluded %d benched tx(s) from the body",
                              slot, excluded)));
            }
            forgeSnapshot = unbenched;
          }
          ph.mark("poisonFilter");
          // BEAN-AR-20260818-04: the interval must contain THIS slot. Nothing between admission and
          // the
          // forge re-checks it (revalidate runs on adoption events only), so a short-TTL
          // transaction
          // held
          // across a quiet window is otherwise signed into a block every stock node rejects.
          forgeSnapshot = retainValidAtForgeSlot(forgeSnapshot, slot, sink);
          ph.mark("validAtSlot");
          // M-FORGEDEP: every filter above can withhold a PARENT whose child it keeps. Judged
          // against
          // the unfiltered held set, such a child is withheld too — before packing AND before the
          // EB
          // overflow split, so it rides neither the RB body nor bean's own announced EB.
          forgeSnapshot = withholdDescendantsOfWithheld(withholdBase, forgeSnapshot, slot, sink);
          ph.mark("descendants");
          if (forgeSnapshot.isEmpty()) {
            ctx.deferEmptyBodyState(
                s ->
                    lastBoundaryEmpty.set(
                        -1L)); // every transaction filtered: not a repeated boundary body
            ctx.deferEmptyBodyState(s -> consecutiveEpochUnknown.set(0L));
            ctx.ebOut().set(List.of());
            submitForgeBodyTelemetry(ctx, slot, true, held, 0, 0, 0, false, mempool);
            return List.of();
          }
          // FORGE-REFSCRIPT-BUDGET: the body may resolve at most maxRefScriptSizePerBlock bytes of
          // reference scripts. Budget the RB body only — what it leaves stays in the EB overflow
          // share below — and withhold any child whose parent fell past the budget (M-FORGEDEP).
          // Recheck immediately before packing. The list above may have been copied before the
          // rebuild.
          int major = protocolMajor.getAsInt();
          if (major == ForgeProtocolMajorSource.UNAVAILABLE) {
            ctx.ebOut()
                .set(List.of()); // T3: no major was ever read; the forge loop refuses the slot
            return List.of();
          }
          // X45: for this slot, so a declared treasury is judged in the block's own epoch.
          Mempool.ForgeValidationState parentState = mempool.forgeValidationState(slot);
          if (!ctx.live() && parentState != null) {
            parentState = parentState.withRefusals(ctx.scratch); // counted at the slot, on a hit
          }
          ph.mark("forgeState");
          if (ctx.stopSpeculation()) {
            return List.of();
          }
          if (ctx.certifyingOverBudget()) {
            return certifyingEbOverBudget(ctx, slot, held, mempool, "forgeState");
          }
          if (mempool.forgeViewEpoch() != forgeEpoch || mempool.forgeRebuildPending()) {
            ctx.ebOut().set(List.of());
            submitForgeBodyTelemetry(ctx, slot, true, held, 0, 0, 0, false, mempool);
            return List.of();
          }
          // NDC-B22: the first block of an epoch, forged before any block of that epoch was
          // applied.
          // Upstream ticks the ledger to the slot (NEWEPOCH: reward update, pool reap, deposit
          // returns,
          // enacted withdrawals, RATIFY) and re-applies the mempool against it (ouroboros-consensus
          // 0ce94ef21, NodeKernel.hs:672-701); bean's held set and every forge re-check read the
          // parent's state. No per-rule list is complete by construction, so the block carries no
          // transaction: the body is empty, nothing is dropped from the mempool, the self-adoption
          // of
          // this block crosses the boundary, and the next led slot packs what the post-boundary
          // revalidation keeps (#204 path, Mempool.revalidateIncremental). The EB overflow is
          // emptied
          // too: no EB is announced from E-1 verdicts (header field 11 nil).
          if (Mempool.ledgerBoundaryAhead(parentState)
              && Mempool.epochUnknownOnWiredSource(parentState)) {
            if (!ctx.live()) {
              ctx.abort(); // counters and warnings of this path belong to the slot
              return List.of();
            }
            if (ctx.ebOnly()) {
              return noCertifyingEb(ctx, slot, held, mempool); // the RB body is not this build's
            }
            // NDC-B22 fail closed: a source is wired but reports no epoch (the ledger tracker was
            // never seeded, or the slot-to-epoch map has none for this slot). The rule cannot be
            // evaluated, so the block carries no transaction and announces no EB, exactly as when
            // the
            // ledger is behind. Unreachable on a producer that booted through the guarded wiring; a
            // hit is a wiring bug.
            ctx.ebOut().set(List.of());
            long emptied = mempool.registrationRefusals().noteEpochUnknownEmptyBody();
            ctx.defer(
                s ->
                    lastBoundaryEmpty.set(
                        -1L)); // a different empty body: not a repeated boundary one
            final long consecutive = consecutiveEpochUnknown.incrementAndGet();
            final long forgeEpochNow = parentState.forgeEpoch();
            final long ledgerEpochNow = parentState.ledgerEpoch();
            final int heldNow = held;
            if (ForgeEmptyBodyStatus.warnEpochUnknown(consecutive)) {
              sink.submit(
                  () ->
                      LOG.log(
                          System.Logger.Level.WARNING,
                          String.format(
                              "⚒️  WARNING: "
                                  + ForgeEmptyBodyStatus.LOG_TAG
                                  + " slot %d: an epoch is unknown on a wired source (forge epoch"
                                  + " %s, ledger epoch %s): forging an EMPTY body and announcing no"
                                  + " EB, %d held tx(s) stay in the mempool (NDC-B22 fail closed,"
                                  + " epochUnknownEmpty=%d, consecutive=%d; logged at the first and"
                                  + " every %dth consecutive one, the counter keeps counting)",
                              slot,
                              forgeEpochNow == Mempool.ForgeValidationState.EPOCH_UNKNOWN
                                  ? "UNKNOWN"
                                  : Long.toString(forgeEpochNow),
                              ledgerEpochNow == Mempool.ForgeValidationState.EPOCH_UNKNOWN
                                  ? "UNKNOWN"
                                  : Long.toString(ledgerEpochNow),
                              heldNow,
                              emptied,
                              consecutive,
                              ForgeEmptyBodyStatus.EPOCH_UNKNOWN_WARN_EVERY)));
            }
            submitForgeBodyTelemetry(ctx, slot, true, held, 0, 0, 0, false, mempool);
            return List.of();
          }
          // P2-B: speculative TICK at a single epoch boundary. When a ticked source is wired,
          // the forge judges against the state after the transition (upstream ouroboros-consensus
          // NodeKernel.hs:672-701: applyChainTick, then getSnapshotFor) instead of failing closed
          // to an NDC-B22 empty body. Any failure falls through to the exact empty-body path below.
          RewardAccountView tickedRewardView = null;
          if (Mempool.ledgerBoundaryAhead(parentState)) {
            if (!ctx.live()) {
              ctx.abort();
              return List.of();
            }
            if (ctx.ebOnly()) {
              return noCertifyingEb(ctx, slot, held, mempool); // the RB body is not this build's
            }
            boolean speculated = false;
            if (tickedSource != null
                && parentState != null
                && parentState.forgeEpoch() == parentState.ledgerEpoch() + 1
                && !ctx.ebOnly()) {
              SpeculativeTickOutcome outcome =
                  trySpeculativeTick(
                      slot, forgeSnapshot, parentState, tickedSource, rulesForSlot, major);
              if (outcome != null) {
                parentState = outcome.parentState();
                forgeSnapshot = outcome.forgeSnapshot();
                tickedRewardView = outcome.rewardAccounts();
                speculated = true;
                if (ctx.live()) {
                  ctx.deferEmptyBodyState(s -> lastBoundaryEmpty.set(-1L));
                  ctx.deferEmptyBodyState(s -> consecutiveEpochUnknown.set(0L));
                }
              }
            }
            if (!speculated) {
              ctx.ebOut().set(List.of());
              long emptied = mempool.registrationRefusals().noteBoundaryEmptyBody();
              ctx.defer(
                  s ->
                      consecutiveEpochUnknown.set(
                          0L)); // a different empty body: ends an epoch-unknown run
              final long forgeEpochNow = parentState.forgeEpoch();
              final long ledgerEpochNow = parentState.ledgerEpoch();
              final int heldNow = held;
              boolean repeat = lastBoundaryEmpty.getAndSet(ledgerEpochNow) == ledgerEpochNow;
              sink.submit(
                  () ->
                      LOG.log(
                          repeat ? System.Logger.Level.WARNING : System.Logger.Level.INFO,
                          String.format(
                              "⚒️  "
                                  + ForgeEmptyBodyStatus.LOG_TAG
                                  + " slot %d is in epoch %d but the ledger has only reached epoch"
                                  + " %d: forging an EMPTY body; %d held tx(s) stay in the mempool"
                                  + " and are re-judged after the boundary; no EB announced"
                                  + " (NDC-B22, boundaryEmpty=%d)%s",
                              slot,
                              forgeEpochNow,
                              ledgerEpochNow,
                              heldNow,
                              emptied,
                              repeat
                                  ? " — SECOND consecutive empty body for the same ledger epoch:"
                                      + " bean's own crossing block did not advance the ledger"
                                      + " (displaced by a reorg, or the SIGMA sink is not folding)"
                                  : "")));
              submitForgeBodyTelemetry(ctx, slot, true, held, 0, 0, 0, false, mempool);
              return List.of();
            }
          }
          if (parentState != null
              && (parentState.forgeEpoch() < 0 || parentState.ledgerEpoch() < 0)) {
            final boolean mapKnown = parentState.forgeEpoch() >= 0;
            final boolean sourceKnown = parentState.ledgerEpoch() >= 0;
            // The once-per-process flag is taken where the line is emitted: at the slot, on a hit.
            ctx.defer(
                s -> {
                  if (warnedEpochUnknown.compareAndSet(false, true)) {
                    s.submit(
                        () ->
                            LOG.log(
                                System.Logger.Level.WARNING,
                                String.format(
                                    "⚒️  WARNING: forge epoch or ledger epoch unknown on an armed"
                                        + " mempool: the NDC-B22 empty-body rule is inert (map=%b,"
                                        + " source=%b)",
                                    mapKnown, sourceKnown)));
                  }
                });
          }
          // WS76 F5: the first block of an epoch whose rules differ from the ones the held set was
          // judged under (its tip's) carries only what the new rules accept. Upstream ticks the
          // ledger
          // to the forging slot and re-applies the mempool against it before packing
          // (ouroboros-consensus release-ouroboros-consensus-4.2.0.0, NodeKernel.hs:675-707,
          // getSnapshotFor); the held set itself only moves when the crossing block is applied.
          BlockValidator.Rules ticked = rulesForSlot == null ? null : rulesForSlot.apply(slot);
          ph.mark("rulesForSlot"); // the NDC-B22/epoch checks above and the rules-for-slot lookup
          if (ctx.stopSpeculation()) {
            return List.of();
          }
          if (ctx.certifyingOverBudget()) {
            return certifyingEbOverBudget(ctx, slot, held, mempool, "rulesForSlot");
          }
          if (ticked != null
              && ticked.params() != null
              && parentState != null
              && (ticked.major() != parentState.protocolMajor()
                  || !java.util.Objects.equals(ticked.params(), parentState.pparams()))) {
            List<Mempool.Tx> rejudged =
                mempool.forgeSnapshotUnder(slot, ticked.params(), ticked.major());
            if (rejudged == null) {
              ctx.ebOut().set(List.of());
              submitForgeBodyTelemetry(ctx, slot, true, held, 0, 0, 0, false, mempool);
              return List.of(); // no ticked view to judge against: sign no transaction
            }
            forgeSnapshot = retainRejudged(forgeSnapshot, rejudged, slot, ticked.major(), sink);
            forgeSnapshot = withholdDescendantsOfWithheld(withholdBase, forgeSnapshot, slot, sink);
            parentState = parentState.under(ticked.params(), ticked.major());
            major = ticked.major();
            ph.mark("rejudge");
          }
          // One memo per build, shared by the RB and EB walks: a tx whose inputs all resolve in the
          // parent UTxO measures the same in both, so each such input is looked up once.
          final Map<LedgerValidator.BlockRefScriptTally.TxIdKey, Long> refScriptMemo =
              new java.util.HashMap<>();
          final RefScriptFacts refFacts = refScriptFacts(mempool, parentState, factsGeneration);
          // WB-11: the ref-script budget reads the judging era, never the stamp. The per-block cap
          // binds on a Conway-born chain at any enacted major (unconditional in Conway's BBODY
          // rule), so it reads max(floor, enacted); the tally counting inside stays PV-gated (>10
          // grows the UTxO). The forge STAMP (a --protocol-major override) must not leak in here:
          // an override of 12 on a Conway birth would run Dijkstra tally rules over a Conway block
          // the ledger judges at major 8. parentState carries the enacted major; without a parent
          // state the budget returns its candidates unchanged, so the fallback never tallies.
          // Astra-B1-N2: one consistent parent snapshot, not a live mempool read beside it (equal
          // today — the floor is armed once at boot — so no behaviour change).
          final int refScriptBudgetMajor =
              Math.max(
                  parentState == null ? mempool.decodeFloorMajor() : parentState.eraFloorMajor(),
                  parentState == null ? major : parentState.protocolMajor());
          // A certifying RB carries no transactions: nothing is body-packed, so the EB share below
          // is
          // the whole candidate list, cut by the same EB caps as on any other RB.
          List<Mempool.Tx> bodyCandidates =
              ctx.ebOnly()
                  ? List.of()
                  : retainWithinRefScriptBudget(
                      forgeSnapshot,
                      refScriptBudgetMajor,
                      parentState,
                      slot,
                      sink,
                      refScriptMemo,
                      refFacts);
          ph.mark("refScriptBudget");
          if (ctx.stopSpeculation()) {
            return List.of();
          }
          bodyCandidates = withholdDescendantsOfWithheld(withholdBase, bodyCandidates, slot, sink);
          ph.mark("descendants");
          // The budget walk is long enough for a pparams rebuild to arm. The snapshot above was
          // copied under the previous epoch; packing it would sign a stale body (WS23).
          if (mempool.forgeViewEpoch() != forgeEpoch || mempool.forgeRebuildPending()) {
            ctx.ebOut().set(List.of());
            submitForgeBodyTelemetry(ctx, slot, true, held, 0, 0, 0, false, mempool);
            return List.of();
          }
          if (ctx.stopSpeculation()) {
            return List.of(); // the last checkpoint before the pack and the re-judge
          }
          if (ctx.certifyingOverBudget()) {
            return certifyingEbOverBudget(ctx, slot, held, mempool, "descendants");
          }
          // E15 (a): the re-judge's lines go through the slot's sink: a pre-build records them and
          // a
          // hit applies them once at the slot, instead of emitting them ~400 ms early (twice on a
          // miss).
          final java.util.function.BiConsumer<System.Logger.Level, String> retainLog =
              (level, msg) -> ctx.defer(s -> s.submit(() -> LOG.log(level, msg)));
          Rechecked rechecked =
              packForForgeRecheckedReporting(
                  heldSnapshot,
                  bodyCandidates,
                  liveLimits.get(),
                  extraBodyBytesForForge(forgeEraMajor(major, parentState), leiosCertSource, slot),
                  bodyFormatForForge(forgeEraMajor(major, parentState)),
                  tickedRewardView != null ? tickedRewardView : mempool.rewardAccountsView(),
                  parentState,
                  retainLog);
          BlockPacker.Packed<Mempool.Tx> packed = rechecked.packed();
          ctx.selected = packed.selected();
          // NDC fix5 (L4/R6): what the pre-sign re-check took out of the body is not "left for
          // size"
          // and must not ride bean's own EB (stock voters judge the EB against the same state that
          // made
          // the re-check drop it), nor may anything that spends its outputs.
          ph.mark("packTail"); // the gap between the pack call returning and the share
          List<Mempool.Tx> overflow =
              ebOverflowShare(
                  excluding(forgeSnapshot, rechecked.droppedByRecheck()), packed.selected());
          overflow =
              withholdDescendantsOf(
                  new java.util.HashSet<>(rechecked.droppedByRecheck()), overflow, slot, sink);
          ph.mark("ebShare");
          if (ctx.certifyingOverBudget()) {
            return certifyingEbOverBudget(ctx, slot, held, mempool, "ebShare");
          }
          // DIJKSTRA-REFSCRIPT-CAPS: the EB has its own reference-script cap (key 48). Only the
          // tail
          // that fits rides the EB; the rest waits for a later block or EB. A certifying RB's EB
          // follows the certified closure, not a body: the closure's outputs resolve (a reference
          // script it creates counts for the EB transaction that reads it) but its bytes do not
          // count.
          if (ebRefScriptCap != null) {
            overflow =
                retainWithinEbRefScriptBudget(
                    overflow,
                    ctx.ebOnly() ? ctx.certifiedClosure : packed.selected(),
                    refScriptBudgetMajor,
                    parentState,
                    ebRefScriptCap.applyAsLong(slot),
                    slot,
                    sink,
                    refScriptMemo,
                    refFacts);
          }
          ph.mark("ebRefScriptCap");
          if (ctx.certifyingOverBudget()) {
            return certifyingEbOverBudget(ctx, slot, held, mempool, "ebRefScriptCap");
          }
          overflow = capEbOverflow(overflow, slot, sink, r -> ctx.defer(s -> r.run()));
          ph.mark("ebCompose");
          if (ctx.certifyingOverBudget()) {
            // The last check: only the EB reservation and forge, signing and append follow.
            return certifyingEbOverBudget(ctx, slot, held, mempool, "ebCompose");
          }
          // packForForgeRechecked and the EB cap run after the pre-pack check. A rebuild that arms
          // inside either one has already moved the epoch; do not sign that body or its overflow.
          if (mempool.forgeViewEpoch() != forgeEpoch || mempool.forgeRebuildPending()) {
            ctx.ebOut().set(List.of());
            submitForgeBodyTelemetry(ctx, slot, true, held, 0, 0, 0, false, mempool);
            return List.of();
          }
          ctx.ebOut().set(overflow);
          submitForgeBodyTelemetry(
              ctx,
              slot,
              true,
              held,
              packed.rawTxs().size(),
              packed.bodySize(),
              overflow.size(),
              false,
              mempool);
          ctx.deferEmptyBodyState(
              s ->
                  lastBoundaryEmpty.set(
                      -1L)); // a body was packed: the next empty one is not a repeat
          ctx.deferEmptyBodyState(s -> consecutiveEpochUnknown.set(0L));
          int dropped = packed.droppedForSize() + packed.droppedForExUnits();
          if (dropped > 0) {
            sink.submit(
                () ->
                    LOG.log(
                        System.Logger.Level.INFO,
                        String.format(
                            "⚒️  packed %d/%d tx(s), body=%d bytes, exUnits=[%d,%d], dropped"
                                + " size=%d, exUnits=%d",
                            packed.rawTxs().size(),
                            heldSnapshot.size(),
                            packed.bodySize(),
                            packed.exUnitsMem(),
                            packed.exUnitsSteps(),
                            packed.droppedForSize(),
                            packed.droppedForExUnits())));
          }
          return packed.rawTxs();
        };
    // Default-off phase timers: one line per body build (see ForgePhaseTimers); disabled, the
    // wrapper adds no clock read.
    return (slot, ctx) -> {
      final ForgePhaseTimers.Phases phases =
          ForgePhaseTimers.start(
              ForgePhaseTimers.BODY_TAG, ForgePhaseTimers.BODY_FIELDS, slot, ctx.sink());
      if (ctx.ebOnly()) {
        phases.note("mode", "certify+eb"); // the certifying RB's EB build, timed like any body
      }
      try {
        return core.build(slot, ctx);
      } finally {
        phases.finish();
      }
    };
  }

  /**
   * Optional A/B cap on the EB ({@code -Dcardano.bean.forge.ebMaxTxs}, {@code ebMaxClosureBytes};
   * default off = the same list). Every EB path (fresh forge, prepared EB, speculative shadow)
   * takes its overflow from this body build, so one call site covers them all. The kept list is a
   * prefix; the descendant withholding is re-run on the cut ids as a guard in case a list is ever
   * not parents-first. Cut txs are never placed in the EB, so they are not reserved.
   */
  static List<Mempool.Tx> capEbOverflow(
      List<Mempool.Tx> overflow, long slot, ForgeTelemetrySink sink) {
    return capEbOverflow(overflow, slot, sink, Runnable::run);
  }

  /**
   * As above; {@code record} runs the per-slot records of what the cut applied (the size range's
   * and the composition's {@code noteApplied}, the cap counters). A pre-build defers them to the
   * slot ({@link BodyCtx#defer}), so of two variants built for one slot (plain and certifying) only
   * the one the slot uses writes the record the announced EB's {@code eb-announced} line reads.
   */
  static List<Mempool.Tx> capEbOverflow(
      List<Mempool.Tx> overflow,
      long slot,
      ForgeTelemetrySink sink,
      java.util.function.Consumer<Runnable> record) {
    // w44 adaptive endorsements (trace only): the scale this body build's EB capacity is cut under.
    final double ebScale = com.zw3rk.bean.node.forge.ForgeEbCapacityScale.factorAt(slot);
    if (ebScale < 1.0
        && UPSTREAM_TRACE
        && sink != null
        && overflow != null
        && !overflow.isEmpty()) {
      final int candidates = overflow.size();
      final long sizeEbTx = com.zw3rk.bean.node.forge.ForgeEbComposition.bytesCeilingAt(slot);
      final long refs = com.zw3rk.bean.node.forge.ForgeEbComposition.referencesCapacityAt(slot);
      sink.submit(
          () ->
              LOG.log(
                  System.Logger.Level.INFO,
                  String.format(
                      java.util.Locale.ROOT,
                      "📐 eb-upstream forge: slot=%d scale=%.4f sizeEbTx=%d refsCapacity=%d"
                          + " candidates=%d",
                      slot,
                      ebScale,
                      sizeEbTx,
                      refs,
                      candidates)));
    }
    // E35: the adaptive controller changes the caps only in apply mode; in shadow (the default) and
    // when it is not installed these are exactly the fixed caps, so the forge is unchanged.
    final long maxTxs =
        com.zw3rk.bean.node.forge.ForgeEbAdaptive.effectiveMaxTxs(
            com.zw3rk.bean.node.forge.ForgeEbCap.configuredMaxTxs());
    final long fixedBytes =
        com.zw3rk.bean.node.forge.ForgeEbAdaptive.effectiveMaxBytes(
            com.zw3rk.bean.node.forge.ForgeEbCap.configuredMaxClosureBytes());
    // ebTxCountRange / ebSelection / ebComposition: the per-EB composition (target tx count,
    // selection policy, or a joint (count, bytes) point). Unset = comp is null and the prefix cut
    // below is exactly today's.
    final com.zw3rk.bean.node.forge.ForgeEbComposition comp =
        com.zw3rk.bean.node.forge.ForgeEbComposition.shared();
    final boolean jointMode = comp != null && comp.joint();
    // Every size below is what the EB closure SERVES (W42: the 4-element block form), the unit of
    // the reference sizes and of EndorserBlock.totalTxBytes, so the drawn limits hold as announced.
    final java.util.function.ToLongFunction<Mempool.Tx> served =
        com.zw3rk.bean.node.forge.ForgeEbCap.servedSizeFn();
    // ebClosureBytesRange: a per-EB limit drawn once per slot (the prebuild, the forge and any
    // re-forge of the same slot share it), combined by minimum with the fixed/apply byte cap.
    // Unset = fixedBytes exactly. A joint point owns the byte limit, so the range is not drawn.
    final com.zw3rk.bean.node.forge.ForgeEbSizeRange range =
        com.zw3rk.bean.node.forge.ForgeEbSizeRange.shared();
    long drawn = 0L;
    boolean freshDraw = false;
    if (range != null && !jointMode && overflow != null && !overflow.isEmpty()) {
      freshDraw = !range.hasDraw(slot);
      drawn = range.drawFor(slot);
      if (freshDraw && EB_SIZE_METRICS.compareAndSet(false, true)) {
        com.zw3rk.bean.node.perf.MetricsSections.shared()
            .register("forge-eb-size", range::prometheus);
      }
    }
    final long maxBytes = com.zw3rk.bean.node.forge.ForgeEbSizeRange.minCap(fixedBytes, drawn);
    if (drawn > 0) {
      final com.zw3rk.bean.node.forge.ForgeEbSizeRange appliedRange = range;
      record.accept(() -> appliedRange.noteApplied(slot, maxBytes));
    }
    // ebTxCountRange / ebSelection / ebComposition (resolved above).
    final boolean composing = comp != null && overflow != null && !overflow.isEmpty();
    com.zw3rk.bean.node.forge.ForgeEbComposition.Draw compDraw = null;
    com.zw3rk.bean.node.forge.ForgeEbComposition.Selection<Mempool.Tx> selection = null;
    List<Mempool.Tx> kept;
    if (composing) {
      // The draw range stops at the tx-count ceiling and at the most minimum-size references the
      // live references capacity can hold; the exact bound is still enforced by the selection.
      final long refsAtDraw =
          com.zw3rk.bean.node.forge.ForgeEbComposition.referencesCapacityAt(slot);
      final long hardMaxTxs =
          com.zw3rk.bean.node.forge.ForgeEbComposition.maxTxsFor(
              com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.MAX_TXS_PER_EB,
              refsAtDraw);
      final boolean freshComp = !comp.hasDraw(slot);
      final long byteCeiling =
          com.zw3rk.bean.node.forge.ForgeEbSizeRange.minCap(
              maxBytes, com.zw3rk.bean.node.forge.ForgeEbComposition.bytesCeilingAt(slot));
      compDraw =
          jointMode
              ? comp.drawJointFor(slot, hardMaxTxs, refsAtDraw, byteCeiling)
              : comp.drawFor(slot, hardMaxTxs);
      if (freshComp && EB_COMPOSITION_METRICS.compareAndSet(false, true)) {
        com.zw3rk.bean.node.perf.MetricsSections.shared()
            .register("forge-eb-composition", comp::prometheus);
      }
      // The drawn target REPLACES the fixed/adaptive tx cap for this EB; the protocol ceilings
      // (tx count per EB, S_EB-tx bytes, the references capacity) still bind and are reported.
      long txCap = compDraw.targetTxs() > 0 ? compDraw.targetTxs() : maxTxs;
      txCap = txCap <= 0 ? hardMaxTxs : Math.min(txCap, hardMaxTxs);
      // A joint point's byte target is the EB's drawn byte limit.
      final long byteCap =
          com.zw3rk.bean.node.forge.ForgeEbSizeRange.minCap(byteCeiling, compDraw.targetBytes());
      if (jointMode) {
        drawn = compDraw.targetBytes();
      }
      selection =
          com.zw3rk.bean.node.forge.ForgeEbComposition.select(
              overflow,
              compDraw.policy(),
              txCap,
              byteCap,
              com.zw3rk.bean.node.forge.ForgeEbComposition.referencesCapacityAt(slot),
              served,
              ProducerWiring::producedKeys,
              ProducerWiring::dependencyInputKeys,
              ProducerWiring::spentInputRefs,
              ProducerWiring::readOnlyInputRefs,
              Mempool::touchesPassState);
      kept = selection.items();
      final com.zw3rk.bean.node.forge.ForgeEbComposition.Applied applied =
          new com.zw3rk.bean.node.forge.ForgeEbComposition.Applied(
              txCap, kept.size(), selection.bytes(), selection.bound());
      final com.zw3rk.bean.node.forge.ForgeEbComposition appliedComp = comp;
      record.accept(() -> appliedComp.noteApplied(slot, applied));
    } else {
      kept = com.zw3rk.bean.node.forge.ForgeEbCap.prefix(overflow, maxTxs, maxBytes, served);
    }
    final String drawnLimitText = drawn > 0 ? " drawnLimit=" + drawn : "";
    if ((drawn > 0 || composing) && sink != null) {
      long keptBytes = 0;
      for (Mempool.Tx tx : kept) {
        keptBytes += served.applyAsLong(tx);
      }
      final long drawnLimit = drawn;
      final long closureBytes = keptBytes;
      final int keptTxs = kept.size();
      final String compositionText =
          composing
              ? com.zw3rk.bean.node.forge.ForgeEbComposition.logFields(
                  compDraw.targetTxs(),
                  compDraw.targetBytes(),
                  compDraw.policy().label(),
                  keptTxs,
                  closureBytes,
                  selection.bound().label())
              : "";
      sink.submit(
          () ->
              LOG.log(
                  System.Logger.Level.INFO,
                  "📏 eb-size: slot="
                      + slot
                      + " drawnLimit="
                      + drawnLimit
                      + " closureBytes="
                      + closureBytes
                      + " txs="
                      + keptTxs
                      + compositionText));
    }
    if (kept == overflow) {
      return overflow;
    }
    if (composing && kept.size() == overflow.size()) {
      return kept; // reordered, nothing cut: no truncation to report
    }
    java.util.Set<BytesKey> cut = new java.util.HashSet<>();
    if (composing) {
      java.util.Set<Mempool.Tx> keptSet =
          java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
      keptSet.addAll(kept);
      for (Mempool.Tx tx : overflow) {
        if (!keptSet.contains(tx)) {
          cut.addAll(producedKeys(tx));
        }
      }
    } else {
      for (int i = kept.size(); i < overflow.size(); i++) {
        cut.addAll(producedKeys(overflow.get(i)));
      }
    }
    kept = withholdDescendantsOf(cut, kept, slot, null);
    final int countedKept = kept.size();
    final int countedOf = overflow.size();
    record.accept(() -> EB_CAP_STATS.count(countedKept, countedOf));
    if (EB_CAP_METRICS.compareAndSet(false, true)) {
      com.zw3rk.bean.node.perf.MetricsSections.shared()
          .register("forge-eb-cap", EB_CAP_STATS::prometheus);
    }
    final int keptN = kept.size();
    final int totalN = overflow.size();
    if (sink != null) {
      sink.submit(
          () ->
              LOG.log(
                  System.Logger.Level.INFO,
                  "✂️  EB truncated at slot "
                      + slot
                      + ": kept "
                      + keptN
                      + "/"
                      + totalN
                      + " txs (ebMaxTxs="
                      + maxTxs
                      + " ebMaxClosureBytes="
                      + maxBytes
                      + drawnLimitText
                      + "); the rest stay in the mempool"));
    }
    return kept;
  }

  /**
   * Install the live Leios sources the EB caps read: the sizeEbTx the ebClosureBytesRange and joint
   * draws are clamped to, the references capacity, and the closure form the caps count bytes in
   * (W42 block inclusion or the standalone envelope). The first two carry the w44
   * adaptive-endorsement scale (exactly 1 unless it applies).
   */
  static void installEbCapSources(com.zw3rk.bean.node.leios.LeiosProducerService leios) {
    com.zw3rk.bean.node.forge.ForgeEbSizeRange.setProtocolMaxSource(
        com.zw3rk.bean.node.forge.ForgeEbCapacityScale.scaled(leios::sizeEbTxAt));
    com.zw3rk.bean.node.forge.ForgeEbComposition.setReferencesCapacitySource(
        com.zw3rk.bean.node.forge.ForgeEbCapacityScale.scaled(leios::ebReferencesCapacityAt));
    com.zw3rk.bean.node.forge.ForgeEbCap.setBlockInclusionSource(leios::forgeServesBlockInclusion);
  }

  /** {@code -Dcardano.bean.forge.ebAdaptive.upstream.trace}: per-sample and per-forge lines. */
  private static final boolean UPSTREAM_TRACE =
      Boolean.getBoolean(
          com.zw3rk.bean.node.forge.LeiosAdaptiveEndorsements.Config.OVERRIDE_PREFIX + "trace");

  /** The process's w44 adaptive-endorsements driver, once resolved (null when off). */
  private static final java.util.concurrent.atomic.AtomicReference<
          com.zw3rk.bean.node.leios.LeiosAdaptiveEndorsementsDriver>
      UPSTREAM_ADAPTIVE = new java.util.concurrent.atomic.AtomicReference<>();

  private static final java.util.concurrent.atomic.AtomicBoolean UPSTREAM_RESOLVED =
      new java.util.concurrent.atomic.AtomicBoolean();

  /**
   * rc-2026w44 adaptive endorsements: resolve the effective EB sizing ({@link
   * com.zw3rk.bean.node.forge.ForgeEbSizing}: the network's node config by default, explicit flags
   * win), state it on one boot line (a WARNING when flags override the network), and start the
   * upstream controller in apply or shadow mode. In apply its scale reaches every EB capacity
   * component through {@link com.zw3rk.bean.node.forge.ForgeEbCapacityScale}. Once per process.
   */
  static void installUpstreamAdaptive(
      com.zw3rk.bean.node.leios.LeiosProducerService leios, ChainDb chainDb, SlotClock slotClock) {
    if (!UPSTREAM_RESOLVED.compareAndSet(false, true)) {
      com.zw3rk.bean.node.leios.LeiosAdaptiveEndorsementsDriver d = UPSTREAM_ADAPTIVE.get();
      if (d != null) {
        // A later producer start in this process takes the controller over whole: announcements,
        // votes, parameters and certificate signers all come from the newer service.
        d.repoint(upstreamProducerOf(leios));
        leios.setCertSignersSink(d::onCertSigners);
        LOG.log(
            System.Logger.Level.INFO,
            "📐 eb-sizing: the upstream controller now follows the newer producer service");
      }
      return;
    }
    com.zw3rk.bean.node.forge.ForgeEbSizing.Resolution r =
        com.zw3rk.bean.node.forge.ForgeEbSizing.resolve(
            System.getProperty(com.zw3rk.bean.node.forge.ForgeEbAdaptive.MODE_PROPERTY),
            com.zw3rk.bean.node.forge.ForgeEbSizing.networkConfig(),
            com.zw3rk.bean.node.forge.ForgeEbSizing.explicitCaps(System::getProperty),
            System::getProperty);
    LOG.log(
        r.overridesNetwork() ? System.Logger.Level.WARNING : System.Logger.Level.INFO,
        r.bootLine());
    if (r.upstream() == com.zw3rk.bean.node.forge.ForgeEbSizing.Upstream.OFF) {
      UPSTREAM_RESOLVED.set(false); // nothing started: a later producer start resolves afresh
      return;
    }
    com.zw3rk.bean.node.leios.LeiosAdaptiveEndorsementsDriver driver =
        new com.zw3rk.bean.node.leios.LeiosAdaptiveEndorsementsDriver(
            r.config(),
            r.upstream(),
            new com.zw3rk.bean.node.leios.LeiosAdaptiveEndorsementsDriver.Chain() {
              @Override
              public long tipVersion() {
                return chainDb.tipVersion();
              }

              @Override
              public void awaitTipChange(long lastSeenVersion, Duration timeout) {
                chainDb.awaitTipChange(lastSeenVersion, timeout);
              }

              @Override
              public Optional<com.zw3rk.bean.node.leios.LeiosAdaptiveEndorsementsDriver.Tip> tip() {
                return chainDb
                    .tip()
                    .map(
                        t ->
                            new com.zw3rk.bean.node.leios.LeiosAdaptiveEndorsementsDriver.Tip(
                                t.hash(), t.slotNo()));
              }

              @Override
              public boolean isChild(byte[] parent, byte[] child) {
                return chainDb.contains(parent)
                    && chainDb
                        .nextHeader(parent)
                        .map(h -> java.util.Arrays.equals(h.hash(), child))
                        .orElse(false);
              }
            },
            upstreamProducerOf(leios),
            () -> slotClock.currentSlot(Clock.systemUTC()),
            System::getProperty,
            System::currentTimeMillis);
    UPSTREAM_ADAPTIVE.set(driver);
    leios.setCertSignersSink(driver::onCertSigners);
    if (r.upstream() == com.zw3rk.bean.node.forge.ForgeEbSizing.Upstream.APPLY) {
      com.zw3rk.bean.node.forge.ForgeEbCapacityScale.install(driver::appliedScale);
    }
    com.zw3rk.bean.node.perf.MetricsSections.shared()
        .register("forge-eb-upstream", driver::prometheus);
    driver.start(
        () -> !chainDb.isClosed(),
        () -> {
          // The chain this driver followed is gone: the forge is no longer scaled by it.
          if (UPSTREAM_ADAPTIVE.compareAndSet(driver, null)) {
            com.zw3rk.bean.node.forge.ForgeEbCapacityScale.install(null);
            UPSTREAM_RESOLVED.set(false);
          }
        });
  }

  /** What the w44 adaptive-endorsements driver reads of {@code leios}. */
  private static com.zw3rk.bean.node.leios.LeiosAdaptiveEndorsementsDriver.Producer
      upstreamProducerOf(com.zw3rk.bean.node.leios.LeiosProducerService leios) {
    return new com.zw3rk.bean.node.leios.LeiosAdaptiveEndorsementsDriver.Producer() {
      @Override
      public boolean announcesEb(byte[] rbHash) {
        return leios.announcesEb(rbHash);
      }

      @Override
      public long minCertificationGapAt(long slot) {
        return leios.minCertificationGapAt(slot);
      }

      @Override
      public java.util.OptionalDouble quorumThresholdAt(long slot) {
        return leios.quorumThresholdAt(slot);
      }

      @Override
      public Map<String, Double> ebVoterWeights(byte[] rbHash) {
        return leios.ebVoterWeights(rbHash);
      }
    };
  }

  /** The w44 adaptive-endorsements driver of this process, or null (tests, diagnostics). */
  static com.zw3rk.bean.node.leios.LeiosAdaptiveEndorsementsDriver upstreamAdaptive() {
    return UPSTREAM_ADAPTIVE.get();
  }

  /**
   * E35: install the adaptive EB cap controller and feed it our own EBs' outcomes. Shadow by
   * default (logs the cap it would use, applies nothing); {@code
   * -Dcardano.bean.forge.ebAdaptive=off} installs nothing. Once per process: a second producer
   * reuses the first controller.
   */
  static void installEbAdaptive(
      com.zw3rk.bean.node.leios.LeiosProducerService leios,
      ChainDb chainDb,
      String network,
      SlotClock slotClock) {
    installUpstreamAdaptive(leios, chainDb, slotClock);
    com.zw3rk.bean.node.forge.ForgeEbAdaptive.Config config =
        com.zw3rk.bean.node.forge.ForgeEbAdaptive.Config.fromProperties(
            System::getProperty,
            com.zw3rk.bean.node.forge.ForgeEbCap.configuredMaxTxs(),
            com.zw3rk.bean.node.forge.ForgeEbCap.configuredMaxClosureBytes());
    if (config.mode() == com.zw3rk.bean.node.forge.ForgeEbAdaptive.Mode.OFF) {
      return;
    }
    com.zw3rk.bean.node.forge.ForgeEbAdaptive controller =
        com.zw3rk.bean.node.forge.ForgeEbAdaptive.installed();
    if (controller == null) {
      controller =
          new com.zw3rk.bean.node.forge.ForgeEbAdaptive(
              config,
              MetricsCsvPath.fromProperty(
                  "bean.leios.eb.adaptive.state", network, "eb-adaptive-state.properties"),
              com.zw3rk.bean.node.forge.ForgeEbCap::configuredMaxTxs);
      com.zw3rk.bean.node.forge.ForgeEbAdaptive.install(controller);
      final com.zw3rk.bean.node.forge.ForgeEbAdaptive registered = controller;
      com.zw3rk.bean.node.perf.MetricsSections.shared()
          .register("forge-eb-adaptive", registered::prometheus);
      LOG.log(
          System.Logger.Level.INFO,
          "📐 eb-adaptive: mode="
              + config.mode().name().toLowerCase(java.util.Locale.ROOT)
              + " start="
              + config.startTxs()
              + " floor="
              + config.floorTxs()
              + " ceiling="
              + config.ceilingTxs()
              + " would="
              + controller.wouldTxs());
    }
    final com.zw3rk.bean.node.forge.ForgeEbAdaptive c = controller;
    // The all-EBs network estimator (statistics + the would-cap's target; ebNetwork=off drops it).
    com.zw3rk.bean.node.forge.ForgeEbNetworkStats netStats =
        com.zw3rk.bean.node.forge.ForgeEbNetworkStats.installed();
    if (netStats == null) {
      com.zw3rk.bean.node.forge.ForgeEbNetworkStats.Config netConfig =
          com.zw3rk.bean.node.forge.ForgeEbNetworkStats.Config.fromProperties(System::getProperty);
      if (netConfig.enabled()) {
        netStats =
            new com.zw3rk.bean.node.forge.ForgeEbNetworkStats(
                netConfig,
                MetricsCsvPath.fromProperty(
                    "bean.leios.eb.network.state", network, "eb-network-state.properties"));
        com.zw3rk.bean.node.forge.ForgeEbNetworkStats.install(netStats);
        com.zw3rk.bean.node.perf.MetricsSections.shared()
            .register("forge-eb-network", netStats::prometheus);
        LOG.log(
            System.Logger.Level.INFO,
            "📐 eb-network: estimator on (shadow) halfLifeMs="
                + netConfig.halfLifeMs()
                + " minSamples="
                + netConfig.minSamples()
                + " minCertRate="
                + netConfig.minCertRate()
                + " maxP90Ms="
                + netConfig.maxP90Ms()
                + " steer="
                + netConfig.steer().mode());
      }
    }
    final com.zw3rk.bean.node.leios.LeiosEbAdaptiveTracker tracker =
        new com.zw3rk.bean.node.leios.LeiosEbAdaptiveTracker(
            c,
            leios::ebAdaptiveTally,
            leios.ebAdaptiveWindow(),
            slot -> slotClock.startOf(slot).toEpochMilli(),
            chainDb::contains,
            rb ->
                chainDb
                    .nextHeader(rb)
                    .map(
                        h ->
                            new com.zw3rk.bean.node.leios.LeiosEbAdaptiveTracker.Child(
                                h.slotNo(), h.hash())),
            c::appliedTxs,
            netStats,
            leios::ebAdaptiveSize,
            System::currentTimeMillis);
    // The byte cap an own EB was forged under (the drawn size limit), by announce slot.
    tracker.setAppliedBytesAtSlot(ProducerWiring::appliedEbBytesAt);
    // The tx cap an own EB was forged under when a tx-count range drew it (0 = the controller's).
    tracker.setAppliedTxsAtSlot(
        slot -> {
          com.zw3rk.bean.node.forge.ForgeEbComposition composition =
              com.zw3rk.bean.node.forge.ForgeEbComposition.shared();
          return composition == null ? 0L : composition.appliedTxsAt(slot);
        });
    leios.setEbAdaptive(tracker);
  }

  /**
   * An EB-only build at an epoch the ledger has not reached: no EB, as on a plain RB, but none of
   * the empty-body counters, flags or lines, which describe RB bodies (a certifying RB carries no
   * transaction whatever the epoch).
   */
  private static List<RawTx> noCertifyingEb(BodyCtx ctx, long slot, int held, Mempool mempool) {
    ctx.ebOut().set(List.of());
    submitForgeBodyTelemetry(ctx, slot, true, held, 0, 0, 0, false, mempool);
    return List.of();
  }

  /**
   * A certifying RB's EB build that spent its {@link
   * com.zw3rk.bean.node.forge.ForgeCertifyingEbBudget budget}: it announces no EB, so the RB forges
   * cert-only now instead of risking the one-shot certificate on a later forge. The candidates stay
   * in the mempool for the next RB or EB. {@code after} names the last phase run.
   */
  private static List<RawTx> certifyingEbOverBudget(
      BodyCtx ctx, long slot, int held, Mempool mempool, String after) {
    final long budget = ctx.certifyingBudgetMs;
    ctx.sink()
        .submit(
            () ->
                LOG.log(
                    System.Logger.Level.WARNING,
                    String.format(
                        "🏅 certify+announce: slot=%d the EB build passed its %d ms budget after"
                            + " %s (counted from the slot start): no EB announced, the RB forges"
                            + " the certificate alone (%d held tx(s) stay in the mempool; -D%s)",
                        slot,
                        budget,
                        after,
                        held,
                        com.zw3rk.bean.node.forge.ForgeCertifyingEbBudget.PROPERTY)));
    return noCertifyingEb(ctx, slot, held, mempool);
  }

  /**
   * The byte cap an own EB at {@code slot} was forged under: the ebClosureBytesRange cap applied,
   * else the joint point's byte target (joint mode draws no range), else 0 (none).
   */
  static long appliedEbBytesAt(long slot) {
    com.zw3rk.bean.node.forge.ForgeEbSizeRange r =
        com.zw3rk.bean.node.forge.ForgeEbSizeRange.shared();
    long applied = r == null ? 0L : r.appliedAt(slot);
    if (applied > 0) {
      return applied;
    }
    com.zw3rk.bean.node.forge.ForgeEbComposition c =
        com.zw3rk.bean.node.forge.ForgeEbComposition.shared();
    return c == null ? 0L : c.targetBytesAt(slot);
  }

  private static void submitForgeBodyTelemetry(
      BodyCtx ctx,
      long slot,
      boolean armed,
      int held,
      int packed,
      long bodyBytes,
      int ebOverflow,
      boolean relaxedWithTxs,
      Mempool mempool) {
    // Live: read now, on the forge thread, so the line reports the counters as of THIS forge
    // decision. A pre-build defers the whole read to the slot, after its refusals are counted.
    ctx.defer(
        sink -> {
          final String emptyBodies =
              ForgeEmptyBodyStatus.statusFragment(
                  mempool == null ? null : mempool.registrationRefusals());
          sink.submit(
              () ->
                  LOG.log(
                      System.Logger.Level.INFO,
                      String.format(
                          "🌿 forge tick slot=%d armed=%b mempool=%d packed=%d body=%dB"
                              + " ebOverflow=%d%s govWithheld=%d%s%s%s",
                          slot,
                          armed,
                          held,
                          packed,
                          bodyBytes,
                          ebOverflow,
                          emptyBodies,
                          // NDC fix5 (R5): governance transactions the forge left out for the epoch
                          // boundary (NDC-B20/B21), a monotonic total; read the rate between two
                          // ticks.
                          mempool == null ? 0L : mempool.registrationRefusals().boundaryWithheld(),
                          // Absent entirely when pre-building is off, so that line is unchanged.
                          ctx.prebuilt() == null ? "" : " prebuilt=" + ctx.prebuilt().get(),
                          // The EB-only build of a certifying RB: its packed/body are the RB's 0.
                          ctx.ebOnly() ? " mode=certify+eb" : "",
                          relaxedWithTxs
                              ? " — RELAXED-WITH-TXS: forging EMPTY despite held txs (arming"
                                  + " missed)"
                              : "")));
        });
  }

  /**
   * Peras Wave P5: the boot-installed forge inclusion supplier ({@code --peras} boots only; {@code
   * null} forever otherwise). The pack budget consults it so a forged block carrying BOTH a Leios
   * cert and a cooldown Peras cert reserves the encoded Peras cert's real length (up to ~20 KB)
   * BEFORE transactions are packed — never {@code WrongBlockBodySizeBBODY}. Steady state supplies
   * empty ⇒ reserves the 1-byte absent segment, identical to the pre-Peras budget. Installed by the
   * composition root from the boot session's {@code forgeCertSupplier()} and cleared on session
   * close; the same supplier feeds each pool's {@code ForgeLoop} via {@link
   * #perasCertForgeSource()}.
   */
  private static volatile java.util.function.Supplier<
          java.util.Optional<com.zw3rk.bean.consensus.peras.PerasCert>>
      perasCertSupplierForForge;

  /** Install (or, with {@code null}, clear) the boot forge inclusion supplier. */
  public static void setPerasCertSupplierForForge(
      java.util.function.Supplier<java.util.Optional<com.zw3rk.bean.consensus.peras.PerasCert>>
          supplier) {
    perasCertSupplierForForge = supplier;
    // C-3: clearing/installing the supplier invalidates any pinned slot latch.
    synchronized (PERAS_SLOT_LATCH) {
      PERAS_LATCH_CACHE.clear();
    }
  }

  /**
   * C-3 slot latch: the Peras cert decision pinned ONCE per slot, shared by the pack budget ({@link
   * #extraBodyBytesForForge}) and {@link ForgeLoop} (via {@link #perasCertForgeSource}). The first
   * caller for a slot computes the segment from the live supplier; every later caller for the SAME
   * slot returns the identical pinned bytes — no TOCTOU, no {@code BLOCK_TOO_LARGE}/{@code
   * WrongBlockBodySizeBBODY} from a state change between packing and splicing. R2 NEW L-1: a
   * bounded 4-entry cache keyed by {@code (slot, supplier identity)} (was single-entry), so
   * overlapping multi-slot prebuild/rearm still pins each slot consistently. Guarded by
   * synchronized(PERAS_SLOT_LATCH).
   */
  private static final Object PERAS_SLOT_LATCH = new Object();

  /** Latch cache key: slot + supplier IDENTITY (suppliers have no meaningful equals). */
  private record PerasLatchKey(
      long slot,
      java.util.function.Supplier<java.util.Optional<com.zw3rk.bean.consensus.peras.PerasCert>>
          supplier) {
    @Override
    public boolean equals(Object other) {
      return other instanceof PerasLatchKey that && slot == that.slot && supplier == that.supplier;
    }

    @Override
    public int hashCode() {
      return Long.hashCode(slot) * 31 + System.identityHashCode(supplier);
    }
  }

  private static final int PERAS_LATCH_CACHE_CAPACITY = 4;

  /** Access-ordered so the eldest (least recently pinned/read) entry evicts first. */
  private static final java.util.LinkedHashMap<
          PerasLatchKey, java.util.Optional<com.zw3rk.bean.consensus.peras.PerasCert>>
      PERAS_LATCH_CACHE = new java.util.LinkedHashMap<>(PERAS_LATCH_CACHE_CAPACITY, 0.75f, true);

  /**
   * The pinned cert for {@code slot} from {@code supplier} (C-3): computes once per (slot, supplier
   * identity), then serves the pinned value. A {@code RuntimeException} from the supplier (e.g. a
   * store closed during shutdown) resolves to empty — the same fail-safe {@code ForgeLoop} applies
   * — and that empty resolution is pinned for the slot.
   */
  static java.util.Optional<com.zw3rk.bean.consensus.peras.PerasCert> pinnedPerasCertForSlot(
      long slot,
      java.util.function.Supplier<java.util.Optional<com.zw3rk.bean.consensus.peras.PerasCert>>
          supplier) {
    if (supplier == null) {
      return java.util.Optional.empty();
    }
    synchronized (PERAS_SLOT_LATCH) {
      var key = new PerasLatchKey(slot, supplier);
      var pinned = PERAS_LATCH_CACHE.get(key);
      if (pinned != null) {
        return pinned;
      }
      java.util.Optional<com.zw3rk.bean.consensus.peras.PerasCert> resolved;
      try {
        var got = supplier.get();
        resolved = got == null ? java.util.Optional.empty() : got;
      } catch (RuntimeException supplierFailure) {
        resolved = java.util.Optional.empty();
      }
      PERAS_LATCH_CACHE.put(key, resolved);
      while (PERAS_LATCH_CACHE.size() > PERAS_LATCH_CACHE_CAPACITY) {
        PERAS_LATCH_CACHE.remove(PERAS_LATCH_CACHE.keySet().iterator().next());
      }
      return resolved;
    }
  }

  /** Clear the slot latch (tests/shutdown): the next slot resolves fresh. */
  static void clearPerasSlotLatch() {
    synchronized (PERAS_SLOT_LATCH) {
      PERAS_LATCH_CACHE.clear();
    }
  }

  /** The installed boot inclusion supplier, or {@code null} when Peras is off. */
  static java.util.function.Supplier<java.util.Optional<com.zw3rk.bean.consensus.peras.PerasCert>>
      perasCertSupplierForForge() {
    return perasCertSupplierForForge;
  }

  /**
   * The in-body {@code peras_certificate} segment for {@code cert}: the cert's CBOR encoding as a
   * CBOR byte string — the ledger slot form {@code DijkstraCertificateSlots.readPeras} requires (a
   * bare CBOR array item is refused by the Haskell decoder). This segment is what {@code ForgeLoop}
   * splices as the body's third field and what the pack budget reserves.
   */
  static byte[] perasCertSegment(com.zw3rk.bean.consensus.peras.PerasCert cert) {
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeBytes(cert.encode())
        .toByteArray();
  }

  /**
   * The slot-keyed encoded-cert source for {@link ForgeLoop#setPerasCertSource}, adapted from the
   * boot inclusion supplier; {@code null} when Peras is off (the loop keeps its always-empty
   * default, byte-identical forged bodies).
   */
  public static java.util.function.LongFunction<java.util.Optional<byte[]>> perasCertForgeSource() {
    var supplier = perasCertSupplierForForge;
    if (supplier == null) {
      return null;
    }
    // C-3: ForgeLoop consults the SAME slot latch the pack budget pinned — identical bytes.
    return slot -> pinnedPerasCertForSlot(slot, supplier).map(ProducerWiring::perasCertSegment);
  }

  static long extraBodyBytesForForge(
      int protocolMajor,
      java.util.function.LongFunction<java.util.Optional<byte[]>> leiosCertSource,
      long slot) {
    return extraBodyBytesForForge(
        protocolMajor, leiosCertSource, slot, perasCertSupplierForForge);
  }

  /**
   * As {@link #extraBodyBytesForForge(int, java.util.function.LongFunction, long)} with an explicit
   * Peras inclusion supplier: reserves {@code leiosCertSegment.length + encodedPerasCert.length}
   * when the supplier fires (cooldown), else the absent 1-byte Peras segment. A {@code null}
   * supplier is the pre-Peras budget, byte-identical.
   */
  static long extraBodyBytesForForge(
      int protocolMajor,
      java.util.function.LongFunction<java.util.Optional<byte[]>> leiosCertSource,
      long slot,
      java.util.function.Supplier<java.util.Optional<com.zw3rk.bean.consensus.peras.PerasCert>>
          perasCertSource) {
    // A-ERA-FORGE: an unknown or pre-Conway major budgets as Conway here, which is harmless — this
    // sizes the body only, and ForgeLoop refuses to sign for a major whose era bean does not forge
    // (ERA_NOT_FORGEABLE) before it asks for the body.
    boolean forgeDijkstra =
        Era.forProtocolMajor(protocolMajor).map(e -> e == Era.DIJKSTRA).orElse(false);
    if (!forgeDijkstra) {
      return 0;
    }
    byte[] leiosCert =
        leiosCertSource == null
            ? DijkstraBlock.absentLeiosCertSegment()
            : leiosCertSource.apply(slot).orElse(DijkstraBlock.absentLeiosCertSegment());
    long perasBytes = DijkstraBlock.absentPerasCertSegment().length;
    if (perasCertSource != null) {
      // C-3: pin through the shared slot latch (identical decision ForgeLoop splices) and
      // never let a RuntimeException (closed store at shutdown) crash body building —
      // fall back to the absent-segment length, matching ForgeLoop's posture.
      try {
        var cert = pinnedPerasCertForSlot(slot, perasCertSource);
        if (cert.isPresent()) {
          // Reserve the actual segment length (byte-string head + encoded cert), exactly the
          // bytes ForgeLoop splices into the third body field.
          perasBytes = perasCertSegment(cert.get()).length;
        }
      } catch (RuntimeException encodeFailure) {
        perasBytes = DijkstraBlock.absentPerasCertSegment().length;
      }
    }
    return (long) leiosCert.length + perasBytes;
  }

  /**
   * The major the forge actually forges at: the birth-era floor when one is armed (birth wins shape
   * — a Conway birth stamped 12 still forges the Conway arm), else the forge stamp. Sizing the pack
   * for the stamp over-reserves on a stamped-12 Conway birth (harmless — {@code maxBlockBodySize}
   * refuses the overshoot — but a lost slot), so both pack call sites resolve through here.
   */
  static int forgeEraMajor(
      int stampMajor, com.zw3rk.bean.ledger.conway.Mempool.ForgeValidationState state) {
    return state != null && state.eraFloorMajor() > 0 ? state.eraFloorMajor() : stampMajor;
  }

  static long liveMaxBlockBodySize(java.util.function.Supplier<byte[]> servedPParams) {
    return liveMaxBlockBodySize(servedPParams, null);
  }

  /** As above with the WP6 genesis fallback (see {@link #blockPackingLimits}). */
  static long liveMaxBlockBodySize(
      java.util.function.Supplier<byte[]> servedPParams,
      com.zw3rk.bean.ledger.conway.ProtocolParams genesisFallback) {
    if (servedPParams == null && genesisFallback != null) {
      return genesisFallback.maxBlockBodySize();
    }
    if (servedPParams == null) {
      return 0;
    }
    try {
      byte[] cbor = servedPParams.get();
      return cbor == null || cbor.length == 0
          ? 0
          : SnapshotLoader.protocolParamsFromArray(cbor).maxBlockBodySize();
    } catch (RuntimeException e) {
      return 0;
    }
  }

  private static void warnBlockPackingFailClosed(
      java.util.concurrent.atomic.AtomicBoolean warned, String reason) {
    if (warned == null || warned.compareAndSet(false, true)) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚒️  WARNING: %s; forging empty block bodies until live block limits are available",
              reason));
    }
  }

  /**
   * #171: compose the leader-only forgeable gate ({@link com.zw3rk.bean.consensus.ForgeLoop}'s
   * {@code forgeableAtSlot}) from the single-peer read-only forge-skip gate and the event-driven
   * veto gate. Pure (no shared state) so the composition is unit-testable in isolation:
   *
   * <ul>
   *   <li>both null → {@code null} (no gate; the multi-peer / relay path, unchanged);
   *   <li>one null → the other, verbatim;
   *   <li>both → {@code forgeSkip AND veto}, short-circuit: if the single-peer gate says SKIP
   *       (defer to the follow loop's reorg) we never consult the veto — there is nothing to forge.
   * </ul>
   *
   * <p>Neither operand mutates any sink or reorg (the single-peer gate is a lock-free read; the
   * veto reads the tip + wall-clock), so the composed gate is safe to run on the forge thread. Both
   * operands are handed the SAME tip forgeSlot read (#133); when the veto is consulted its verdict
   * (which may carry a fresher tip its late-spin waited for) is the composed result.
   */
  static ForgeLoop.ForgeableGate composeForgeableGate(
      ForgeLoop.ForgeableGate forgeSkipGate, ForgeLoop.ForgeableGate vetoGate) {
    if (forgeSkipGate == null) {
      return vetoGate;
    }
    if (vetoGate == null) {
      return forgeSkipGate;
    }
    return (leaderSlot, tip) -> {
      ForgeLoop.Verdict skip = forgeSkipGate.decide(leaderSlot, tip);
      // Short-circuit: a single-peer SKIP wins (defer to the follow loop's reorg); otherwise the
      // veto's verdict — carrying the tip to build on — is the result.
      return skip.forge() ? vetoGate.decide(leaderSlot, tip) : skip;
    };
  }

  /**
   * Quarantine leadership after a σ-fold gap without stopping the follow loop. A fresh tracker is
   * the only recovery boundary: its monotone census is clean after deterministic replay, while a
   * tracker that has skipped a body can never silently become forgeable again.
   */
  static java.util.function.BooleanSupplier composeSigmaReadiness(
      java.util.function.BooleanSupplier inner,
      com.zw3rk.bean.consensus.runtime.LedgerStateTracker tracker) {
    return composeSigmaReadiness(inner, tracker == null ? null : tracker::sigmaDependentStateReady);
  }

  /**
   * S4b (fold-l0): the quarantine gate over an explicit σ-readiness source — the adopted tip's
   * {@code sigmaReady} in production. A null source enforces no quarantine (a boot with no stateful
   * stack), as a null tracker did.
   */
  static java.util.function.BooleanSupplier composeSigmaReadiness(
      java.util.function.BooleanSupplier inner, java.util.function.BooleanSupplier sigmaReady) {
    java.util.concurrent.atomic.AtomicBoolean warned =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    return () -> {
      if (sigmaReady != null && !sigmaReady.getAsBoolean()) {
        if (warned.compareAndSet(false, true)) {
          LOG.log(
              System.Logger.Level.WARNING,
              "⚒️  not forging: σ-dependent ledger state is quarantined after a fold failure;"
                  + " follow remains live, deterministic refold/restart required");
        }
        return false;
      }
      warned.set(false);
      return inner == null || inner.getAsBoolean();
    };
  }

  /** The partition forge-veto flag ({@code -Dcardano.bean.forge.partitionVeto}). Default OFF. */
  static final String PARTITION_VETO_PROP = "cardano.bean.forge.partitionVeto";

  /**
   * Partition forge-veto mode from {@code -Dcardano.bean.forge.partitionVeto} — {@code
   * off|monitor|enforce} (plus the legacy {@code true→enforce} / {@code false→off}). DEFAULT OFF —
   * unset ⇒ no partition veto ever (byte-identical to today). Set at deploy via the leios launch
   * flag: {@code monitor} first (soak the would-veto lines), then {@code enforce}.
   */
  static ForgeSyncGate.PartitionVetoMode partitionVetoMode() {
    return ForgeSyncGate.PartitionVetoMode.parse(System.getProperty(PARTITION_VETO_PROP));
  }

  /**
   * PROBLEM 3: the resolved partition forge-veto config as a one-line boot echo, so an operator can
   * VERIFY on the box that {@code mode} + {@code confirmFires} actually took effect (the live soak
   * had no such echo, so it could not confirm whether {@code -DpartitionVetoConfirmFires=1} was
   * honoured). Pure, so the exact format is unit-tested.
   *
   * @param mode the resolved {@code -Dcardano.bean.forge.partitionVeto} rollout mode
   * @param confirmFires the resolved {@code -Dcardano.bean.forge.partitionVetoConfirmFires} bar
   * @param activeSlotsPerSecond the density the multi-peer follower's watch/veto are gated on (0.0
   *     ⇒ unconfigured ⇒ the veto can never arm)
   */
  static String partitionVetoConfigEcho(
      ForgeSyncGate.PartitionVetoMode mode, int confirmFires, double activeSlotsPerSecond) {
    if (mode == ForgeSyncGate.PartitionVetoMode.OFF) {
      return "🛡 partition forge-veto: mode=off (-Dcardano.bean.forge.partitionVeto unset) —"
          + " disabled, byte-identical to today";
    }
    String armed =
        activeSlotsPerSecond > 0 ? "armed on the multi-peer follow path" : "density-unset ⇒ off";
    return String.format(
        java.util.Locale.ROOT,
        "🛡 partition forge-veto: mode=%s confirmFires=%d activeSlotsPerSecond=%.3f (%s) —"
            + " a CONFIRMED network partition (delivery drought past the e⁻⁷ bar, ≥confirmFires"
            + " fires, after a delivery baseline) %s elected slots",
        mode.name().toLowerCase(java.util.Locale.ROOT),
        confirmFires,
        activeSlotsPerSecond,
        armed,
        mode == ForgeSyncGate.PartitionVetoMode.ENFORCE ? "skips" : "logs a would-veto for");
  }

  /** The running hit count, advanced once per slot: a repeat consult of the same slot reuses it. */
  private static long hitNo(
      java.util.concurrent.atomic.AtomicLong hits,
      java.util.concurrent.atomic.AtomicLong lastSlot,
      long slot) {
    return lastSlot.getAndSet(slot) == slot ? hits.get() : hits.incrementAndGet();
  }

  /**
   * feat/partition-forge-veto: wrap the composed forgeable gate with the partition veto — the
   * leader-only decision on a CONFIRMED network partition. Consulted <b>first</b> (in ENFORCE a
   * confirmed partition skips before any inner gate runs), so during a persistent partition bean
   * emits no solo block to be orphaned.
   *
   * <ul>
   *   <li><b>OFF</b> (the default) ⇒ returns {@code inner} verbatim — byte-identical to today, no
   *       partition veto ever (guardrail 1).
   *   <li><b>not confirmed</b> (any mode) ⇒ delegates to {@code inner} (or {@code forgeOn(tip)}
   *       when {@code inner} is null — the leios path where no other gate is installed): a healthy
   *       / sole-producer / single-peer / first-suspicion slot forges exactly as before (guardrails
   *       2–5, all upheld by {@code partitionState} being HEALTHY on those paths).
   *   <li><b>MONITOR + confirmed</b> ⇒ log a would-veto line, then still delegate to {@code inner}
   *       (the block is emitted — soak-then-enforce).
   *   <li><b>ENFORCE + confirmed</b> ⇒ {@link ForgeLoop.Verdict#skip()} + the veto log.
   * </ul>
   *
   * <p>Both logs run on a degraded confirmed-partition slot (in ENFORCE we are skipping, not
   * forging; in MONITOR the log is off the hot path for a leios producer whose forges are minutes
   * apart), so an inline write costs nothing material. Pure aside from that log; safe on the forge
   * thread (it only reads the follower's volatile {@link MultiPeerFollower.PartitionState}
   * snapshot).
   */
  static ForgeLoop.ForgeableGate composePartitionVeto(
      ForgeLoop.ForgeableGate inner,
      ForgeSyncGate.PartitionVetoMode mode,
      java.util.function.Supplier<MultiPeerFollower.PartitionState> partitionState) {
    if (mode == ForgeSyncGate.PartitionVetoMode.OFF) {
      return inner; // guardrail 1: default OFF ⇒ byte-identical (inner may itself be null)
    }
    // PROBLEM 3: a monotonic counter of elected forge slots that hit a CONFIRMED partition (VETO in
    // enforce, would-veto in monitor). Closure-captured (no mutable static state), so the soak can
    // read the running firing rate from the log tail (…#N) and verify the veto engages next time.
    java.util.concurrent.atomic.AtomicLong confirmedForgeSlotHits =
        new java.util.concurrent.atomic.AtomicLong();
    // A re-forge of the same led slot consults this gate again; it is one elected slot, so it is
    // counted once (the log line repeats with the same number).
    java.util.concurrent.atomic.AtomicLong lastHitSlot =
        new java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE);
    return (leaderSlot, tip) -> {
      MultiPeerFollower.PartitionState ps = partitionState.get();
      switch (ForgeSyncGate.partitionVetoDecision(mode, ps.confirmed())) {
        case VETO -> {
          LOG.log(
              System.Logger.Level.WARNING,
              String.format(
                  "⛔ forge veto #%d: network partition (no delivery %ds, %d solo blocks would"
                      + " orphan) — skipping slot %d",
                  hitNo(confirmedForgeSlotHits, lastHitSlot, leaderSlot),
                  ps.droughtSeconds(),
                  ps.soloBlocks(),
                  leaderSlot));
          return ForgeLoop.Verdict.skip();
        }
        case MONITOR_LOG ->
            // Soak: log what ENFORCE would have skipped, then fall through and forge anyway.
            LOG.log(
                System.Logger.Level.WARNING,
                String.format(
                    "⛔ would-veto (monitor) #%d: network partition (no delivery %ds, %d solo blocks"
                        + " would orphan) — slot %d",
                    hitNo(confirmedForgeSlotHits, lastHitSlot, leaderSlot),
                    ps.droughtSeconds(),
                    ps.soloBlocks(),
                    leaderSlot));
        case FORGE -> {
          /* not confirmed (or OFF, unreachable here) — the inner gate decides below */
        }
      }
      // Not vetoed ⇒ the remaining gates decide; a null inner is the leios/relay path where no
      // other gate is installed, so forge on the tip forgeSlot read (byte-identical to ALWAYS).
      return inner == null ? ForgeLoop.Verdict.forgeOn(tip) : inner.decide(leaderSlot, tip);
    };
  }

  /**
   * #178 (FG-1): the MONITOR-mode forge-veto verdict for a led slot, with its per-forge diagnostic
   * log routed through {@code telemetry} (the shared async drain) instead of an inline synchronized
   * {@code System.err.printf} on the forge critical path.
   *
   * <p><b>RCA.</b> On preview/preprod ({@code --forge-veto monitor}) this gate is the whole {@code
   * forge_gate} StageTiming stage, and its inline {@code System.err.printf} — a synchronized,
   * auto-flushed {@code PrintStream} write, contended by ~40 forge/serve threads and redirected to
   * a file — cost ~0.4 ms <em>on every led slot</em>, inside {@code forgeSlot}'s {@code
   * synchronized} block. Leios ({@code --abandon-equal-height-fork}, veto OFF) does only a
   * lock-free snapshot read here, hence its ~0.01 ms. The stage does <b>no</b> VRF prove (that is
   * the earlier {@code vrf} stage, already served from the #75/#82 leader-VRF cache) and no {@code
   * preferCandidate} tiebreak (that is {@code mayForge}, upstream of {@code forgeSlot} and outside
   * every StageTiming bucket) — the cost was purely this telemetry write.
   *
   * <p><b>Fix.</b> MONITOR never blocks — it <em>always</em> forges on the tip {@code forgeSlot}
   * read; only <em>where/when</em> the "would FORGE/SKIP" line is written changes, never the
   * decision. The {@link ForgeSyncGate#forgeAction ForgeAction} it logs — the ENFORCE-equivalent
   * verdict (height-only lag axis plus the equal-height VRF tiebreak under the abandon policy, so
   * the soak telemetry calibrates exactly what ENFORCE will do) — and the {@code lag} string are
   * built <em>inside</em> the submitted task, so neither the formatting nor the flush sits in the
   * {@code forge_gate} stage. This mirrors #164 (the 🎲 decision log) and #141 (the ⚒️ forge log),
   * which moved their writes off the forge thread the same way.
   *
   * <p>Extracted (and sink-parameterised) from the vetoGate lambda so it is unit-testable: a test
   * drives it with a recording {@link ForgeTelemetrySink}, asserts the verdict is the
   * byte-identical {@code forgeOn(tip)} and that the log is <em>submitted</em> (deferred off the
   * forge path), never run inline. The live drain is {@link ForgeTelemetrySink#DIRECT} until {@code
   * runConsolidated} publishes the async one — but the gate only runs on the producer thread,
   * started after that publish, so a live forge always routes through the async drain.
   */
  /**
   * Peras Wave P2: the weighted monitor verdict — MONITOR must log the ENFORCE-equivalent verdict,
   * and ENFORCE is weighted (see the spinner overload), so the height-only + equal-height-only
   * refinement here is audited and replaced when boosts are active. The snapshot overload below is
   * the production form (BLOCKER-3); this separate-supplier form is the legacy test seam and
   * delegates to it with one adapted snapshot read per deferred task.
   */
  static ForgeLoop.Verdict monitorForgeVetoVerdict(
      long leaderSlot,
      Optional<StoredBlock> tip,
      long wallClockSlot,
      long nowMillis,
      long staleTipThreshold,
      double activeSlotsPerSecond,
      long bestCandidateBlockNo,
      boolean following,
      java.util.function.Supplier<SelectView> ourTipView,
      java.util.function.Supplier<ForgeSyncGate.BestCandidateTip> bestCandidate,
      boolean abandonOwnForkAtEqualHeight,
      ChainOrder order,
      java.util.function.Supplier<ForgeSyncGate.WeightedBoosts> weightedBoosts,
      ForgeTelemetrySink telemetry) {
    // Legacy separate-supplier seam (tests): adapt to ONE snapshot read in the deferred task.
    return monitorForgeVetoVerdict(
        leaderSlot,
        tip,
        wallClockSlot,
        nowMillis,
        staleTipThreshold,
        activeSlotsPerSecond,
        bestCandidateBlockNo,
        following,
        ourTipView,
        () -> {
          ForgeSyncGate.WeightedBoosts b = weightedBoosts == null ? null : weightedBoosts.get();
          return new ForgeSyncGate.ForgeGateSnapshot(
              bestCandidate == null ? null : bestCandidate.get(),
              b == null ? ForgeSyncGate.WeightedBoosts.INACTIVE : b,
              null);
        },
        abandonOwnForkAtEqualHeight,
        order,
        telemetry);
  }

  /**
   * Peras Wave P2 BLOCKER-3: as the weighted overload, but best candidate + boosts come from ONE
   * atomic {@link ForgeSyncGate.ForgeGateSnapshot} read inside the deferred task — eliminating both
   * the torn {@code (best, boosts)} pair and the double-{@code get()} TOCTOU NPE in the
   * weighted-ahead computation below.
   */
  static ForgeLoop.Verdict monitorForgeVetoVerdict(
      long leaderSlot,
      Optional<StoredBlock> tip,
      long wallClockSlot,
      long nowMillis,
      long staleTipThreshold,
      double activeSlotsPerSecond,
      long bestCandidateBlockNo,
      boolean following,
      java.util.function.Supplier<SelectView> ourTipView,
      java.util.function.Supplier<ForgeSyncGate.ForgeGateSnapshot> forgeGateSnapshot,
      boolean abandonOwnForkAtEqualHeight,
      ChainOrder order,
      ForgeTelemetrySink telemetry) {
    long tipSlot = tip.map(StoredBlock::slotNo).orElse(Long.MIN_VALUE);
    long tipBlk = tip.map(StoredBlock::blockNo).orElse(Long.MIN_VALUE);
    // Defer the ForgeAction compute + the synchronized System.err.printf (format + flush) to the
    // async drain, so the forge_gate stage carries none of it. The captured primitives make the
    // logged decision reflect the forge-time state; monitor never blocks (always forgeOn(tip)).
    // The suppliers below are evaluated INSIDE the deferred task (never on the forge path): the
    // SelectView projection decodes the already-captured tip header, and the best-candidate
    // snapshot is the torn-free follower view — no chainDb re-read, so the logged verdict is the
    // forge-time one ENFORCE would have taken.
    telemetry.submit(
        () -> {
          // The ENFORCE-equivalent fork choice: height-only, plus the equal-height VRF tiebreak
          // under the abandon policy (mirrors LateForgeSpinner.awaitForgeableTip). Without it
          // MONITOR would log FORGE on an equal-height fork ENFORCE would skip, and the recount
          // would under-count the fork axis wherever --abandon-equal-height-fork is on.
          // Peras P2 AUDIT: mirror the weighted spinner (ENFORCE-equivalence): active boosts
          // decide by total weight at ANY heights; inactive ⇒ legacy height + equal-height VRF.
          // BLOCKER-3: ONE atomic snapshot read — best + boosts from the same publication;
          // `best` below is the captured local (never a second supplier get — the old
          // 4776/4782 double-read NPE hazard is gone).
          ForgeSyncGate.ForgeGateSnapshot snap =
              forgeGateSnapshot == null ? null : forgeGateSnapshot.get();
          ForgeSyncGate.BestCandidateTip best = snap == null ? null : snap.best();
          ForgeSyncGate.WeightedBoosts boosts =
              snap == null
                  ? null
                  : snap.boostsForCurrentTip(tip.map(b -> b.hash()).orElse(null));
          boolean forkChoiceOk;
          if (boosts != null
              && boosts.active()
              && ourTipView != null
              && snap != null
              && order != null) {
            SelectView ours = ourTipView.get();
            forkChoiceOk =
                (best == null || ours == null)
                    ? ForgeSyncGate.onBestValidatedChain(tipBlk, bestCandidateBlockNo)
                    : ForgeSyncGate.onBestValidatedChain(
                        ours, best, abandonOwnForkAtEqualHeight, order, boosts);
          } else {
            forkChoiceOk = ForgeSyncGate.onBestValidatedChain(tipBlk, bestCandidateBlockNo);
            if (forkChoiceOk
                && abandonOwnForkAtEqualHeight
                && ourTipView != null
                && snap != null
                && order != null) {
              SelectView ours = ourTipView.get();
              if (best != null
                  && ours != null
                  && best.view() != null
                  && best.view().blockNo() == tipBlk) {
                forkChoiceOk = ForgeSyncGate.onBestValidatedChain(ours, best, true, order);
              }
            }
          }
          ForgeSyncGate.ForgeAction action =
              ForgeSyncGate.forgeAction(
                  tipSlot,
                  tipBlk,
                  leaderSlot,
                  wallClockSlot,
                  nowMillis,
                  nowMillis,
                  staleTipThreshold,
                  bestCandidateBlockNo,
                  following,
                  forkChoiceOk);
          // Stale-tip redesign 2026-11-28: the dashboard / vetocompare script parses the
          // "[forge-veto monitor]" prefix; the lag-axis inputs ride along as fields. lag=-1 and
          // p_no_block=n/a when there is no tip. peer_tip_ahead is the validated-candidate
          // evidence — the real stale-fork signal on a low-density net, where a large lag alone
          // is ordinary Poisson spacing. peer_ahead_blocks is the signed distance
          // (best − ours; n/a when either height is unknown) so recounts can read exactly how
          // far ahead the peer was — vetoge2 vetoes only at +2 or more (one above is a fair
          // slot battle our forge can still win).
          String lagProse =
              tipSlot == Long.MIN_VALUE ? "no-tip" : (wallClockSlot - tipSlot) + " slots";
          long lag = tipSlot == Long.MIN_VALUE ? -1 : wallClockSlot - tipSlot;
          String pNoBlock =
              tipSlot == Long.MIN_VALUE
                  ? "n/a"
                  : String.format(
                      java.util.Locale.ROOT,
                      "%.4g",
                      ForgeSyncGate.noBlockProbability(lag, activeSlotsPerSecond));
          boolean weightedAhead =
              boosts != null && boosts.active() && tipBlk != Long.MIN_VALUE && best != null;
          long weightedPeerAheadBlocks = Long.MIN_VALUE;
          if (weightedAhead) {
            long ourTotalW = ForgeSyncGate.saturatingAdd(tipBlk, boosts.ourBoost());
            long candTotalW =
                ForgeSyncGate.saturatingAdd(best.view().blockNo(), boosts.candBoost());
            weightedPeerAheadBlocks = candTotalW - ourTotalW;
          }
          boolean peerTipAhead =
              weightedAhead
                  ? weightedPeerAheadBlocks > 0
                  : bestCandidateBlockNo != Long.MIN_VALUE
                      && (tipBlk == Long.MIN_VALUE || tipBlk < bestCandidateBlockNo);
          long peerAheadBlocks =
              weightedAhead
                  ? weightedPeerAheadBlocks
                  : (tipBlk == Long.MIN_VALUE || bestCandidateBlockNo == Long.MIN_VALUE)
                      ? Long.MIN_VALUE
                      : bestCandidateBlockNo - tipBlk;
          String peerAheadStr =
              peerAheadBlocks == Long.MIN_VALUE ? "n/a" : Long.toString(peerAheadBlocks);
          LOG.log(
              System.Logger.Level.WARNING,
              String.format(
                  java.util.Locale.ROOT,
                  "⚒️  [forge-veto monitor] leader slot %d: tip %s behind wall-clock"
                      + " (lag=%d threshold=%d p_no_block=%s peer_tip_ahead=%b"
                      + " peer_ahead_blocks=%s) — would %s"
                      + " (forging anyway)",
                  leaderSlot,
                  lagProse,
                  lag,
                  staleTipThreshold,
                  pNoBlock,
                  peerTipAhead,
                  peerAheadStr,
                  action));
        });
    return ForgeLoop.Verdict.forgeOn(tip);
  }

  /** How often (in slots) the throttled "catching up / on a fork" forge-skip warning may repeat. */
  private static final long SYNC_WARN_EVERY_SLOTS = 30;

  /**
   * Whether the throttled forge-skip warning is due: the FIRST time ({@code lastWarnSlot ==
   * Long.MIN_VALUE}, the unset {@code lastSyncWarnSlot} sentinel) and then at most once per {@link
   * #SYNC_WARN_EVERY_SLOTS}. Computed overflow-safe: the previous inline {@code wallClockSlot -
   * lastWarnSlot >= 30} with the {@code Long.MIN_VALUE} sentinel UNDERFLOWED to a negative
   * difference, so the condition was never true and the warning NEVER fired — silently hiding the
   * from-genesis caught-up deadlock that {@link ForgeSyncGate#caughtUp} now fixes (no warning ⇒ the
   * sole producer looked merely idle, not vetoed). Short-circuiting the sentinel keeps it honest.
   */
  static boolean dueForSyncWarn(long lastWarnSlot, long wallClockSlot) {
    return lastWarnSlot == Long.MIN_VALUE || wallClockSlot - lastWarnSlot >= SYNC_WARN_EVERY_SLOTS;
  }

  /**
   * P1.1 (#143): bean's own adopted ChainDb tip projected into a Praos {@link SelectView} for the
   * VRF-aware forge gate, or {@code null} when there is no tip. Decodes bean's OWN forged/adopted
   * tip header (always era-valid) once per slot on the chain-level gate — negligible. Defensive: a
   * decode hiccup returns {@code null} so the fork sub-gate fails open (the caught-up gate still
   * governs the stale-tip axis) rather than throwing on the forge thread.
   */
  private static SelectView safeTipView(ChainDb chainDb) {
    var tip = chainDb.tip();
    if (tip.isEmpty()) {
      return null;
    }
    try {
      return SelectView.from(BlockHeader.decode(tip.get().header()));
    } catch (RuntimeException e) {
      return null; // never break the forge thread on a tip-decode edge case ⇒ fail open
    }
  }

  /**
   * The forge-time own-tip projection for the MONITOR log: decodes the already-captured tip header
   * (never a chainDb re-read — the async drain may run after the tip advanced, and the forge path
   * must not carry the decode). Fail-open {@code null}, as in {@link #safeTipView}.
   */
  private static SelectView vetoOwnTipView(Optional<StoredBlock> tip) {
    if (tip.isEmpty()) {
      return null;
    }
    try {
      return SelectView.from(BlockHeader.decode(tip.get().header()));
    } catch (RuntimeException e) {
      return null; // never break the telemetry drain on a tip-decode edge case ⇒ fail open
    }
  }

  /**
   * Stale-tip redesign 2026-11-28: the chain's active-slot coefficient as the veto density — the
   * exact genesis rational ({@code 0.05 → 1/20}, as cardano-node parses it), never a bean constant.
   * The one f the validators also use ({@code ProductionStage} K-FPARAM), so the lag threshold the
   * producer actually enforces ({@link ForgeSyncGate#resolveStaleTipThreshold} via the call site
   * below) follows the genesis f. Extracted so the praos→f wiring is unit-testable.
   */
  static double vetoActiveSlots(PraosParams praos) {
    return praos.activeSlotCoeff().numerator().doubleValue()
        / praos.activeSlotCoeff().denominator().doubleValue();
  }

  /**
   * WS91: the forge's own epoch schedule, routed through the ONE genesis-derived seam ({@link
   * FullNodeMain#followEpochSchedule}) the follow path, the Leios producer and (via {@link
   * BootServices#scheduleEpochsFor}) the leadership emitter already use, instead of reimplementing
   * its fromGenesis/forNetwork guard inline without the Byron-prefix fail-closed check
   * (BEAN-ADR-20260817-18): before this fix a from-genesis forge boot on a Byron-prefixed named
   * network silently forged against {@code EpochSchedule.fromGenesis(epochLength)} instead of
   * refusing — the same class of wrong-epoch-boundary bug WS90 found at {@code GovernanceBoot}.
   */
  static EpochSchedule forgeEpochsFor(
      boolean fromGenesis, Optional<ShelleyGenesis> shelleyGenesis, String network) {
    return FullNodeMain.followEpochSchedule(fromGenesis, shelleyGenesis, network);
  }

  /**
   * The producer's epoch-nonce (η) source, by follow topology. The three cases — and why a
   * snapshot-less devnet MUST self-maintain:
   *
   * <ul>
   *   <li><b>multi-peer</b> ({@code override != null}, a {@link LiveEpochNonce}): the network η of
   *       the selected chain, published from the winning per-peer validator on each adoption (the
   *       shared HeaderMonitor is not fed under multi-peer). Seeded from genesis by {@code
   *       LiveEpochNonce.seedIfUnset} so the first slot is not skipped — see below.
   *   <li><b>from-genesis single-peer</b> ({@code fromGenesis}, override null): there is no follow
   *       η yet — the HeaderMonitor is empty until a block is followed, and on an all-bean devnet
   *       bean IS the η source. Return {@code null} so {@link BlockProducer} self-maintains η from
   *       the seeded neutral nonce (it folds its own forged blocks; exact within the genesis
   *       epoch). <b>WITHOUT this</b> the single-peer producer would read the empty HeaderMonitor →
   *       {@code forEpoch(0)} is null every slot → it never forges: the genesis bootstrap deadlock
   *       (no η ⇒ no forge ⇒ no followed block ⇒ no η). This is the single-peer twin of the
   *       multi-peer {@code seedIfUnset} fix — both break the same chicken-and-egg from genesis.
   *   <li><b>snapshot single-peer</b> (override null, monitor present, not from-genesis): the
   *       HeaderMonitor maintains the network-matching η (G1a-verified) from every followed block;
   *       return it only when the follow has reached the slot's epoch (it lags the tip by seconds
   *       at a boundary), else null ⇒ the producer skips that slot rather than forge a stale-η
   *       block.
   * </ul>
   */
  static BlockProducer.FollowEpochNonce resolveFollowEpochNonce(
      BlockProducer.FollowEpochNonce override, HeaderMonitor headerMonitor, boolean fromGenesis) {
    return resolveFollowEpochNonce(override, headerMonitor, fromGenesis, null);
  }

  /**
   * S4b (fold-l0): {@link #resolveFollowEpochNonce(BlockProducer.FollowEpochNonce, HeaderMonitor,
   * boolean)} with the adopted tip's η snapshot for the single-peer snapshot arm. The override
   * (multi-peer) and from-genesis (self-maintained) arms are unchanged (Q5/N4); without a {@link
   * LiveLedger} the arm keeps today's monitor snapshot.
   */
  static BlockProducer.FollowEpochNonce resolveFollowEpochNonce(
      BlockProducer.FollowEpochNonce override,
      HeaderMonitor headerMonitor,
      boolean fromGenesis,
      LiveLedger live) {
    if (override != null) {
      return override;
    }
    if (fromGenesis || headerMonitor == null) {
      return null;
    }
    // ZD56 sibling: the immediate next epoch is served once its η is frozen, like
    // LiveEpochNonce.forEpoch (FOLLOW-6) — else the first slots of E+1 are forfeited (#137).
    // One snapshot per adoption (S4b): the tip's η snapshot applies the same freeze rule the
    // monitor snapshot below does, resolved once per adopted block instead of per forge slot,
    // so the read cannot straddle a boundary tick (ZD56 torn read).
    if (live != null) {
      return epoch -> live.tip().epochNonceFor(epoch).orElse(null);
    }
    return epoch -> headerMonitor.epochSnapshot().forEpoch(epoch);
  }

  /**
   * #68 liveness window: a peer announcement (the running-max network tip) counts as "fresh" —
   * proof the follow is live — only if observed within this many millis. ~4–5 Preview block
   * intervals: a healthy follow sees a RollForward every ~20 s, while the 4400466 stall went 6 min
   * without one. An older stamp ⇒ blind follow ⇒ the gate's wall-clock backstop engages (see
   * ForgeSyncGate).
   */
  private static final long NETWORK_TIP_FRESH_MILLIS = 90_000;

  /**
   * FORGE-6: the loud startup warning for a producer running with its network-sync gates
   * <b>inert</b> — no network-tip signal source is wired, so {@code netFresh=true} / {@code
   * following=false} and the caught-up gate, the #177 peer-ahead-by-height floor, {@code
   * tipTooStaleToForge} and the fork-choice gate all fail open. This is deliberate for a
   * sole-producer devnet (its own tip IS the chain), but the identical single-{@code --target}
   * wiring also covers a real-network producer following one relay — where forging on a stale tip
   * is the #68/#137 orphan class. Announcing it at startup means an operator on a single-target
   * real-network producer is never silently gate-open.
   *
   * @param networkTipSignalsWired whether a real network-tip signal source (the multi-peer {@code
   *     LiveEpochNonce}) is wired — {@code true} ⇒ the gates are live and no warning is needed
   * @return the warning to log, or empty when the tip signals are wired
   */
  public static Optional<String> gateOpenStartupWarning(boolean networkTipSignalsWired) {
    if (networkTipSignalsWired) {
      return Optional.empty();
    }
    return Optional.of(
        "⚠️  --producer: no network-tip signal source (single --target / sole-producer path) —"
            + " the caught-up, peer-ahead-by-height, tip-too-stale and fork-choice sync gates are"
            + " ALL running GATE-OPEN (fail-open). Fine for a sole-producer devnet, but a"
            + " real-network producer following one relay can forge on a stale tip (the #68/#137"
            + " orphan class). Use --peers for multi-peer follow to arm the gates.");
  }

  /**
   * Parameter object for {@link #startBlockProducer}. It replaces a 41-parameter positional
   * signature (ARCH-1 / TEL-1 in the 2026-08-23 code-quality review: a transposition compiled
   * silently whenever two argument types coincided). The per-component RCA rationale is carried
   * verbatim on the components below; {@code startBlockProducer} destructures them straight back
   * into locals so its body is byte-for-byte unchanged.
   */
  public record ProducerSpec(
      java.util.List<Path> poolKeysDirs,
      int protocolMajorArg,
      String network,
      NetworkTarget target,
      ChainDb chainDb,
      LedgerStateTracker tracker,
      HeaderMonitor headerMonitor,
      byte[] snapshotStateBytes,
      // T1.5 (#51): the loaded shelley-genesis (empty on a snapshot net). On a snapshot-less devnet
      // it supplies the system-start, epoch schedule, stability window, active-slot coeff and the
      // genesis (neutral) η/epoch — the consensus seed the snapshot would otherwise carry.
      Optional<ShelleyGenesis> shelleyGenesis,
      // K-FPARAM / C-KESGEN: the node's one set of Praos constants (f, ⌈4k/f⌉, KES bounds) — the
      // SAME instance the follow validators were built with, so forge and validator agree.
      PraosParams praos,
      java.util.function.Supplier<byte[]> servedPParams,
      Mempool mempool,
      BlockSink localAdoptionSink,
      boolean enforce,
      BlockProducer.FollowEpochNonce overrideEpochNonce,
      java.util.function.LongSupplier networkTipSlot,
      java.util.function.LongSupplier networkTipObservedAtMillis,
      boolean forgeSpinToBoundary,
      long forgeSpinPreBoundaryMillis,
      LatencyStats latency,
      DiffusionTracker diffusion,
      // #114: per-forge network adoption verdict; registered on each forge, resolved by its
      // follow-sink half. Nullable ⇒ verdict logging off (no forged block is registered).
      ForgeAdoptionTracker forgeAdoption,
      // FAD-09: joins producer led-slot outcomes with forgeAdoption's verdict stream for the
      // adopted / eligible-led KPI. Nullable ⇒ the legacy CSV/log streams still run.
      ForgeAdoptionLedger forgeAdoptionLedger,
      // 2026-08-28 orphan-run containment: rider strike-ledger fed by every forge (manifest) and
      // by forgeAdoption's verdict stream (in FullNodeMain's composed sink). Detection (the
      // [forge-poison] alarm) is always on when non-null; the forge-side body filter arms only
      // under -Dcardano.bean.forge.poisonBench=true. Nullable ⇒ no detection, no filtering.
      ForgePoisonBench poisonBench,
      // #101 fork-choice gate: the highest validated cross-peer candidate height — mayForge skips a
      // slot when bean's tip is behind it (don't forge a stale-fork born-orphan). Long.MIN_VALUE on
      // the single-peer path ⇒ fail-open. #104: the gate reads this in-memory only; adoption runs
      // on MultiPeerFollower's continuous selection ticker, never on this forge thread.
      java.util.function.LongSupplier bestCandidateBlockNo,
      // BLOCKER-3: the follower's atomic forge-gate snapshot (best candidate + normalized boosts
      // + our-tip hash, ONE volatile publication). Every forge consumer reads it ONCE per
      // evaluation so (best, boosts) can never tear on an unchanged our-tip hash. Null on the
      // single-peer path ⇒ the gates fail open; INACTIVE boosts ⇒ legacy raw-blockNo gates
      // bit-for-bit (--peras off).
      java.util.function.Supplier<ForgeSyncGate.ForgeGateSnapshot> forgeGateSnapshot,
      // feat/partition-forge-veto: the follower's torn-free partition signal (confirmed flag +
      // drought/solo evidence for the log). Wired to followerRef.get().partitionState(); returns
      // PartitionState.HEALTHY on the single-peer path / before the follower exists ⇒ never veto.
      java.util.function.Supplier<MultiPeerFollower.PartitionState> partitionState,
      // P1.1 (#143): the NodeConfig.abandonOwnForkAtEqualHeight() policy — only under it does the
      // gate's equal-height VRF tiebreak arm (the no-relay multi-peer producer, e.g. leios). A
      // relayed producer (preview/preprod) keeps the strict height-only equal-height forge it wins.
      boolean abandonOwnForkAtEqualHeight,
      // #171 adopt-best-before-forge (LIVE-SAFE redesign): the single-peer reorg engine SHARED with
      // the --target follow loop. The producer NEVER reorgs here — it only reads the engine's
      // lock-free forgeShouldDeferToNetworkBranch snapshot to decide whether to SKIP this forge
      // slot, because our tip is a known-losing private fork the follow loop is about to adopt. All
      // reorg / sink mutation stays on the follow thread (the reverted first #171 mutated the sink
      // from this thread and wedged the live node). Null on the multi-peer path ⇒ no skip.
      SinglePeerForkReorg preForgeReorg,
      // #137 event-driven forge veto: the shared tip-event bus (the follow publishes adoptions, the
      // late-spin awaits them), the rollout mode (OFF/MONITOR/ENFORCE), and the tunables K (slots
      // behind wall-clock ⇒ too stale to forge) and W (millis past the leader slot to wait for a
      // fresh tip before skipping). When the veto is active the stale-tip gate moves OFF mayForge
      // into the leader-only forgeable gate so the producer can forge LATE on a recovered tip.
      TipEvents tipEvents,
      NodeConfig.ForgeVetoMode forgeVetoMode,
      long forgeMaxSlotsBehind,
      // Stale-tip redesign 2026-11-28: whether the operator explicitly set the K above (else the
      // lag threshold is derived from f + forgeVetoStalePBound).
      boolean forgeMaxSlotsBehindSet,
      double forgeVetoStalePBound,
      long forgeLateSpinMillis,
      // leios-512 fix #1: the INDEPENDENT AHEAD-on-a-private-fork veto — its own rollout mode plus
      // the delivery-drought view it reads at forge-time (the last genuine peer-delivery stamp,
      // bean's own forges since it, the competing peer chain — E53) and the net's active-slot
      // density. Null view ⇒ no follower yet ⇒ fail open. See ForgeSyncGate#aheadForkVeto.
      NodeConfig.ForgeVetoMode aheadForkVetoMode,
      java.util.function.Supplier<ForgeSyncGate.DeliveryDroughtView> deliveryDrought,
      java.util.function.DoubleSupplier activeSlotsPerSecond,
      // Forge-on-partition guard (b): the INDEPENDENT bounded no-delivery veto — its own rollout
      // mode plus the suppression window (millis). Reads the same delivery-drought view (stamp +
      // baseline); unlike the ahead-fork veto it needs no peer-ahead evidence and unlike the
      // partition veto no confirmed reconnect failure — a pure delivery-clock bound. Default OFF.
      NodeConfig.ForgeVetoMode noDeliveryVetoMode,
      long noDeliveryVetoWindowMillis,
      // FAD-11: when the producer relies on an owned public relay, skip leader slots until the
      // startup health gate proves the relay fan-out carries this producer's current tip.
      java.util.function.BooleanSupplier relayHealthReady,
      // M9 T2 (--leios-produce): the live Leios producer service, or null when Leios production is
      // off. When present, each forged RB also forges + publishes an EB (onForgeTick), and the
      // forge embeds a ready quorum certificate (leiosCertSource → ForgeLoop.setLeiosCertSource).
      com.zw3rk.bean.node.leios.LeiosProducerService leios,
      // #168 (LX2): the Dijkstra Leios header-format mode (--leios-header-mode auto|v1|v2). AUTO
      // (default) follows the shared detector below; v1/v2 force 10-/12-field. Threaded to each
      // pool's ForgeLoop via buildPoolProducer → setLeiosHeaderMode.
      com.zw3rk.bean.consensus.LeiosHeaderMode leiosHeaderMode,
      // #168 (LX2): the shared network-format detector the follow path feeds with the format of
      // each canonical adopt; in AUTO mode each pool's ForgeLoop reads its shouldForgeV2 verdict so
      // the forge auto-switches 10→12-field when the network definitively moves — no redeploy.
      com.zw3rk.bean.consensus.LeiosHeaderFormatDetector leiosHeaderDetector,
      // #169 (Lat-1) opportunistic announce: the shared fast-path buffer each pool's ForgeLoop
      // publishes its just-forged block into, and the serve-path ChainDbChainReader consults FIRST,
      // so a peer parked at our tip is rolled the header forward at forge-time. Null ⇒ the fast
      // path
      // is off (behaviour byte-for-byte unchanged).
      com.zw3rk.bean.network.protocols.PendingHeaderBuffer announceBuffer,
      // #172 (SW-2) trusted block PUSH: the shared sink each pool's ForgeLoop offers its
      // just-forged
      // block's ns8Header + cardanoBlock bytes to, so the producer's authenticated relay-push
      // client (RelayUpstreamClient → RelayBlockPushClient) pushes it downstream at forge-time.
      // Null
      // ⇒ no push wired (behaviour byte-for-byte unchanged); the SW-2 flag also gates the client
      // end.
      com.zw3rk.bean.consensus.ForgeLoop.BlockPushSink blockPushSink,
      java.util.function.BooleanSupplier running,
      // WS76 F5: the rules of a forging slot's epoch (BlockValidator::rulesForSlot), or null.
      java.util.function.LongFunction<BlockValidator.Rules> forgeRulesForSlot,
      // S4b (fold-l0): the LiveLedger for the forge's η/σ reads (null ⇒ the tracker/monitor
      // arms below, as today).
      LiveLedger liveLedger,
      // WB-11: the schedule's birth era (empty when no fork schedule is configured or no
      // shelley genesis is loaded). The forge shapes its blocks by this era, not by the
      // stamped ledger major.
      java.util.Optional<com.zw3rk.bean.network.protocols.era.Era> birthEra,
      // The live ENACTED protocol major of a snapshot-less (from-genesis) boot, which has no served
      // pparams: the parameter follower's folded enacted array. Null on a snapshot boot or when
      // unavailable; the forge then reads the mempool's era-pinned major alone.
      java.util.function.LongSupplier enactedMajor) {}

  /**
   * DEF-5 escalation (owner decision 2026-08-24): the pool-start loop below isolates one broken key
   * dir from the others (a missing/corrupt {@code kes.skey}/{@code vrf.skey}/{@code opcert.cert}
   * must not kill a healthy BEAN2..BEAN10-style sibling pool), but when {@code keyDirs} is
   * non-empty and EVERY dir failed, {@code started} comes out at zero — a configured {@code
   * --producer} that cannot forge at all. Degrading silently to a healthy-looking follower hides
   * that from a supervisor that only watches the exit code / log level, so this throws instead: a
   * configured producer that cannot forge is an incident, not a quiet mode change.
   *
   * <p>{@code keyDirs.isEmpty()} is excluded on purpose — it is the "no --producer" case (never
   * actually reached from {@link #startBlockProducer}, since an empty {@code poolKeysDirs} is
   * defaulted to a single wallet dir before the loop runs), kept here only so the guard states its
   * own precondition rather than relying on the caller never passing an empty list.
   */
  static void requireStartedPools(int started, java.util.List<Path> keyDirs) {
    if (started == 0 && !keyDirs.isEmpty()) {
      throw new IllegalStateException(
          "--producer: configured with "
              + keyDirs.size()
              + " pool key dir(s) but ZERO pools could be started — refusing to run as a silent"
              + " follower; fix the key dirs or remove --producer");
    }
  }

  /**
   * WB-11: the schedule's birth era for the forge, when the boot is fork-scheduled: the staged node
   * config's {@code Test*HardForkAtEpoch} schedule ({@link com.zw3rk.bean.node.genesis.BirthEra} —
   * the same rule the wrapper enforces) judged against the loaded shelley genesis major. Empty on
   * every other boot — no shelley genesis (a snapshot net), no schedule (the legacy rule judges the
   * stamped major alone, as before), or a refused combination (a scheduled refusal aborts the boot
   * in {@link BootConfigStage}, so the forge never sees it). Never throws.
   */
  static Optional<Era> birthEraFor(
      NodeConfigFile nodeConfig, Optional<ShelleyGenesis> shelleyGenesis) {
    if (shelleyGenesis.isEmpty()
        || !com.zw3rk.bean.node.genesis.BirthEra.isScheduled(
            nodeConfig.loaded() ? nodeConfig.keys() : null)) {
      return Optional.empty();
    }
    return com.zw3rk.bean.node.genesis.BirthEra.infer(
            nodeConfig.loaded() ? nodeConfig.keys() : null, shelleyGenesis.get().protocolMajor())
        .birth();
  }

  /**
   * CON-14: this pool's live relative stake σ for an epoch, memoized per epoch — but only once the
   * epoch is settled.
   *
   * <p>{@code poolDistributionForEpoch} answers epoch {@code e} from the {@code mark} snapshot as
   * soon as the ledger fold crosses into {@code e - 1}, before the fold reaches the {@code 3k/f}
   * settlement frontier — and a boundary-crossing reorg can still replace that {@code mark}.
   * Memoizing that first non-empty answer froze a re-orgable snapshot for the rest of the epoch. So
   * an answer is cached only when {@code epoch <= distributions.leadershipSettledEpoch()} (the
   * {@link com.zw3rk.bean.ledger.conway.PoolDistributionSource} contract: settled ⇒ immutable). An
   * unsettled epoch serves its LIVE answer every slot without caching it — returning {@code null}
   * there would starve the producer (the forge-time {@code sigmaForEpoch} maps an unavailable
   * result to {@code Ratio.ZERO}) whenever an epoch is unsettled. Unavailable distributions are
   * never memoized; absent pools and present zero-stake members remain distinct. The frontier is
   * read BEFORE the answer (the {@code SettledDistributionCache} rule in {@code
   * CatchUpParityComposition}): an epoch settled now was settled when the answer was computed.
   *
   * <p>Package-private as a test seam ({@code Regression_con14_sigma_memoizer_settlement_gate}).
   */
  static java.util.function.LongFunction<Ratio> memoizedSigmaForPool(
      com.zw3rk.bean.ledger.conway.PoolDistributionSource distributions, String beanPoolIdHex) {
    return new com.zw3rk.bean.node.forge.PoolStakeLookup(distributions, beanPoolIdHex)::liveSigma;
  }

  /**
   * Build one pool's producer with the {@code boot.producer-arm} phase attributed: the synchronous
   * arm (pool key load, KES/opcert checks, pool build). The producer thread's own "block producer
   * started" line timestamps completion. Default-off; without the flag this is one volatile read.
   */
  private static ProducerService.PoolProducer buildPoolProducerTimed(
      ProducerService.PoolProducerSpec spec) {
    final ProducerService.PoolProducer[] pool = new ProducerService.PoolProducer[1];
    BootTimers.global()
        .runPhase("boot.producer-arm", () -> pool[0] = ProducerService.buildPoolProducer(spec));
    return pool[0];
  }

  static void startBlockProducer(ProducerSpec spec) {
    var poolKeysDirs = spec.poolKeysDirs();
    var protocolMajorArg = spec.protocolMajorArg();
    var network = spec.network();
    var target = spec.target();
    var chainDb = spec.chainDb();
    var tracker = spec.tracker();
    var liveLedger = spec.liveLedger();
    var headerMonitor = spec.headerMonitor();
    var snapshotStateBytes = spec.snapshotStateBytes();
    var shelleyGenesis = spec.shelleyGenesis();
    var praos = spec.praos();
    var servedPParams = spec.servedPParams();
    var mempool = spec.mempool();
    var localAdoptionSink = spec.localAdoptionSink();
    var enforce = spec.enforce();
    var overrideEpochNonce = spec.overrideEpochNonce();
    var networkTipSlot = spec.networkTipSlot();
    var networkTipObservedAtMillis = spec.networkTipObservedAtMillis();
    var forgeSpinToBoundary = spec.forgeSpinToBoundary();
    var forgeSpinPreBoundaryMillis = spec.forgeSpinPreBoundaryMillis();
    var latency = spec.latency();
    var diffusion = spec.diffusion();
    var forgeAdoption = spec.forgeAdoption();
    var forgeAdoptionLedger = spec.forgeAdoptionLedger();
    var bestCandidateBlockNo = spec.bestCandidateBlockNo();
    // BLOCKER-3: ONE atomic snapshot supplier for every forge consumer (nullable ⇒ legacy gates).
    var forgeGateSnapshot = spec.forgeGateSnapshot();
    var partitionState = spec.partitionState();
    var abandonOwnForkAtEqualHeight = spec.abandonOwnForkAtEqualHeight();
    var preForgeReorg = spec.preForgeReorg();
    var tipEvents = spec.tipEvents();
    var forgeVetoMode = spec.forgeVetoMode();
    var forgeMaxSlotsBehind = spec.forgeMaxSlotsBehind();
    // Stale-tip redesign 2026-11-28: the EFFECTIVE lag threshold — the operator's explicit K when
    // set, else derived from the chain's own f (praos, from genesis — never a bean constant) and
    // the configured probability bound. One rule for MONITOR and ENFORCE alike, so the soak
    // telemetry calibrates exactly what ENFORCE will do ("count first, then flip").
    double vetoF = vetoActiveSlots(praos);
    var staleTipThreshold =
        ForgeSyncGate.resolveStaleTipThreshold(
            forgeMaxSlotsBehind, spec.forgeMaxSlotsBehindSet(), vetoF, spec.forgeVetoStalePBound());
    var forgeLateSpinMillis = spec.forgeLateSpinMillis();
    var aheadForkVetoMode = spec.aheadForkVetoMode();
    var deliveryDrought = spec.deliveryDrought();
    var activeSlotsPerSecond = spec.activeSlotsPerSecond();
    var noDeliveryVetoMode = spec.noDeliveryVetoMode();
    var noDeliveryVetoWindowMillis = spec.noDeliveryVetoWindowMillis();
    var relayHealthReady = spec.relayHealthReady();
    var leios = spec.leios();
    var leiosHeaderMode = spec.leiosHeaderMode();
    var leiosHeaderDetector = spec.leiosHeaderDetector();
    var announceBuffer = spec.announceBuffer();
    var blockPushSink = spec.blockPushSink();
    var running = spec.running();
    var birthEra = spec.birthEra();

    java.util.List<Path> keyDirs =
        poolKeysDirs.isEmpty() ? List.of(Path.of("wallet", network)) : poolKeysDirs;
    // The forge major. We don't NEED --protocol-major: bean knows the network's ENACTED version —
    // idx 12 of the served pparams, which the snapshot carries (from a certified Mithril snapshot,
    // so it is the real enacted value, NOT a header's higher SIGNALLED version). So with no
    // override
    // we DETECT it from the snapshot's enacted pparams. The --protocol-major arg stays as an
    // explicit
    // override (devnet / a deliberate signalling vote); the devnet default is the last resort.
    //
    // The startup value is only the fallback/run-provenance value. The forge loop below receives a
    // live supplier over served pparams so a mid-run enactment changes the stamped header major on
    // the next forge; an explicit --protocol-major remains a loud devnet/test override.
    // WB-11: resolved by resolveForgeProtocolMajor (override, else snapshot, else the
    // shelley-genesis major on a from-genesis boot, else the devnet default) so the
    // run-provenance row reports the identical value.
    int protocolMajor =
        resolveForgeProtocolMajor(protocolMajorArg, snapshotStateBytes, shelleyGenesis);
    if (protocolMajorArg < 0) {
      if (snapshotStateBytes != null) {
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "⚒️  --producer: forge protocol major %d detected from the snapshot's enacted"
                    + " pparams (not tracked across a mid-run hard-fork enactment — see comment)",
                protocolMajor));
      } else if (shelleyGenesis.isPresent()) {
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "⚒️  --producer: forge protocol major %d from the shelley genesis (from-genesis"
                    + " boot: the chain's enacted ledger version)",
                protocolMajor));
      }
    }
    java.util.concurrent.atomic.AtomicBoolean warnedProtocolMajorOverride =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    java.util.function.IntSupplier protocolMajorForForge =
        forgeProtocolMajorSupplier(
            protocolMajorArg,
            servedPParams,
            protocolMajor,
            warnedProtocolMajorOverride,
            spec.enactedMajor(),
            mempool == null ? null : mempool::protocolMajor);
    // T1.5 (#51) blocker 1: prefer the shelley-genesis system-start (the magic table knows only
    // Preprod/Preview, so magic 164 was empty here ⇒ "producer disabled: no system start"). With a
    // genesis loaded a snapshot-less devnet gets its slot-0 wall-clock from it.
    Optional<Instant> systemStart = FullNodeMain.networkSystemStart(target.magic(), shelleyGenesis);
    if (systemStart.isEmpty()) {
      LOG.log(
          System.Logger.Level.WARNING,
          "--producer disabled: no system start configured for " + network);
      return;
    }
    // Caught-up gate: map wall-clock → current slot (Shelley/Praos 1s slots) to clamp the announced
    // network tip, so a peer cannot suppress forging with a future-slot tip (see ForgeSyncGate).
    SlotClock forgeSlotClock = new SlotClock(systemStart.get(), Duration.ofSeconds(1));
    // First-class realtime telemetry: every 30s, log the windowed latencies (forge/adopt/serve)
    // recorded into `latency`, plus the live tip lag — how many slots our adopted tip trails
    // wall-clock and the network's best-announced tip. A growing lag is "we're falling behind";
    // forge latency near 0 + small lag is "on the fast path". One virtual thread, ends with the
    // node.
    Thread.ofVirtual()
        .name("latency-reporter")
        // WS78: node-wide: an unhandled failure halts.
        .uncaughtExceptionHandler(NodeFatal.HANDLER)
        .start(
            () -> {
              while (running.getAsBoolean()) {
                try {
                  Thread.sleep(30_000);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                }
                try {
                  long wall = forgeSlotClock.currentSlot(Clock.systemUTC());
                  long tip = chainDb.tip().map(b -> b.slotNo()).orElse(-1L);
                  long net = networkTipSlot.getAsLong();
                  String stats = latency.drainAndFormat();
                  LOG.log(
                      System.Logger.Level.INFO,
                      String.format(
                          "📊 lat[30s] %s | tip %d (behind wall-clock %ds, network %s)",
                          stats.isEmpty() ? "(no samples)" : stats,
                          tip,
                          tip < 0 ? -1 : wall - tip,
                          net < 0 ? "?" : Long.toString(Math.max(0, net - tip))));
                  // Accumulated (lifetime) forge distribution — forges are minutes/hours apart, so
                  // the
                  // 30s window above never shows a distribution. Printed only once any forge has
                  // fired.
                  String forgeDist = latency.formatLifetime("forge");
                  if (!forgeDist.isEmpty()) {
                    LOG.log(
                        System.Logger.Level.INFO, String.format("📈 forge[life] %s", forgeDist));
                  }
                } catch (RuntimeException telemetryFailure) {
                  LOG.log(
                      System.Logger.Level.WARNING,
                      "Latency telemetry reporting failed; continuing node operation",
                      telemetryFailure);
                }
              }
            });
    // The producer's η source, by follow topology — see resolveFollowEpochNonce. fromGenesis is the
    // snapshot-less devnet seed condition (reused for the consensus seed block further below).
    boolean fromGenesis = snapshotStateBytes == null && shelleyGenesis.isPresent();
    BlockProducer.FollowEpochNonce followEpochNonce =
        resolveFollowEpochNonce(overrideEpochNonce, headerMonitor, fromGenesis, liveLedger);
    // G3 enforce-prep: gate forging on the current tip being one bean's header validation accepted.
    // Shared across pools (it depends only on the tip + the monitor). Logs once per divergent tip
    // (throttled by hash). In enforce mode it returns false ⇒ the producer skips the slot rather
    // than building on an illegitimate tip; in monitor mode it warns but returns true (a still-
    // imperfect validator must not stall production — the hard skip waits on a clean soak).
    java.util.concurrent.atomic.AtomicReference<String> warnedDivergentTip =
        new java.util.concurrent.atomic.AtomicReference<>("");
    java.util.concurrent.atomic.AtomicBoolean warnedTooOld =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    java.util.concurrent.atomic.AtomicBoolean warnedRelayHealth =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    java.util.concurrent.atomic.AtomicLong lastSyncWarnSlot =
        new java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE);
    // P1.1 (#143): the SAME Praos comparator the cross-peer selector folds (FullNodeMain wires
    // MultiPeerSelection with ChainOrder.conway()), so the forge gate's equal-height VRF tiebreak
    // and fork choice can never disagree. Immutable — shared freely across the forge threads.
    final ChainOrder forgeChainOrder = ChainOrder.conway();
    // -Dcardano.bean.forge.waitForPendingMs (default 400; 0 = off): at a led slot wait that long
    // for
    // a validated-but-unadopted block, then forge on the newest tip. Since vetoge2 one above
    // never skips the slot (fair slot battle) with the wait on or off; two or more above still
    // skips (TIP_TOO_STALE) either way.
    final long pendingWaitMs = com.zw3rk.bean.node.forge.ForgePendingWait.configuredWaitMs();
    // -Dcardano.bean.forge.reconcileWait=<ms> (default 0 = off): see ForgeReconcileWait.
    final long reconcileWaitMs = com.zw3rk.bean.node.forge.ForgeReconcileWait.configuredWaitMs();
    java.util.function.Supplier<ForgeGateVerdicts.Verdict> chainGate =
        () -> {
          // #142/#137: the legacy CHAIN-LEVEL skips (the caught-up gate + the #101 fork-choice
          // gate) apply whenever ForgeSyncGate.legacySkipsActive(mode) holds — i.e. in OFF AND
          // MONITOR (see ForgeSyncGate#legacyForgeSkip / #legacySkipsActive for the mode contract).
          // Only ENFORCE moves the stale-tip / fork-choice decision OFF mayForge into the leader-
          // only event-driven veto (ForgeLoop.forgeSlot via the LateForgeSpinner) — so the producer
          // reaches the slot even on a momentarily-stale tip and can wait briefly for a fresh one
          // and forge LATE on recovery, rather than hard-skip here before it even knows it leads.
          // In
          // MONITOR the event-driven veto decision is still LOGGED (as enforce-calibration
          // telemetry) by the forgeableGate below — but this guard MUST stay live, or MONITOR would
          // be strictly WEAKER than OFF (forging born-orphans on stale/worse forks with no guard).
          // mayForge then keeps only the always-on guards (hard-fork refuse, header divergence)
          // below.
          //
          // #104: this stays a PURE IN-MEMORY check (chainDb tip + the best validated candidate) —
          // never an adopt/BlockFetch on the forge thread. Adoption runs continuously on the
          // MultiPeerFollower selection ticker; an inline adoptBestNow() here stalled the forge
          // loop
          // past a slot boundary under 20-pool contention (the JAVA8 miss).
          if (ForgeSyncGate.legacySkipsActive(forgeVetoMode)) {
            long wallClockSlot = forgeSlotClock.currentSlot(Clock.systemUTC());
            long beanTip = chainDb.tip().map(b -> b.slotNo()).orElse(Long.MIN_VALUE);
            // #68 liveness signal: the announced tip is a running max that FREEZES when the follow
            // stalls — a frozen max looks identical to "caught up". Treat the announcement as fresh
            // only if a peer was observed within NETWORK_TIP_FRESH_MILLIS; a never-observed source
            // (Long.MIN_VALUE, i.e. the single-peer/sole-producer path) is also "fresh" so the
            // wall-clock backstop does NOT suppress a devnet's only forger.
            long observedAt = networkTipObservedAtMillis.getAsLong();
            boolean netFresh =
                observedAt == Long.MIN_VALUE
                    || System.currentTimeMillis() - observedAt < NETWORK_TIP_FRESH_MILLIS;
            long ourBlockNo = chainDb.tip().map(b -> b.blockNo()).orElse(Long.MIN_VALUE);
            // P1.1 (#143): project bean's own adopted tip into a Praos SelectView (once per slot —
            // mayForge is a chain-level check evaluated once/slot, so the header decode is
            // negligible), and read the follower's torn-free best-candidate snapshot. The VRF-aware
            // composite tiebreaks an equal-height fork with the shipped ChainOrder — under the
            // abandon policy — instead of the height-only compare. A decode hiccup on bean's own
            // (always-valid) tip falls back to null ⇒ the fork sub-gate fails open (the caught-up
            // gate still governs the stale-tip axis).
            SelectView ourTipView = safeTipView(chainDb);
            // BLOCKER-3: read the atomic snapshot ONCE — bestCand + boosts from one publication.
            ForgeSyncGate.ForgeGateSnapshot forgeSnap =
                forgeGateSnapshot == null ? null : forgeGateSnapshot.get();
            ForgeSyncGate.BestCandidateTip bestCand = forgeSnap == null ? null : forgeSnap.best();
            ForgeSyncGate.WeightedBoosts forgedBoosts =
                forgeSnap == null
                    ? null
                    : forgeSnap.boostsForCurrentTip(
                        chainDb.tip().map(b -> b.hash()).orElse(null));
            // #177: whether bean is following a real network (a peer tip was ever observed). Gates
            // the peer-ahead-by-height staleness floor below — a sole producer / devnet (never
            // observed a peer tip) IS the chain, so its own tip is never "behind the network". Same
            // condition as the ENFORCE late-spin's `following`, so OFF/MONITOR and ENFORCE agree.
            boolean following = observedAt != Long.MIN_VALUE;
            // The composite clamps the announced tip to wall-clock, applies the caught-up gate, the
            // #177 peer-ahead-by-height floor (recalibrated from a raw wall-clock slot lag, which
            // mis-skipped legitimate forges on a low-density net where a current head is normally
            // far behind wall-clock — it now skips only when a VALIDATED peer chain is strictly
            // higher), then the #101 equal-height VRF fork gate (first that fires wins); all fail
            // open.
            ForgeSyncGate.LegacySkip skip =
                ForgeSyncGate.legacyForgeSkip(
                    forgeVetoMode,
                    beanTip,
                    networkTipSlot.getAsLong(),
                    wallClockSlot,
                    netFresh,
                    ourTipView,
                    bestCand,
                    abandonOwnForkAtEqualHeight,
                    forgeChainOrder,
                    following,
                    // A validated chain ahead of ours is a pending block: the leader-only
                    // ForgePendingWait gate waits for it, then forges on the newest tip.
                    // (Since vetoge2 one above never skips anyway; the wait still helps
                    // adoption catch up before the forge.)
                    pendingWaitMs > 0,
                    // Peras P2 AUDIT: the legacyForgeSkip above compared raw blockNo
                    // (onBestValidatedChain height shortcut + behindNetworkByHeight). The
                    // weighted overload compares total weight when boosts are active. BLOCKER-3:
                    // forgedBoosts came from the SAME snapshot read as bestCand above.
                    forgedBoosts);
            if (skip == ForgeSyncGate.LegacySkip.BEHIND_NETWORK) {
              long netTip = Math.min(networkTipSlot.getAsLong(), wallClockSlot);
              long w = lastSyncWarnSlot.get();
              if (dueForSyncWarn(w, wallClockSlot)
                  && lastSyncWarnSlot.compareAndSet(w, wallClockSlot)) {
                LOG.log(
                    System.Logger.Level.WARNING,
                    ForgeGateVerdicts.behindNetworkLine(
                        wallClockSlot, beanTip, netTip, wallClockSlot, netFresh));
              }
              return ForgeGateVerdicts.Verdict.BEHIND_NETWORK;
            }
            if (skip == ForgeSyncGate.LegacySkip.TIP_TOO_STALE) {
              long w = lastSyncWarnSlot.get();
              if (dueForSyncWarn(w, wallClockSlot)
                  && lastSyncWarnSlot.compareAndSet(w, wallClockSlot)) {
                long candBlk = bestCand != null ? bestCand.view().blockNo() : Long.MIN_VALUE;
                LOG.log(
                    System.Logger.Level.WARNING,
                    ForgeGateVerdicts.tipTooStaleLine(wallClockSlot, ourBlockNo, candBlk));
              }
              return ForgeGateVerdicts.Verdict.TIP_TOO_STALE;
            }
            if (skip == ForgeSyncGate.LegacySkip.ON_WORSE_FORK) {
              long w = lastSyncWarnSlot.get();
              if (dueForSyncWarn(w, wallClockSlot)
                  && lastSyncWarnSlot.compareAndSet(w, wallClockSlot)) {
                // bestCand is non-null here (a null candidate fails the gate open). Distinguish a
                // strict height loss from an equal-height VRF-tiebreak loss (P1.1 #143) so the log
                // says WHY the fork lost.
                long candBlk = bestCand.view().blockNo();
                String hx = HexFormat.of().formatHex(bestCand.tipHash());
                String why =
                    candBlk == ourBlockNo
                        ? "equal-height sibling wins the Praos VRF tiebreak"
                        : "a validated peer chain is higher";
                LOG.log(
                    System.Logger.Level.WARNING,
                    ForgeGateVerdicts.worseForkLine(wallClockSlot, ourBlockNo, candBlk, hx, why));
              }
              return ForgeGateVerdicts.Verdict.ON_WORSE_FORK;
            }
          }
          // leios-512 fix #1: the AHEAD-on-a-private-fork veto (INDEPENDENT of --forge-veto: gated
          // by its own --forge-veto-ahead-fork, default OFF). Every gate above fails open when bean
          // is AHEAD — this is the missing floor. Fire when ahead AND a delivery drought, with
          // positive fork evidence or past the blind tail (E53), shows the network is extending a
          // chain bean can't adopt; stopping here freezes bean's tip so the network out-grows it
          // and the longest-chain reorg reclaims bean (bounding the fork far inside k — no genesis
          // resync). This runs per slot, before leadership: it is a forge-gate veto, not a
          // leadership verdict. Computes its own tip/slot (those above are scoped to the legacy
          // block) so it runs regardless of the --forge-veto mode.
          if (aheadForkVetoMode != NodeConfig.ForgeVetoMode.OFF) {
            long aheadOurBlockNo = chainDb.tip().map(b -> b.blockNo()).orElse(Long.MIN_VALUE);
            long aheadWallClockSlot = forgeSlotClock.currentSlot(Clock.systemUTC());
            ForgeSyncGate.AheadForkVeto aheadVeto =
                ForgeSyncGate.aheadForkVeto(
                    aheadOurBlockNo,
                    bestCandidateBlockNo.getAsLong(),
                    deliveryDrought.get(),
                    System.currentTimeMillis(),
                    activeSlotsPerSecond.getAsDouble());
            if (aheadVeto != null) {
              boolean aheadEnforce = aheadForkVetoMode == NodeConfig.ForgeVetoMode.ENFORCE;
              long w = lastSyncWarnSlot.get();
              if (dueForSyncWarn(w, aheadWallClockSlot)
                  && lastSyncWarnSlot.compareAndSet(w, aheadWallClockSlot)) {
                LOG.log(
                    System.Logger.Level.WARNING,
                    String.format(
                        java.util.Locale.ROOT,
                        "⚒️  forge-gate veto [ahead-fork-veto %s] slot %d: bean tip block %d is"
                            + " ahead of every peer, no network block adopted for %ds while bean"
                            + " forged %d (~%.1f network blocks expected); evidence: %s — %s",
                        aheadEnforce ? "ENFORCE" : "MONITOR",
                        aheadWallClockSlot,
                        aheadOurBlockNo,
                        aheadVeto.droughtSeconds(),
                        aheadVeto.selfForged(),
                        aheadVeto.expectedNetworkBlocks(),
                        aheadVeto.evidence().describe(),
                        aheadEnforce
                            ? "not forging while it holds, so the network out-grows our tip and"
                                + " the reorg reclaims us"
                            : "would not forge; forging anyway (monitor)"));
              }
              if (aheadEnforce) {
                return ForgeGateVerdicts.Verdict.AHEAD_FORK_VETO;
              }
            }
          }
          // Forge-on-partition guard (b): the bounded no-delivery veto (INDEPENDENT of
          // --forge-veto-ahead-fork: gated by its own --forge-no-delivery-veto, default OFF).
          // Suppress a leader slot once no network-delivered block has landed for the window —
          // the pure delivery-clock bound that fires behind-or-level too, where the ahead-fork
          // veto (needs bean ahead of every peer) and the partition veto (needs a confirmed
          // reconnect failure) stay quiet. Runs per slot, before leadership, like the ahead
          // veto above.
          if (noDeliveryVetoMode != NodeConfig.ForgeVetoMode.OFF) {
            ForgeSyncGate.DeliveryDroughtView noDeliveryView = deliveryDrought.get();
            // F1: drive the veto from the delivery-ANCHORED clock (reset only on a genuine
            // network delivery), never the follower's rebased working stamp — the working stamp
            // is re-armed on every partition-watch fire / stall reconnect, so a veto read from
            // it never trips. F3: liveness is presence + recency (peers connected NOW, or a tip
            // observed within the window), never the sticky ever-observed flag.
            MultiPeerFollower.NetworkDeliveryStamp noDeliveryStamp =
                ForgeSyncGate.noDeliveryVetoStamp(noDeliveryView);
            long noDeliveryNow = System.currentTimeMillis();
            long noDeliverySlot = forgeSlotClock.currentSlot(Clock.systemUTC());
            ForgeSyncGate.NoDeliveryVetoDecision noDelivery =
                ForgeSyncGate.noDeliveryVetoDecision(
                    noDeliveryVetoMode,
                    noDeliveryView != null && noDeliveryView.deliveryBaselineSeen(),
                    noDeliveryView == null ? -1 : noDeliveryView.connectedPeerCount(),
                    networkTipObservedAtMillis.getAsLong(),
                    noDeliveryStamp == null ? Long.MIN_VALUE : noDeliveryStamp.atMillis(),
                    noDeliveryNow,
                    noDeliveryVetoWindowMillis);
            if (noDelivery != ForgeSyncGate.NoDeliveryVetoDecision.FORGE) {
              boolean noDeliveryEnforce = noDelivery == ForgeSyncGate.NoDeliveryVetoDecision.VETO;
              long w = lastSyncWarnSlot.get();
              if (dueForSyncWarn(w, noDeliverySlot)
                  && lastSyncWarnSlot.compareAndSet(w, noDeliverySlot)) {
                LOG.log(
                    System.Logger.Level.WARNING,
                    String.format(
                        java.util.Locale.ROOT,
                        "⛔ forge-gate veto [no-delivery-veto %s] slot %d: no network-delivered"
                            + " block for %ds (window %ds) — %s",
                        noDeliveryEnforce ? "ENFORCE" : "MONITOR",
                        noDeliverySlot,
                        noDeliveryStamp == null
                            ? -1L
                            : (noDeliveryNow - noDeliveryStamp.atMillis()) / 1000,
                        noDeliveryVetoWindowMillis / 1000,
                        noDeliveryEnforce
                            ? "not forging while it holds, so a stale tip cannot orphan"
                            : "would not forge; forging anyway (monitor)"));
              }
              if (noDeliveryEnforce) {
                return ForgeGateVerdicts.Verdict.NO_DELIVERY_VETO;
              }
            }
          }
          // Hard-fork safety (new-era refuse): stop forging once the ENACTED protocol major moves
          // into an era bean cannot PRODUCE blocks for. The ceiling is era-aware and derived from
          // the Era registry (Era.highestForgeableProtocolMajor) — NOT a hard-coded constant — so a
          // Conway→Dijkstra fork is a FORGE era (bean forges the arm-8 Leios ranking block, see
          // ForgeLoop), not a refuse era. Only a major beyond every forgeable era (e.g. the era
          // after Dijkstra) is a genuine "bean too old to forge". Reads the LIVE served pparams
          // (governance-enacted, signalling-clean — see ProtocolVersionEnactor), never a header's
          // signalled major.
          if (servedPParams != null) {
            long enactedMajor = Enact.protocolVersionOf(servedPParams.get()).major();
            if (refuseForgeForEnactedMajor(enactedMajor)) {
              if (warnedTooOld.compareAndSet(false, true)) {
                LOG.log(
                    System.Logger.Level.WARNING,
                    String.format(
                        "⚒️  not forging: enacted protocol major %d exceeds bean's forgeable %d —"
                            + " bean is too old for this era; upgrade bean (refusing rather than"
                            + " forging invalid blocks)",
                        enactedMajor, Era.highestForgeableProtocolMajor()));
              }
              return ForgeGateVerdicts.Verdict.PROTOCOL_TOO_OLD;
            }
          }
          if (relayHealthReady != null && !relayHealthReady.getAsBoolean()) {
            if (warnedRelayHealth.compareAndSet(false, true)) {
              LOG.log(
                  System.Logger.Level.WARNING,
                  "⚒️  not forging: relay-health gate has not proved the public relay carries this"
                      + " producer tip yet");
            }
            return ForgeGateVerdicts.Verdict.RELAY_HEALTH;
          }
          if (headerMonitor == null) {
            return ForgeGateVerdicts.Verdict
                .PASS; // no header monitor (e.g. the --peers path) ⇒ no tip verdict to consult
          }
          var tip = chainDb.tip();
          if (tip.isEmpty() || !headerMonitor.headerDiverged(tip.get().hash())) {
            return ForgeGateVerdicts.Verdict.PASS;
          }
          String hx = HexFormat.of().formatHex(tip.get().hash());
          boolean firstWarn = !hx.equals(warnedDivergentTip.getAndSet(hx));
          if (enforce) {
            if (firstWarn) {
              LOG.log(
                  System.Logger.Level.WARNING,
                  String.format(
                      "⚒️  not forging: tip %s… failed bean's header validation (enforce)",
                      hx.substring(0, Math.min(16, hx.length()))));
            }
            return ForgeGateVerdicts.Verdict.HEADER_DIVERGED;
          }
          if (firstWarn) {
            LOG.log(
                System.Logger.Level.WARNING,
                String.format(
                    "⚒️  WARNING: forging on tip %s… that bean's header validation flagged"
                        + " (monitor mode; --enforce-validation to skip such tips)",
                    hx.substring(0, Math.min(16, hx.length()))));
          }
          return ForgeGateVerdicts.Verdict.PASS;
        };
    // One evaluation of the per-slot gate = one count under its verdict (pass included). The gate
    // runs BEFORE the leadership check, so a skip is not a missed leader slot.
    java.util.function.BooleanSupplier chainMayForge =
        () -> {
          ForgeGateVerdicts.Verdict v = chainGate.get();
          GATE_VERDICTS.count(v);
          return v == ForgeGateVerdicts.Verdict.PASS;
        };
    // S4b (fold-l0 §1.1: ProducerWiring:3977 → tip().sigmaReady()): the forge's σ quarantine
    // gate reads the adopted tip's readiness — the same value the publisher reads from the
    // tracker under the ordering lock — with no ordering lock on the forge thread (M1). Without
    // a LiveLedger (a boot with no stateful stack) the gate keeps today's tracker read.
    java.util.function.BooleanSupplier sigmaReady =
        liveLedger != null
            ? () -> liveLedger.tip().sigmaReady()
            : (tracker == null ? null : tracker::sigmaDependentStateReady);
    java.util.function.BooleanSupplier mayForge = composeSigmaReadiness(chainMayForge, sigmaReady);
    // #137 event-driven forge veto: the leader-only forgeable gate installed on each pool's
    // ForgeLoop (consulted inside forgeSlot, AFTER leadership + the KES window — so it runs only
    // when bean actually leads this slot, the one point that knows it). OFF ⇒ null (no gate; the
    // legacy mayForge path above governs). MONITOR ⇒ compute + LOG the FORGE/SKIP decision but
    // forge anyway — never blocks (the de-risk deploy). ENFORCE ⇒ the bounded late-spin decides:
    // wait ≤W for a fresh tip (woken via TipEvents), forge LATE on recovery, else skip a born-
    // orphan. "following" mirrors mayForge's fail-open — an unobserved network tip (single-peer /
    // sole-producer / before the first peer) disables the wall-clock veto. Shared across pools: it
    // reads only the chainDb tip, wall-clock, and the best validated candidate.
    // #178 (FG-1): the shared async drain the MONITOR forge-veto gate routes its per-forge log
    // through, so the synchronized System.err.printf leaves the forge critical path (it was ~0.4 ms
    // in the forge_gate StageTiming stage on preview/preprod). runConsolidated publishes its drain
    // into this holder once it is built — before the producer thread (and thus the gate) runs — so
    // a
    // live forge always uses the async drain; until then the safe inline DIRECT default stands
    // (byte-for-byte today's behaviour). One volatile holder: the gate reads it, runConsolidated
    // writes it.
    final AtomicReference<ForgeTelemetrySink> monitorForgeVetoTelemetry =
        new AtomicReference<>(ForgeTelemetrySink.DIRECT);
    final boolean enforceVeto = forgeVetoMode == NodeConfig.ForgeVetoMode.ENFORCE;
    ForgeLoop.ForgeableGate vetoGate =
        forgeVetoMode == NodeConfig.ForgeVetoMode.OFF
            ? null
            : (leaderSlot, tip) -> {
              boolean following = networkTipObservedAtMillis.getAsLong() != Long.MIN_VALUE;
              if (!enforceVeto) {
                // MONITOR: the instantaneous decision (deadline = now ⇒ no WAIT, never blocks).
                // Uses the tip forgeSlot already read (#133 — no chainDb.tip() re-read here) and
                // forges on it regardless (monitor never blocks — the de-risk deploy). #178 (FG-1):
                // the ForgeAction compute + the synchronized log write are deferred to the async
                // drain by monitorForgeVetoVerdict, so the forge_gate stage carries none of it. The
                // forge/skip verdict is byte-identical (always forgeOn(tip)).
                long wall = forgeSlotClock.currentSlot(Clock.systemUTC());
                return monitorForgeVetoVerdict(
                    leaderSlot,
                    tip,
                    wall,
                    System.currentTimeMillis(),
                    staleTipThreshold,
                    vetoF,
                    bestCandidateBlockNo.getAsLong(),
                    following,
                    // ENFORCE-equivalence (Nit 2): the deferred task projects the own-tip
                    // SelectView
                    // from the already-captured tip header and reads the torn-free candidate — the
                    // same inputs the ENFORCE spin consults, evaluated off the forge path.
                    () -> vetoOwnTipView(tip),
                    forgeGateSnapshot, // BLOCKER-3: atomic (best, boosts) — ENFORCE-equivalent
                    abandonOwnForkAtEqualHeight,
                    forgeChainOrder,
                    monitorForgeVetoTelemetry.get());
              }
              // ENFORCE: event-driven bounded spin (may block ≤W, woken by a fresh adoption). The
              // spinner reads the tip ONCE per iteration via a single snapshot supplier (#133); on
              // FORGE it builds on the freshest adopted tip (one chainDb.tip() read, which the
              // late-
              // spin may have waited for — this replaces forgeSlot's post-gate re-read).
              LateForgeSpinner.Result r =
                  LateForgeSpinner.awaitForgeableTip(
                      leaderSlot,
                      staleTipThreshold,
                      forgeLateSpinMillis,
                      () -> forgeSlotClock.currentSlot(Clock.systemUTC()),
                      System::currentTimeMillis,
                      () ->
                          chainDb
                              .tip()
                              .map(
                                  b ->
                                      new LateForgeSpinner.TipView(
                                          b.slotNo(), b.blockNo(), b.hash()))
                              .orElse(LateForgeSpinner.TipView.NONE),
                      bestCandidateBlockNo,
                      following,
                      tipEvents,
                      () -> safeTipView(chainDb),
                      forgeGateSnapshot, // BLOCKER-3: atomic (best, boosts) weighted fork choice
                      abandonOwnForkAtEqualHeight,
                      forgeChainOrder);
              if (!r.shouldForge()) {
                LOG.log(
                    System.Logger.Level.WARNING,
                    String.format(
                        "⚒️  [forge-veto] leader slot %d: tip too stale, skipped after %dms"
                            + " (would be a born-orphan)",
                        leaderSlot, r.waitedMillis()));
                return ForgeLoop.Verdict.skip();
              }
              if (r.waitedMillis() > 5) {
                LOG.log(
                    System.Logger.Level.WARNING,
                    String.format(
                        "⚒️  [forge-veto] leader slot %d: forged late after %dms wait for a fresh"
                            + " tip",
                        leaderSlot, r.waitedMillis()));
              }
              return ForgeLoop.Verdict.forgeOn(chainDb.tip());
            };
    // #171 adopt-best-before-forge (LIVE-SAFE): the single-peer read-only forge gate. Consulted
    // leader-only (ForgeLoop calls the forgeable gate only when the pool actually leads this slot).
    // It reads the SHARED SinglePeerForkReorg's lock-free snapshot — NEVER the sink, NEVER a reorg
    // — to decide whether our tip is a known-losing private fork with a network branch ≥ our height
    // already buffered by the follow loop; if so, SKIP this slot so we do not pile another orphan.
    // The follow loop adopts that branch (all sink mutation there), so by the next leader slot the
    // producer forges on the network tip, not its own un-adopted fork. Null preForgeReorg
    // (multi-peer / preview / preprod / relay) ⇒ no skip. Composed with the veto below.
    final ForgeLoop.ForgeableGate singlePeerForgeGate =
        preForgeReorg == null
            ? null
            : (leaderSlot, tip) -> {
              if (preForgeReorg.forgeShouldDeferToNetworkBranch()) {
                long ourTipBlk = tip.map(b -> b.blockNo()).orElse(-1L);
                LOG.log(
                    System.Logger.Level.WARNING,
                    String.format(
                        "⏭️  [pre-forge #171] leader slot %d: tip block %d is a private fork (the"
                            + " follow loop has a competing network branch buffered) — SKIP; we"
                            + " forge on the network tip once it adopts",
                        leaderSlot, ourTipBlk));
                return ForgeLoop.Verdict.skip(); // defer to the follow loop's reorg
              }
              return ForgeLoop.Verdict.forgeOn(tip); // on the network tip — forge normally
            };
    // Compose the single-peer skip gate (first) with the event-driven veto gate. Either may be null
    // (unused); the combined gate is null only when BOTH are — exactly the pre-#171 behaviour.
    ForgeLoop.ForgeableGate composedGate = composeForgeableGate(singlePeerForgeGate, vetoGate);
    // feat/partition-forge-veto: wrap with the partition veto (leader-only action on a CONFIRMED
    // persistent partition), governed by its own -Dcardano.bean.forge.partitionVeto=off|monitor|
    // enforce flag. OFF (the default) returns composedGate verbatim ⇒ byte-identical to today.
    // MONITOR logs a would-veto line then forges (soak); ENFORCE skips before any inner gate — no
    // solo block is forged to be orphaned.
    final ForgeSyncGate.PartitionVetoMode partitionVetoMode = partitionVetoMode();
    // PROBLEM 3: echo the RESOLVED partition forge-veto config at boot so an operator can VERIFY on
    // the box that mode + confirmFires actually took effect (the live soak could not confirm
    // whether
    // -DpartitionVetoConfirmFires=1 was honoured — there was no echo). The density is the value the
    // multi-peer follower's watch/veto are gated on (0.0 ⇒ unconfigured ⇒ never arms); the veto
    // only
    // arms on the multi-peer follow path (a MultiPeerFollower exists), never a single --target.
    int resolvedConfirmFires =
        MultiPeerFollower.resolvePartitionConfirmFires(
            System.getProperty(MultiPeerFollower.PARTITION_CONFIRM_FIRES_PROP));
    double vetoDensity =
        praos.activeSlotCoeff().numerator().doubleValue()
            / praos.activeSlotCoeff().denominator().doubleValue();
    LOG.log(
        System.Logger.Level.INFO,
        partitionVetoConfigEcho(partitionVetoMode, resolvedConfirmFires, vetoDensity));
    // The readiness gate needs to know whether a REORG bracket is open: outside one the chain is
    // settled and an unreconciled mempool costs only the body, so (when opted in) take the slot
    // with an empty block rather than forfeit it. Inside one, still skip.
    boolean emptyOnUnreconciled = emptyOnUnreconciledEnabled();
    if (emptyOnUnreconciled) {
      LOG.log(
          System.Logger.Level.INFO,
          "⚒️  forge: -D"
              + EMPTY_ON_UNRECONCILED
              + "=true — a led slot whose mempool is behind"
              + " will be taken with an EMPTY body rather than skipped (outside a reorg, or in a"
              + " forward-only adoption).");
    }
    // The longest recent build+append, fed by every pool's ForgeLoop: sizes the wait's build
    // reserve.
    final java.util.concurrent.atomic.AtomicLong lastBuildNanos =
        new java.util.concurrent.atomic.AtomicLong();
    // Outermost: wait for a known pending block first, so every inner gate (partition veto,
    // mempool readiness, fork choice) sees the tip we will build on. null/0 ⇒ verbatim.
    // E27 (default off): bounded wait for the mempool's reconcile before the #204 readiness veto.
    final com.zw3rk.bean.node.forge.ForgeReconcileWait.Config reconcileWait =
        reconcileWaitMs > 0 && mempool != null
            ? new com.zw3rk.bean.node.forge.ForgeReconcileWait.Config(
                mempoolReadiness(mempool),
                reconcileWaitMs,
                s -> Duration.between(forgeSlotClock.startOf(s), Instant.now()).toNanos(),
                s -> Duration.between(Instant.now(), forgeSlotClock.startOf(s + 1)).toNanos(),
                lastBuildNanos::get,
                System::nanoTime,
                chainDb::tip,
                RECONCILE_WAIT_STATS)
            : null;
    if (reconcileWait != null && RECONCILE_WAIT_METRICS.compareAndSet(false, true)) {
      com.zw3rk.bean.node.perf.MetricsSections.shared()
          .register("forge-reconcile-wait", RECONCILE_WAIT_STATS::prometheus);
    }
    // ZD73: the pending wait's once-per-slot latch lives in each wrap() instance, so every pool
    // gets
    // its own wrap of the one shared inner gate; a shared instance let a second elected pool's
    // only consult for a slot skip the wait and forge a sibling on the pre-adoption tip.
    final ForgeLoop.ForgeableGate innerForgeableGate =
        composeMempoolReadiness(
            composePartitionVeto(composedGate, partitionVetoMode, partitionState),
            mempool,
            emptyOnUnreconciled,
            reconcileWait);
    final java.util.function.Supplier<ForgeLoop.ForgeableGate> forgeableGateFactory =
        pendingWaitGatePerPool(
            innerForgeableGate,
            chainDb,
            forgeGateSnapshot, // BLOCKER-3: atomic (best, boosts) pending-wait decisions
            s -> Duration.between(Instant.now(), forgeSlotClock.startOf(s + 1)).toNanos(),
            lastBuildNanos::get,
            mempoolReadiness(mempool),
            pendingWaitMs,
            PENDING_WAIT_STATS,
            forgeVetoMode == NodeConfig.ForgeVetoMode.ENFORCE);
    if (pendingWaitMs > 0 && PENDING_WAIT_METRICS.compareAndSet(false, true)) {
      com.zw3rk.bean.node.perf.MetricsSections.shared()
          .register("forge-pending-wait", PENDING_WAIT_STATS::prometheus);
    }
    // #104 forge-thread consolidation: build each pool's forge state in the loop, then drive ALL of
    // them from ONE shared platform thread (ProducerService.runConsolidated) — instead of one
    // busy-spinning platform thread per pool. With 20 pools × 2 producers = 40 threads contending
    // for 8 cores, the forge thread was descheduled past slot boundaries and silently dropped
    // leader
    // slots. The SlotClock + forge-metrics CSV are chain-level (identical for every pool), so
    // resolve
    // them ONCE here and share them. forgeSlotClock (built above for the caught-up gate) is the
    // same
    // 1s-slot clock from this network's system start, so reuse it as the producer clock too.
    Path forgeCsv = ProducerService.forgeCsvPath(network);
    java.util.List<ProducerService.PoolProducer> poolProducers = new java.util.ArrayList<>();
    // #75 leadership-schedule inputs, index-aligned with poolProducers: each pool's VRF secret key
    // and its RAW (null-on-miss) σ lookup — the memoizedSigma below, NOT the ZERO-coalescing
    // wrapper,
    // so the schedule builder defers on a not-yet-settled epoch instead of baking a σ=0 whole-epoch
    // skip. Consumed once, after the loop, to build the shared LeadershipScheduleProvider.
    java.util.List<byte[]> scheduleVrfSecretKeys = new java.util.ArrayList<>();
    java.util.List<java.util.function.LongFunction<Ratio>> scheduleSigmas =
        new java.util.ArrayList<>();
    java.util.List<java.util.function.LongFunction<Boolean>> scheduleMembers =
        new java.util.ArrayList<>();
    // T1.5 (#51) blockers 2 + 4: the consensus seed the snapshot would otherwise carry. On the
    // snapshot path these come from the loaded snapshot + the per-magic tables; on a snapshot-less
    // genesis devnet they are derived from the shelley-genesis instead:
    //  - epoch schedule = slot/epochLength (no Byron prefix) — blocker 2 (EpochSchedule.forNetwork
    //    only knows the named networks);
    //  - active-slot coeff f and the randomness-stabilisation window ⌈4k/f⌉ come from the node's
    //    one PraosParams on EVERY path (K-FPARAM), not only from genesis;
    //  - η/epoch: the genesis epoch nonce is the NEUTRAL nonce (proto-devnet extraEntropy
    //    NeutralNonce) and the epoch is 0 — blocker 4 (SnapshotLoader.loadNonces/loadEpoch throw on
    //    a null snapshot). The producer self-maintains η from here (followEpochNonce null on the
    //    sole/all-bean devnet path — set above by resolveFollowEpochNonce), folding only its own
    //    blocks — exact for an all-bean chain.
    EpochSchedule forgeEpochs = forgeEpochsFor(fromGenesis, shelleyGenesis, network);
    com.zw3rk.bean.node.forge.PendingParentFeed.shared().setEpochOf(forgeEpochs::epochOf);
    // K-FPARAM: ONE f for the whole process. It used to be Ratio.fromDouble(genesis f) here on a
    // from-genesis net — the binary double nearest 0.05, not 1/20 — and the compiled 1/20 on the
    // snapshot path, while the follow validators used 1/20 everywhere. Now the forge, the schedule
    // and the validators share the exact genesis rational, and the wiring asserts it.
    Ratio forgeActiveSlotCoeff = praos.activeSlotCoeff();
    if (headerMonitor != null) {
      praos.requireSameActiveSlotCoeff(
          headerMonitor.activeSlotCoeff(), "the single-peer follow validator (HeaderMonitor)");
    }
    long forgeStabilityWindow = praos.randomnessStabilisationWindow();
    // η/epoch seed: the genesis neutral nonce at epoch 0 (blocker 4) vs the snapshot's PraosState.
    PraosNonces seedNonces =
        fromGenesis
            ? new PraosNonces(
                Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL)
            : SnapshotLoader.loadNonces(snapshotStateBytes);
    long seedEpoch = fromGenesis ? 0L : SnapshotLoader.loadEpoch(snapshotStateBytes);
    if (fromGenesis) {
      // #119: with a network-η override (FromGenesisEpochNonce, folded from η₀ + the local chain)
      // the producer forges with the REAL Praos nonce — the neutral seedNonces below only seed the
      // (now-unused) self-maintained fallback. Without an override (legacy all-bean devnet) it
      // still
      // self-maintains the neutral nonce. Say which, so the log is honest about the forge η.
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⚒️  --producer: from-genesis consensus seed (epoch 0, η=%s, epochLength %d,"
                  + " f %s, stabilityWindow %d) — no snapshot",
              overrideEpochNonce != null
                  ? "NETWORK nonce folded from the local chain (#119)"
                  : "neutral",
              shelleyGenesis.get().epochLength(),
              forgeActiveSlotCoeff,
              forgeStabilityWindow));
      // Genesis bootstrap (multi-bean devnet): break the η chicken-and-egg. On the multi-peer path
      // the producer forges with overrideEpochNonce (the LiveEpochNonce), which MultiPeerFollower
      // fills only on a chain ADOPTION — but at genesis no peer has forged yet, so there is no
      // adoption, so forEpoch(0) returns null, so EVERY bean skips EVERY slot waiting for the
      // others
      // and the chain never starts (the live 2-bean magic-42 devnet's "no block forged" deadlock).
      // The genesis epoch η is not discovered — it is the canonical neutral nonce on every bean —
      // so
      // seed it now. seedIfUnset only writes while nothing has been published, so the first real
      // adoption's η is never clobbered. (The single-peer path uses the HeaderMonitor, which the
      // sole-producer follow likewise self-seeds from genesis, so this is the multi-peer analogue.)
      if (overrideEpochNonce instanceof LiveEpochNonce live) {
        boolean seeded =
            live.seedIfUnset(seedEpoch, seedNonces.epoch().value(), seedNonces.epoch().value());
        if (seeded) {
          LOG.log(
              System.Logger.Level.INFO,
              String.format(
                  "⚒️  --producer: seeded genesis epoch %d η (neutral) into the multi-peer η feed —"
                      + " breaks the no-block bootstrap deadlock",
                  seedEpoch));
        }
      }
    }
    // magic-164 respin: the slot-keyed legacy cert source is retired — the producer's certificates
    // ride the one-shot certify decision below (LeiosProducerService.certifyFor, consulted with
    // the PARENT block on the v2 non-segwit forge path). The legacy segwit path keeps its
    // always-nil leios_cert (the deployed pre-respin behaviour).
    java.util.function.LongFunction<java.util.Optional<byte[]>> leiosCertSource = null;
    // certifySource, not the certifyFor method reference: the source also declines a plain RB
    // that would end an open EB (parent announced, closure held, no certificate).
    com.zw3rk.bean.consensus.ForgeLoop.LeiosCertifySource leiosCertifySource =
        leios != null ? leios.certifySource() : null;
    // WP5: the dedicated per-slot VOTE PULSE. The forge tick (onForged → onVoteTick) fires only
    // when BEAN forges — on a minority-forger net the [announce+3, announce+7] window essentially
    // never coincides with a forge, so votes were never cast (live: closures complete, votes
    // cast=0). The upstream voter is slot-clock-driven, independent of forging (LeiosVoting.hs);
    // pulse the vote gate off the shared wall-clock slot until the producer stops.
    if (leios != null) {
      // Align the vote pulse to the slot boundary the vote window opens on. Without this the gate
      // is evaluated at an arbitrary phase and ~125ms is given away on every vote (measured p50 was
      // 149ms), which is a large fraction of a race that certificates settle in well under a
      // second.
      // Vote-path timers (default off) date the vote-window open from the slot clock.
      leios.setSlotStartMillis(
          slot -> {
            try {
              return forgeSlotClock.startOf(slot).toEpochMilli();
            } catch (RuntimeException outOfRange) {
              return 0L; // unknown onset: the window-open stamp reads n/a, the gate judges slots
            }
          });
      // rc-2026w44: the vote window is judged on wall-clock instants from the announcing slot's
      // onset (the slot clock above), as upstream's vote timer and its `now > deadline` TooLate.
      leios.setVoteWallClock(System::currentTimeMillis);
      installEbAdaptive(leios, chainDb, network, forgeSlotClock);
      installEbCapSources(leios);
      leios.registerQuorumGateMetrics();
      // w45a: the mempool capacity follows the governed Leios parameters and the reachable-quorum
      // EB reservation (unless an explicit override fixed it).
      if (mempool != null && mempool.dynamicCapacity() instanceof DynamicMempoolCapacity dyn) {
        java.util.function.LongSupplier nowSlot =
            () -> forgeSlotClock.currentSlot(Clock.systemUTC());
        dyn.attachLeios(
            () -> leios.rankingBlockBytesAt(nowSlot.getAsLong()),
            () -> leios.mempoolEbReservationAt(nowSlot.getAsLong()));
        leios.setCommitteeChangeListener(mempool::recomputeCapacity);
        mempool.recomputeCapacity();
      }
      leios.startVotePulse(
          () -> forgeSlotClock.currentSlot(Clock.systemUTC()),
          running,
          () -> {
            Instant now = Instant.now();
            Instant nextStart = forgeSlotClock.startOf(forgeSlotClock.slotAt(now) + 1);
            return Duration.between(now, nextStart).toMillis();
          });
      // The Leios ingest latency probe — OFF unless -Dcardano.bean.leios.probe.ingest /
      // .unknownRb say otherwise. It answers WHERE the [announce+3, announce+7] vote window goes;
      // see LeiosIngestProbe for the stage semantics (and what they cannot tell you).
      com.zw3rk.bean.node.leios.LeiosIngestProbe probe =
          com.zw3rk.bean.node.leios.LeiosIngestProbe.fromProperties(
              forgeSlotClock, System::getProperty);
      if (probe != null) {
        com.zw3rk.bean.node.leios.LeiosIngestProbe.install(probe);
        LOG.log(System.Logger.Level.INFO, probe.legendLine());
      }
    }
    // WP6: the from-genesis producer has no served-pparams CBOR; its packing limits are the
    // parameters its mempool runs on (the network's, followed per epoch: FromGenesisParamFollower),
    // or the shelley-genesis scalars before the mempool is armed (the respin announcing RB carries
    // a FULL normal body).
    final java.util.function.Supplier<com.zw3rk.bean.ledger.conway.ProtocolParams> genesisPParams =
        fromGenesisForgeParams(shelleyGenesis, mempool);
    // H1 (count first, then flip): no script-bearing tx in a from-genesis ranking block unless
    // -Dcardano.bean.fromgenesis.rbPlutus=true; they go to the EB overflow, as before.
    final boolean rbPlutus = fromGenesisRbPlutusAllowed();
    if (servedPParams == null && shelleyGenesis.isPresent()) {
      LOG.log(System.Logger.Level.INFO, fromGenesisRbPlutusLine(rbPlutus));
    }
    // NDC-B22: the empty-body counters on /metrics (added names only), once per process: the
    // mempool is shared by every pool of this producer.
    if (com.zw3rk.bean.node.forge.ForgeBodyPrebuild.configuredPrebuildMs() > 0
        && PREBUILD_METRICS.compareAndSet(false, true)) {
      com.zw3rk.bean.node.perf.MetricsSections.shared()
          .register("forge-prebuild", PREBUILD_STATS::prometheus);
    }
    if (GATE_METRICS.compareAndSet(false, true)) {
      com.zw3rk.bean.node.perf.MetricsSections.shared()
          .register("forge-gate-verdicts", GATE_VERDICTS::prometheus);
      com.zw3rk.bean.node.perf.MetricsSections.shared()
          .register("forge-protocol-major", ForgeProtocolMajorSource::prometheus);
    }
    if (SpeculativeShadow.configuredMode() != SpeculativeShadow.Mode.OFF
        && SPECULATIVE_METRICS.compareAndSet(false, true)) {
      com.zw3rk.bean.node.perf.MetricsSections.shared()
          .register("forge-speculative", SPECULATIVE_STATS::prometheus);
    }
    if (mempool != null && EMPTY_BODY_METRICS.compareAndSet(false, true)) {
      ForgeEmptyBodyStatus.register(com.zw3rk.bean.node.perf.MetricsSections.shared(), mempool);
    }
    int started = 0;
    java.util.List<String> watchedPools = new java.util.ArrayList<>(); // σ-drift monitor (#35)
    // The boot line of the forge fast paths, formatted once the schedule provider exists (the
    // pre-build trigger needs it); set by the first pool, every pool shares the same switches.
    final java.util.concurrent.atomic.AtomicReference<java.util.function.Function<Boolean, String>>
        fastPathsLine = new java.util.concurrent.atomic.AtomicReference<>();
    // ZD180: the first pool's pre-build (and its certifying variant) serves every pool of this
    // producer: the trigger arms the first elected pool, but the forger is the first one to
    // succeed, and the body is pool-independent.
    final java.util.concurrent.atomic.AtomicReference<com.zw3rk.bean.node.forge.ForgeBodyPrebuild>
        sharedPrebuild = new java.util.concurrent.atomic.AtomicReference<>();
    // The first pool's speculative shadow is armed for every pool's slot (via the shared
    // pre-build), so every pool resolves it at its own slot; null when the shadow is off.
    final java.util.concurrent.atomic.AtomicReference<SpeculativeShadow> sharedShadow =
        new java.util.concurrent.atomic.AtomicReference<>();
    final java.util.concurrent.atomic.AtomicReference<CertifyingPrebuild> sharedCertifying =
        new java.util.concurrent.atomic.AtomicReference<>();
    for (Path keysDir : keyDirs) {
      try {
        // C-KESOC: the forging load refuses a kes.skey the op-cert does not authorize, or an
        // op-cert
        // whose cold signature does not verify — either makes every forged block invalid. The
        // IOException lands in the per-pool catch below: this pool is disabled loudly, the others
        // keep forging, and requireStartedPools fails the boot if none is left.
        PoolKeys keys = PoolKeys.loadForForging(keysDir);
        String beanPoolId = HexFormat.of().formatHex(Blake2b.hash224(keys.coldVerificationKey()));
        com.zw3rk.bean.node.forge.PendingParentFeed.shared()
            .registerOwnIssuer(Blake2b.hash224(keys.coldVerificationKey()));
        watchedPools.add(beanPoolId);
        // Preserve availability, membership and σ separately. A present zero-stake member leads
        // at f=1; absent pools and unavailable distributions do not forge.
        // Memoized per epoch (#58): σ comes from the epoch's FROZEN stake snapshot, so it is
        // epoch-invariant, yet leadership is checked every slot — the un-cached
        // poolDistributionForEpoch re-aggregates ~649 pools each call (measured ~58 ms, ~48 % of
        // forge latency). One compute per epoch per pool instead of ~86 400.
        //
        // Correctness at the catch-up edge: while the ledger lags the wall-clock slot (e.g. just
        // after a restart), a query for a not-yet-reached epoch returns an EMPTY distribution. The
        // unavailable result is not cached, while an available distribution pins membership and
        // σ only once the epoch is settled (CON-14).
        // S4b (fold-l0 §1.1: ProducerWiring:5458-5462 → PoolDistributionSource): the σ lookup
        // reads the adopted tip's distributions through the LiveLedger — the same tracker
        // source underneath (TrackerLiveLedger delegates poolDistributionForEpoch), with no
        // ordering lock on the forge thread (M1).
        com.zw3rk.bean.node.forge.PoolStakeLookup stakeLookup =
            new com.zw3rk.bean.node.forge.PoolStakeLookup(
                liveLedger != null ? liveLedger : tracker, beanPoolId);
        java.util.function.LongFunction<Ratio> memoizedSigma = stakeLookup::liveSigma;
        java.util.function.LongFunction<Boolean> zeroStakeMembership =
            stakeLookup::memberFromLastLookup;
        java.util.function.LongFunction<Ratio> sigmaForEpoch =
            epoch -> {
              Ratio r = memoizedSigma.apply(epoch);
              return r != null ? r : Ratio.ZERO;
            };
        // Q2 non-empty blocks: draw the body from the shared mempool. The supplier snapshots the
        // mempool for this forge tick; onForged then drains the txs the forged block actually
        // carried (defect B2 — by the block's own tx ids), so a tx submitted over N2C/N2N is forged
        // once and not re-forged. The shared mempool is also pruned by the follower on adoption of
        // others' blocks.
        java.util.concurrent.atomic.AtomicBoolean warnedRelaxedMempoolForge =
            new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean warnedBlockPackingUnavailable =
            new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.function.Supplier<BlockPacker.Limits> liveBlockPackingLimits =
            forgePackingLimits(
                servedPParams, genesisPParams, rbPlutus, warnedBlockPackingUnavailable);
        // WP6: the EB share of THIS forge tick's snapshot — the disjoint overflow the body packing
        // left behind (ebOverflowShare, the packing-split seam). Captured per pool per tick; the
        // announce source below consumes it exactly once (getAndSet), so a forge that never
        // consults the announce path (cert block / v1) leaves nothing stale.
        java.util.concurrent.atomic.AtomicReference<List<Mempool.Tx>> capturedEbOverflow =
            new java.util.concurrent.atomic.AtomicReference<>(List.of());
        // Poison-bench filter: armed only under -Dcardano.bean.forge.poisonBench=true (opt-in;
        // detection stays on regardless via the verdict-stream feed below / in FullNodeMain).
        final ForgePoisonBench poisonBenchFilter = poisonBenchEnabled() ? spec.poisonBench() : null;
        if (spec.poisonBench() != null) {
          LOG.log(
              System.Logger.Level.INFO,
              poisonBenchFilter != null
                  ? "⛔ [forge-poison] bench ENFORCING: benched txs are excluded from forged bodies"
                  : "⛔ [forge-poison] bench MONITORING: strikes and alarms only —"
                      + " -Dcardano.bean.forge.poisonBench=true excludes benched txs from bodies");
        }
        // Pre-build (-Dcardano.bean.forge.prebuildMs, default 400, 0 = off): the body for a known
        // upcoming leader slot is packed ahead of its boundary and reused when nothing it depends
        // on moved (ForgeBodyKey); the producer loop triggers it, the supplier consumes it.
        // Item 2 (-Dcardano.bean.forge.prebuildEb, default off): also build the EB ahead.
        final java.util.concurrent.atomic.AtomicReference<
                com.zw3rk.bean.node.leios.LeiosProducerService.PreparedEb>
            preparedEbHolder = new java.util.concurrent.atomic.AtomicReference<>();
        final com.zw3rk.bean.node.forge.ForgeBodyPrebuild.EbPrebuilder ebPrebuilder =
            leios != null && com.zw3rk.bean.node.forge.ForgeBodyPrebuild.ebPrebuildConfigured()
                ? new com.zw3rk.bean.node.forge.ForgeBodyPrebuild.EbPrebuilder() {
                  @Override
                  public Object prepare(long slot, List<Mempool.Tx> overflow) {
                    return leios.prepareEbAhead(slot, overflow).orElse(null);
                  }

                  @Override
                  public void deliver(Object prepared) {
                    preparedEbHolder.set(
                        (com.zw3rk.bean.node.leios.LeiosProducerService.PreparedEb) prepared);
                  }
                }
                : null;
        ForgeBody forgeBody =
            productionForgeBody(
                mempool,
                warnedRelaxedMempoolForge,
                liveBlockPackingLimits,
                protocolMajorForForge,
                leiosCertSource,
                leios == null ? null : leios::isTransactionReserved,
                capturedEbOverflow,
                monitorForgeVetoTelemetry,
                poisonBenchFilter,
                // key 48 under the w44 adaptive-endorsement scale (exactly 1 unless it applies)
                leios == null
                    ? null
                    : com.zw3rk.bean.node.forge.ForgeEbCapacityScale.scaled(
                        leios::ebRefScriptCapAt),
                spec.forgeRulesForSlot(),
                () -> chainDb.tip().map(t -> HexFormat.of().formatHex(t.hash())).orElse(null),
                leios == null ? null : leios::reservationViewToken,
                com.zw3rk.bean.node.forge.ForgeBodyPrebuild.configuredPrebuildMs(),
                PREBUILD_STATS,
                ebPrebuilder,
                null,
                sharedPrebuild.get(),
                sharedShadow.get(),
                spec.tracker());
        sharedPrebuild.compareAndSet(null, forgeBody.prebuild());
        sharedShadow.compareAndSet(null, forgeBody.speculative());
        // One boot line for the whole producer, computed from the predicates the wiring above just
        // used; logged below once the schedule provider (the pre-build trigger's input) is known.
        final ForgeBody fastPathsBody = forgeBody;
        final ForgePoisonBench fastPathsBench = spec.poisonBench();
        fastPathsLine.compareAndSet(
            null,
            scheduled ->
                ForgeFastPaths.line(
                    fastPathsBody,
                    com.zw3rk.bean.node.forge.ForgeBodyPrebuild.configuredPrebuildMs(),
                    mempool != null,
                    scheduled,
                    pendingWaitMs,
                    fastPathsBench != null,
                    poisonBenchFilter != null,
                    forgeSpinToBoundary,
                    forgeSpinPreBoundaryMillis,
                    mempool != null ? reconcileWaitMs : 0L));
        java.util.function.LongFunction<List<RawTx>> pendingTxs = forgeBody.supplier();
        java.util.function.Consumer<com.zw3rk.bean.consensus.ForgeLoop.Forged> onForged =
            forged -> {
              // Diffusion timing: start tracking this block's fan-out the instant it's forged, so
              // the serve paths can attribute announce/pull deltas against its forge instant.
              diffusion.register(forged.hash(), forged.slot(), forged.blockNo());
              // ForgedBlock is emitted inside ForgeLoop, before announce publish. A second line
              // here would be BPEDuplicateForge, and it would be after the buffer publish.
              // #114: register this forge for a network adoption verdict — it resolves ADOPTED once
              // we follow it back from the upstream, or ORPHANED once the network outruns its slot.
              if (forgeAdoption != null) {
                forgeAdoption.onForged(forged.blockNo(), forged.slot(), forged.hash());
              }
              // Defect B2: drain the txs that are ACTUALLY in the forged block — decoded from its
              // bytes — never the per-tick `capturedBody` snapshot. On a CERTIFYING RB (empty body)
              // or a v2 forge where the body supplier was not consulted this tick, capturedBody
              // still holds a PREVIOUS tick's set; removing that would strand txs the block never
              // carried. Draining by the block's own tx ids removes exactly what it confirmed, and
              // no more. The drain is recorded (with the forge slot) in the mempool's re-admit
              // buffer, so if this block later loses an equal-height fork (#171) the txs return
              // (defect B — reAdmitDrainedAbove on rollback).
              List<byte[]> confirmed = MempoolPruneBlockSink.blockTxIds(forged.block());
              // Poison bench: record this forge's body manifest (possibly empty) so the later
              // adoption verdict can strike or exonerate exactly the txs that actually rode it.
              if (spec.poisonBench() != null) {
                spec.poisonBench()
                    .onForged(forged.blockNo(), forged.slot(), forged.hash(), confirmed);
              }
              // M-04: ForgeLoop has already linked this block into ChainDb. Advance every derived
              // state through the SAME sink used by follow before pruning/logging locally, so the
              // exact-tip readiness point names this forged block before another led slot.
              // L-A3: only while the block is still selected — a reorg may have displaced it since
              // the append. The drain runs inside the same adoption step, so a displaced block's
              // transactions are never drained, and a reorg landing mid-adoption rolls back after
              // the drain and re-admits them.
              boolean adopted =
                  selfAdoptForged(
                      localAdoptionSink,
                      forged,
                      chainDb,
                      () -> {
                        if (confirmed.isEmpty()) {
                          return;
                        }
                        int before = mempool.size();
                        mempool.remove(confirmed, forged.slot());
                        int drained = before - mempool.size();
                        if (drained > 0) {
                          LOG.log(
                              System.Logger.Level.INFO,
                              String.format(
                                  "⚒️  block %d carried %d tx(s)", forged.blockNo(), drained));
                        }
                      });
              if (!adopted) {
                return; // displaced: bean's seats must not vote on an orphan's announcement either
              }
              // WP6: the EB is now forged + announced INSIDE the RB forge (the ForgeLoop's
              // announce source, from the tick's mempool overflow) — the old post-forge
              // onForgeTick EB forge would double-forge, so it is gone; votes ride the dedicated
              // slot pulse (WP5).
              //
              // WP14 (B): a SELF-forged announcing RB bypasses the follow sinks (WP11) and reaches
              // the announcement observer only via the reorg heal at the NEXT adoption — routinely
              // past the [announce+3, announce+7] vote window, so bean's own seats never voted on
              // bean's OWN EBs (live: rb 66a45931…/EB 7d70cc05…, zero self-votes). Upstream counts
              // the forger as tip-holder of its own block instantly: observe the announcement AT
              // FORGE TIME so the vote pulse can cast bean's seats within the window (tip == our
              // fresh block, closure held locally). Idempotent with the heal's later delivery.
              if (leios != null) {
                observeSelfForged(leios, forged);
                leios.noteForgedBlock(forged.hash(), forged.slot());
              }
            };
        // #104 consolidated driver with the T1.5 (#51) from-genesis-aware consensus seed: on the
        // snapshot path forgeEpochs/seedNonces/seedEpoch/forgeStabilityWindow/forgeActiveSlotCoeff
        // equal the snapshot-derived values master hard-coded here (byte-identical); on a
        // snapshot-less genesis devnet they are the shelley-genesis-derived seed (see the block
        // above). Either way the pool is driven by the ONE shared ProducerService.runConsolidated.
        // The M9 T2.6 leiosCertSource is installed on the pool's ForgeLoop so a forged Dijkstra RB
        // embeds a ready quorum cert (null ⇒ CBOR-null leios_cert; pre-Leios behaviour, flag off).
        ProducerService.PoolProducer poolProducer =
            buildPoolProducerTimed(
                new ProducerService.PoolProducerSpec(
                    chainDb,
                    keys,
                    forgeEpochs,
                    forgeSlotClock,
                    praos.slotsPerKesPeriod(), // C-KESGEN: the genesis KES bounds, not mainnet's
                    praos.maxKesEvolutions(),
                    protocolMajor,
                    seedNonces,
                    seedEpoch,
                    forgeStabilityWindow,
                    forgeActiveSlotCoeff,
                    pendingTxs,
                    onForged,
                    sigmaForEpoch,
                    followEpochNonce,
                    forgeableGateFactory.get(),
                    leiosCertSource,
                    protocolMajorForForge,
                    () -> liveMaxBlockBodySize(servedPParams, genesisPParams.get()),
                    leiosHeaderMode,
                    leiosHeaderDetector,
                    forgeBody.prebuild(),
                    birthEra,
                    ledgerMajorForForgeEra(spec.enactedMajor(), mempool)));
        // magic-164 respin (one-shot certify): a v2 (12-field-header) Dijkstra forge extending an
        // announcing RB embeds the assembled [bitfield, aggregate] cert per the one-shot rule —
        // parent announced ∧ gap met ∧ closure held ∧ 3/4 cert ready (certifyFor). The same source
        // declines the slot when the parent announced, the closure is held, and no cert will be
        // embedded, so the plain child does not end the EB. Absent (no --leios-produce) the loop
        // keeps its never-certify default.
        if (leiosCertifySource != null) {
          // Bound to this pool so the opt-in full-vote embed can be allowlisted per pool.
          poolProducer
              .loop()
              .setLeiosCertifySource(
                  leios != null ? leios.certifySource(beanPoolId) : leiosCertifySource);
        }
        // WP6 announce arm: a non-certifying v2 forge asks for this slot's EB announcement — the
        // service forges the EB from the tick's captured overflow (consumed once), persists it
        // into the producer + demo stores BEFORE the header diffuses, and returns the header
        // field 11 [announced_eb, announced_eb_size]; empty overflow ⇒ nil (no EB).
        // A certifying forge announces too, as upstream does: its EB is the held set rebased onto
        // the certified closure, built by the same body builder with no RB body.
        if (leios != null) {
          final com.zw3rk.bean.node.leios.LeiosProducerService leiosService = leios;
          final CertifyingEb certifyingEb = forgeBody.certifyingEb();
          // OWNER 2026-11-03: the certifying variant on a second, low-priority pre-build worker,
          // armed with the plain one when the slot will likely certify the tip's EB.
          // ZD180: later pools reuse the first pool's, which the shared pre-build arms.
          final CertifyingPrebuild ownCertifying =
              sharedCertifying.get() != null
                  ? null
                  : newCertifyingPrebuild(
                      certifyingEb, forgeBody.prebuild(), chainDb, leiosService);
          if (ownCertifying != null) {
            sharedCertifying.set(ownCertifying);
            CertifyingPrebuild.registerMetrics();
            forgeBody
                .prebuild()
                .onCertifyingArm(
                    (slot, start, clock) -> ownCertifying.arm(slot), ownCertifying::leadMs);
            forgeBody.prebuild().onClose(ownCertifying::close);
          }
          final CertifyingPrebuild certifyingPrebuild = sharedCertifying.get();
          poolProducer
              .loop()
              .setLeiosAnnounceSource(
                  com.zw3rk.bean.consensus.ForgeLoop.LeiosAnnounceSource.transactional(
                      slot ->
                          leiosService.reserveOverflowAnnouncement(
                              slot,
                              capturedEbOverflow.getAndSet(List.of()),
                              preparedEbHolder.getAndSet(null)),
                      (slot, parentHash) ->
                          certifyingEb == null
                              ? java.util.Optional.empty()
                              : reserveCertifyingWithPrebuild(
                                  slot,
                                  parentHash,
                                  leiosService,
                                  certifyingEb,
                                  certifyingPrebuild,
                                  forgeSlotClock.startOf(slot),
                                  PENDING_WAIT_STATS.slotWait(),
                                  RECONCILE_WAIT_STATS.slotWait())));
        }
        poolProducers.add(poolProducer);
        poolProducer
            .producer()
            .setZeroStakeMemberForEpoch(
                epoch -> Boolean.TRUE.equals(zeroStakeMembership.apply(epoch)));
        // #75: capture this pool's leadership-schedule inputs in producer order. σ and membership
        // use the settled distribution; both must match the live producer inputs once settled.
        scheduleVrfSecretKeys.add(keys.vrfSecretKey());
        scheduleSigmas.add(stakeLookup::settledSigma);
        scheduleMembers.add(stakeLookup::memberFromLastLookup);
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "⚒️  --producer: forging as the pool in %s (id %s…, protocol major %d)",
                keysDir,
                beanPoolId.substring(0, Math.min(16, beanPoolId.length())),
                protocolMajor));
        started++;
      } catch (Exception e) {
        // DELIBERATE multi-pool isolation (DEF-5: KEEP-BROAD): one broken pool dir (missing or
        // corrupt keys — IOException / decode RuntimeException) must not kill the other pools on a
        // BEAN2..BEAN10-style multi-pool producer. The full stack is logged so a wiring BUG is
        // distinguishable from a bad key file; the all-pools-failed case IS escalated below —
        // requireStartedPools throws once every dir in this loop has failed.
        LOG.log(System.Logger.Level.WARNING, "--producer: pool in " + keysDir + " disabled", e);
      }
    }
    if (poolProducers.isEmpty()) {
      LOG.log(System.Logger.Level.WARNING, "--producer disabled: no pools could be started");
      requireStartedPools(started, keyDirs);
    } else {
      if (started > 1) {
        LOG.log(
            System.Logger.Level.INFO,
            String.format("⚒️  --producer: %d pools forging on the shared chain", started));
      }
      // #75: the precomputed leadership schedule the shared thread consults each slot — so the
      // elected pool forges without waiting for the other ~19 pools' VRF leader checks (the ~7-20
      // ms
      // serial-VRF announce lag #104 introduced). Wired only when a FOLLOW η source exists (the
      // multi-producer node path); its absence (sole-producer devnet) leaves the provider null, so
      // runConsolidated keeps the live per-slot check. η/σ/f/EpochSchedule/stabilityWindow MUST
      // match
      // buildPoolProducer's exactly, so the schedule's verdict is bit-identical to the live forge.
      // WP2: the off-forge-path schedule build telemetry sink → forge-schedule-build-<net>.csv (a
      // sibling of forge-metrics), so the preprod epoch sweep's cost + deferral reason is visible.
      Path scheduleBuildCsv = ProducerService.scheduleBuildPath(network);
      java.util.function.Consumer<LeadershipScheduleProvider.ScheduleBuild> buildTelemetry =
          rec -> ProducerService.appendScheduleBuildCsv(scheduleBuildCsv, rec);
      // FORGE-4: build the schedule provider from the EXACT genesis-derived consensus parameters
      // the
      // forge uses (forgeEpochs / forgeActiveSlotCoeff / forgeStabilityWindow) — NOT the per-magic
      // constants (EpochSchedule.forNetwork, MAINNET_ACTIVE_SLOT_COEFF, ⌈4k/f⌉ from securityParam).
      // A #129 cache HIT skips the live isLeader re-check on the identical σ+f, so the schedule
      // MUST
      // decide leadership with the same f/epochs/stabilityWindow the forge signs with; a
      // from-genesis
      // devnet with f != 1/20 would otherwise elect with the wrong f and KES-sign an invalid block.
      // The former per-magic derivation also threw on forNetwork(<unknown>), wedging a from-genesis
      // producer once.
      LeadershipScheduleProvider scheduleProvider =
          followEpochNonce == null
              ? null
              : new LeadershipScheduleProvider(
                  forgeEpochs,
                  forgeActiveSlotCoeff,
                  forgeStabilityWindow,
                  followEpochNonce::forEpoch,
                  scheduleVrfSecretKeys,
                  scheduleSigmas,
                  buildTelemetry,
                  scheduleMembers);
      if (fastPathsLine.get() != null) {
        LOG.log(System.Logger.Level.INFO, fastPathsLine.get().apply(scheduleProvider != null));
      }
      // FORGE-4: enforce the ":MUST match exactly" invariant in code, not a comment — a future edit
      // that reintroduces the divergence fails loudly at startup rather than mis-electing silently.
      if (scheduleProvider != null) {
        assertLeadershipScheduleMatchesForge(
            scheduleProvider, forgeActiveSlotCoeff, forgeStabilityWindow, forgeEpochs);
      }
      // Reuse the schedule's already-proved leader VRF cert on the forge path: install, on each
      // pool's ForgeLoop, a cache bound to that pool's index → the schedule proved the cert once
      // when it decided leadership, so forgeSlot need not re-prove the identical VRF on the
      // announce-
      // critical path (the ~0.7 ms `vrf` stage). A miss (no schedule yet / η mismatch / wrong key)
      // recomputes — byte-identical. Index i is aligned: poolProducers, scheduleVrfSecretKeys and
      // the
      // provider's key list are all appended in the same loop order above.
      if (scheduleProvider != null) {
        final LeadershipScheduleProvider sp = scheduleProvider;
        for (int i = 0; i < poolProducers.size(); i++) {
          final int poolIndex = i;
          // The cache hands back the schedule's already-proved cert (lookup, byte-identical) AND a
          // cheap status probe (WP2) so the forge can record WHY it missed — the preprod cache-miss
          // diagnostic — without a second cert computation on the hit path.
          poolProducers
              .get(i)
              .loop()
              .setLeaderVrfCache(
                  new com.zw3rk.bean.consensus.ForgeLoop.LeaderVrfCache() {
                    @Override
                    public Optional<com.zw3rk.bean.consensus.BlockForge.VrfCert> lookup(
                        long slot, byte[] nonce, byte[] sk) {
                      return sp.certFor(poolIndex, slot, nonce, sk);
                    }

                    @Override
                    public com.zw3rk.bean.consensus.ForgeLoop.VrfCacheStatus status(
                        long slot, byte[] nonce, byte[] sk) {
                      return sp.statusFor(poolIndex, slot, nonce, sk);
                    }

                    @Override
                    public boolean sigmaAgrees(
                        long slot, com.zw3rk.bean.ledger.conway.Ratio sigma) {
                      return sp.sigmaAgrees(poolIndex, slot, sigma);
                    }
                  });
        }
      }
      // #169 (Lat-1): install the shared opportunistic-announce buffer on every pool's ForgeLoop,
      // so
      // whichever pool wins a slot publishes its just-forged block into the SAME buffer the serve
      // path consults first (only one pool wins each slot on the shared chain). Null ⇒ fast path
      // off.
      if (announceBuffer != null) {
        for (ProducerService.PoolProducer pp : poolProducers) {
          pp.loop().setAnnounceBuffer(announceBuffer);
        }
      }
      // #172 (SW-2): install the trusted block-push sink on every pool's ForgeLoop, so whichever
      // pool wins a slot offers its just-forged block to the SAME feed the producer's relay-push
      // client drains (only one pool wins each slot on the shared chain). Null ⇒ no push wired.
      if (blockPushSink != null) {
        for (ProducerService.PoolProducer pp : poolProducers) {
          pp.loop().setBlockPushSink(blockPushSink);
        }
      }
      // A led slot re-forged on a moved tip re-asks the same chain-level check the producer ran
      // once
      // for the slot (caught-up / fork choice / readiness), now against the new tip.
      if (mayForge != null) {
        for (ProducerService.PoolProducer pp : poolProducers) {
          pp.loop().setRetryRecheck(mayForge);
        }
      }
      ForgeTrace forgeTrace = locliForgeTrace();
      // The BlockContext tip is the same chain handle the forge reads: one live read per slot,
      // rendered "<hex>@<slot>" with tipBlockNo one past the header block number.
      setBlockContextTip(chainDb::tip);
      // The LedgerMetrics sampler: one daemon thread on a producer (relays sample nothing,
      // upstream's relay frequency 0), one line per slot ~700 ms past its start — but only when
      // the locli trace is installed (StorageStage installs before production starts, so the
      // holder is final here). A trace-off producer takes no sampler thread and no per-slot
      // live-state locks at all.
      if (LocliTraceHookup.installed() != null) {
        com.zw3rk.bean.node.forge.LedgerMetricsSampler.start(
            forgeSlotClock, chainDb, mempool, tracker, running);
      }
      for (ProducerService.PoolProducer pp : poolProducers) {
        pp.loop().setForgeTrace(forgeTrace);
        // The live mempool sync point for the ForgingMempoolSnapshot trace, read per forge
        // attempt after the body snapshot.
        pp.loop().setMempoolSyncPointSupplier(() -> mempoolSyncPoint(mempool));
        pp.loop()
            .setBuildNanosSink(
                buildReserveSink(
                    lastBuildNanos,
                    () -> {
                      var pb = sharedPrebuild.get();
                      return pb == null ? null : pb.lastStatus();
                    }));
      }
      // ONE shared platform thread for every pool (#104) — the consolidation that removes the
      // 40-thread contention. mayForge/schedule/spin/latency/forgeCsv are chain-level, passed once.
      ProducerService.runConsolidated(
          poolProducers,
          network,
          forgeSlotClock,
          mayForge,
          scheduleProvider,
          forgeSpinToBoundary,
          forgeSpinPreBoundaryMillis,
          latency,
          forgeCsv,
          protocolMajor,
          com.zw3rk.bean.ledger.conway.ConwayProtocolParams.MAX_BLOCK_BODY_SIZE,
          forgeAdoptionLedger,
          running,
          // #178 (FG-1): publish the shared async telemetry drain into this holder so the MONITOR
          // forge-veto gate routes its per-forge log off the forge critical path (built above,
          // before the drain existed).
          monitorForgeVetoTelemetry);
    }
    startSigmaDriftMonitor(tracker, chainDb, watchedPools, running);
  }

  /**
   * σ-drift monitor (#35): a virtual-thread heartbeat that, every 10 s, reads each watched pool's
   * <em>live</em> delegated stake from the tracker and logs a {@code DROP} the moment it falls —
   * the follow-path event that (a freeze later) becomes a σ=0 leadership miss. Cross-referenced
   * with the {@code [reorg] rollback depth=…} lines, a DROP pins the exact reorg that mis-applied a
   * delegation under the multi-peer adoption (the path the offline replay harness proved correct
   * for strict forward + clean rollback, so the bug is a live transient-fork interaction). Pure
   * observation — never mutates state.
   *
   * <p>It also carries the <b>σ-fold census</b>: the count of transactions the stake fold could not
   * apply and dropped (see {@code LedgerStateTracker.recordFoldFailure}). A drop is a permanent σ
   * hole — the fold never revisits the body — so the count is re-reported on every full dump even
   * when it is zero (so an operator can see the counter exists and reads clean), and the moment it
   * rises the alarm line is printed on the very next 10 s tick rather than waiting for the dump.
   * The watched-pool list may now be empty: the census is worth reporting on its own.
   */
  private static void startSigmaDriftMonitor(
      LedgerStateTracker tracker,
      ChainDb chainDb,
      java.util.List<String> watchedPools,
      java.util.function.BooleanSupplier running) {
    if (tracker == null) {
      return;
    }
    Thread.ofVirtual()
        .name("sigma-drift-monitor")
        // WS78: node-wide: an unhandled failure halts.
        .uncaughtExceptionHandler(NodeFatal.HANDLER)
        .start(
            () -> {
              java.util.Map<String, Long> last = new java.util.HashMap<>();
              long ticks = 0;
              long lastFoldDrops = 0;
              while (running.getAsBoolean()) {
                try {
                  Thread.sleep(10_000);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                }
                long tipSlot = chainDb.tip().map(b -> b.slotNo()).orElse(-1L);
                boolean fullDump = (ticks++ % 30) == 0; // a full per-pool heartbeat every ~5 min
                // The σ-fold census: on every full dump (so the counter is visibly present and
                // clean), and immediately on any tick where the fold dropped another transaction.
                var census = tracker.sigmaFoldCensus();
                long foldDrops = census.total();
                if (fullDump || foldDrops != lastFoldDrops) {
                  LOG.log(System.Logger.Level.INFO, census.statusLine());
                }
                lastFoldDrops = foldDrops;
                for (String pid : watchedPools) {
                  long stake = tracker.liveDelegatedStake(pid);
                  int cnt = tracker.liveDelegatorCount(pid);
                  boolean reg = tracker.isPoolRegistered(pid);
                  String tag = pid.substring(0, Math.min(12, pid.length()));
                  Long prev = last.put(pid, stake);
                  if (prev != null && stake < prev) {
                    LOG.log(
                        System.Logger.Level.INFO,
                        String.format(
                            "[σ-watch] DROP pool %s… live stake %d → %d (delegators=%d,"
                                + " registered=%b) at tip slot %d",
                            tag, prev, stake, cnt, reg, tipSlot));
                  }
                  // The σ=0 symptom is delegated stake present but VRF key absent (distributionOf
                  // drops such a pool). Log it the moment it holds — the precise root-cause signal.
                  if (stake > 0 && !reg) {
                    LOG.log(
                        System.Logger.Level.INFO,
                        String.format(
                            "[σ-watch] UNREGISTERED pool %s… liveStake=%d (delegators=%d) but NO"
                                + " VRF key → σ=0 at tip slot %d",
                            tag, stake, cnt, tipSlot));
                  }
                  if (fullDump) {
                    LOG.log(
                        System.Logger.Level.INFO,
                        String.format(
                            "[σ-watch] pool %s… liveStake=%d delegators=%d registered=%b (tip %d)",
                            tag, stake, cnt, reg, tipSlot));
                  }
                }
              }
            });
  }
}
