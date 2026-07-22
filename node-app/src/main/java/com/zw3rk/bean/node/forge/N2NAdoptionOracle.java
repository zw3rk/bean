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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.relay.RelayFleetHealthMain;
import com.zw3rk.bean.node.relay.RelayFleetHealthMain.HealthRow;
import com.zw3rk.bean.node.relay.RelayFleetHealthMain.Target;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * A <b>wire-native adoption oracle</b>: a third {@link ForgeAdoptionOracle} implementation
 * (alongside Koios / KleioScan / the sentry fleet) that answers "did the network adopt the block we
 * forged?" purely over the <b>N2N ChainSync</b> protocol — <em>no external indexer at all</em>.
 *
 * <p><b>Why the wire can answer this.</b> ChainSync {@code MsgFindIntersect} is a
 * point-<em>membership</em> query: offer a peer the forged block's own point {@code [slot, hash]}
 * and it replies {@code IntersectFound} iff that block is on its <em>selected</em> chain, else
 * {@code IntersectNotFound} — and the reply always carries the peer's tip {@link
 * com.zw3rk.bean.network.protocols.Tip}, so we also learn how deep the block is buried. This
 * is the exact primitive {@link com.zw3rk.bean.node.relay.RelayHealthCheck} already uses to
 * ask "does this relay carry our tip?"; here we offer the <em>forged block's</em> point instead of
 * our tip, reusing {@link RelayFleetHealthMain#probe} verbatim (handshake + one findIntersect) so
 * there is no new networking code. Adoption is a membership test, unlike {@code diverge}'s backward
 * walk which the wire cannot serve.
 *
 * <p><b>More authoritative than an indexer, not less.</b> Koios/KleioScan read a lagging
 * projection; this asks live consensus nodes what their <em>current selected chain</em> is, in real
 * time, works on leios where KleioScan is flaky, and — unlike our own {@code ChainDb} — is not the
 * biased, fork-prone source we are trying to escape (a stranded producer's own view says its
 * private fork is canonical; the network's does not).
 *
 * <p><b>Trust model: honest-majority-of-the-peer-set.</b> A single peer can lie or be on its own
 * fork, so a verdict is a <b>quorum</b> over independent peers (bean's follow peers + the IOG
 * upstream). {@link #classify} enforces the {@link AdoptionStatus} <b>asymmetric fail-soft</b>
 * contract — <em>never</em> a false {@code ORPHANED}:
 *
 * <ul>
 *   <li>{@code ADOPTED} — a majority of reachable peers hold the block <em>buried</em> at least
 *       {@code minConfirmations} deep (tipBlockNo − blockNo ≥ minConfirmations).
 *   <li>{@code ORPHANED} — a majority of reachable peers have moved at least {@code orphanGap}
 *       blocks <em>past</em> the block's height <em>without</em> it, <b>and not a single reachable
 *       peer still holds it</b> (one holder vetoes the orphan verdict). A not-found only counts as
 *       orphan-evidence when the block is within {@code orphanMaxDepth} of that peer's tip — beyond
 *       that a not-found is uninformative (a <b>windowed / non-archival</b> peer such as bean's own
 *       relay simply does not retain blocks that deep, and a block deeper than {@code k} cannot be
 *       orphaned anyway — it is immutable), so it must never be read as an orphan.
 *   <li>{@code UNKNOWN} — everything else: split votes, found-but-shallow (settle window not yet
 *       passed), not-found-but-not-yet-past (the block simply has not propagated to that peer),
 *       not-found-but-too-deep (a possibly-windowed peer's uninformative miss), or fewer than
 *       {@code minReachable} witnesses answered.
 * </ul>
 *
 * <p><b>Use full-history peers.</b> A windowed peer can confirm {@code ADOPTED} for a recent block
 * (its found is positive evidence) but cannot testify to an orphan for a block below its window;
 * the {@code orphanMaxDepth} guard keeps such a peer from ever manufacturing a false orphan. The
 * default quorum is therefore the full-history IOG upstream, and operator-supplied {@code --peer}s
 * should be full-history nodes (real SPO relays), not bean's own windowed relay.
 *
 * <p><b>Driven by the same {@link ForgeAdoptionAuthoritative#refresh} join</b> as every other
 * oracle: it is only asked about blocks already past the slot-settle window and not yet terminal,
 * so the per-run cost is the small recent tail, not the whole history. Per {@link #verdict} the
 * peers are probed <b>concurrently</b> on virtual threads; the pure {@link #classify} does the
 * aggregation. Stateless and thread-safe.
 */
public final class N2NAdoptionOracle implements ForgeAdoptionOracle {

  /** Default depth (confirmations) a peer must have on top of the block to vote {@code ADOPTED}. */
  public static final int DEFAULT_MIN_CONFIRMATIONS = 3;

  /**
   * Default blocks a peer must be past the block's height (without it) to vote {@code ORPHANED}.
   */
  public static final long DEFAULT_ORPHAN_GAP = 3;

  /** Default minimum number of reachable peers that must answer for any non-UNKNOWN verdict. */
  public static final int DEFAULT_MIN_REACHABLE = 1;

  /**
   * Default max depth (peerTip − blockNo) at which a peer's not-found still counts as orphan
   * evidence — the Cardano security parameter {@code k}. Nothing deeper than {@code k} can be
   * orphaned (it is immutable), and a windowed peer may simply not retain it, so a deeper not-found
   * is uninformative and never an orphan vote. Full-history peers still testify to ADOPTED at any
   * depth (found is unbounded); only the ORPHANED side is bounded, and real orphans are always
   * shallow, so this rejects no genuine orphan.
   */
  public static final long DEFAULT_ORPHAN_MAX_DEPTH = 2160;

  /** Default per-peer probe timeout. */
  public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(6);

  /**
   * One peer's answer to "is block H on your chain?". {@code carriesBlock} is the {@code
   * IntersectFound}-at-the-offered-point signal; {@code peerTipBlockNo} is that peer's tip height
   * ({@code -1} when unknown/unreachable), used for the depth and orphan-gap tests.
   */
  public record PeerObservation(boolean reachable, boolean carriesBlock, long peerTipBlockNo) {}

  /**
   * The injectable probe seam: ask one peer whether it holds the given block point. Production
   * wires this to {@link RelayFleetHealthMain#probe}; tests supply canned observations with no I/O.
   */
  @FunctionalInterface
  public interface Prober {
    PeerObservation observe(Target peer, Point blockPoint);
  }

  private final List<Target> peers;
  private final Map<Long, Long> blockNoToSlot;
  private final Prober prober;
  private final int minConfirmations;
  private final long orphanGap;
  private final long orphanMaxDepth;
  private final int minReachable;

  public N2NAdoptionOracle(
      List<Target> peers,
      Map<Long, Long> blockNoToSlot,
      Prober prober,
      int minConfirmations,
      long orphanGap,
      long orphanMaxDepth,
      int minReachable) {
    this.peers = List.copyOf(Objects.requireNonNull(peers, "peers"));
    this.blockNoToSlot = Map.copyOf(Objects.requireNonNull(blockNoToSlot, "blockNoToSlot"));
    this.prober = Objects.requireNonNull(prober, "prober");
    this.minConfirmations = minConfirmations;
    this.orphanGap = orphanGap;
    this.orphanMaxDepth = orphanMaxDepth;
    this.minReachable = minReachable;
  }

  @Override
  public AdoptionStatus verdict(long blockNo, String forgedHashHex) {
    // Fail-soft on any input we cannot turn into a wire query (never a false ORPHANED).
    if (forgedHashHex == null || forgedHashHex.isBlank()) {
      return AdoptionStatus.UNKNOWN;
    }
    Long slot = blockNoToSlot.get(blockNo);
    if (slot == null) {
      // No slot for this blockNo — a Point is [slot, hash], so we cannot ask the wire. Surface the
      // ambiguity honestly rather than guess.
      return AdoptionStatus.UNKNOWN;
    }
    byte[] hash;
    try {
      String hex = forgedHashHex.trim();
      if (hex.startsWith("0x") || hex.startsWith("0X")) {
        hex = hex.substring(2);
      }
      hash = HexFormat.of().parseHex(hex);
    } catch (RuntimeException e) {
      return AdoptionStatus.UNKNOWN;
    }
    Point point = Point.at(slot, hash);
    List<PeerObservation> observations = probeAll(point);
    return classify(
        blockNo, observations, minConfirmations, orphanGap, orphanMaxDepth, minReachable);
  }

  /** An observation for a peer we could not reach (probe threw, timed out, or was interrupted). */
  private static final PeerObservation UNREACHABLE = new PeerObservation(false, false, -1);

  /** Probe every peer concurrently on virtual threads; any failure resolves to unreachable. */
  private List<PeerObservation> probeAll(Point point) {
    List<PeerObservation> out = new ArrayList<>(peers.size());
    try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<PeerObservation>> futures = new ArrayList<>(peers.size());
      for (Target peer : peers) {
        futures.add(
            exec.submit(
                () -> {
                  try {
                    return prober.observe(peer, point);
                  } catch (RuntimeException e) {
                    return UNREACHABLE;
                  }
                }));
      }
      for (Future<PeerObservation> f : futures) {
        try {
          out.add(f.get());
        } catch (ExecutionException e) {
          out.add(UNREACHABLE);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          out.add(UNREACHABLE);
        }
      }
    }
    return out;
  }

  /**
   * The pure quorum aggregation. See the class Javadoc for the ADOPTED / ORPHANED / UNKNOWN rules.
   * Package-visible for direct unit testing without any network.
   *
   * @param blockNo the height of the block whose fate we are deciding
   * @param observations one entry per peer probed (reachable or not)
   * @param minConfirmations depth a peer must have on top of the block to count it ADOPTED
   * @param orphanGap blocks a peer must be past the block's height (without it) to count it
   *     orphaned
   * @param orphanMaxDepth max depth (peerTip − blockNo) at which a not-found still counts as orphan
   *     evidence — beyond it a possibly-windowed peer's miss is uninformative (never an orphan)
   * @param minReachable minimum reachable witnesses required for any non-UNKNOWN verdict
   */
  public static AdoptionStatus classify(
      long blockNo,
      List<PeerObservation> observations,
      int minConfirmations,
      long orphanGap,
      long orphanMaxDepth,
      int minReachable) {
    List<PeerObservation> reachable =
        observations.stream().filter(PeerObservation::reachable).toList();
    if (reachable.size() < Math.max(1, minReachable)) {
      return AdoptionStatus.UNKNOWN; // not enough witnesses to conclude anything
    }
    int majority = reachable.size() / 2 + 1;

    boolean anyHolds = reachable.stream().anyMatch(PeerObservation::carriesBlock);
    long adoptedVotes =
        reachable.stream()
            .filter(o -> o.carriesBlock() && o.peerTipBlockNo() - blockNo >= minConfirmations)
            .count();
    // A not-found is orphan evidence only when the peer is past the height AND the block is within
    // orphanMaxDepth of its tip — deeper, a windowed peer simply may not retain it (and nothing
    // past k can be orphaned anyway), so the miss is uninformative, never a vote.
    long orphanVotes =
        reachable.stream()
            .filter(
                o ->
                    !o.carriesBlock()
                        && o.peerTipBlockNo() >= blockNo + orphanGap
                        && o.peerTipBlockNo() - blockNo <= orphanMaxDepth)
            .count();

    if (adoptedVotes >= majority) {
      return AdoptionStatus.ADOPTED;
    }
    // ORPHANED is the dangerous verdict — require a majority moved-past AND that NOT ONE reachable
    // peer still holds the block. A lone holder is enough to fall back to UNKNOWN (fail-soft).
    if (!anyHolds && orphanVotes >= majority) {
      return AdoptionStatus.ORPHANED;
    }
    return AdoptionStatus.UNKNOWN;
  }

  // -------------------------------------------------------------------------------------- //
  // Production wiring: the real prober over N2N (handshake + one findIntersect per peer).   //
  // -------------------------------------------------------------------------------------- //

  /**
   * A production {@link Prober} that offers the block point to each peer over N2N and reads the
   * {@code IntersectFound}/{@code NotFound} membership answer + the peer's tip. Reuses {@link
   * RelayFleetHealthMain#probe} unchanged: passing the forged block's point as the "our tip"
   * argument turns {@code carriesOurChain} into "peer holds this block".
   */
  public static Prober wireProber(Duration timeout) {
    return (peer, point) -> {
      HealthRow row =
          RelayFleetHealthMain.probe(
              "adopt:" + peer.host() + ":" + peer.port(), peer, point, timeout);
      return new PeerObservation(row.reachable(), row.carriesOurChain(), row.tipBlockNo());
    };
  }
}
