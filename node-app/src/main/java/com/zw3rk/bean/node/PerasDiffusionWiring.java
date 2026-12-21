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

import com.zw3rk.bean.consensus.peras.PerasCertDiffusion;
import com.zw3rk.bean.consensus.peras.PerasCertStore;
import com.zw3rk.bean.consensus.peras.PerasMetrics;
import com.zw3rk.bean.consensus.peras.PerasObjectAdmission;
import com.zw3rk.bean.consensus.peras.PerasParams;
import com.zw3rk.bean.consensus.peras.PerasPeerRateLimiter;
import com.zw3rk.bean.consensus.peras.PerasVoteDiffusion;
import com.zw3rk.bean.consensus.peras.PerasVoteStore;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.node.perf.MetricsSections;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.function.BooleanSupplier;

/**
 * Wave P4 N2N wiring for Peras ObjectDiffusion (PERAS_CERT 16 / PERAS_VOTE 17): spawns the inbound
 * (initiator) and outbound (responder) drivers on a negotiated connection, and registers the {@link
 * PerasMetrics} Prometheus section.
 *
 * <p><b>Flag-off safety is structural:</b> both starters return {@code false} and spawn nothing
 * unless {@link Mux#acceptedPerasSupport()} — which itself requires the local {@code --peras} offer
 * AND the remote's support on a field-carrying version. With {@code --peras} off (the default) no
 * session is ever constructed, the handshake offers {@code perasSupport=false}, and SDUs on 16/17
 * tear the connection down at the mux exactly as before this wave. Egress classes are the mux's
 * {@code EgressPriority} mapping (cert {@code PERAS_CERT}, vote {@code ELEVATED}, both strictly
 * below HIGH ChainSync/KeepAlive).
 *
 * <p>Driver threads are virtual; a protocol violation inside a driver records the violation and
 * closes the mux itself (see the ObjectDiffusion drivers), so this wiring only supervises thread
 * exit and the peer gauges. The composition root ({@code BootConfigStage}) opens the boot session
 * via {@link #openSession} and installs it in the {@code PerasSessionRegistry} when {@code --peras}
 * is on; connection paths consult the registry. Epoch <em>contexts</em> (committees per epoch) are
 * provisioned by {@code LedgerStage} from the live ledger state (nonces + pool distributions +
 * 96-byte BLS keys, read outside the lock-free resolver) at boot and on every epoch transition via
 * {@link Session#provisionEpochContexts}, which also re-runs cryptographically-verified WAL restore
 * (C-4). Until a context resolves admission cleanly defers every object. Producer
 * voting/aggregation scheduling ({@code PerasVotingLoop}/{@code PerasCertAggregator}) has no CLI
 * voter-key provisioning yet and is therefore NOT scheduled in production — the
 * cert-inclusion/validator/diffusion surface is live, but a pool only votes once a composition-root
 * caller supplies its credentials.
 */
public final class PerasDiffusionWiring {

  private PerasDiffusionWiring() {}

  /**
   * Live Peras muxes and their per-mux state (M-4 / NEW CRITICAL-1 / NEW HIGH-2): cert+vote x
   * initiator+responder share one record per mux, so a duplex connection counts as ONE active peer
   * and {@code peerDisconnected} fires only when every Peras driver on that mux has exited. The
   * record also makes a duplicate {@code startInitiator}/{@code startResponder} on the same mux an
   * atomic no-op (belt-and-suspenders against a caller that starts a direction twice, e.g. {@code
   * N2nDuplex.start} plus an explicit starter at the call site).
   */
  private static final Map<Mux, PeerState> ACTIVE_PEERS =
      Collections.synchronizedMap(new WeakHashMap<>());

  /** Per-mux Peras driver state; every field guarded by {@code synchronized (ACTIVE_PEERS)}. */
  private static final class PeerState {
    boolean initiatorStarted;
    boolean responderStarted;

    /** Exact number of drivers actually spawned and not yet exited (2 per direction). */
    int activeDrivers;
  }

  /**
   * A live Peras diffusion session: the durable cert store, the vote store, the own-vote WAL (when
   * boot-opened; {@code null} for hand-built test sessions), the epoch-context resolver, the
   * admission pipeline over them, and the P5 boot-restoration state (restored own-vote count,
   * chain-relative arrival slot, follower wakeup hook, on-chain cert-round source).
   */
  public static final class Session {
    private final PerasCertStore certStore;
    private final PerasVoteStore voteStore;
    private final PerasObjectAdmission admission;
    private final com.zw3rk.bean.consensus.peras.PerasEpochContextResolver resolver;
    private final com.zw3rk.bean.consensus.peras.PerasOwnVoteWal ownVoteWal;
    private final PerasParams params;

    /**
     * C-4 chain-relative arrival clock: nanoseconds since the chain's {@code SystemStart}
     * (RelativeTime), fed to admission's VR-1A clock. Backed by the composition root's {@code
     * SlotClock} supplier in production ({@code Duration.between(systemStart, now).toNanos()}); the
     * cell fallback is only for hand-built test sessions. NEVER a slot counter and never a
     * JVM-local {@code nanoTime}.
     */
    private final java.util.concurrent.atomic.AtomicLong arrivalNanosCell;

    /**
     * R2 NEW H-1: THE single arrival clock shared with {@link PerasObjectAdmission} (and the cert
     * aggregator). Admission reads {@code () -> arrivalClockRef.get().getAsLong()}, so {@link
     * #setArrivalRelativeNanos} and {@link #setChainArrivalSlot} both take effect on the very next
     * admission — previously the session copied the shared cell's initial {@code 0L} into a private
     * cell and admission kept reading the orphaned cell forever.
     */
    private final java.util.concurrent.atomic.AtomicReference<java.util.function.LongSupplier>
        arrivalClockRef;

    private volatile EpochNonceView epochNonceView;
    private volatile boolean closed;

    /** R3 L-1: the "peras-live-clock" daemon thread, registered so close() interrupts it at once. */
    private volatile Thread liveClockThread;

    /** R3 L-2: genesis slot length in millis for the wall-clock round advance (default 1s). */
    private volatile long slotLengthMillis = 1000L;

    /** R3 L-1: register the live-clock thread LedgerStage started, for interrupt-on-close. */
    public void registerLiveClockThread(Thread thread) {
      this.liveClockThread = thread;
    }

    /** The registered live-clock thread, or null before LedgerStage starts it. */
    public Thread liveClockThread() {
      return liveClockThread;
    }

    /** R3 L-2: wire the genesis slot length (ShelleyGenesis.slotLengthMillis); non-positive ignored. */
    public void setSlotLengthMillis(long slotLengthMillis) {
      if (slotLengthMillis > 0) {
        this.slotLengthMillis = slotLengthMillis;
      }
    }

    public long slotLengthMillis() {
      return slotLengthMillis;
    }

    /** The chain-relative arrival-nanos supplier admission reads (C-4/R2 H-1: live-ref view). */
    public java.util.function.LongSupplier arrivalRelativeNanos() {
      return () -> arrivalClockRef.get().getAsLong();
    }

    /** Wire the production RelativeTime supplier (SlotClock-backed; tests pass deterministic). */
    public void setArrivalRelativeNanos(java.util.function.LongSupplier supplier) {
      arrivalClockRef.set(supplier != null ? supplier : arrivalNanosCell::get);
    }

    /**
     * R2 NEW C-2: the topology-appropriate epoch-nonce view resolved by FinishStage (live after
     * LedgerStage's boot provisioning), late-bound so epoch provisioning reads the CURRENT view
     * instead of a boot-time guess.
     */
    public void setEpochNonceView(EpochNonceView view) {
      this.epochNonceView = view;
    }

    public EpochNonceView epochNonceView() {
      return epochNonceView;
    }

    /** R2 C-2: the snapshot epoch whose nonces {@code SnapshotLoader.loadNonces} may supply. */
    private volatile long perasSnapshotEpoch = -1L;

    public void setPerasSnapshotEpoch(long epoch) {
      this.perasSnapshotEpoch = epoch;
    }

    public long perasSnapshotEpoch() {
      return perasSnapshotEpoch;
    }

    public boolean isClosed() {
      return closed;
    }

    private volatile Runnable snapshotWakeup;
    private volatile java.util.function.Supplier<java.util.Optional<com.zw3rk.bean.consensus.peras.PerasRoundNo>>
        latestCertOnChainRoundSource = java.util.Optional::empty;
    private volatile int restoredOwnVoteCount;

    /** Hand-built session (tests): no WAL, empty resolver, default params. */
    public Session(PerasCertStore certStore, PerasVoteStore voteStore, PerasObjectAdmission admission) {
      this(
          certStore,
          voteStore,
          admission,
          new com.zw3rk.bean.consensus.peras.PerasEpochContextResolver(),
          null,
          PerasParams.DEFAULT_CONSENSUS);
    }

    public Session(
        PerasCertStore certStore,
        PerasVoteStore voteStore,
        PerasObjectAdmission admission,
        com.zw3rk.bean.consensus.peras.PerasEpochContextResolver resolver,
        com.zw3rk.bean.consensus.peras.PerasOwnVoteWal ownVoteWal,
        PerasParams params) {
      this(certStore, voteStore, admission, resolver, ownVoteWal, params, null, null);
    }

    /** Boot constructor sharing the arrival cell + clock ref admission was built against. */
    Session(
        PerasCertStore certStore,
        PerasVoteStore voteStore,
        PerasObjectAdmission admission,
        com.zw3rk.bean.consensus.peras.PerasEpochContextResolver resolver,
        com.zw3rk.bean.consensus.peras.PerasOwnVoteWal ownVoteWal,
        PerasParams params,
        java.util.concurrent.atomic.AtomicLong sharedArrivalSlot,
        java.util.concurrent.atomic.AtomicReference<java.util.function.LongSupplier>
            sharedArrivalClock) {
      this.certStore = Objects.requireNonNull(certStore, "certStore");
      this.voteStore = Objects.requireNonNull(voteStore, "voteStore");
      this.admission = Objects.requireNonNull(admission, "admission");
      this.resolver = Objects.requireNonNull(resolver, "resolver");
      this.ownVoteWal = ownVoteWal;
      this.params = Objects.requireNonNull(params, "params");
      // R2 H-1: assign the SHARED cell directly (never copy its initial value into a private
      // cell), and share the one clock ref admission reads through.
      this.arrivalNanosCell =
          sharedArrivalSlot != null
              ? sharedArrivalSlot
              : new java.util.concurrent.atomic.AtomicLong();
      this.arrivalClockRef =
          sharedArrivalClock != null
              ? sharedArrivalClock
              : new java.util.concurrent.atomic.AtomicReference<>(this.arrivalNanosCell::get);
    }

    public PerasCertStore certStore() {
      return certStore;
    }

    public PerasVoteStore voteStore() {
      return voteStore;
    }

    public PerasObjectAdmission admission() {
      return admission;
    }

    public com.zw3rk.bean.consensus.peras.PerasEpochContextResolver resolver() {
      return resolver;
    }

    /** The own-vote WAL, or {@code null} for hand-built sessions with no durable WAL. */
    public com.zw3rk.bean.consensus.peras.PerasOwnVoteWal ownVoteWal() {
      return ownVoteWal;
    }

    public PerasParams params() {
      return params;
    }

    /** How many WAL-retained own votes boot restoration re-inserted into the vote store. */
    public int restoredOwnVoteCount() {
      return restoredOwnVoteCount;
    }

    void noteRestoredOwnVotes(int count) {
      this.restoredOwnVoteCount = count;
    }

    /**
     * Feed the chain-relative arrival clock (C-4): converts the chain slot at the canonical 1s slot
     * length to RelativeTime nanoseconds. Production prefers {@link #setArrivalRelativeNanos}
     * (SlotClock-backed); this remains for slot-driven callers/tests. Saturates instead of
     * overflowing.
     */
    public void setChainArrivalSlot(long slot) {
      long nanos;
      try {
        nanos = Math.multiplyExact(slot, 1_000_000_000L);
      } catch (ArithmeticException overflow) {
        nanos = Long.MAX_VALUE;
      }
      arrivalNanosCell.set(nanos);
    }

    long chainArrivalSlot() {
      long nanos = arrivalNanosCell.get();
      return nanos / 1_000_000_000L;
    }

    /**
     * C-4 epoch provisioning hook: install the {@code (curr, prev)} bounded-context window from the
     * live ledger state (nonces + BLS pool distribution, read strictly OUTSIDE any resolver lock
     * per CON4-3 by the caller), then re-run WAL own-vote restoration now that contexts resolve.
     * Called at boot (LedgerStage, live tracker) and on every epoch transition.
     *
     * @return how many WAL own votes restoration admitted
     */
    public int provisionEpochContexts(
        com.zw3rk.bean.consensus.peras.PerasEpochContextResolver.BoundedContext curr,
        com.zw3rk.bean.consensus.peras.PerasEpochContextResolver.BoundedContext prev) {
      // R2 NEW C-2: on a forward +1 transition with no authored prev, SLIDE curr -> prev via
      // advanceTo instead of replace(curr, empty) wiping the previous epoch's context.
      var existing = resolver.snapshot();
      boolean slide =
          curr != null
              && prev == null
              && existing.curr().map(c -> c.epoch() == curr.epoch() - 1).orElse(false);
      // R3 M-1: re-provisioning the SAME curr epoch with no authored prev (FinishStage's nonce
      // view lacks E_boot-1) must not wipe the boot-provisioned prev context — preserve it.
      boolean preservePrev =
          !slide
              && curr != null
              && prev == null
              && existing.prev().isPresent()
              && existing.curr().map(c -> c.epoch() == curr.epoch()).orElse(false);
      if (slide) {
        resolver.advanceTo(curr);
      } else if (preservePrev) {
        resolver.replace(java.util.Optional.of(curr), existing.prev());
      } else {
        resolver.replace(java.util.Optional.ofNullable(curr), java.util.Optional.ofNullable(prev));
      }
      int restored = restoreOwnVotesFromWal(this);
      noteRestoredOwnVotes(restored);
      return restored;
    }

    /**
     * C-4 settled-tip GC wiring: prune certs and votes strictly below the ImmutableDb settled tip
     * slot. Best-effort (logged, never thrown into the settled-advance path): a prune failure
     * defers to the next settled advance.
     */
    public void pruneSettledBefore(long immTipSlot) {
      try {
        certStore.pruneStrictlyBefore(immTipSlot);
      } catch (java.io.IOException | RuntimeException pruneFailure) {
        System.getLogger(PerasDiffusionWiring.class.getName())
            .log(
                System.Logger.Level.WARNING,
                "Peras settled-tip cert prune failed at slot " + immTipSlot,
                pruneFailure);
      }
      voteStore.pruneStrictlyBefore(immTipSlot);
    }

    /** C-4 round-clock tick: advance the vote store's current round (monotonic in the store). */
    public void advanceVoteRound(com.zw3rk.bean.consensus.peras.PerasRoundNo round) {
      voteStore.advanceCurrentRound(round);
      metrics().setCurrentRound(voteStore.currentRound());
    }

    /**
     * C-4 slot/round clock tick from a chain slot: advance the vote-store round to the round
     * containing {@code slot} under the genesis-anchored global round numbering ({@code round =
     * slot / roundLength}, unsigned) the bounded contexts are built with.
     */
    public void advanceVoteRoundForSlot(long slot) {
      if (slot < 0L) {
        return; // R3 L-2: a negative sentinel must never unsigned-jump the round to ~2^63/len
      }
      long len = params.roundLength();
      if (len <= 0) {
        return;
      }
      long round = Long.divideUnsigned(slot, len);
      voteStore.advanceCurrentRound(new com.zw3rk.bean.consensus.peras.PerasRoundNo(round));
      metrics().setCurrentRound(voteStore.currentRound()); // R3 L-2
    }

    /**
     * R2 NEW C-3: wall-clock round refresh — advance the vote round to the round containing the
     * current chain-relative instant (arrival-clock nanos at the canonical 1s slot length), so the
     * round clock moves even through quiet/cooldown slots with no block adoption.
     */
    public void advanceVoteRoundFromClock() {
      long nanos = arrivalClockRef.get().getAsLong();
      if (nanos <= 0) {
        return;
      }
      // R3 L-2: honor the genesis slot length (non-1s devnets), not a hardcoded 1s.
      advanceVoteRoundForSlot(nanos / (slotLengthMillis * 1_000_000L));
    }

    /** Install the follower fingerprint wakeup fired after every cert-store snapshot change. */
    public void setSnapshotWakeup(Runnable wakeup) {
      this.snapshotWakeup = wakeup;
    }

    /**
     * Install the rollback-coupled latest-on-chain cert-round source (the ledger tracker's {@code
     * latestPerasCertOnChainRound} in production; empty until wired).
     */
    public void setLatestCertOnChainRoundSource(
        java.util.function.Supplier<java.util.Optional<com.zw3rk.bean.consensus.peras.PerasRoundNo>> source) {
      this.latestCertOnChainRoundSource =
          source == null ? java.util.Optional::empty : source;
    }

    /**
     * The forge inclusion source (Wave P5): the latest cert seen, encoded, iff {@link
     * com.zw3rk.bean.consensus.peras.PerasCertInclusion#needCert} fires for the vote store's
     * current round — steady state ({@code noCertsFromTwoRoundsAgo} false) supplies empty, so
     * forged blocks carry no Peras cert exactly as before Peras existed.
     */
    public java.util.function.Supplier<java.util.Optional<com.zw3rk.bean.consensus.peras.PerasCert>>
        forgeCertSupplier() {
      return () -> {
        // M-3: ONE atomic inclusion view (latest + known rounds incl. pruned summaries under
        // a single stateLock) — never two torn lock acquisitions.
        var inclusion = certStore.inclusionView();
        var latest = inclusion.latestCertSeen();
        if (latest.isEmpty()) {
          return java.util.Optional.empty();
        }
        var view =
            new com.zw3rk.bean.consensus.peras.PerasCertInclusion.View(
                params,
                voteStore.currentRound(),
                latest.get().cert(),
                latestCertOnChainRoundSource.get(),
                inclusion.knownRoundIds());
        var decision = com.zw3rk.bean.consensus.peras.PerasCertInclusion.needCert(view);
        return decision instanceof com.zw3rk.bean.consensus.peras.PerasCertInclusion.InclusionDecision.IncludeCert include
            ? java.util.Optional.of(include.cert())
            : java.util.Optional.empty();
      };
    }

    /** The metrics sink of the admission pipeline. */
    public PerasMetrics metrics() {
      return admission.metrics();
    }

    /**
     * Close the session (H-2): wake parked outbound awaiters via the vote-store close, close the
     * durable cert store and own-vote WAL (releasing their file locks), and clear the process-wide
     * registry so no later boot in this JVM inherits armed Peras state. Idempotent at the store
     * level.
     */
    public void close() {
      closed = true;
      // R3 L-1: interrupt the live-clock daemon so shutdown is immediate (no up-to-1s poll wait).
      Thread clock = liveClockThread;
      if (clock != null) {
        clock.interrupt();
      }
      voteStore.close();
      try {
        certStore.close();
      } catch (java.io.IOException closeFailure) {
        System.getLogger(PerasDiffusionWiring.class.getName())
            .log(System.Logger.Level.WARNING, "Peras cert store close failed", closeFailure);
      }
      if (ownVoteWal != null) {
        try {
          ownVoteWal.close();
        } catch (java.io.IOException closeFailure) {
          System.getLogger(PerasDiffusionWiring.class.getName())
              .log(System.Logger.Level.WARNING, "Peras own-vote WAL close failed", closeFailure);
        }
      }
      if (bootSession == this) {
        bootSession = null;
      }
      com.zw3rk.bean.network.protocols.objectdiffusion.PerasSessionRegistry.clear();
    }
  }

  /** The boot-armed session, for composition-root sites that run after {@link #armBootSession}. */
  private static volatile Session bootSession;

  /** The boot-armed session, or {@code null} when no {@code --peras} boot armed one. */
  public static Session bootSession() {
    return bootSession;
  }

  /**
   * M-2: clear the process-wide boot session reference (no close — the owning BootConfig closes the
   * stores). Called on {@code --peras}-OFF boots and boot-failure paths so a stale session from a
   * prior boot in this JVM is never visible to later stages.
   */
  public static void clearBootSession() {
    bootSession = null;
  }

  /**
   * Attach a freshly built follower to the boot session (Wave P5 boot ordering): install the cert
   * store's rebuilt {@link com.zw3rk.bean.consensus.peras.PerasWeightSnapshot} as the follower's
   * live snapshot source and fire its fingerprint wakeup on every snapshot change. The snapshot was
   * rebuilt from the durable cert log inside {@link #openSession} — before any follower or forge
   * gate existed — so the follower never selects against an empty snapshot on a restarted node.
   * No-op when no boot session is armed ({@code --peras} off).
   */
  public static void attachBootFollower(MultiPeerFollower follower) {
    Session session = bootSession;
    if (session == null || follower == null) {
      return;
    }
    follower.perasWeightSnapshots(session.certStore()::weightSnapshot);
    session.setSnapshotWakeup(follower::onPerasWeightSnapshotChanged);
  }

  /**
   * Canonical rate-limit key for a mux (H-1): the remote host/IP with any ephemeral port and
   * direction prefix stripped, so reconnect churn from one host shares one bucket; an unknown label
   * ({@code "?"}) gets a unique per-connection identity so unrelated peers never collide.
   */
  static String canonicalPeerKey(String peerLabel, Mux mux) {
    String label = peerLabel == null ? "" : peerLabel.trim();
    for (String prefix : new String[] {"inbound:", "outbound:", "in ", "out "}) {
      if (label.startsWith(prefix)) {
        label = label.substring(prefix.length()).trim();
        break;
      }
    }
    int slash = label.lastIndexOf('/');
    if (slash >= 0) {
      label = label.substring(slash + 1);
    }
    // NEW LOW-3: strip a trailing :port only when it unambiguously IS a port — at most one
    // colon (IPv4/hostname), or a bracketed [ipv6]:port. A bare portless IPv6 address
    // (many colons, no brackets) must never be mangled by dropping its last hextet.
    if (label.startsWith("[") && label.endsWith("]")) {
      // bare bracketed IPv6 with no port: keep as-is
    } else if (label.startsWith("[") && label.contains("]:")) {
      int close = label.indexOf("]:");
      String tail = label.substring(close + 2);
      if (!tail.isEmpty() && tail.chars().allMatch(Character::isDigit)) {
        label = label.substring(0, close + 1);
      }
    } else if (label.chars().filter(c -> c == ':').count() <= 1) {
      int colon = label.lastIndexOf(':');
      if (colon > 0) {
        String tail = label.substring(colon + 1);
        if (!tail.isEmpty() && tail.chars().allMatch(Character::isDigit)) {
          label = label.substring(0, colon);
        }
      }
    }
    label = label.trim();
    if (label.isEmpty() || label.equals("?")) {
      return "mux-" + System.identityHashCode(mux);
    }
    return label;
  }

  /**
   * Atomically claim one direction (initiator or responder) on {@code mux} and reserve {@code
   * drivers} driver slots (exactly 2: cert + vote). Returns {@code true} iff the caller won the
   * claim and must spawn the drivers; a duplicate claim on the same mux+direction is a no-op
   * returning {@code false} (NEW CRITICAL-1). {@code true} is also returned iff this claim took
   * {@code activeDrivers} from 0 to positive — encoded by the caller checking the pre-claim state
   * via {@link Claim}.
   */
  private enum Claim { FIRST, SUBSEQUENT, DUPLICATE }

  private static Claim claimDirection(Mux mux, boolean responder, int drivers) {
    synchronized (ACTIVE_PEERS) {
      PeerState state = ACTIVE_PEERS.get(mux);
      if (state == null) {
        state = new PeerState();
        ACTIVE_PEERS.put(mux, state);
      }
      if (responder) {
        if (state.responderStarted) {
          return Claim.DUPLICATE;
        }
        state.responderStarted = true;
      } else {
        if (state.initiatorStarted) {
          return Claim.DUPLICATE;
        }
        state.initiatorStarted = true;
      }
      boolean first = state.activeDrivers == 0;
      state.activeDrivers += drivers;
      return first ? Claim.FIRST : Claim.SUBSEQUENT;
    }
  }

  /** Release one driver slot; {@code true} iff the last one went away (peerDisconnected). */
  private static boolean releasePeer(Mux mux) {
    synchronized (ACTIVE_PEERS) {
      PeerState state = ACTIVE_PEERS.get(mux);
      if (state == null) {
        return false;
      }
      state.activeDrivers--;
      if (state.activeDrivers <= 0) {
        ACTIVE_PEERS.remove(mux);
        return true;
      }
      return false;
    }
  }

  /** Test/diagnostic visibility: drivers currently registered on {@code mux} (0 if none). */
  static int activeDriverCount(Mux mux) {
    synchronized (ACTIVE_PEERS) {
      PeerState state = ACTIVE_PEERS.get(mux);
      return state == null ? 0 : state.activeDrivers;
    }
  }

  private static Runnable peerExit(Mux mux, Session session, String rateKey) {
    return () -> {
      if (releasePeer(mux)) {
        session.metrics().peerDisconnected();
        // H-1: only a refilled-to-full bucket may be dropped on disconnect (never reset an
        // attacker's depleted bucket); idle eviction in the limiter handles the rest.
        session.admission().rateLimiter().removePeerIfFull(rateKey);
      }
    };
  }

  /**
   * Start the responder (outbound) drivers for certs and votes on {@code mux}, iff Peras was
   * negotiated on this connection. Channels are acquired BEFORE the peer is registered (M-4), so a
   * channel failure can never leak a {@code peerConnected} count.
   *
   * @return {@code true} iff any driver was spawned
   */
  public static boolean startResponder(Mux mux, Session session) {
    Objects.requireNonNull(mux, "mux");
    Objects.requireNonNull(session, "session");
    if (!mux.acceptedPerasSupport()) {
      return false;
    }
    String rateKey = canonicalPeerKey(mux.peerLabel(), mux);
    MuxChannel certChannel;
    MuxChannel voteChannel;
    try {
      certChannel = mux.responderChannel(MiniProtocolId.PERAS_CERT);
      voteChannel = mux.responderChannel(MiniProtocolId.PERAS_VOTE);
    } catch (RuntimeException channelFailure) {
      System.getLogger(PerasDiffusionWiring.class.getName())
          .log(System.Logger.Level.WARNING, "Peras responder channel acquisition failed", channelFailure);
      return false;
    }
    // NEW CRITICAL-1/HIGH-2: atomically claim the responder direction and reserve exactly
    // 2 driver slots; a duplicate start on this mux is a no-op returning false.
    Claim claim = claimDirection(mux, true, 2);
    if (claim == Claim.DUPLICATE) {
      return false;
    }
    if (claim == Claim.FIRST) {
      session.metrics().peerConnected();
    }
    Runnable onExit = peerExit(mux, session, rateKey);
    spawn(
        "peras-cert-outbound",
        () ->
            PerasCertDiffusion.outbound(
                    certChannel, session.certStore(), rateKey, ProtocolViolationLog.shared())
                .run(),
        onExit);
    spawn(
        "peras-vote-outbound",
        () ->
            PerasVoteDiffusion.outbound(
                    voteChannel, session.voteStore(), rateKey, ProtocolViolationLog.shared())
                .run(),
        onExit);
    return true;
  }

  /**
   * Start the initiator (inbound) drivers for certs and votes on {@code mux}, iff Peras was
   * negotiated on this connection. {@code terminateRequested} is polled between pipeline steps (the
   * upstream control-message seam); {@code null} means run until the connection ends. Channels are
   * acquired before peer registration (M-4); admission is keyed by the canonical host key (H-1).
   *
   * @return {@code true} iff any driver was spawned
   */
  public static boolean startInitiator(Mux mux, Session session, BooleanSupplier terminateRequested) {
    Objects.requireNonNull(mux, "mux");
    Objects.requireNonNull(session, "session");
    if (!mux.acceptedPerasSupport()) {
      return false;
    }
    String rateKey = canonicalPeerKey(mux.peerLabel(), mux);
    MuxChannel certChannel;
    MuxChannel voteChannel;
    try {
      certChannel = mux.channel(MiniProtocolId.PERAS_CERT);
      voteChannel = mux.channel(MiniProtocolId.PERAS_VOTE);
    } catch (RuntimeException channelFailure) {
      System.getLogger(PerasDiffusionWiring.class.getName())
          .log(System.Logger.Level.WARNING, "Peras initiator channel acquisition failed", channelFailure);
      return false;
    }
    Claim claim = claimDirection(mux, false, 2);
    if (claim == Claim.DUPLICATE) {
      return false;
    }
    if (claim == Claim.FIRST) {
      session.metrics().peerConnected();
    }
    Runnable onExit = peerExit(mux, session, rateKey);
    spawn(
        "peras-cert-inbound",
        () ->
            PerasCertDiffusion.inbound(
                    certChannel,
                    session.certStore(),
                    session.admission(),
                    rateKey,
                    ProtocolViolationLog.shared(),
                    terminateRequested)
                .run(),
        onExit);
    spawn(
        "peras-vote-inbound",
        () ->
            PerasVoteDiffusion.inbound(
                    voteChannel,
                    session.voteStore(),
                    session.admission(),
                    rateKey,
                    ProtocolViolationLog.shared(),
                    terminateRequested)
                .run(),
        onExit);
    return true;
  }

  /**
   * Open the boot session under {@code dir} (created as needed): the durable cert store, the
   * own-vote WAL, the vote store, and the admission pipeline over them with the production
   * verifiers. Wave P5 boot restoration, in order, all before this returns (hence before any
   * follower/forge gate can be enabled by the composition root):
   *
   * <ol>
   *   <li>open {@link PerasCertStore} — replaying its durable log rebuilds {@link
   *       com.zw3rk.bean.consensus.peras.PerasWeightSnapshot};
   *   <li>open {@link com.zw3rk.bean.consensus.peras.PerasOwnVoteWal} under {@code dir/ own-votes}
   *       and reload its active-round own votes into the vote store
   *       (crash-between-fsync-and-diffuse recovery: the vote was durable before it was ever
   *       visible, so a restart must make it visible, never re-sign or drop it);
   *   <li>wire the cert store's snapshot-change callback to the metrics fingerprint and the
   *       session's follower wakeup hook.
   * </ol>
   *
   * <p>The vote store's context resolver delegates to {@code resolver} (the 2-epoch {@code (curr,
   * prev)} cache the composition root provisions; lock-safe per CON4-3); admission's arrival clock
   * reads the session's chain-relative arrival slot (0 until the chain feeds it). With no contexts
   * resolved every object still defers cleanly rather than verifying against nothing, and WAL votes
   * whose context is not yet resolvable stay WAL-retained for the voting loop's restore pass once
   * contexts land.
   */
  public static Session openSession(
      java.nio.file.Path dir, com.zw3rk.bean.consensus.peras.PerasEpochContextResolver resolver)
      throws java.io.IOException {
    return openSession(dir, resolver, PerasParams.DEFAULT_CONSENSUS);
  }

  /**
   * As {@link #openSession(java.nio.file.Path, PerasEpochContextResolver)} with explicit {@code
   * params} (H-2: the boot wires {@link PerasParams} from the Dijkstra genesis when present,
   * falling back to {@link PerasParams#DEFAULT_CONSENSUS} only when absent).
   */
  public static Session openSession(
      java.nio.file.Path dir,
      com.zw3rk.bean.consensus.peras.PerasEpochContextResolver resolver,
      PerasParams params)
      throws java.io.IOException {
    return openSession(dir, resolver, params, null);
  }

  /**
   * As {@link #openSession(java.nio.file.Path, PerasEpochContextResolver, PerasParams)} with an
   * explicit chain-relative arrival-nanos supplier (C-4: the production {@code SlotClock}-backed
   * {@code RelativeTime} supplier; {@code null} = the session cell, tests only).
   */
  public static Session openSession(
      java.nio.file.Path dir,
      com.zw3rk.bean.consensus.peras.PerasEpochContextResolver resolver,
      PerasParams params,
      java.util.function.LongSupplier arrivalRelativeNanos)
      throws java.io.IOException {
    java.util.Objects.requireNonNull(dir, "dir");
    java.util.Objects.requireNonNull(resolver, "resolver");
    java.util.Objects.requireNonNull(params, "params");
    PerasMetrics metrics = new PerasMetrics();
    // 1.+2. Durable stores first: cert store (rebuilding the weight snapshot from its log) and
    // the own-vote WAL in its own subdir (its lock/data files must not collide with the cert
    // store's). H-5: ANY failure after the cert store opens (IOException, RuntimeException —
    // SingleWriterLockException is one — or Error) closes everything opened so far with
    // suppressed cleanup failures instead of leaking FileLocks/HELD_LOCK_PATHS for the JVM.
    PerasCertStore certStore = PerasCertStore.open(dir, params);
    com.zw3rk.bean.consensus.peras.PerasOwnVoteWal ownVoteWal = null;
    PerasVoteStore voteStore = null;
    try {
      ownVoteWal = com.zw3rk.bean.consensus.peras.PerasOwnVoteWal.open(dir.resolve("own-votes"));
      voteStore =
          new PerasVoteStore(
              round -> resolver.resolve(round).resolvedContext().filter(ctx -> ctx.contains(round)),
              512,
              10_000,
              1_000_000,
              com.zw3rk.bean.consensus.peras.PerasRoundNo.ZERO);
      // Admission reads the CHAIN-RELATIVE arrival nanos (C-4/R2 H-1): ONE shared clock ref —
      // the composition root's SlotClock RelativeTime supplier when given, else the session
      // cell — read through the ref on every admission, so Session setters take effect live.
      java.util.concurrent.atomic.AtomicLong arrivalCell =
          new java.util.concurrent.atomic.AtomicLong();
      java.util.concurrent.atomic.AtomicReference<java.util.function.LongSupplier> arrivalClockRef =
          new java.util.concurrent.atomic.AtomicReference<>(
              arrivalRelativeNanos != null ? arrivalRelativeNanos : arrivalCell::get);
      java.util.function.LongSupplier admissionClock = () -> arrivalClockRef.get().getAsLong();
      PerasObjectAdmission admission =
          new PerasObjectAdmission(
              certStore,
              voteStore,
              resolver,
              PerasObjectAdmission.certVerifier(params),
              PerasObjectAdmission.voteVerifier(),
              metrics,
              voteStore::currentRound,
              voteStore::minAdmissibleRound,
              admissionClock,
              new PerasPeerRateLimiter(32, 8),
              null);
      Session live =
          new Session(
              certStore,
              voteStore,
              admission,
              resolver,
              ownVoteWal,
              params,
              arrivalCell,
              arrivalClockRef);
      // 3. Snapshot-change callback -> metrics fingerprint + follower wakeup (outside cert-store
      // lock, per the store contract). Installed on the live session's store; the follower hook
      // is attached later by attachBootFollower.
      certStore.setOnWeightSnapshotChanged(
          () -> {
            metrics.setWeightSnapshotFingerprint(certStore.weightSnapshot().fingerprint());
            Runnable wakeup = live.snapshotWakeup;
            if (wakeup != null) {
              wakeup.run();
            }
          });
      // Boot restoration: publish the rebuilt snapshot fingerprint, then reload WAL own votes.
      metrics.setWeightSnapshotFingerprint(certStore.weightSnapshot().fingerprint());
      certStore
          .latestCertSeen()
          .ifPresent(stored -> metrics.observeCertRound(stored.cert().roundNo()));
      int restored = restoreOwnVotesFromWal(live);
      live.noteRestoredOwnVotes(restored);
      return live;
    } catch (java.io.IOException | RuntimeException | Error failure) {
      if (voteStore != null) {
        try {
          voteStore.close();
        } catch (RuntimeException closeFailure) {
          failure.addSuppressed(closeFailure);
        }
      }
      if (ownVoteWal != null) {
        try {
          ownVoteWal.close();
        } catch (java.io.IOException | RuntimeException closeFailure) {
          failure.addSuppressed(closeFailure);
        }
      }
      try {
        certStore.close();
      } catch (java.io.IOException | RuntimeException closeFailure) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
  }

  /**
   * Reload the WAL's retained own votes into the session's vote store (boot restoration,
   * crash-between-fsync-and-diffuse recovery). The vote store's current round is first advanced to
   * the newest restored round so the restored votes sit inside its admission window. Votes whose
   * epoch context does not yet resolve are refused by the store and stay WAL-retained — the voting
   * loop's restore pass re-runs once contexts provision. Best-effort counts only votes now present
   * in the store.
   */
  public static int restoreOwnVotesFromWal(Session session) {
    var wal = session.ownVoteWal();
    if (wal == null) {
      return 0;
    }
    java.util.List<com.zw3rk.bean.consensus.peras.PerasOwnVoteWal.StoredOwnVote> active;
    try {
      active = wal.activeOwnVotes(session.voteStore().minAdmissibleRound());
    } catch (IllegalStateException closed) {
      return 0;
    }
    // H-3/M-3: cryptographically verify against the CURRENT context first (a stale WAL seat
    // after an epoch-boundary reorg must never poison its new owner's seat), compute the
    // target max round from the VERIFIABLE votes, advance currentRound ONCE, then admit.
    // Unverifiable votes stay WAL-retained for a later restore pass once contexts provision.
    java.util.List<com.zw3rk.bean.consensus.peras.PerasOwnVoteWal.StoredOwnVote> verifiable =
        new java.util.ArrayList<>();
    com.zw3rk.bean.consensus.peras.PerasRoundNo maxRound = null;
    for (var stored : active) {
      var resolved = session.resolver().resolve(stored.roundNo());
      if (!(resolved
              instanceof com.zw3rk.bean.consensus.peras.PerasEpochContextResolver.ResolveResult.Found
              found)
          || !found.context().contains(stored.roundNo())
          // R2 L-2: the seat at the vote's index must belong to the WAL-recorded pool.
          || found.context().committee().seats().stream()
              .filter(s -> s.index() == stored.vote().seatIndex())
              .findFirst()
              .map(seat -> !java.util.Arrays.equals(seat.poolId(), stored.poolId()))
              .orElse(true)
          || !com.zw3rk.bean.consensus.peras.PerasVoteVerifier.verify(
                  found.context(), stored.vote())
              .valid()) {
        continue;
      }
      verifiable.add(stored);
      if (maxRound == null || stored.roundNo().compareTo(maxRound) > 0) {
        maxRound = stored.roundNo();
      }
    }
    if (maxRound != null) {
      session.voteStore().advanceCurrentRound(maxRound);
    }
    int present = 0;
    for (var stored : verifiable) {
      PerasVoteStore.Admission admission = session.voteStore().admit(stored.vote());
      if (admission == PerasVoteStore.Admission.ADMITTED) {
        session.metrics().voteAdmitted();
        present++;
      } else if (admission == PerasVoteStore.Admission.DUPLICATE_IDENTICAL) {
        present++;
      }
    }
    return present;
  }

  /**
   * As {@link #openSession(java.nio.file.Path,
   * com.zw3rk.bean.consensus.peras.PerasEpochContextResolver)} with an empty resolver (resolves
   * nothing until P5 provisions epoch contexts).
   */
  public static Session openSession(java.nio.file.Path dir) throws java.io.IOException {
    return openSession(dir, new com.zw3rk.bean.consensus.peras.PerasEpochContextResolver());
  }

  /**
   * Arm a boot session process-wide: install it in the {@code PerasSessionRegistry} (local offer +
   * gated starters) and register its metrics section. Returns the metrics registration, which the
   * boot carries on its config and closes on shutdown (H-2). Called only on a {@code --peras} boot
   * — flag-off boots install nothing and behave exactly as before.
   */
  public static MetricsSections.Registration armBootSession(Session session) {
    java.util.Objects.requireNonNull(session, "session");
    bootSession = session;
    com.zw3rk.bean.network.protocols.objectdiffusion.PerasSessionRegistry.install(
        true,
        mux -> startResponder(mux, session),
        mux -> startInitiator(mux, session, null));
    return registerMetrics(session.metrics());
  }

  /**
   * Register {@code metrics} as the shared {@code /metrics} "peras" section (close unregisters).
   */
  public static MetricsSections.Registration registerMetrics(PerasMetrics metrics) {
    Objects.requireNonNull(metrics, "metrics");
    return MetricsSections.shared().register("peras", metrics::prometheus);
  }

  private static void spawn(String name, Runnable body, Runnable onExit) {
    Thread.ofVirtual()
        .name(name)
        .start(
            () -> {
              try {
                body.run();
              } catch (RuntimeException driverFailure) {
                // The drivers record their own violation and close the mux before throwing;
                // supervision here only keeps the failure visible, never fatal to the node.
                System.getLogger(PerasDiffusionWiring.class.getName())
                    .log(System.Logger.Level.WARNING, "[" + name + "] driver ended: " + driverFailure);
              } finally {
                if (onExit != null) {
                  onExit.run();
                }
              }
            });
  }
}
