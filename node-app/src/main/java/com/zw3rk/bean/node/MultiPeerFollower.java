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

import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Stage E: follow several peers at once, run bean's own Praos fork choice across all their
 * candidate chains, and adopt the best — never trusting any single peer (the multi-peer realisation
 * of D1). Each peer runs its own ChainSync on a virtual thread, maintaining a {@link
 * CandidateFragment} in a shared {@link CandidateRegistry}; after any candidate change a single
 * <em>synchronized</em> selection pass folds the {@link MultiPeerSelection} over every peer's tip
 * and, if a candidate beats our chain, fetches that branch's bodies from the peer that has them and
 * reorgs (B2).
 *
 * <p>Peer lifecycle (E4): a peer that serves an invalid/non-linking header or a fork deeper than
 * {@code k} is banned (its candidate dropped, no reconnect); a clean disconnect reconnects with
 * backoff; the registry bounds the concurrent peer count. Confining the decision to one monitor
 * (the selection pass) avoids races between peers racing to switch the shared chain.
 *
 * <p>The socket details sit behind {@link PeerSession} / {@link PeerSessionFactory} so the
 * orchestration (fragment maintenance, selection, ban/reconnect) is testable with a scripted peer;
 * {@link #tcpFactory} is the live mux-backed factory. The single-peer {@link NodeFollower} stays
 * the default follow path until this is proven on a live multi-peer soak (Stage F3, owner-gated).
 */
public final class MultiPeerFollower {

  /** One peer's ChainSync + BlockFetch, abstracted from the mux for testability. */
  public interface PeerSession extends AutoCloseable {
    ChainSyncMessage findIntersect(List<Point> points);

    ChainSyncMessage requestNext();

    /** Fetch one block's raw bytes by point, or empty if the peer cannot serve it. */
    Optional<byte[]> fetch(Point point);

    @Override
    void close();
  }

  /** Opens a {@link PeerSession} to a peer address (host:port). */
  public interface PeerSessionFactory {
    PeerSession connect(String peerAddress);
  }

  /**
   * The live mux-backed factory: connect TCP to {@code host:port}, negotiate the N2N handshake, and
   * expose ChainSync + BlockFetch over the mux. (Glue over the same setup {@code NodeFollower}
   * uses; exercised by the live soak, not unit tests.)
   */
  public static PeerSessionFactory tcpFactory(long networkMagic) {
    return address -> {
      int colon = address.lastIndexOf(':');
      String host = address.substring(0, colon);
      int port = Integer.parseInt(address.substring(colon + 1));
      Mux mux = Mux.connectTcp(host, port, 10_000);
      HandshakeResult handshake =
          HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), networkMagic);
      if (!(handshake instanceof HandshakeResult.Accepted)) {
        mux.close();
        throw new ProtocolException("handshake refused by " + address + ": " + handshake);
      }
      ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      BlockFetchClient blockFetch = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
      return new PeerSession() {
        @Override
        public ChainSyncMessage findIntersect(List<Point> points) {
          return chainSync.findIntersect(points);
        }

        @Override
        public ChainSyncMessage requestNext() {
          return chainSync.requestNext();
        }

        @Override
        public Optional<byte[]> fetch(Point point) {
          List<byte[]> blocks = blockFetch.fetchRange(point, point);
          return blocks.isEmpty() ? Optional.empty() : Optional.of(blocks.get(0));
        }

        @Override
        public void close() {
          mux.close();
        }
      };
    };
  }

  /** A {@link SelectView} any real candidate beats — our tip before any local chain exists. */
  private static final SelectView GENESIS_FLOOR =
      new SelectView(-1L, -1L, new byte[0], -1L, new byte[0]);

  /** One peer's candidate fragment paired with its private, rollback-able header validator. */
  private record PeerState(CandidateFragment fragment, PeerHeaderValidator validator) {}

  private final ChainDb chainDb;
  private final ReorgCoordinator coordinator;
  private final MultiPeerSelection selection;
  private final Supplier<PeerHeaderValidator> validatorFactory;
  private final CandidateRegistry registry;
  private final PeerSessionFactory factory;
  private final Point fallbackStart;
  private final long reconnectBackoffMillis;
  private final Map<String, PeerSession> sessions = new ConcurrentHashMap<>();
  private final Object selectionMonitor = new Object();
  private long adopted; // guarded by selectionMonitor; for throttled progress logging

  /**
   * @param validatorFactory builds a fresh per-peer {@link PeerHeaderValidator} (each peer evolves
   *     its own nonce/opcert state along its candidate chain — see that class).
   * @param fallbackStart where to begin when our chain store is empty — the snapshot point (the
   *     validators are seeded at the snapshot epoch, so following must begin there, not at origin).
   */
  public MultiPeerFollower(
      ChainDb chainDb,
      ReorgCoordinator coordinator,
      MultiPeerSelection selection,
      Supplier<PeerHeaderValidator> validatorFactory,
      int maxPeers,
      PeerSessionFactory factory,
      Point fallbackStart,
      long reconnectBackoffMillis) {
    this.chainDb = chainDb;
    this.coordinator = coordinator;
    this.selection = selection;
    this.validatorFactory = validatorFactory;
    this.registry = new CandidateRegistry(maxPeers);
    this.factory = factory;
    this.fallbackStart = fallbackStart;
    this.reconnectBackoffMillis = reconnectBackoffMillis;
  }

  /** The peer/candidate registry (for inspection + tests). */
  CandidateRegistry registry() {
    return registry;
  }

  /** Run the follow against the configured {@code peers} until {@code running} goes false. */
  public void follow(List<String> peers, BooleanSupplier running) {
    List<Thread> threads = new ArrayList<>();
    for (String peer : peers) {
      threads.add(Thread.ofVirtual().name("peer-" + peer).start(() -> runPeer(peer, running)));
    }
    for (Thread t : threads) {
      try {
        t.join();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  /** One peer's connect → intersect → follow → reconnect loop. Package-visible for testing. */
  void runPeer(String peer, BooleanSupplier running) {
    while (running.getAsBoolean() && !registry.isBanned(peer)) {
      try (PeerSession session = factory.connect(peer)) {
        sessions.put(peer, session);
        PeerState state = openFragment(peer, session);
        if (state == null) {
          return; // could not register (banned or at the bound)
        }
        boolean cursorPositioned = false;
        while (running.getAsBoolean() && !registry.isBanned(peer)) {
          if (!handle(peer, session, state, session.requestNext(), cursorPositioned)) {
            break; // Done / re-intersect / banned → leave the inner loop (reconnect or stop)
          }
          cursorPositioned = true;
        }
      } catch (RuntimeException disconnect) {
        if (!running.getAsBoolean()) {
          return;
        }
      } finally {
        sessions.remove(peer);
      }
      if (registry.isBanned(peer)) {
        return; // never reconnect to a banned peer
      }
      sleep(reconnectBackoffMillis);
    }
  }

  /**
   * findIntersect at our tip, build a fresh per-peer validator fast-forwarded to that anchor, and
   * register a fragment verified by it. Returns {@code null} if registration is refused.
   */
  private PeerState openFragment(String peer, PeerSession session) {
    // Begin at our chain-store tip, or — when the store is empty — the snapshot point (never
    // origin:
    // the validators are seeded at the snapshot epoch, so headers from earlier epochs could not be
    // validated and we would walk the whole chain pointlessly). resumeStart mirrors the single-peer
    // follow (the earlier of the store tip and the snapshot/overlay point).
    Point chainDbTip = chainDb.tip().map(b -> Point.at(b.slotNo(), b.hash())).orElse(null);
    Point start = NodeFollower.resumeStart(chainDbTip, fallbackStart);
    ChainSyncMessage intersect = session.findIntersect(List.of(start));
    byte[] anchor =
        intersect instanceof ChainSyncMessage.IntersectFound found && !found.point().isOrigin()
            ? found.point().hash()
            : new byte[0];
    PeerHeaderValidator validator = validatorFactory.get();
    fastForwardToAnchor(validator, anchor);
    CandidateFragment fragment = new CandidateFragment(anchor, validator, 2160);
    if (!registry.register(peer, fragment)) {
      return null;
    }
    System.out.printf("[multipeer] peer %s connected; following from %s%n", peer, start);
    return new PeerState(fragment, validator);
  }

  /**
   * Evolve a fresh validator (seeded at the snapshot) through the on-chain headers up to {@code
   * anchorHash} so its nonce/opcert state is current at the fragment's anchor before it validates
   * the candidate suffix. No-op when the anchor is our chain's start (the snapshot point itself,
   * which is not a stored block) — the seed state is already correct there. Costs one walk of the
   * settled chain per peer connect; a shared tip-nonce cache is the future optimisation.
   */
  private void fastForwardToAnchor(PeerHeaderValidator validator, byte[] anchorHash) {
    if (anchorHash.length == 0 || chainDb.get(anchorHash).isEmpty()) {
      return;
    }
    List<BlockHeader> trusted = new ArrayList<>();
    Optional<StoredBlock> cur = chainDb.next(null);
    while (cur.isPresent()) {
      StoredBlock b = cur.get();
      trusted.add(BlockHeader.decode(b.header()));
      if (Arrays.equals(b.hash(), anchorHash)) {
        break;
      }
      cur = chainDb.next(b.hash());
    }
    validator.fastForwardThrough(trusted);
  }

  /**
   * Handle one ChainSync message for a peer: maintain its fragment, then (on a forward) run the
   * cross-peer selection. Returns {@code false} when the inner loop should end (Done, re-intersect,
   * or the peer was banned).
   */
  private boolean handle(
      String peer,
      PeerSession session,
      PeerState state,
      ChainSyncMessage message,
      boolean cursorPositioned) {
    switch (message) {
      case ChainSyncMessage.AwaitReply ignored -> {
        return true; // at the peer's tip; keep waiting
      }
      case ChainSyncMessage.Done ignored -> {
        return false; // reconnect
      }
      case ChainSyncMessage.IntersectFound ignored -> {
        return true;
      }
      case ChainSyncMessage.IntersectNotFound ignored -> {
        return false; // re-open from origin on reconnect
      }
      case ChainSyncMessage.RollForward rollForward -> {
        BlockHeader header = BlockHeader.decode(rollForward.header());
        if (!header.isConway()) {
          return true; // skip legacy eras
        }
        // The fragment's verifier IS this peer's validator, so a successful extend has already
        // enforce-validated the header and evolved the validator's nonce/opcert state.
        if (!state.fragment().extend(header)) {
          registry.ban(peer); // invalid / non-linking header
          System.err.printf(
              "[multipeer] peer %s BANNED — invalid/non-linking header at slot %d%n",
              peer, header.slot());
          return false;
        }
        selectAndMaybeSwitch();
        return true;
      }
      case ChainSyncMessage.RollBackward rollBackward -> {
        if (cursorPositioned && !rollBackward.point().isOrigin()) {
          if (!state.fragment().rollback(rollBackward.point().hash())) {
            return false; // below the anchor → re-intersect on reconnect
          }
          // Rewind the validator's nonce/opcert state in lock-step with the fragment.
          state.validator().rollbackTo(rollBackward.point().slotNo());
        }
        return true;
      }
    }
  }

  /**
   * The single cross-peer decision: pick the best candidate over all peers, and if it beats our
   * chain, fetch its branch from that peer and reorg. Synchronized so only one switch happens at a
   * time (peers maintain fragments concurrently; the chain mutates serially).
   */
  void selectAndMaybeSwitch() {
    synchronized (selectionMonitor) {
      SelectView ourTip = chainDbTipView().orElse(GENESIS_FLOOR);
      Optional<String> winner = selection.bestPeer(ourTip, registry.candidateTips());
      if (winner.isEmpty()) {
        return; // our chain is preferred
      }
      String peer = winner.get();
      CandidateFragment fragment = registry.fragment(peer).orElse(null);
      PeerSession session = sessions.get(peer);
      if (fragment == null || session == null) {
        return; // the peer vanished mid-decision
      }
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(chainDb, coordinator, branchBuilderFor(session));
      ChainSelection.Outcome outcome = executor.execute(fragment.anchorHash(), fragment.headers());
      if (outcome == ChainSelection.Outcome.REJECTED_TOO_DEEP) {
        registry.ban(peer); // a >k fork honest Praos never requires
        System.err.printf("[multipeer] peer %s BANNED — fork deeper than k%n", peer);
      } else if (outcome == ChainSelection.Outcome.SWITCHED) {
        adopted++;
        if (adopted <= 3 || adopted % 500 == 0) {
          chainDb
              .tip()
              .ifPresent(
                  t ->
                      System.out.printf(
                          "[multipeer] adopted via %s → tip block %d at slot %d (%d total)%n",
                          peer, t.blockNo(), t.slotNo(), adopted));
        }
      }
    }
  }

  /** Fetch the suffix's bodies from this peer; empty if any block is unavailable. */
  private ChainDbReorgExecutor.BranchBuilder branchBuilderFor(PeerSession session) {
    return headers -> {
      List<ReorgCoordinator.ForkBlock> out = new ArrayList<>(headers.size());
      for (BlockHeader h : headers) {
        Optional<byte[]> body = session.fetch(Point.at(h.slot(), h.headerHash()));
        if (body.isEmpty()) {
          return Optional.empty();
        }
        // The ChainDb stores the ns8 era-tagged header (the form re-served to downstream clients
        // and
        // re-decoded for our tip's SelectView); the block identity hash stays over the bare Conway
        // header (h.headerHash()), so re-wrapping does not change linkage.
        ChainDb.Block stored =
            new ChainDb.Block(
                h.blockNo(),
                h.slot(),
                h.headerHash(),
                h.prevHash(),
                ns8Wrap(h.rawHeader()),
                body.get());
        out.add(
            new ReorgCoordinator.ForkBlock(
                stored, new LedgerPoint(h.slot(), h.headerHash()), body.get()));
      }
      return Optional.of(out);
    };
  }

  /** Re-wrap a bare Conway header as the ns8 era-tagged form {@code [eraIndex, #6.24(header)]}. */
  private static byte[] ns8Wrap(byte[] conwayHeader) {
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeCborInCbor(conwayHeader)
        .toByteArray();
  }

  private Optional<SelectView> chainDbTipView() {
    Optional<StoredBlock> tip = chainDb.tip();
    if (tip.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(SelectView.from(BlockHeader.decode(tip.get().header())));
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
