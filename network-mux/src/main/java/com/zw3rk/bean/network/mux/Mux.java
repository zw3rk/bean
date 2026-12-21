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
package com.zw3rk.bean.network.mux;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketOption;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;
import jdk.net.ExtendedSocketOptions;

/**
 * The Ouroboros multiplexer over a single {@link MuxBearer}. A single ingress virtual thread reads
 * SDUs and routes each payload to its mini-protocol's {@link MuxChannel}; egress writes are
 * serialized and split into SDUs. Each mini-protocol client runs on its own (virtual) thread,
 * calling {@code channel.receive(...)} / {@code channel.send(...)}.
 *
 * <p>Each mini-protocol runs in two independent instances on a duplex connection, distinguished by
 * the SDU M-bit (0 = initiator, 1 = responder — the sender's role). A {@link #channel initiator
 * channel} sends with M=0 and receives the peer's responder replies (M=1); a {@link
 * #responderChannel responder channel} (server side) sends with M=1 and receives the peer's
 * initiator requests (M=0). Inbound SDUs are therefore routed to the channel of the
 * <em>opposite</em> direction to the SDU's M-bit.
 */
public final class Mux implements AutoCloseable {

  private static final System.Logger LOG = System.getLogger(Mux.class.getName());

  /**
   * Maximum payload we put in one outbound SDU. Matches the Cardano initiator default; the 16-bit
   * length field allows up to 65535. Inbound SDUs are read at whatever length the peer announces.
   */
  public static final int MAX_SDU_PAYLOAD = 12288;

  /**
   * Highest valid <em>original</em> Ouroboros mini-protocol number (PeerSharing = 10). The 15-bit
   * conversation-id field allows 0..32767, but only 0..10 are assigned across N2N and N2C
   * (handshake 0, N2C tx-sub 1, chain-sync 2, block-fetch 3, tx-submission2 4, local chain-sync 5,
   * local tx-sub 6, local state-query 7, keep-alive 8, local tx-monitor 9, peer-sharing 10) — plus
   * plus Peras 16/17, demo Leios 18/19 and the bean-local Leios ids 0x4C01..0x4C04
   * (N-LOW-03: this constant alone does <em>not</em> bound what the demuxer admits). The demuxer
   * refuses an SDU naming any id outside {@code 0..MAX_KNOWN_PROTOCOL} and those ids
   * (see {@link #N2N_PROTOCOLS} / {@link #N2C_PROTOCOLS} for the per-bearer allow-list) rather than
   * allocating a channel for it — otherwise a peer could name tens of thousands of distinct
   * protocol ids and force us to allocate (and buffer into) a channel for each, a
   * pre-authentication heap-exhaustion DoS (MUX-1).
   */
  private static final int MAX_KNOWN_PROTOCOL = 10;

  /**
   * The mini-protocol ids valid on an N2N bearer (MUX-A2): handshake(0), chain-sync(2),
   * block-fetch(3), tx-submission2(4), keep-alive(8), peer-sharing(10), PerasCert(16) /
   * PerasVote(17) (admitted only when perasSupport was negotiated, see
   * {@link #acceptedPerasSupport}), DemoLeiosNotify(18) / DemoLeiosFetch(19), and the bean-local
   * Leios split (0x4C01..0x4C04).
   */
  public static final Set<Integer> N2N_PROTOCOLS =
      Set.of(
          0, 2, 3, 4, 8, 10, 16, 17, 18, 19, 0x4C01, 0x4C02, 0x4C03, 0x4C04);

  /**
   * The mini-protocol ids valid on an N2C bearer (MUX-A2): handshake(0), local-chain-sync(5),
   * local-tx-submission(6), local-state-query(7), local-tx-monitor(9).
   */
  public static final Set<Integer> N2C_PROTOCOLS = Set.of(0, 5, 6, 7, 9);

  /**
   * Highest protocol id with a pre-boxed {@code channels} key (0..19 covers the assigned N2N ids
   * incl. Peras 16/17 and demo Leios 18/19). Bean-local Leios (0x4C01..0x4C04) and the relay
   * custom ids have their own pre-boxed keys below; anything else falls back to a fresh box.
   */
  private static final int MAX_PREBOXED_ID = 19;

  /** Whether {@code protocolId} is a bean-local Leios split id (0x4C01..0x4C04). */
  private static boolean isBeanLocalLeios(int protocolId) {
    return protocolId >= MiniProtocolId.LEIOS_ANNOUNCE.number()
        && protocolId <= MiniProtocolId.LEIOS_VOTES.number();
  }

  /** Whether {@code protocolId} is an upstream Peras ObjectDiffusion id (16/17). */
  private static boolean isPerasProtocol(int protocolId) {
    return protocolId == MiniProtocolId.PERAS_CERT.number()
        || protocolId == MiniProtocolId.PERAS_VOTE.number();
  }

  /**
   * Pre-boxed {@code channels} keys for every admittable protocol id in both directions: the demux
   * and every send path look the same few ids up per SDU, and boxing them once (rather than per
   * lookup) keeps the hot path allocation-free. Ids outside {@code 0..MAX} (never admittable today)
   * fall back to a fresh box in {@link #boxedKey}.
   */
  private static final Integer[] INITIATOR_KEYS = new Integer[MAX_PREBOXED_ID + 1];

  private static final Integer[] RESPONDER_KEYS = new Integer[MAX_PREBOXED_ID + 1];

  static {
    for (int i = 0; i <= MAX_PREBOXED_ID; i++) {
      INITIATOR_KEYS[i] = key(i, false);
      RESPONDER_KEYS[i] = key(i, true);
    }
  }

  /**
   * Pre-boxed ids and {@code channels} keys for the bean-custom producer↔relay duplex protocols:
   * the relay hot path looks these up per SDU, and boxing them once keeps it allocation-free.
   * ({@link MiniProtocolId} is an enum, so the numbers are read off with {@code number()}.)
   */
  private static final Integer RELAY_AUTH_PROTOCOL_ID = MiniProtocolId.RELAY_UPSTREAM_AUTH.number();

  private static final Integer RELAY_PUSH_PROTOCOL_ID = MiniProtocolId.RELAY_BLOCK_PUSH.number();
  private static final Integer RELAY_AUTH_INITIATOR_KEY =
      key(MiniProtocolId.RELAY_UPSTREAM_AUTH.number(), false);
  private static final Integer RELAY_AUTH_RESPONDER_KEY =
      key(MiniProtocolId.RELAY_UPSTREAM_AUTH.number(), true);
  private static final Integer RELAY_PUSH_INITIATOR_KEY =
      key(MiniProtocolId.RELAY_BLOCK_PUSH.number(), false);
  private static final Integer RELAY_PUSH_RESPONDER_KEY =
      key(MiniProtocolId.RELAY_BLOCK_PUSH.number(), true);

  private static final Integer LEIOS_ANNOUNCE_INITIATOR_KEY =
      key(MiniProtocolId.LEIOS_ANNOUNCE.number(), false);
  private static final Integer LEIOS_ANNOUNCE_RESPONDER_KEY =
      key(MiniProtocolId.LEIOS_ANNOUNCE.number(), true);
  private static final Integer LEIOS_BLOCK_NOTIFY_INITIATOR_KEY =
      key(MiniProtocolId.LEIOS_BLOCK_NOTIFY.number(), false);
  private static final Integer LEIOS_BLOCK_NOTIFY_RESPONDER_KEY =
      key(MiniProtocolId.LEIOS_BLOCK_NOTIFY.number(), true);
  private static final Integer LEIOS_FETCH_INITIATOR_KEY =
      key(MiniProtocolId.LEIOS_FETCH.number(), false);
  private static final Integer LEIOS_FETCH_RESPONDER_KEY =
      key(MiniProtocolId.LEIOS_FETCH.number(), true);
  private static final Integer LEIOS_VOTES_INITIATOR_KEY =
      key(MiniProtocolId.LEIOS_VOTES.number(), false);
  private static final Integer LEIOS_VOTES_RESPONDER_KEY =
      key(MiniProtocolId.LEIOS_VOTES.number(), true);

  private static final Integer LEIOS_ANNOUNCE_PROTOCOL_ID =
      MiniProtocolId.LEIOS_ANNOUNCE.number();
  private static final Integer LEIOS_BLOCK_NOTIFY_PROTOCOL_ID =
      MiniProtocolId.LEIOS_BLOCK_NOTIFY.number();
  private static final Integer LEIOS_FETCH_PROTOCOL_ID = MiniProtocolId.LEIOS_FETCH.number();
  private static final Integer LEIOS_VOTES_PROTOCOL_ID = MiniProtocolId.LEIOS_VOTES.number();

  /**
   * N-SINK — the channel <b>direction(s)</b> this side of a bearer actually drains.
   *
   * <p>A mini-protocol runs in two independent instances on a duplex connection, told apart by the
   * SDU M-bit, and an inbound SDU is routed to the channel of the <em>opposite</em> direction. A
   * server-side bearer starts responders only, so every SDU it can serve carries M=0; an SDU with
   * M=1 lands in an initiator-direction channel that {@code channelFor} creates on demand and that
   * no thread on this bearer will ever read. Those channels are pure sinks — roughly 55 MiB per
   * inbound connection across the admitted N2N ids, parked one byte below each per-channel cap.
   *
   * <p>Declaring the role lets the demuxer refuse such an SDU as the framing violation it is,
   * before a channel or its payload is allocated.
   */
  public enum ServedRole {
    /** Both directions may be used — the prior, unrestricted behaviour and the default. */
    BOTH,
    /** This side runs responders only: every inbound SDU must carry M=0 (the peer initiates). */
    RESPONDER,
    /** This side runs initiators only: every inbound SDU must carry M=1 (the peer responds). */
    INITIATOR
  }

  /**
   * N-SINK — default ceiling on the total un-decoded bytes ALL of this bearer's channels may hold
   * at once.
   *
   * <p>The per-channel {@code MuxChannel.ingressCapFor} caps are correct and stay; what was missing
   * is that a peer need not stop at one channel. Ten admitted ids in two directions summed to about
   * 119 MiB per inbound connection — 3.8 GB from one IP at the per-IP cap, and in the documented
   * reverse-SSH topology, where the per-IP cap is deliberately waived because every peer arrives on
   * 127.0.0.1, bounded only by the global connection cap.
   *
   * <p>32 MiB sits above every legitimate backlog — one BlockFetch batch tops out at 8 MiB of
   * bodies (the responder's own budget) against a 23 MiB channel cap, a Leios EB closure at 12 MiB
   * under devnet parameters, an N2C whole-UTxO query result at 16 MiB — while being far below the
   * sum of the per-channel caps, which is what makes it bind. It counts only bytes a reader has not
   * consumed, so it is a backlog bound, not a throughput one: a drained connection sits near zero
   * however much it carries.
   */
  public static final long DEFAULT_MAX_INGRESS_BUFFERED_BYTES = 32L << 20;

  /**
   * N-SDU — the time one inbound SDU may take, from its first header byte to its last payload byte:
   * ouroboros-network's {@code sduTimeout} (30 s, {@code Ouroboros.Network.ConnectionHandler}),
   * applied the same way as its socket bearer ({@code Network.Mux.Bearer.Socket.readSocket}). The
   * wait for the <em>first</em> header byte has no deadline — an idle bearer is bounded by the
   * socket read timeout and the protocols' own time limits instead. One deadline covers the rest of
   * the header and the whole payload, and it interrupts a read that is blocked: when it expires a
   * watchdog closes the bearer, so the blocked read throws. A per-read {@code SO_TIMEOUT} cannot do
   * this — it resets on every byte, and N2C Unix-socket streams ignore it altogether.
   *
   * <p>A full 65 535-byte SDU in 30 s is about 17 kbit/s, so no conforming peer reaches it.
   */
  public static final int DEFAULT_SDU_READ_TIMEOUT_MILLIS = 30_000;

  private final MuxBearer bearer;
  private final ConcurrentHashMap<Integer, MuxChannel> channels = new ConcurrentHashMap<>();
  // O(1) bearer-wide backlog (PERF): the sum of every channel's un-decoded bytes, maintained
  // from MuxChannel.append/compact deltas instead of re-summing every channel on every SDU.
  private final AtomicLong bufferedIngressBytes = new AtomicLong();
  // The egress gate: serializes bearer writes. HC59: by default upstream's round-robin (one SDU
  // per writer per turn, FIFO); with -Dcardano.bean.mux.egress=priority bean's high/low gate,
  // which admits a ready consensus (HIGH) writer ahead of any waiting best-effort (LOW) one. See
  // EgressScheduling / EgressScheduler.
  private final EgressScheduler egress = new EgressScheduler(EgressScheduling.configured());
  // Reusable egress frame (PERF): one SDU's header plus its payload slice. Only ever touched
  // while the caller holds the egress gate (begin..end), so no two writers share it; transient
  // egress garbage per SDU chunk drops from one array to none.
  private final byte[] egressFrame = new byte[SduHeader.SIZE + MAX_SDU_PAYLOAD];
  private final int writeTimeoutMillis;
  // The mini-protocol ids valid on this bearer (MUX-A2); null = all assigned ids (≤ the max),
  // the prior behaviour, kept for tests and the trusted-outbound path.
  private volatile Set<Integer> allowedProtocols;
  // N-SINK: the direction(s) this side serves, and the bearer-wide un-decoded-byte ceiling.
  private volatile ServedRole servedRole = ServedRole.BOTH;
  // Whether the handshake on this connection negotiated perasSupport (both peers): only then
  // are SDUs on PERAS_CERT(16)/PERAS_VOTE(17) admitted; otherwise they are a fatal framing
  // violation (fail-closed, channels 16/17 are never registered). Default false.
  private volatile boolean acceptedPerasSupport;
  // HIGH-2 client race: while a perasSupport=true MsgProposeVersions is in flight (before
  // MsgAcceptVersion is processed), 16/17 SDUs are provisionally admitted — a conforming
  // responder sends MsgAcceptVersion first, so a back-to-back accept+16/17 pair demuxes the
  // accept (proto 0) before the Peras SDU and must not be torn down merely because the
  // handshake thread has not yet resumed. The admission is enforced at finalize: see
  // provisionalPerasSupport(boolean).
  private volatile boolean provisionalPerasSupport;
  // Set when an inbound handshake (proto 0) SDU is demuxed while a Peras proposal is in flight:
  // on the wire, any following 16/17 SDU arrived after the handshake response.
  private volatile boolean handshakeResponseSeen;
  // Set when a 16/17 SDU is demuxed before any handshake response (a protocol violation), and
  // when any 16/17 SDU is demuxed during the provisional window (to tear down if the final
  // agreed support is false).
  private volatile boolean perasSduBeforeHandshakeAccept;
  private volatile boolean perasSduDuringProvisional;
  private volatile long maxIngressBufferedBytes = DEFAULT_MAX_INGRESS_BUFFERED_BYTES;
  // NET-6: steady-state idle deadline (ms) with no traffic in EITHER direction; 0 disables.
  // The per-SDU watchdog above only bounds a STARTED frame, and the wait for the first header
  // byte has no deadline at all — so a connected-but-silent peer held its slot forever.
  private volatile long idleTimeoutMillis;
  private volatile long lastActivityNanos = System.nanoTime();
  private volatile ScheduledFuture<?> idleTask;
  // NET-1: the node-wide budget this connection reports to (null = standalone, production
  // RelayServer
  // always sets one). Guarded by sharedLock with sharedReported: the ingress loop reports and
  // close() withdraws, and the lock keeps a racing close from dropping a contribution the loop
  // then re-adds (or vice versa).
  private volatile MuxIngressBudget sharedIngress;
  private final Object sharedLock = new Object();
  private long sharedReported;
  // N-SDU: the deadline for one SDU, from its first header byte to its last payload byte.
  private volatile int sduReadTimeoutMillis = DEFAULT_SDU_READ_TIMEOUT_MILLIS;
  // The scheduler that arms that deadline. Production uses WRITE_WATCHDOG; tests inject one that
  // can hold the task after it has been accepted so the cancel race is deterministic.
  private volatile ScheduledExecutorService sduWatchdog = WRITE_WATCHDOG;
  // Set by the SDU watchdog when it closes the bearer, so the read failure names the deadline.
  private volatile boolean sduTimedOut;
  private volatile boolean running;
  private volatile boolean closed;
  // True once WE tore the bearer down (close() / the write watchdog) — so the drop log can tell a
  // local close (our churn: reap/deactivate/forget) from a peer-initiated RST/EOF.
  private volatile boolean closedLocally;
  // One ingress thread per bearer: start() is idempotent so a double start() never spawns a second
  // mux-ingress thread that races bearer reads (interleaving frames / logging phantom idle drops).
  private final AtomicBoolean ingressStarted = new AtomicBoolean(false);
  // Diagnostic only: a human label for the remote end + direction (e.g. "out 1.2.3.4:3001" /
  // "in 5.6.7.8:54xxx"), surfaced in the ingress-termination log so a drop names WHO + which way.
  private volatile String peerLabel = "?";
  // Egress instrumentation (default off): the node-wide meter this connection reports to, and the
  // connection's tier as its classifier answers it (unranked without one). Null = not metered.
  private volatile EgressMeter egressMeter;
  private volatile IntSupplier egressTier;
  // Scheduled egress (EgressPolicy): this connection's handle on the node budget; null leaves the
  // mux unscheduled, every write as before.
  private volatile EgressBudget.Connection egressConnection;
  // Partner standing (EgressPolicy): when our ChainSync client started sending on this connection
  // without a gap over HOT_GAP_NANOS (0 = never), when it last sent, and when the peer's ChainSync
  // client last sent to our responder. Written by the one sending / the one ingress thread.
  private volatile long hotUpstreamSinceNanos;
  private volatile long lastUpstreamSendNanos;
  private volatile long lastRemoteHotNanos;

  /**
   * Whether this bearer serves LOCAL one-shot clients (the N2C server). Such a client connects,
   * runs one query, and closes — so a peer EOF on a frame boundary is the normal end of every
   * session here, not a fault worth a WARNING. See {@link #quietTermination}.
   */
  private volatile boolean localClient;

  // The owning socket when built by connectTcp — lets a caller retune the read timeout after
  // construction (e.g. a short handshake gate raised to the steady-state timeout once connected).
  private volatile Socket socket;
  // N-PROMO: the pending one-shot watch for the first delivered SDU outside an excluded id set
  // (see firstIngressOutside); null when none is pending. One volatile read per SDU when idle.
  private volatile IngressWatch ingressWatch;
  // Install, noteIngress and failIngressWatch share this lock. Two volatiles are not enough:
  // a write to closed does not happen-before a read of ingressWatch, so close and register can
  // each miss the other and leave the future pending (Dekker).
  private final Object ingressWatchLock = new Object();
  // The Peras gate fields (acceptedPerasSupport / provisionalPerasSupport /
  // handshakeResponseSeen / perasSduBeforeHandshakeAccept / perasSduDuringProvisional) are
  // written by the handshake thread and read/written by the ingress thread. Two separate
  // volatile reads are not enough: the ingress thread could read acceptedPerasSupport==false,
  // get preempted while the handshake thread finalizes (accepted=true, provisional=false),
  // then resume and tear down a valid connection — and the mirror-image Dekker race lets an
  // unnegotiated 16/17 SDU slip through between the finalize check and the flag clear. Every
  // access to these fields therefore happens under this lock (the ingressWatchLock pattern);
  // the check-and-set in readSdu and finalizePerasSupport are atomic under it.
  private final Object perasGateLock = new Object();

  private record IngressWatch(Set<Integer> excluded, CompletableFuture<Integer> seen) {}

  public Mux(MuxBearer bearer) {
    this(bearer, DEFAULT_WRITE_TIMEOUT_MILLIS);
  }

  /**
   * As {@link #Mux(MuxBearer)} but with an explicit egress write deadline (ms); a non-positive
   * value disables the write watchdog (the prior, unbounded blocking-write behaviour). See {@link
   * #DEFAULT_WRITE_TIMEOUT_MILLIS} (MUX-W1).
   */
  public Mux(MuxBearer bearer, int writeTimeoutMillis) {
    this(bearer, writeTimeoutMillis, null);
  }

  /**
   * As above but restricting the bearer to a specific set of mini-protocol ids (MUX-A2): an SDU
   * naming any id outside {@code allowedProtocols} is a fatal framing violation. Pass {@link
   * #N2N_PROTOCOLS} on an N2N bearer / {@link #N2C_PROTOCOLS} on an N2C bearer so a peer cannot
   * address the other direction's protocols (and force a 16 MiB channel buffer for them). {@code
   * null} allows every assigned id (≤ {@value #MAX_KNOWN_PROTOCOL}).
   */
  public Mux(MuxBearer bearer, int writeTimeoutMillis, Set<Integer> allowedProtocols) {
    this.bearer = bearer;
    this.writeTimeoutMillis = writeTimeoutMillis;
    this.allowedProtocols = allowedProtocols == null ? null : Set.copyOf(allowedProtocols);
  }

  /**
   * Replace this bearer's mini-protocol allowlist. Relay upstream-listen uses this to run the mux
   * with a minimal pre-auth set, then promote to the full upstream set only after RelayAuth
   * succeeds.
   */
  public void allowedProtocols(Set<Integer> allowedProtocols) {
    this.allowedProtocols = allowedProtocols == null ? null : Set.copyOf(allowedProtocols);
  }

  /**
   * Declare whether this connection negotiated Peras support in the handshake (Wave P0.5): the
   * handshake client/server set it from the negotiated result. While false (the default), an
   * inbound SDU on PERAS_CERT(16) or PERAS_VOTE(17) tears the connection down as a protocol
   * violation and no channel for 16/17 is ever created by the demuxer (fail-closed).
   */
  public Mux acceptedPerasSupport(boolean accepted) {
    synchronized (perasGateLock) {
      this.acceptedPerasSupport = accepted;
      this.provisionalPerasSupport = false;
    }
    return this;
  }

  /**
   * Whether this connection negotiated Peras support (see {@link #acceptedPerasSupport(boolean)}).
   */
  public boolean acceptedPerasSupport() {
    synchronized (perasGateLock) {
      return acceptedPerasSupport;
    }
  }

  /**
   * Atomically finalize the provisional Peras window with the negotiated outcome (client side,
   * HIGH-2): computes {@code violation = perasSduBeforeHandshakeAccept || (!agreed &&
   * perasSduDuringProvisional)}, sets {@code acceptedPerasSupport = agreed && !violation}, clears
   * {@code provisionalPerasSupport}, and returns whether any violation occurred. The whole
   * check-and-set runs under {@code perasGateLock}, so a 16/17 SDU demuxed concurrently by the
   * ingress thread is either fully before this call (and counted) or fully after it (and judged
   * against the finalized {@code acceptedPerasSupport}) — never in between.
   */
  public boolean finalizePerasSupport(boolean agreed) {
    synchronized (perasGateLock) {
      boolean violation = perasSduBeforeHandshakeAccept || (!agreed && perasSduDuringProvisional);
      acceptedPerasSupport = agreed && !violation;
      provisionalPerasSupport = false;
      return violation;
    }
  }

  /**
   * Declare that a {@code perasSupport=true} handshake proposal is in flight on this connection
   * (client side, HIGH-2): inbound Peras 16/17 SDUs are provisionally admitted until the handshake
   * finalizes via {@link #finalizePerasSupport(boolean)} — which clears this flag — because a
   * responder's back-to-back {@code MsgAcceptVersion} + first Peras SDU would otherwise race the
   * handshake thread and be torn down before it can record the negotiated support. A 16/17 SDU
   * demuxed before any handshake response, or any such SDU when the final agreed support is false,
   * is a protocol violation the handshake client enforces at finalize (see {@link
   * #perasSduBeforeHandshakeAccept()} / {@link #perasSduDuringProvisional()}).
   */
  public Mux provisionalPerasSupport(boolean proposed) {
    synchronized (perasGateLock) {
      this.provisionalPerasSupport = proposed;
      if (proposed) {
        this.handshakeResponseSeen = false;
        this.perasSduBeforeHandshakeAccept = false;
        this.perasSduDuringProvisional = false;
      }
    }
    return this;
  }

  /** Whether a Peras proposal is provisionally in flight (see {@link #provisionalPerasSupport}). */
  public boolean provisionalPerasSupport() {
    synchronized (perasGateLock) {
      return provisionalPerasSupport;
    }
  }

  /** Whether a 16/17 SDU arrived before any handshake response during a Peras proposal. */
  public boolean perasSduBeforeHandshakeAccept() {
    synchronized (perasGateLock) {
      return perasSduBeforeHandshakeAccept;
    }
  }

  /** Whether any 16/17 SDU arrived during the provisional Peras-proposal window. */
  public boolean perasSduDuringProvisional() {
    synchronized (perasGateLock) {
      return perasSduDuringProvisional;
    }
  }

  /**
   * N-PROMO — a future that completes with the protocol id of the first SDU this bearer
   * <em>delivers</em> (it passed every ingress check) whose id is <em>not</em> in {@code excluded}.
   * It fails with a {@link MuxException} as soon as the bearer tears down first, or at once if it
   * already has.
   *
   * <p>This is how a dialer learns, from the wire alone, that its peer has left a restricted phase.
   * The authenticated relay backhaul is the user: the relay admits only the pre-auth ids until it
   * promotes the bearer, and {@code RelayAuth} carries no acknowledgement, so the producer must not
   * start an initiator before it sees the relay speak on a post-auth id. Only SDUs that arrive
   * after the call count, so register before sending the message that ends the restricted phase.
   *
   * <p>One watch per bearer at a time: a second call while one is pending is refused.
   */
  public CompletableFuture<Integer> firstIngressOutside(Set<Integer> excluded) {
    IngressWatch watch = new IngressWatch(Set.copyOf(excluded), new CompletableFuture<>());
    synchronized (ingressWatchLock) {
      if (ingressWatch != null) {
        throw new IllegalStateException("an ingress watch is already pending on this bearer");
      }
      ingressWatch = watch;
      // close() stores closed before it takes this lock, so a close that already happened is
      // visible here, and a close that has not yet taken the lock will fail the watch itself.
      if (closed) {
        failIngressWatchLocked();
      }
    }
    return watch.seen();
  }

  // System.nanoTime of the last SDU this bearer delivered on ANY mini-protocol (0 until the first).
  // A link-wide liveness signal: a KeepAlive prober treats "the peer is still sending" as alive.
  private volatile long lastIngressNanos = System.nanoTime();

  /**
   * {@link System#nanoTime} of the last SDU this bearer delivered on any mini-protocol (the mux
   * creation time until the first one). Link-wide liveness evidence for a prober whose own protocol
   * reply is queued behind bulk traffic on a busy link.
   */
  public long lastIngressNanos() {
    return lastIngressNanos;
  }

  /** Complete the pending watch if {@code protocolId} is outside its excluded set. */
  private void noteIngress(int protocolId) {
    if (ingressWatch == null) {
      return;
    }
    synchronized (ingressWatchLock) {
      IngressWatch watch = ingressWatch;
      if (watch != null && !watch.excluded().contains(boxedProtocolId(protocolId))) {
        ingressWatch = null;
        watch.seen().complete(protocolId);
      }
    }
  }

  /** Fail the pending watch (if any): the bearer is gone, so the evidence can never arrive. */
  private void failIngressWatch() {
    synchronized (ingressWatchLock) {
      failIngressWatchLocked();
    }
  }

  /** Caller holds {@link #ingressWatchLock}. */
  private void failIngressWatchLocked() {
    IngressWatch watch = ingressWatch;
    if (watch != null) {
      ingressWatch = null;
      watch.seen().completeExceptionally(new MuxException("bearer closed (" + peerLabel + ")"));
    }
  }

  /**
   * N-SINK — declare which channel direction(s) this side of the bearer drains, so the demuxer can
   * refuse an SDU whose M-bit names a direction nothing here will ever read (see {@link
   * ServedRole}). Set it before {@link #start()}. The default, {@link ServedRole#BOTH}, is the
   * prior behaviour.
   */
  public Mux servedRole(ServedRole role) {
    this.servedRole = role == null ? ServedRole.BOTH : role;
    return this;
  }

  /**
   * NET-6: evict the connection after {@code millis} ms with no traffic in either direction. A
   * non-positive value disables the idle deadline (the default — the prior behaviour, kept for
   * bearers that have their own liveness bound, e.g. N2N sockets under the relay's steady-state
   * read timeout). Unix-socket bearers ignore socket timeouts, so the N2C server arms this: a
   * silent local client could otherwise hold a slot forever. Set it before {@link #start()}.
   */
  public Mux idleTimeoutMillis(long millis) {
    this.idleTimeoutMillis = millis;
    if (millis <= 0) {
      cancelIdleTimeout();
    } else {
      armIdleTimeout();
    }
    return this;
  }

  /** Record traffic in either direction: just move the stamp the armed idle check reads. */
  private void noteActivity() {
    if (idleTimeoutMillis > 0 && !closed) {
      lastActivityNanos = System.nanoTime();
    }
  }

  private void armIdleTimeout() {
    long idle = idleTimeoutMillis;
    if (idle <= 0 || closed) {
      return;
    }
    ScheduledFuture<?> prev = idleTask;
    if (prev != null && !prev.isDone()) {
      return; // already armed; noteActivity moved the stamp the check reads
    }
    scheduleIdleCheck(idle);
  }

  /** Arm the single lazy idle check {@code idle} ms from now. */
  private void scheduleIdleCheck(long idle) {
    idleTask =
        sduWatchdog.schedule(
            () -> {
              // Re-check actual idleness at fire time rather than comparing a stamp: an SDU
              // that landed between the schedule and the fire must not be evicted. On activity,
              // reschedule for the remainder instead of evicting — the same eviction point as
              // re-arming on every SDU, without a cancel+schedule per frame.
              long idleNanos = TimeUnit.MILLISECONDS.toNanos(idleTimeoutMillis);
              long elapsed = System.nanoTime() - lastActivityNanos;
              if (elapsed >= idleNanos) {
                closedLocally = true; // our eviction, not a peer reset
                try {
                  bearer.close(); // the blocked read throws; ingress teardown follows
                } catch (RuntimeException ignored) {
                  // best-effort
                }
              } else if (!closed) {
                scheduleIdleCheck(Math.max(1L, TimeUnit.NANOSECONDS.toMillis(idleNanos - elapsed)));
              } else {
                idleTask = null;
              }
            },
            idle,
            TimeUnit.MILLISECONDS);
  }

  private void cancelIdleTimeout() {
    ScheduledFuture<?> task = idleTask;
    if (task != null) {
      idleTask = null;
      task.cancel(false);
    }
  }

  /**
   * N-SINK — override the bearer-wide un-decoded-byte ceiling (see {@link
   * #DEFAULT_MAX_INGRESS_BUFFERED_BYTES}). A non-positive value disables the aggregate, leaving
   * only the per-channel caps — the pre-fix behaviour, kept for a trusted local bearer that
   * legitimately parks more.
   */
  public Mux maxIngressBufferedBytes(long bytes) {
    this.maxIngressBufferedBytes = bytes;
    return this;
  }

  /**
   * NET-1 — report this bearer's buffered backlog to the listener-wide {@link MuxIngressBudget}.
   * The connection that pushes the node-wide reported total over the budget is torn down, so 256
   * parked bearers cannot sum to 8 GiB against a 3 GiB heap. Set it before {@link #start()}; the
   * default ({@code null}) is the standalone behaviour — per-connection aggregate only.
   */
  public Mux sharedIngressBudget(MuxIngressBudget budget) {
    this.sharedIngress = budget;
    return this;
  }

  /**
   * NET3-1 — a channel drained buffered bytes without a new inbound SDU arriving (a mini-protocol
   * thread consumed messages via {@code MuxChannel.compact()}, which has no SDU to report on). Fold
   * the new bearer total into the node-wide {@link MuxIngressBudget} now, so an idle-but-drained
   * connection holds ~0 instead of pinning its peak burst until the next frame (or forever, when
   * the peer goes quiet). Without this, drained idle connections exhaust the node-wide budget and
   * the loop tears down healthy active connections. A no-op without a shared budget. Never throws:
   * draining only lowers this bearer's contribution.
   */
  void noteDrained() {
    MuxIngressBudget shared = sharedIngress;
    if (shared == null) {
      return;
    }
    synchronized (sharedLock) {
      if (closed) {
        return;
      }
      // NET5-3: snapshot inside the lock so the read and the report are atomic: a frame
      // arriving between a pre-lock read and the report would be erased from the shared
      // budget while remaining buffered in the channel queue.
      long buffered = bufferedIngressBytes();
      shared.report(sharedReported, buffered);
      sharedReported = buffered;
    }
  }

  /**
   * N-SDU — override the per-SDU read deadline (ms; see {@link #DEFAULT_SDU_READ_TIMEOUT_MILLIS}).
   * A non-positive value disables it. Set it before {@link #start()}.
   */
  Mux sduReadTimeoutMillis(int millis) {
    this.sduReadTimeoutMillis = millis;
    return this;
  }

  /** Test seam: arm N-SDU deadlines on {@code watchdog} instead of {@link #WRITE_WATCHDOG}. */
  Mux sduWatchdog(ScheduledExecutorService watchdog) {
    this.sduWatchdog = watchdog == null ? WRITE_WATCHDOG : watchdog;
    return this;
  }

  /**
   * The un-decoded bytes every channel on this bearer is holding, totalled (N-SINK). Lock-free:
   * each channel folds its backlog deltas into the shared counter, so this is one volatile read and
   * never contends with a reader draining one.
   */
  long bufferedIngressBytes() {
    return bufferedIngressBytes.get();
  }

  /** Fold a channel's signed backlog change into the bearer-wide total. */
  void addBufferedIngressBytes(long delta) {
    if (delta != 0) {
      bufferedIngressBytes.addAndGet(delta);
    }
  }

  /**
   * HC59: select this bearer's egress scheduling ({@link EgressScheduling}); the default is {@link
   * EgressScheduling#configured()}. Call before the mux carries traffic. Fluent.
   */
  public Mux egressScheduling(EgressScheduling mode) {
    egress.mode(mode);
    return this;
  }

  /** The egress scheduling this bearer uses. */
  public EgressScheduling egressScheduling() {
    return egress.mode();
  }

  /** Tag this mux with a human label for the remote end + direction (diagnostic logs only). */
  public Mux peerLabel(String label) {
    this.peerLabel = label;
    return this;
  }

  /**
   * Report this connection's egress to a node-wide {@link EgressMeter} (instrumentation, default
   * off): bytes per tier, lane and mini-protocol, and the queueing delay before each write. Null
   * detaches. Fluent.
   */
  public Mux egressMeter(EgressMeter meter) {
    this.egressMeter = meter;
    return this;
  }

  /**
   * The connection's egress tier as a classifier answers it at each write ({@link
   * EgressTier#number()}, or {@link EgressTier#UNRANKED_NUMBER}); read by the meter only. Fluent.
   */
  public Mux egressTier(IntSupplier tier) {
    this.egressTier = tier;
    return this;
  }

  private static final int CHAIN_SYNC_ID = MiniProtocolId.CHAIN_SYNC.number();

  /**
   * The longest gap between our ChainSync client's sends, or since the peer's ChainSync client last
   * sent, for the connection to stay hot that way: 300 s, fifteen times the mean block interval at
   * f = 0.05 (a client at the tip sends once per block), so a gap this long means the client
   * stopped.
   */
  static final long HOT_GAP_NANOS = TimeUnit.SECONDS.toNanos(300);

  private void noteUpstreamSend(long now) {
    long since = hotUpstreamSinceNanos;
    if (since == 0 || now - lastUpstreamSendNanos > HOT_GAP_NANOS) {
      hotUpstreamSinceNanos = now == 0 ? 1 : now;
    }
    lastUpstreamSendNanos = now;
  }

  /**
   * Upstream's partner test ({@code ouroboros-network/lib/Ouroboros/Network/Diffusion.hs:521-532}
   * at {@code 2f1c154f}): a duplex peer hot upstream for at least {@code tenureNanos} and hot the
   * other way now. In bean's mux: our ChainSync client has been sending on this connection without
   * a {@link #HOT_GAP_NANOS} gap for the tenure, and the peer's ChainSync client sent to our
   * responder within the gap. Both directions on one connection is what makes it duplex.
   */
  public boolean partnerAt(long nowNanos, long tenureNanos) {
    long since = hotUpstreamSinceNanos;
    return since != 0
        && nowNanos - lastUpstreamSendNanos <= HOT_GAP_NANOS
        && nowNanos - since >= tenureNanos
        && lastRemoteHotNanos != 0
        && nowNanos - lastRemoteHotNanos <= HOT_GAP_NANOS;
  }

  /** Test seam: pretend the hot-both-ways history (nanos on the {@link System#nanoTime} scale). */
  void hotHistoryForTest(long upstreamSince, long lastUpstreamSend, long lastRemoteHot) {
    hotUpstreamSinceNanos = upstreamSince;
    lastUpstreamSendNanos = lastUpstreamSend;
    lastRemoteHotNanos = lastRemoteHot;
  }

  /**
   * Hand this connection to the node-wide {@link EgressPolicy}, if one is installed: metering and,
   * when egress is scheduled, its budget, ranked by what the policy makes of {@code remote} (and,
   * for a dial, {@code dialedHost}). A no-op without a policy. Called once, before the first write.
   */
  public Mux attachEgress(InetAddress remote, String dialedHost) {
    EgressPolicy policy = EgressPolicy.installed();
    if (policy != null) {
      policy.attach(this, remote, dialedHost);
    }
    return this;
  }

  /**
   * Schedule this connection's egress on a node budget (null: unscheduled). Responder writes and
   * the tx bodies peers pull wait for their grant; our own requests are taken on credit. Fluent.
   */
  public Mux egressConnection(EgressBudget.Connection connection) {
    this.egressConnection = connection;
    return this;
  }

  private void closeEgressConnection() {
    EgressBudget.Connection c = egressConnection;
    if (c != null) {
      c.close();
    }
  }

  /** The tier number the classifier answers now, or unranked without one. */
  int egressTierNow() {
    IntSupplier t = egressTier;
    return t == null ? EgressTier.UNRANKED_NUMBER : t.getAsInt();
  }

  /** The current peer label ({@code "?"} until {@link #peerLabel(String)} is set). */
  public String peerLabel() {
    return peerLabel;
  }

  /**
   * Mark this bearer as serving local one-shot clients (the N2C server), so a routine
   * end-of-session close is not logged as a connection fault. Fluent, like {@link
   * #peerLabel(String)}; N2N bearers never set it and are unaffected.
   */
  public Mux localClient() {
    this.localClient = true;
    return this;
  }

  /**
   * True once this mux has torn down (the ingress loop ended — peer drop/EOF/framing fault — or
   * {@link #close()} was called). A serve-side caller that started responders (which spawn and
   * return) can poll this to detect a dropped connection and reconnect.
   */
  public boolean isClosed() {
    return closed;
  }

  /** Remember the owning socket so {@link #readTimeoutMillis} can retune its read timeout. */
  Mux socket(Socket s) {
    this.socket = s;
    return this;
  }

  /**
   * Retune the bearer's steady-state read timeout (ms) after construction — e.g. dial with a short
   * handshake timeout (a non-responsive peer fails fast), then raise to the longer follow timeout
   * once the handshake completes. No-op unless this mux was built over a socket ({@link
   * #connectTcp}).
   */
  public void readTimeoutMillis(int millis) {
    Socket s = socket;
    if (s != null) {
      try {
        s.setSoTimeout(Math.max(0, millis));
      } catch (java.net.SocketException ignored) {
        // socket already dead — the ingress loop will tear the connection down on its next read
      }
    }
  }

  /**
   * Steady-state read timeout (ms) applied to an outbound N2N connection: an application-level
   * backstop that tears the connection down — so the follow loop reconnects — when an upstream goes
   * <em>silently</em> dead (no FIN, no RST, no data), which OS {@code SO_KEEPALIVE} only catches
   * after its (≈2 h default) probe interval. Generously above the follow loop's keep-alive cadence
   * (20 s) and the relay's ~97.5 s reset (which sends a FIN, surfacing as EOF, not a timeout), so a
   * healthy idle connection — e.g. ChainSync caught up at the tip, where a keep-alive response
   * arrives every ~20 s — is never falsely dropped. ~the lower bound of ouroboros-network's
   * randomized 135–269 s ChainSync timeout.
   */
  public static final int DEFAULT_READ_TIMEOUT_MILLIS = 135_000;

  /**
   * Egress write deadline (ms) applied to every framed message (MUX-W1). A blocking TCP {@code
   * write} has <em>no</em> OS-level send timeout ({@code SO_TIMEOUT} governs reads only), so a peer
   * that stops draining its socket — opening a zero TCP receive window — would otherwise pin the
   * writing thread, and the priority-aware egress slot with it, indefinitely, starving every other
   * mini-protocol's egress on the connection (and, ×N connections, parking that many serving
   * threads). A per-write watchdog closes the bearer if a message does not finish writing within
   * this deadline, unblocking the stuck write (which then throws) and tearing the connection down.
   * Set generously above any healthy peer's drain time — 60 s matches ouroboros-network's
   * BlockFetch streaming {@code longWait}.
   */
  public static final int DEFAULT_WRITE_TIMEOUT_MILLIS = 60_000;

  /**
   * One shared daemon scheduler arms every egress write watchdog (MUX-W1). A single {@code static
   * final} timer is deliberate, justified infrastructure — shared state is allowed only with a
   * documented performance rationale, and this is it: scheduling — then cancelling on completion —
   * a lightweight timeout on one shared queue costs far less than spawning a thread per message or
   * per connection, and a watchdog only ever <em>fires</em> on a genuinely stalled write (rare).
   * {@code removeOnCancelPolicy} keeps the queue from accumulating the cancelled timeouts of the
   * overwhelming majority of writes that complete in microseconds. The reference is final and the
   * service holds no per-connection state — each write closes over its own bearer. Safe to share
   * across co-resident networks: holds no per-network state; sizing is process-wide by design. The
   * per-SDU read deadline (N-SDU) arms its watchdog on the same scheduler, for the same reason.
   */
  private static final ScheduledThreadPoolExecutor WRITE_WATCHDOG = newWriteWatchdog();

  private static ScheduledThreadPoolExecutor newWriteWatchdog() {
    ScheduledThreadPoolExecutor exec =
        new ScheduledThreadPoolExecutor(
            1,
            r -> {
              Thread t = new Thread(r, "mux-write-watchdog");
              t.setDaemon(true);
              // WS78: the shared timer is node-wide. A watchdog task's own failure stays in its
              // ScheduledFuture (JDK FutureTask.run); only the pool machinery can reach this.
              t.setUncaughtExceptionHandler(NodeFatal.HANDLER);
              return t;
            });
    exec.setRemoveOnCancelPolicy(true);
    return exec;
  }

  /**
   * Open a TCP connection to {@code host:port}, wrap it in a {@link Mux}, and start the ingress
   * loop. The socket uses TCP_NODELAY (mux SDUs are small and latency-sensitive) and the default
   * steady-state read timeout ({@link #DEFAULT_READ_TIMEOUT_MILLIS}).
   */
  public static Mux connectTcp(String host, int port, int timeoutMillis) {
    return connectTcp(host, port, timeoutMillis, DEFAULT_READ_TIMEOUT_MILLIS);
  }

  /**
   * As {@link #connectTcp(String, int, int)} but with an explicit steady-state read timeout (ms); a
   * non-positive {@code readTimeoutMillis} disables it (blocking reads, the prior behaviour).
   */
  public static Mux connectTcp(
      String host, int port, int connectTimeoutMillis, int readTimeoutMillis) {
    return connectTcp(host, port, connectTimeoutMillis, readTimeoutMillis, null);
  }

  /**
   * As {@link #connectTcp(String, int, int, int)} but with an explicit {@code allowedProtocols} set
   * (see {@link #Mux(MuxBearer, int, Set)}). {@code null} keeps the permissive default (every
   * assigned id ≤ {@link #MAX_KNOWN_PROTOCOL}); pass a set to dial a bearer carrying a bean-custom
   * id (e.g. the light relay's {@code RELAY_UPSTREAM_AUTH}), which both ends must explicitly
   * enable.
   */
  public static Mux connectTcp(
      String host,
      int port,
      int connectTimeoutMillis,
      int readTimeoutMillis,
      Set<Integer> allowedProtocols) {
    return connectTcp(host, port, connectTimeoutMillis, readTimeoutMillis, allowedProtocols, 0);
  }

  /**
   * As {@link #connectTcp(String, int, int, int, Set)} but opting the dialed socket into
   * <b>aggressive OS TCP keepalive</b> (#92): a positive {@code aggressiveKeepAliveSeconds} tunes
   * {@code TCP_KEEPIDLE}/{@code TCP_KEEPINTERVAL} to that many seconds and {@code TCP_KEEPCOUNT} to
   * {@link #AGGRESSIVE_KEEPALIVE_PROBE_COUNT}, so a truly TCP-dead path (the peer's host vanished
   * with no FIN/RST — "mode A") is reaped by the OS in ~seconds instead of the ≈2 h {@code
   * SO_KEEPALIVE} default. {@code 0} keeps the OS default (every existing caller). Only the
   * producer's opaque single relay dial ({@code RelayUpstreamClient}) opts in; this OS-level probe
   * does <b>not</b> catch an app-level black-hole where the proxy still ACKs (mode B) — the
   * app-level KeepAlive prober is the portable backstop for that.
   */
  public static Mux connectTcp(
      String host,
      int port,
      int connectTimeoutMillis,
      int readTimeoutMillis,
      Set<Integer> allowedProtocols,
      int aggressiveKeepAliveSeconds) {
    Socket socket = new Socket();
    try {
      socket.connect(new InetSocketAddress(host, port), connectTimeoutMillis);
      socket.setTcpNoDelay(true);
      // SO_KEEPALIVE: let the OS detect and drop a dead peer that stops responding without a clean
      // FIN, so a half-open connection does not pin the mux-ingress thread forever (MUX-3,
      // partial).
      socket.setKeepAlive(true);
      // #92: opt-in aggressive keepalive cadence on the producer's relay dial only (no-op at 0).
      applyAggressiveKeepalive(socket, aggressiveKeepAliveSeconds);
      // App-level dead-upstream backstop (much faster than SO_KEEPALIVE's default probe interval);
      // a
      // read that blocks past the timeout throws SocketTimeoutException → the ingress loop tears
      // the
      // connection down → the follow loop reconnects. See DEFAULT_READ_TIMEOUT_MILLIS.
      if (readTimeoutMillis > 0) {
        socket.setSoTimeout(readTimeoutMillis);
      }
      MuxBearer bearer = new StreamBearer(socket.getInputStream(), socket.getOutputStream());
      Mux mux =
          allowedProtocols == null
              ? new Mux(bearer)
              : new Mux(bearer, DEFAULT_WRITE_TIMEOUT_MILLIS, allowedProtocols);
      mux.peerLabel("out " + host + ":" + port);
      mux.socket(
          socket); // so the read timeout can be retuned after the handshake (readTimeoutMillis)
      // Egress: meter and, when scheduled, rank this dial by the node-wide policy (no-op without).
      mux.attachEgress(socket.getInetAddress(), host);
      mux.start();
      return mux;
    } catch (IOException e) {
      try {
        socket.close(); // M-9: don't leak the connected socket when a later setup step fails
      } catch (IOException ignored) {
        // best-effort: already failing
      }
      throw new MuxException("connect to " + host + ":" + port + " failed", e);
    }
  }

  /**
   * Unanswered-probe count before aggressive OS keepalive drops the connection (#92). With a 1 s
   * idle + 1 s interval this makes a truly-dead TCP path fail in ~idle + count·interval ≈ 3 s.
   */
  static final int AGGRESSIVE_KEEPALIVE_PROBE_COUNT = 2;

  /**
   * Tune the aggressive OS TCP keepalive knobs on {@code socket} (#92), best-effort. {@code
   * seconds} ≤ 0 is a no-op (returns empty) — the default for every caller. Otherwise sets {@code
   * TCP_KEEPIDLE} and {@code TCP_KEEPINTERVAL} to {@code seconds} and {@code TCP_KEEPCOUNT} to
   * {@link #AGGRESSIVE_KEEPALIVE_PROBE_COUNT}. jdk.net's {@link ExtendedSocketOptions} are
   * platform-conditional (unsupported on some OSes), so each knob is set independently and an
   * unsupported/failing one is logged-and-skipped rather than failing the dial — the app-level
   * KeepAlive prober is the portable backstop. Returns the options actually applied (a test seam).
   * Package-private + pure-ish (only mutates the given socket) so the guard is unit-testable
   * without a live {@link #connectTcp}.
   */
  static Set<SocketOption<?>> applyAggressiveKeepalive(Socket socket, int seconds) {
    if (seconds <= 0) {
      return Set.of();
    }
    Set<SocketOption<?>> applied = new HashSet<>();
    trySetOption(socket, ExtendedSocketOptions.TCP_KEEPIDLE, seconds, applied);
    trySetOption(socket, ExtendedSocketOptions.TCP_KEEPINTERVAL, seconds, applied);
    trySetOption(
        socket, ExtendedSocketOptions.TCP_KEEPCOUNT, AGGRESSIVE_KEEPALIVE_PROBE_COUNT, applied);
    return applied;
  }

  /** Set one keepalive knob, recording success; swallow an unsupported/failing option (#92). */
  private static void trySetOption(
      Socket socket, SocketOption<Integer> option, int value, Set<SocketOption<?>> applied) {
    try {
      socket.setOption(option, value);
      applied.add(option);
    } catch (IOException | RuntimeException unsupported) {
      // Platform doesn't support this extended keepalive knob (or the socket is already dead): skip
      // it. The producer's app-level KeepAlive prober catches the stall the OS knob would have.
    }
  }

  /**
   * The initiator (client) channel for a mini-protocol: sends M=0, receives the peer's M=1 replies.
   */
  public MuxChannel channel(MiniProtocolId id) {
    return channelFor(id.number(), false);
  }

  /**
   * The responder (server) channel for a mini-protocol: sends M=1, receives the peer's M=0
   * requests.
   */
  public MuxChannel responderChannel(MiniProtocolId id) {
    return channelFor(id.number(), true);
  }

  /**
   * The initiator channel for a mini-protocol addressed by its raw number — for protocol families
   * that don't use {@link MiniProtocolId} (Node-to-Client numbers protocols differently: e.g.
   * localTxSubmission = 6, localStateQuery = 7).
   */
  public MuxChannel channel(int protocolId) {
    return channelFor(protocolId, false);
  }

  /**
   * The responder channel for a mini-protocol addressed by its raw number (e.g. Node-to-Client).
   */
  public MuxChannel responderChannel(int protocolId) {
    return channelFor(protocolId, true);
  }

  /**
   * A direction is its own channel; key the two instances apart within the protocol-number space.
   */
  private static int key(int protocolId, boolean responder) {
    return responder ? (protocolId | 0x1_0000) : protocolId;
  }

  /** The pre-boxed {@link #channels} key when admittable, a fresh box otherwise. */
  private static Integer boxedKey(int protocolId, boolean responder) {
    if (protocolId >= 0 && protocolId <= MAX_PREBOXED_ID) {
      return responder ? RESPONDER_KEYS[protocolId] : INITIATOR_KEYS[protocolId];
    }
    if (protocolId == MiniProtocolId.RELAY_UPSTREAM_AUTH.number()) {
      return responder ? RELAY_AUTH_RESPONDER_KEY : RELAY_AUTH_INITIATOR_KEY;
    }
    if (protocolId == MiniProtocolId.RELAY_BLOCK_PUSH.number()) {
      return responder ? RELAY_PUSH_RESPONDER_KEY : RELAY_PUSH_INITIATOR_KEY;
    }
    if (protocolId == MiniProtocolId.LEIOS_ANNOUNCE.number()) {
      return responder ? LEIOS_ANNOUNCE_RESPONDER_KEY : LEIOS_ANNOUNCE_INITIATOR_KEY;
    }
    if (protocolId == MiniProtocolId.LEIOS_BLOCK_NOTIFY.number()) {
      return responder ? LEIOS_BLOCK_NOTIFY_RESPONDER_KEY : LEIOS_BLOCK_NOTIFY_INITIATOR_KEY;
    }
    if (protocolId == MiniProtocolId.LEIOS_FETCH.number()) {
      return responder ? LEIOS_FETCH_RESPONDER_KEY : LEIOS_FETCH_INITIATOR_KEY;
    }
    if (protocolId == MiniProtocolId.LEIOS_VOTES.number()) {
      return responder ? LEIOS_VOTES_RESPONDER_KEY : LEIOS_VOTES_INITIATOR_KEY;
    }
    return key(protocolId, responder);
  }

  /**
   * The pre-boxed protocol id when admittable, a fresh box otherwise — for id-set probes ({@code
   * excluded}, {@code allowedProtocols}) that must not box per SDU.
   */
  private static Integer boxedProtocolId(int protocolId) {
    if (protocolId >= 0 && protocolId <= MAX_PREBOXED_ID) {
      return INITIATOR_KEYS[protocolId];
    }
    if (protocolId == MiniProtocolId.RELAY_UPSTREAM_AUTH.number()) {
      return RELAY_AUTH_PROTOCOL_ID;
    }
    if (protocolId == MiniProtocolId.RELAY_BLOCK_PUSH.number()) {
      return RELAY_PUSH_PROTOCOL_ID;
    }
    if (protocolId == MiniProtocolId.LEIOS_ANNOUNCE.number()) {
      return LEIOS_ANNOUNCE_PROTOCOL_ID;
    }
    if (protocolId == MiniProtocolId.LEIOS_BLOCK_NOTIFY.number()) {
      return LEIOS_BLOCK_NOTIFY_PROTOCOL_ID;
    }
    if (protocolId == MiniProtocolId.LEIOS_FETCH.number()) {
      return LEIOS_FETCH_PROTOCOL_ID;
    }
    if (protocolId == MiniProtocolId.LEIOS_VOTES.number()) {
      return LEIOS_VOTES_PROTOCOL_ID;
    }
    return protocolId;
  }

  private MuxChannel channelFor(int protocolId, boolean responder) {
    // Fast path first: a plain get on the pre-boxed key resolves every established channel
    // without boxing or allocating the creation lambda; only a miss falls into computeIfAbsent.
    Integer k = boxedKey(protocolId, responder);
    MuxChannel channel = channels.get(k);
    if (channel == null) {
      channel =
          channels.computeIfAbsent(
              k,
              kk ->
                  new MuxChannel(
                      this, protocolId, responder, MuxChannel.ingressCapFor(protocolId)));
    }
    // If the mux has already torn down, a freshly-created channel must reflect
    // that so a subsequent receive() fails fast instead of blocking forever.
    if (closed) {
      channel.closeChannel();
    }
    return channel;
  }

  /** Start the ingress demux loop on a virtual thread. Idempotent — a second call is a no-op. */
  public void start() {
    if (!ingressStarted.compareAndSet(false, true)) {
      return; // already started — never spawn a second ingress thread on the same bearer
    }
    running = true;
    // Fire-and-forget: the loop self-terminates when close() closes the bearer (the read throws).
    // WS78: the loop handles a RuntimeException itself; anything else (an Error) still closes the
    // bearer in its finally and is then counted and logged as a per-connection failure.
    Thread.ofVirtual()
        .name("mux-ingress")
        .uncaughtExceptionHandler(PeerThreadFailures.endsConnection("mux-ingress", this))
        .start(this::ingressLoop);
  }

  private void ingressLoop() {
    byte[] header = new byte[SduHeader.SIZE];
    // Connection-lifetime counters for drop diagnostics (see the teardown log below): how long the
    // bearer lived and how much it carried before it died tell apart a peer dropping us
    // mid-activity
    // (e.g. a relay rate-limit) from an idle-timeout close.
    long startNanos = System.nanoTime();
    long sdus = 0;
    long bytes = 0;
    armIdleTimeout(); // a peer that connects and sends nothing is idle from now
    try {
      while (running) {
        byte[] payload = readSdu(header);
        noteActivity();
        int protocolId = inboundProtocolId;
        boolean fromResponder = inboundFromResponder;
        int payloadLength = inboundPayloadLength;
        sdus++;
        bytes += SduHeader.SIZE + payloadLength;
        // The M-bit marks the sender's role; we receive it on our opposite-direction channel.
        MuxChannel target = channelFor(protocolId, !fromResponder);
        // MUX-5: a deliver failure is a framing-integrity violation — most notably the per-channel
        // reassembly-size overrun, an explicit adversarial signal. Let it propagate to the outer
        // catch so the whole connection is torn down, rather than shedding one channel and
        // continuing on a now-desynchronised stream (which a peer could re-seed into a zombie
        // channel and keep buffering into).
        target.deliver(payload, 0, payloadLength);
        lastIngressNanos = System.nanoTime();
        if (protocolId == CHAIN_SYNC_ID && !fromResponder) {
          lastRemoteHotNanos = lastIngressNanos; // the peer's ChainSync client follows us
        }
        noteIngress(protocolId);
        // N-SINK: the AGGREGATE backlog bound. Each channel's own cap is correct, but a peer simply
        // uses many: ten admitted ids in two directions came to ~119 MiB per inbound connection,
        // never drained, held open with a KeepAlive inside the steady-state read timeout. This is
        // the one bound that is per BEARER, so it holds however the peer spreads the load — and,
        // being per connection, it needs no per-source accounting, so it applies uniformly whether
        // a peer arrives on its own address or (as every inbound peer does behind the reverse-SSH
        // forward) on 127.0.0.1. Like every other reassembly overrun this is fatal for the bearer.
        long budget = maxIngressBufferedBytes;
        long buffered = -1;
        if (budget > 0) {
          buffered = bufferedIngressBytes();
          if (buffered > budget) {
            throw new MuxException(
                "bearer ingress backlog "
                    + buffered
                    + " bytes across "
                    + channels.size()
                    + " channels exceeds the "
                    + budget
                    + "-byte aggregate; closing (undrained mini-protocol channels)");
          }
        }
        // NET-1: the node-wide backlog bound. The per-connection aggregate above grants
        // every connection the same 32 MiB, and hundreds of parked connections sum past the
        // heap; this trips on the cross-connection total first, tearing down the connection
        // that pushed the node-wide total over. Like every other reassembly overrun this is
        // fatal for the connection.
        MuxIngressBudget shared = sharedIngress;
        if (shared != null) {
          long total;
          synchronized (sharedLock) {
            // NET5-3: snapshot inside the lock (see noteDrained): a pre-lock read can go
            // stale while this thread waits for the lock.
            buffered = bufferedIngressBytes();
            total = shared.report(sharedReported, buffered);
            sharedReported = buffered;
          }
          if (total > shared.capBytes()) {
            throw new MuxException(
                "node-wide ingress backlog "
                    + total
                    + " bytes exceeds the "
                    + shared.capBytes()
                    + "-byte budget; closing");
          }
        }
      }
    } catch (RuntimeException terminated) {
      // Bearer closed or errored: tear everything down (below). Detailed one-line diagnostic of
      // *why* and *when* — the cause chain (peer reset vs broken pipe vs EOF vs a malformed SDU)
      // plus the connection's lifetime (ms) and how much it carried (SDUs/bytes) and how many
      // channels were open. This is what distinguishes a relay dropping us mid-catch-up (high
      // SDUs/bytes, short-to-medium uptime) from an idle-timeout close (low traffic), which the
      // catch-up relay-drop investigation needs.
      long upMillis = (System.nanoTime() - startNanos) / 1_000_000L;
      // Quiet a connection that never carried a real mux conversation — see quietTermination: a
      // never-spoke scan (sdus == 0: a port scanner / HTTP probe with proto id 0x2F31 = "/1", a
      // TCP-connect-then-silence scan, or a peer that accepts TCP but never serves N2N) OR a
      // handshake-only connection we refused locally (sdus == 1 + LOCAL: it sent only the handshake
      // frame and we closed it — wrong network magic, a capability probe, a malformed proposal —
      // before any mini-protocol ran; a legit peer reaches sdus > 1). Both are routine, high-volume
      // churn on a publicly reachable + dialing node with no diagnostic value here. The
      // wrong-network
      // REFUSAL itself is still recorded in the ProtocolViolationLog (#53), so adversary
      // observability is unaffected — this only drops the redundant per-connection churn line.
      // Everything that DID converse (sdus > 1, or a peer-initiated drop) still logs the one-liner.
      // SEC-E-3: rapid peer-termination loops (a flapping peer, a scanner) must not flood
      // WARNING logs — the non-quiet drop line is rate-limited process-wide (first per interval
      // immediate, the rest counted and summarised). quietTermination above is untouched.
      if (!quietTermination(sdus, closedLocally, localClient, idlePeerClose(terminated))
          && shouldLogPeerDrop()) {
        // who closed it (local churn vs peer reset/EOF) + a per-channel activity summary naming
        // which
        // mini-protocols were live (and which never spoke) when it dropped.
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "mux[%s] terminated %s after %d ms (%d SDUs, %d bytes): %s [%s]",
                peerLabel,
                closedLocally ? "LOCAL" : "PEER",
                upMillis,
                sdus,
                bytes,
                describeCause(terminated),
                channelSummary()));
      }
    } finally {
      running = false;
      closed = true;
      cancelIdleTimeout();
      closeEgressConnection(); // a writer queued at the node budget fails fast too
      // Wake any egress writer parked on the priority gate so it fails fast — the bearer is dead,
      // so
      // a LOW writer waiting behind HIGH (or any writer waiting for the slot) must not hang.
      egress.shutdown();
      // NET-1: retract this connection's contribution from the node-wide budget (if any),
      // so a dead connection stops counting against the survivors. The ingress loop's
      // termination and close() race here under sharedLock: exactly one of them observes the
      // nonzero contribution and withdraws it.
      MuxIngressBudget sharedOnClose = sharedIngress;
      if (sharedOnClose != null) {
        synchronized (sharedLock) {
          if (sharedReported != 0) {
            sharedOnClose.withdraw(sharedReported);
            sharedReported = 0;
          }
        }
      }
      channels.values().forEach(MuxChannel::closeChannel);
      bearer.close();
      failIngressWatch();
    }
  }

  /**
   * The last SDU's decoded header fields ({@link #readSdu} return value). Confined to the single
   * ingress thread: {@link #readSdu} sets them while decoding, {@link #ingressLoop} reads them
   * right after — the inline decode avoids the per-SDU {@code Sdu}/{@code SduHeader} allocations.
   */
  private int inboundProtocolId;

  private boolean inboundFromResponder;

  /**
   * The last SDU's payload length, and the scratch buffer it was read into ({@link #readSdu} return
   * value). Confined to the single ingress thread like the header fields above: {@link
   * MuxChannel#deliver} copies synchronously, so the next SDU reuses the same array. The delivered
   * length rides alongside because the buffer is only grown, never shrunk.
   */
  private int inboundPayloadLength;

  private byte[] ingressPayload;

  /**
   * Read and admit one SDU (N-SDU). The wait for its first header byte has no deadline; from that
   * byte on, the rest of the header and the whole payload share one {@link #sduReadTimeoutMillis}
   * deadline, as in ouroboros-network's socket bearer. When the deadline expires a watchdog closes
   * the bearer, which interrupts the blocked read. The framing checks (MUX-1/MUX-A2, N-SINK,
   * MUX-A1) run in between, before the payload is allocated.
   *
   * @return the SDU payload; its header fields are left in {@link #inboundProtocolId} and {@link
   *     #inboundFromResponder} for the ingress thread
   */
  private byte[] readSdu(byte[] header) {
    int got = bearer.readSome(header, 0, SduHeader.SIZE);
    int timeoutMillis = sduReadTimeoutMillis;
    // Same race as writeWithDeadline: cancel(false) does not stop a task that has already been
    // dequeued. Whichever of the read and the watchdog flips settled first wins, so a deadline
    // that fires as the SDU completes does not close a healthy bearer.
    AtomicBoolean settled = new AtomicBoolean(false);
    ScheduledFuture<?> watchdog =
        timeoutMillis > 0
            ? sduWatchdog.schedule(
                () -> {
                  if (settled.compareAndSet(false, true)) {
                    sduTimedOut = true; // only a watchdog that won the race
                    closedLocally = true; // our teardown (peer stalled mid-SDU), not a peer reset
                    bearer.close();
                  }
                },
                timeoutMillis,
                TimeUnit.MILLISECONDS)
            : null;
    try {
      if (got < SduHeader.SIZE) {
        bearer.readFully(header, got, SduHeader.SIZE - got);
      }
      // Inline SduHeader.decode(header, 0): the range checks of its compact constructor cannot
      // fail (the masks below admit only in-range values), and the 8-byte length check holds by
      // construction — the header array is always SduHeader.SIZE.
      int conv = ((header[4] & 0xFF) << 8) | (header[5] & 0xFF);
      int protocolId = conv & 0x7FFF;
      boolean fromResponder = (conv & 0x8000) != 0;
      int length = ((header[6] & 0xFF) << 8) | (header[7] & 0xFF);
      // MUX-1 / MUX-A2: refuse an SDU naming a mini-protocol that is not valid on THIS bearer —
      // an unassigned id, or (when the bearer's id set is known) an id for the other direction
      // (e.g. an N2C protocol on an N2N bearer). A peer could otherwise force a per-id channel
      // (each with a buffer) for ids we never serve — a pre-auth heap-exhaustion DoS. A bad id is
      // a fatal framing violation: tear the whole connection down (propagates to the outer
      // catch). The trusted path (allowedProtocols == null) admits every assigned id plus the
      // 18/19 and bean-local Leios 0x4C01..0x4C04. Peras 16/17 require negotiated perasSupport.
      // HIGH-2: the whole Peras gate check-and-set is atomic under perasGateLock, against the
      // handshake thread's finalizePerasSupport — no torn reads, no Dekker escape.
      synchronized (perasGateLock) {
        if (protocolId == 0 && fromResponder && provisionalPerasSupport) {
          if (perasSduDuringProvisional) {
            // A 16/17 SDU was interleaved between fragments of the handshake response: the
            // first fragment flipped handshakeResponseSeen, but the response was not yet
            // complete. Fail closed immediately.
            perasSduBeforeHandshakeAccept = true;
            throw new MuxException(
                "Peras mini-protocol SDU interleaved between fragments of the handshake"
                    + " response (protocol violation; connection torn down)");
          }
          // The handshake response is being demuxed now (wire order): a following 16/17 SDU
          // arrived after MsgAcceptVersion/Refused, not before it. Only a responder-direction
          // (M=1) proto-0 SDU counts — an M=0 SDU is routed elsewhere and must not flip this.
          handshakeResponseSeen = true;
        }
        if (isPerasProtocol(protocolId) && !acceptedPerasSupport) {
          if (!provisionalPerasSupport || !handshakeResponseSeen) {
            // Fail closed BEFORE channel creation / payload buffering: a conforming peer
            // cannot send 16/17 before its own responder proto-0 SDU on this stream.
            perasSduBeforeHandshakeAccept = true;
            throw new MuxException(
                "SDU for Peras mini-protocol "
                    + protocolId
                    + " sent without negotiated perasSupport (protocol violation; channels 16/17"
                    + " are not registered on this connection)");
          }
          // Provisional window (client handshake in flight, response already seen): admit
          // for now, record for the finalize-time enforcement in the handshake client.
          perasSduDuringProvisional = true;
        }
      }
      boolean valid =
          allowedProtocols != null
              ? allowedProtocols.contains(boxedProtocolId(protocolId))
              : protocolId <= MAX_KNOWN_PROTOCOL
                  || isPerasProtocol(protocolId)
                  || protocolId == MiniProtocolId.DEMO_LEIOS_NOTIFY.number()
                  || protocolId == MiniProtocolId.DEMO_LEIOS_FETCH.number()
                  || isBeanLocalLeios(protocolId);
      if (!valid) {
        throw new MuxException("SDU for mini-protocol " + protocolId + " not valid on this bearer");
      }
      // N-SINK / MUX-A3: refuse an SDU whose M-bit names a direction this bearer does not serve.
      // The M-bit is the SENDER's role, so we route it to our OPPOSITE-direction channel; on a
      // bearer that runs responders only, an M=1 SDU therefore lands in an initiator channel
      // created on demand that no thread here will ever read — a pure sink, ~55 MiB per inbound
      // connection across the admitted ids. Checked BEFORE the channel is created and before the
      // payload is allocated, and fatal like any other framing violation.
      ServedRole role = servedRole;
      if ((role == ServedRole.RESPONDER && fromResponder)
          || (role == ServedRole.INITIATOR && !fromResponder)) {
        throw new MuxException(
            "SDU with M="
                + (fromResponder ? 1 : 0)
                + " for mini-protocol "
                + protocolId
                + " names a direction this bearer does not serve (serving "
                + role
                + ")");
      }
      // NET9-1: a zero-length SDU carries no mini-protocol message — ouroboros-network
      // rejects mhLength == 0 as an SDUDecodeError ("short SDU"). Refuse it before allocating.
      if (length == 0) {
        throw new MuxException("short SDU: SDU length must be > 0 for mini-protocol " + protocolId);
      }
      // MUX-A1: a single SDU cannot legitimately exceed the protocol's reassembly cap (the node's
      // per-protocol ingress queue bounds it the same way), so reject an over-cap SDU before
      // allocating its payload — a conformant SDU is at most the egress SDU size, under the cap.
      int sduCap = MuxChannel.ingressCapFor(protocolId);
      if (length > sduCap) {
        throw new MuxException(
            "SDU length " + length + " for mini-protocol " + protocolId + " exceeds cap " + sduCap);
      }
      // Reuse the ingress scratch buffer (growing only): deliver() copies synchronously, so
      // the next SDU may overwrite it. The length rides in inboundPayloadLength.
      if (ingressPayload == null || length > ingressPayload.length) {
        ingressPayload = new byte[length];
      }
      byte[] payload = ingressPayload;
      if (length > 0) {
        bearer.readFully(payload, 0, length);
      }
      inboundProtocolId = protocolId;
      inboundFromResponder = fromResponder;
      inboundPayloadLength = length;
      return payload;
    } catch (MuxException e) {
      if (sduTimedOut) {
        throw new MuxException(
            "SDU read exceeded the " + timeoutMillis + " ms deadline (peer stalled mid-SDU)", e);
      }
      throw e;
    } finally {
      if (watchdog != null && settled.compareAndSet(false, true)) {
        watchdog.cancel(false); // the read settled first — the watchdog must not close the bearer
      }
    }
  }

  /**
   * Per-channel activity summary for the drop log — each open channel's protocol + direction +
   * sent/ received counts + ms-since-last-activity, so a drop names which mini-protocols were live
   * (and which never spoke). e.g. {@code cs.i r17/s9@250ms bf.r r0/s0@31000ms ka.i r1/s2@9000ms}.
   */
  private String channelSummary() {
    long now = System.nanoTime();
    StringBuilder sb = new StringBuilder();
    for (MuxChannel ch : channels.values()) {
      if (sb.length() > 0) {
        sb.append(' ');
      }
      sb.append(ch.describe(now));
    }
    return sb.toString();
  }

  /**
   * Whether a terminated mux connection carries no diagnostic value and should not be logged: a
   * never-spoke scan ({@code sdus == 0}) or a handshake-only connection we refused locally ({@code
   * sdus == 1 && closedLocally} — a wrong-network / capability-probe / malformed-proposal dial that
   * never reached a mini-protocol; a real peer reaches {@code sdus > 1}). Package-visible + pure so
   * the predicate is unit-tested without driving a live bearer. The refusal itself is still counted
   * in the ProtocolViolationLog (#53); this governs only the redundant connection-churn one-liner.
   */
  static boolean quietTermination(
      long sdus, boolean closedLocally, boolean localClient, boolean idlePeerClose) {
    return sdus == 0
        || (sdus == 1 && closedLocally)
        // A local one-shot client that finished its exchange and hung up on a frame boundary. This
        // is how EVERY N2C session ends, so warning per connection buried the log: one tool
        // polling the node at 33 queries/s produced 238k of the 264k lines in a two-hour window,
        // i.e. ~720 MB/day, and left the line anonymous ("mux[?]") because the N2C accept path set
        // no peer label either. A TRUNCATED close (read > 0 ⇒ idlePeerClose false) still warns, so
        // a client dying mid-frame is as visible as before, and N2N is untouched.
        || (localClient && idlePeerClose);
  }

  /**
   * Whether {@code terminated} is — anywhere in its cause chain — a peer EOF on an SDU frame
   * boundary ({@link MuxException#idlePeerClose}). Walked rather than tested on the head because
   * the bearer wraps an {@link java.io.IOException} cause around some throws.
   */
  // ---- SEC-E-3: process-wide bound on non-quiet peer-drop WARNING lines ----------------------
  //
  // The limiter is static: a per-mux window would be useless (each connection logs at most once),
  // while the flood comes from connection churn — thousands of muxes. It holds no per-peer state,
  // only one window, so it is bounded by construction. The first drop per interval logs
  // immediately; the rest are counted and summarised when the next interval's first drop arrives.

  /** How often a peer-drop summary may be emitted, once the first line has been logged. */
  private static final long PEER_DROP_LOG_INTERVAL_NANOS = 60L * 1_000_000_000L;

  private static final java.util.concurrent.atomic.AtomicLong lastPeerDropLogNanos =
      new java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE);

  private static final java.util.concurrent.atomic.AtomicLong suppressedPeerDropLogs =
      new java.util.concurrent.atomic.AtomicLong();

  /** How many peer-drop WARNING lines have actually been emitted (the SEC-E-3 bound, tests). */
  private static final java.util.concurrent.atomic.AtomicLong peerDropLogLines =
      new java.util.concurrent.atomic.AtomicLong();

  /** Whether this peer drop may log: first per interval immediate, the rest counted. */
  static boolean shouldLogPeerDrop() {
    long now = System.nanoTime();
    long last = lastPeerDropLogNanos.get();
    boolean first = last == Long.MIN_VALUE;
    if (!first && now - last < PEER_DROP_LOG_INTERVAL_NANOS) {
      suppressedPeerDropLogs.incrementAndGet(); // counted, not logged — the flood path
      return false;
    }
    if (!lastPeerDropLogNanos.compareAndSet(last, now)) {
      suppressedPeerDropLogs.incrementAndGet(); // another thread is emitting this interval's line
      return false;
    }
    long dropped = suppressedPeerDropLogs.getAndSet(0);
    if (!first && dropped > 0) {
      peerDropLogLines.incrementAndGet();
      LOG.log(
          System.Logger.Level.WARNING,
          "mux: suppressed "
              + dropped
              + " further peer-drop line(s) in the last "
              + (PEER_DROP_LOG_INTERVAL_NANOS / 1_000_000_000L)
              + "s");
    }
    peerDropLogLines.incrementAndGet();
    return true;
  }

  private static boolean idlePeerClose(Throwable terminated) {
    for (Throwable c = terminated; c != null; c = c.getCause()) {
      if (c instanceof MuxException mux && mux.idlePeerClose()) {
        return true;
      }
      if (c.getCause() == c) {
        break; // guard a self-referential cause
      }
    }
    return false;
  }

  /**
   * A readable one-line cause chain ({@code MuxException <- IOException: reason}) for drop logs.
   */
  private static String describeCause(Throwable t) {
    StringBuilder sb = new StringBuilder();
    for (Throwable c = t; c != null; c = c.getCause()) {
      if (sb.length() > 0) {
        sb.append(" <- ");
      }
      sb.append(c.getClass().getSimpleName());
      if (c.getMessage() != null) {
        sb.append(": ").append(c.getMessage());
      }
      if (c.getCause() == c) {
        break; // guard a self-referential cause
      }
    }
    return sb.toString();
  }

  /**
   * Test seam (package-private): the egress priority gate, so an integration test can observe its
   * parked-writer counts and arrange a deterministic backlog before asserting admission order.
   */
  EgressScheduler egressSchedulerForTest() {
    return egress;
  }

  /**
   * Write one message as one or more SDUs, framing and writing one SDU chunk at a time. A large
   * BlockFetch reply can be thousands of SDUs; buffering the fully-framed message here would
   * duplicate that block in heap and turn fan-out into a memory amplifier, so per-SDU framing caps
   * transient egress heap at one mux chunk.
   *
   * <p><b>HIGH</b> (consensus-critical) holds the egress slot for the <em>whole</em> message, so
   * its SDUs stay contiguous — the original message-granular priority scope.
   *
   * <p><b>LOW</b> (best-effort) re-acquires the egress slot for <em>every</em> chunk instead (Track
   * A.2, lode/research/performance/follow-stall-under-diffusion-load.md §5): between any two chunks
   * the scheduler re-evaluates its gate ({@link EgressScheduler#begin}), so a HIGH writer that
   * becomes ready mid-message is admitted after at most one chunk's write — bounding how long an
   * oversized LOW message (e.g. a large TxSubmission2 {@code ReplyTxs}) can delay a ready HIGH
   * write (ChainSync {@code RequestNext}/{@code RequestRange}) to a small, ~constant amount instead
   * of the whole message's write duration. This closes {@link EgressScheduler}'s documented "single
   * oversized LOW message" residual (its class doc). Chunk boundaries are unchanged (still {@link
   * #MAX_SDU_PAYLOAD}-sized SDUs), so the wire format and per-channel reassembly are unaffected:
   * another writer's SDUs may now land between this message's chunks on the shared bearer, which is
   * wire-safe — each SDU is self-tagged with its protocol id + direction, and a receiver's
   * per-channel buffer only requires ITS OWN SDUs to arrive in order, which is preserved because a
   * channel's own chunks are still written strictly in sequence by the one thread that owns that
   * channel's send-side (the Ouroboros mini-protocol agency model — never two concurrent writers on
   * the same channel).
   */
  void writeSdu(int protocolId, boolean responder, byte[] payload, int off, int len) {
    if (len == 0) {
      // ZD145: an empty payload is no mini-protocol message, and the one length-0 SDU it would
      // frame is a "short SDU" violation on every receiver (NET9-1, as ouroboros-network does
      // for mhLength == 0). Send nothing rather than tear the peer's connection down.
      return;
    }
    noteActivity(); // our reply is traffic too — a served client is not idle
    if (protocolId == CHAIN_SYNC_ID && !responder) {
      noteUpstreamSend(System.nanoTime());
    }
    EgressPriority priority = EgressPriority.of(protocolId);
    // HC59: under round-robin every message is written one SDU per turn (the yielding path, whose
    // gate is then a plain FIFO); only the priority gate keeps a HIGH message contiguous.
    boolean perSdu =
        priority != EgressPriority.HIGH || egress.mode() == EgressScheduling.ROUND_ROBIN;
    EgressBudget.Connection budget = egressConnection;
    if (budget != null) {
      EgressLane lane = EgressLane.of(protocolId, responder);
      if (lane == EgressLane.SCHEDULED || lane == EgressLane.SLICE) {
        // Scheduled egress: every chunk waits for its grant from the node budget BEFORE taking
        // this mux's priority gate, so a waiting grant never holds the gate against our own
        // requests (upstream runs one muxer per lane for the same reason, Egress.hs:136-153).
        writeChunksYielding(protocolId, responder, payload, off, len, priority, budget, lane);
        return;
      }
      if (lane == EgressLane.DIRECT) {
        // the node's own request: written at once, then taken on credit (Egress.hs:305-307)
        if (perSdu) {
          writeChunksYielding(protocolId, responder, payload, off, len, priority, null, lane);
        } else {
          writeChunksAtomic(protocolId, responder, payload, off, len, priority);
        }
        budget.chargeDirect(len + sduCount(len) * SduHeader.SIZE);
        return;
      }
    }
    if (perSdu) {
      writeChunksYielding(
          protocolId,
          responder,
          payload,
          off,
          len,
          priority,
          null,
          EgressLane.of(protocolId, responder));
    } else {
      writeChunksAtomic(protocolId, responder, payload, off, len, priority);
    }
  }

  /** How many SDUs a message of {@code len} payload bytes takes (an empty message is one). */
  private static int sduCount(int len) {
    return Math.max(1, (len + MAX_SDU_PAYLOAD - 1) / MAX_SDU_PAYLOAD);
  }

  /**
   * HIGH path: one egress hold for every chunk of the message (unchanged from before Track A.2).
   */
  private void writeChunksAtomic(
      int protocolId, boolean responder, byte[] payload, int off, int len, EgressPriority priority) {
    EgressMeter meter = egressMeter;
    long gateStart = meter == null ? 0L : System.nanoTime();
    egress.begin(priority);
    long gateWait = meter == null ? 0L : System.nanoTime() - gateStart;
    // One deadline spans the whole multi-chunk message: the per-chunk watchdog alone lets a peer
    // that drains one frame per window hold the HIGH egress slot for chunks x window.
    ScheduledFuture<?> messageWatchdog = null;
    int chunks = (len + MAX_SDU_PAYLOAD - 1) / MAX_SDU_PAYLOAD;
    // Single-SDU writes (and the untimed path) never arm the watchdog, so they need no flag.
    AtomicBoolean messageSettled =
        (writeTimeoutMillis > 0 && chunks > 1) ? new AtomicBoolean(false) : null;
    if (writeTimeoutMillis > 0 && chunks > 1) {
      long budget =
          writeTimeoutMillis
              + (long) chunks * Math.max(1L, writeTimeoutMillis / DRAIN_ALLOWANCE_DIV);
      messageWatchdog =
          WRITE_WATCHDOG.schedule(
              () -> {
                if (messageSettled.compareAndSet(false, true)) {
                  closedLocally = true;
                  bearer.close(); // message exceeded its drain budget: peer dribbling
                }
              },
              budget,
              TimeUnit.MILLISECONDS);
    }
    try {
      int pos = off;
      int remaining = len;
      do {
        int chunk = Math.min(remaining, MAX_SDU_PAYLOAD);
        writeFramedChunk(protocolId, responder, payload, pos, chunk);
        pos += chunk;
        remaining -= chunk;
      } while (remaining > 0);
      if (meter != null) {
        meter.record(
            egressTierNow(),
            EgressLane.of(protocolId, responder),
            protocolId,
            len + (long) Math.max(1, chunks) * SduHeader.SIZE,
            gateWait,
            0L,
            true);
      }
    } finally {
      if (messageSettled != null && messageSettled.compareAndSet(false, true)) {
        messageWatchdog.cancel(false);
      }
      egress.end();
    }
  }

  /**
   * A multi-chunk HIGH message may take the write timeout plus this fraction of it per chunk (1/60:
   * one second per 12 KiB chunk at the 60 s default, a minimum drain rate of about 12 KiB/s).
   */
  private static final int DRAIN_ALLOWANCE_DIV = 60;

  /**
   * LOW path (Track A.2): a fresh egress hold per chunk, so a waiting HIGH can jump in between.
   *
   * <p>NET-7: the per-chunk watchdog alone is not a message bound — a peer draining one 12 KiB
   * chunk just inside each 60 s window stretches a multi-megabyte LOW reply across {@code chunks ×
   * window} while pinning the responder thread and the outbound buffer. So the LOW path carries the
   * same whole-message drain deadline as {@link #writeChunksAtomic}: one watchdog spans all chunks
   * and closes the connection on expiry. Yielding is unaffected (the deadline only fires on
   * expiry); a HIGH writer still jumps in between chunks.
   */
  private void writeChunksYielding(
      int protocolId,
      boolean responder,
      byte[] payload,
      int off,
      int len,
      EgressPriority gatePriority,
      EgressBudget.Connection nodeBudget,
      EgressLane lane) {
    int chunks = (len + MAX_SDU_PAYLOAD - 1) / MAX_SDU_PAYLOAD;
    // As above: no watchdog, no flag.
    AtomicBoolean messageSettled =
        (writeTimeoutMillis > 0 && chunks > 1) ? new AtomicBoolean(false) : null;
    // T19: nanos parked in egress.begin(LOW) behind our own HIGH writers — both completed waits
    // (gateWaitNanos) and an in-progress park (gateParkStartNanos). Time parked on the local
    // priority gate is scheduling contention, NOT peer stall, so the watchdog credits both.
    record GateParkCredit(long waitNanos, long parkStartNanos) {}
    AtomicReference<GateParkCredit> gateCredit = new AtomicReference<>(new GateParkCredit(0L, 0L));
    AtomicReference<ScheduledFuture<?>> watchRef = new AtomicReference<>();
    if (writeTimeoutMillis > 0 && chunks > 1) {
      long budget =
          writeTimeoutMillis
              + (long) chunks * Math.max(1L, writeTimeoutMillis / DRAIN_ALLOWANCE_DIV);
      Runnable drainCheck =
          new Runnable() {
            @Override
            public void run() {
              long now = System.nanoTime();
              GateParkCredit prev =
                  gateCredit.getAndUpdate(
                      cur -> new GateParkCredit(0L, cur.parkStartNanos() > 0 ? now : 0L));
              long creditNanos =
                  prev.waitNanos()
                      + (prev.parkStartNanos() > 0
                          ? Math.max(1L, now - prev.parkStartNanos())
                          : 0L);
              if (creditNanos > 0 && !messageSettled.get()) {
                ScheduledFuture<?> next =
                    WRITE_WATCHDOG.schedule(
                        this,
                        Math.max(1L, TimeUnit.NANOSECONDS.toMillis(creditNanos)),
                        TimeUnit.MILLISECONDS);
                watchRef.set(next);
                if (messageSettled.get()) {
                  next.cancel(false);
                }
                return;
              }
              if (messageSettled.compareAndSet(false, true)) {
                closedLocally = true;
                bearer.close(); // message exceeded its drain budget: peer dribbling
              }
            }
          };
      watchRef.set(WRITE_WATCHDOG.schedule(drainCheck, budget, TimeUnit.MILLISECONDS));
    }
    try {
      int pos = off;
      int remaining = len;
      do {
        int chunk = Math.min(remaining, MAX_SDU_PAYLOAD);
        long parkAt = System.nanoTime();
        gateCredit.updateAndGet(cur -> new GateParkCredit(cur.waitNanos(), parkAt));
        // A wait for the node budget is scheduling, not a peer stall: it sits inside the parked
        // window the drain watchdog credits, like the wait at our own gate (T19).
        long budgetWait = 0L;
        if (nodeBudget != null) {
          budgetWait =
              lane == EgressLane.SLICE
                  ? nodeBudget.awaitSlice(protocolId, chunk + SduHeader.SIZE)
                  : nodeBudget.awaitScheduled(protocolId, chunk + SduHeader.SIZE);
        }
        long gateAt = nodeBudget == null ? parkAt : System.nanoTime();
        egress.begin(gatePriority);
        long unparkAt = System.nanoTime();
        gateCredit.updateAndGet(
            cur -> {
              long waited =
                  cur.parkStartNanos() > 0 ? Math.max(0L, unparkAt - cur.parkStartNanos()) : 0L;
              return new GateParkCredit(cur.waitNanos() + waited, 0L);
            });
        try {
          writeFramedChunk(protocolId, responder, payload, pos, chunk);
        } finally {
          egress.end();
        }
        EgressMeter meter = egressMeter;
        if (meter != null) {
          meter.record(
              nodeBudget != null ? nodeBudget.lastTierNumber() : egressTierNow(),
              lane,
              protocolId,
              chunk + SduHeader.SIZE,
              unparkAt - gateAt,
              budgetWait,
              false);
        }
        pos += chunk;
        remaining -= chunk;
      } while (remaining > 0);
    } finally {
      if (messageSettled != null && messageSettled.compareAndSet(false, true)) {
        ScheduledFuture<?> active = watchRef.get();
        if (active != null) {
          active.cancel(false);
        }
      }
    }
  }

  /**
   * Frame one SDU chunk (header + payload slice) and write it under the write-deadline watchdog.
   */
  private void writeFramedChunk(
      int protocolId, boolean responder, byte[] payload, int pos, int chunk) {
    int timestamp = (int) ((System.nanoTime() / 1000L) & 0xFFFF_FFFFL);
    // PERF: encode into the shared egress frame (held under begin..end) instead of allocating one
    // array per SDU chunk; the framed bytes on the wire are unchanged. The shared frame already
    // covers a full-size chunk (header + MAX_SDU_PAYLOAD), so no per-chunk frame is allocated.
    SduHeader.encodeInto(egressFrame, 0, timestamp, protocolId, responder, chunk);
    if (chunk > 0) {
      System.arraycopy(payload, pos, egressFrame, SduHeader.SIZE, chunk);
    }
    writeWithDeadline(egressFrame, SduHeader.SIZE + chunk);
  }

  /**
   * Write the fully-framed message to the bearer under a deadline (MUX-W1). Called only while the
   * caller holds the priority-aware egress slot. A per-write watchdog (a cheap virtual thread)
   * closes the bearer if the write does not complete within {@link #writeTimeoutMillis}, unblocking
   * a write stuck on a non-draining peer (it then throws) and tearing the connection down. The
   * watchdog is cancelled the instant the write settles; the {@link AtomicBoolean} makes that
   * cancel race-free — whichever of the writer and the watchdog flips it first wins, so a write
   * that finishes at the deadline is never closed out from under a healthy connection.
   */
  private void writeWithDeadline(byte[] bytes, int length) {
    if (writeTimeoutMillis <= 0) {
      bearer.writeFully(bytes, 0, length); // watchdog disabled: prior blocking behaviour
      return;
    }
    AtomicBoolean settled = new AtomicBoolean(false);
    ScheduledFuture<?> watchdog =
        WRITE_WATCHDOG.schedule(
            () -> {
              if (settled.compareAndSet(false, true)) {
                closedLocally = true; // our teardown (peer not draining), not a peer reset
                bearer.close(); // deadline exceeded: peer not draining — tear the bearer down
              }
            },
            writeTimeoutMillis,
            TimeUnit.MILLISECONDS);
    try {
      bearer.writeFully(bytes, 0, length);
    } finally {
      if (settled.compareAndSet(false, true)) {
        watchdog.cancel(false); // the write settled first — cancel the (un-fired) watchdog
      }
      // else: the watchdog already fired and closed the bearer; writeFully threw.
    }
  }

  @Override
  public void close() {
    running = false;
    closed = true;
    cancelIdleTimeout();
    closedLocally =
        true; // we initiated this — distinguishes our churn from a peer reset in the log
    // Wake any egress writer parked on the priority gate so it fails fast rather than hanging on a
    // bearer we are tearing down.
    egress.shutdown();
    closeEgressConnection();
    try {
      bearer.close();
    } catch (RuntimeException ignored) {
      // best-effort
    }
    // NET-1: retract this connection's contribution from the node-wide budget (if any),
    // so a dead connection stops counting against the survivors. The ingress loop's
    // termination and close() race here under sharedLock: exactly one of them observes the
    // nonzero contribution and withdraws it.
    MuxIngressBudget sharedOnClose = sharedIngress;
    if (sharedOnClose != null) {
      synchronized (sharedLock) {
        if (sharedReported != 0) {
          sharedOnClose.withdraw(sharedReported);
          sharedReported = 0;
        }
      }
    }
    channels.values().forEach(MuxChannel::closeChannel);
    failIngressWatch();
  }
}
