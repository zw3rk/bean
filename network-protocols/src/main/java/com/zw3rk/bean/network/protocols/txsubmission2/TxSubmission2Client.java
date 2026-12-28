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
package com.zw3rk.bean.network.protocols.txsubmission2;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.IntSupplier;

/**
 * Initiator side of TxSubmission2 — the tx <em>provider</em>: we offer our mempool to a peer that
 * pulls from it. Sends {@link TxSubmission2Message.Init} first, then answers each request the
 * consumer ({@link TxSubmission2Server}) drives: acknowledge the oldest announced txids, announce
 * up to {@code reqNo} fresh ones from the {@link TxProvider}, and serve the full transactions on
 * demand.
 *
 * <p>Per-peer state is the mempool cursor (how far we have announced) and a FIFO of
 * announced-but-unacknowledged entries (keyed by txid for {@code MsgRequestTxs} lookup). On a
 * blocking request with nothing to offer we <em>hold the reply open</em>, polling the mempool until
 * a transaction arrives (so a tx submitted after the peer is already waiting still diffuses) or the
 * connection closes. Run {@link #run} on its own (virtual) thread.
 */
public final class TxSubmission2Client {

  private static final System.Logger LOG = System.getLogger(TxSubmission2Client.class.getName());

  /**
   * Liveness re-check interval while holding a blocking reply open. This is NOT a latency-poll: a
   * tx accepted into the mempool wakes {@link TxProvider#awaitChange} at once (event-driven); the
   * timeout only bounds how often we re-check that the channel is still open while idle.
   */
  private static final java.time.Duration MEMPOOL_RECHECK = java.time.Duration.ofMillis(200);

  /**
   * The {@code [txsub]} diffusion trace — the operational signal for whether a relay is pulling our
   * mempool (used when diagnosing N2N diffusion). Low-volume (one line per request/reply, not
   * per-block), and ON by default to preserve that signal; silence it on a busy relay with {@code
   * -Dcardano.bean.txsub.trace=false}.
   */
  private static final boolean TXSUB_TRACE =
      !"false".equalsIgnoreCase(System.getProperty("cardano.bean.txsub.trace", "true"));

  // LF-8 (#187) diffusion diagnostics: when enabled, log the EXACT bytes + structural decode of
  // each
  // tx we hand off in a ReplyTxs — the diffused inner-tx hex, its CBOR arity (4 = Conway [body,
  // wits, is_valid, aux]; 3 = Dijkstra [body, wits, aux]), and the HardFork ERA ARM we tag it with.
  // This is the definitive confirmation that a Dijkstra-tip producer diffuses a 3-element tx under
  // the Dijkstra arm (7), not the Conway arm (6) — the pairing the network's GenTx decoder needs.
  // OFF by default (a reg tx is ~600 B of hex per pull); enable with -Dcardano.bean.txdiffuse.hex.
  private static final boolean DIFFUSE_HEX =
      "true".equalsIgnoreCase(System.getProperty("cardano.bean.txdiffuse.hex", "false"));

  private static void trace(String message) {
    if (TXSUB_TRACE) {
      LOG.log(System.Logger.Level.INFO, message);
    }
  }

  /**
   * The top-level CBOR array arity of a standalone tx (its {@code 0x8N} header), or {@code -1} when
   * it is not a small definite array — a standalone tx is always a 3/4-element array, so this reads
   * the low 5 bits of the first byte directly (no full decode). Diagnostics only; never throws.
   */
  private static int standaloneArity(byte[] tx) {
    return (tx.length > 0 && (tx[0] & 0xe0) == 0x80) ? (tx[0] & 0x1f) : -1;
  }

  /**
   * Maximum distinct txids a single {@code RequestTxs} may name (N2N-4). The consumer's in-flight
   * window is small ({@code TxSubmission2Server.MAX_UNACKED} = 10); a request far above that is a
   * protocol violation and a likely amplification attempt. 1024 is generous for any honest peer.
   */
  private static final int MAX_REQUEST_TXIDS = 1024;

  /**
   * Byte budget for one {@code ReplyTxs} (N2N-4) — bounds the amplification a hostile peer can
   * force.
   */
  private static final long MAX_REPLY_BYTES = 512L * 1024;

  /**
   * Maximum announced-but-unacknowledged entries we will hold for one peer (POOLCRY-2). The
   * consumer controls the in-flight window and must acknowledge as it pulls; a peer that keeps
   * requesting fresh txids without acking would otherwise grow {@code outstanding} without bound,
   * each entry pinning a full transaction's bytes. An honest consumer's window is tiny (bean's own
   * consumer uses 10), so 1024 is far above any legitimate exchange — exceeding it is a protocol
   * violation (or amplification attempt) and tears the connection down.
   */
  private static final int MAX_OUTSTANDING = 1024;

  /**
   * {@code ackNo}/{@code reqNo} are Word16 on the wire; a larger value is malformed (POOLCRY-2).
   */
  private static final int MAX_WORD16 = 0xFFFF;

  private final MuxChannel channel;
  private final TxProvider provider;
  // The HardFork era arm to tag diffused txids/txs with — the live tip era, so a peer past the
  // Conway→Dijkstra fork accepts what we diffuse (a Conway-tagged tx is rejected by a Dijkstra
  // ledger as an era mismatch). A supplier so it tracks the tip across the fork.
  private final IntSupplier eraIndex;
  private int cursor; // mempool index of the next entry to announce
  // announced-not-acknowledged entries keyed by (era, txid) for lookup, plus FIFO announce slots so
  // duplicate announcements of the same txid (e.g. re-admitted after a rollback) preserve exact
  // per-announcement acknowledgement accounting
  private final LinkedHashMap<TxKey, TxProvider.Entry> outstanding = new LinkedHashMap<>();

  /**
   * PERF-BYTES-4-2: a binary era-bound txid key (hex is formatted only in the two {@code
   * ProtocolException} messages).
   */
  private record TxKey(int era, byte[] bytes, int hash) {
    static TxKey of(int era, byte[] txId) {
      byte[] copy = txId.clone();
      return new TxKey(era, copy, 31 * era + Arrays.hashCode(copy));
    }

    /**
     * A lookup-only key over {@code txId} without cloning it. For read-only map lookups only; the
     * announce path (which retains keys) keeps using {@link #of}.
     */
    static TxKey wrap(int era, byte[] txId) {
      return new TxKey(era, txId, 31 * era + Arrays.hashCode(txId));
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof TxKey k && era == k.era && Arrays.equals(bytes, k.bytes);
    }

    @Override
    public int hashCode() {
      return hash;
    }
  }

  // NET4-2: one slot per announcement, in announce order: the txid plus its per-slot request
  // state (false = announced but not yet requested). Each announcement is servable at most once:
  // a RequestTxs for an unknown id, or for more copies of an id than are currently unrequested,
  // is a protocol violation. Head removal (ack) and tail state are O(1) on the deque — no array
  // shifting — and outstandingCounts drops the map entry in O(1) when the last slot for an id
  // leaves, instead of scanning the queue for a remaining occurrence.
  private final ArrayDeque<AnnouncementSlot> outstandingSlots = new ArrayDeque<>();
  private final HashMap<TxKey, Integer> outstandingCounts = new HashMap<>();
  // PERF-ALLOC-S3-02: per-txid queues of announced-but-unrequested slots, so markOneServed and ack
  // removal of unserved slots are O(1) per txid instead of an O(W) linear scan over
  // outstandingSlots. The deque for a txid holds its unrequested slots in announce order; both
  // serve (earliest unrequested) and ack (head removal in announce order) consume from the head.
  private final HashMap<TxKey, ArrayDeque<AnnouncementSlot>> unrequestedSlots = new HashMap<>();

  /** One announced-but-unacknowledged txid, with its per-announcement request state. */
  private static final class AnnouncementSlot {
    final TxKey txId;
    // HC80: the mempool index this announcement came from (the cursor value it was read at), so a
    // truncated reply can rewind a positional provider to exactly the first omitted entry.
    final int position;
    boolean served;

    AnnouncementSlot(TxKey txId, int position) {
      this.txId = txId;
      this.position = position;
    }
  }

  /** Diffuse with the Conway era arm (backward-compatible default; pre-fork chains). */
  public TxSubmission2Client(MuxChannel channel, TxProvider provider) {
    this(channel, provider, () -> TxSubmission2.CONWAY_ERA);
  }

  /**
   * Diffuse tagging txids/txs with {@code eraIndex} — the live tip era (Dijkstra after the fork).
   */
  public TxSubmission2Client(MuxChannel channel, TxProvider provider, IntSupplier eraIndex) {
    this.channel = channel;
    this.provider = provider;
    this.eraIndex = eraIndex;
  }

  /** Announce + serve our mempool until the peer is done or the channel closes. */
  public void run() {
    // TD-1 (#181): treat a MuxException from EITHER direction as "this peer's bearer/mux is gone"
    // and end only THIS peer's diffusion loop — never let it propagate and kill the tx-diffuse
    // thread. The receive side was already guarded; the three channel.send(...) calls (Init below,
    // ReplyTxIds in announce, ReplyTxs in serve) were not, so a bearer-WRITE failure — a peer's
    // link
    // flapping mid-write (e.g. the WG forwarder dropping) — escaped uncaught and killed diffusion.
    // On the single-peer (--target) follow that one thread IS the whole mempool-diffusion path, so
    // a
    // tx admitted over N2C then never reached the network. Every other peer runs its own run() on
    // its own thread and keeps being served. A deliberate ProtocolException teardown (POOLCRY-2
    // amplification guards) is NOT a MuxException and still propagates, as before.
    try {
      channel.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
      while (true) {
        TxSubmission2Message request = channel.receive(TxSubmission2::decode);
        switch (request) {
          case TxSubmission2Message.RequestTxIds r -> {
            if (!announce(r)) {
              return; // we answered Done
            }
          }
          case TxSubmission2Message.RequestTxs r -> serve(r);
          // The consumer never sends these to us: Init is ours to send, and ReplyTxIds /
          // ReplyTxs are client-agency answers the provider must never receive. A peer
          // sending them violates mini-protocol agency, so fail loudly with a
          // ProtocolException instead of silently dropping diffusion. Only the
          // MsgDone is not legal either in StIdle (CN13).
          case TxSubmission2Message.Init ignored -> {
            throw new ProtocolException("TxSubmission2 provider received Init (consumer agency)");
          }
          case TxSubmission2Message.ReplyTxIds ignored -> {
            throw new ProtocolException(
                "TxSubmission2 provider received ReplyTxIds (consumer agency)");
          }
          case TxSubmission2Message.ReplyTxs ignored -> {
            throw new ProtocolException(
                "TxSubmission2 provider received ReplyTxs (consumer agency)");
          }
          case TxSubmission2Message.Done ignored -> {
            // CN13: MsgDone decodes only in StTxIds StBlocking (client agency) — the consumer
            // cannot send it in StIdle, where the reference codec fails with "unexpected key"
            // (TxSubmission2/Codec.hs:437-438) and the connection goes down.
            throw new ProtocolException(
                "TxSubmission2 provider received MsgDone in StIdle (consumer has no Done)");
          }
        }
      }
    } catch (ProtocolException violation) {
      if (channel.mux() != null) {
        channel.mux().close();
      }
      throw violation;
    } catch (MuxException peerGone) {
      // The peer disconnected (receive) or its bearer write failed (send). Drop just this peer's
      // diffusion; log low-volume via the diffusion trace so a live relay can see the link end.
      trace("[txsub] peer link gone (" + peerGone.getMessage() + ") — ending diffusion to it");
    }
  }

  /** Acknowledge then announce; returns false when we answered {@code Done} (nothing left). */
  private boolean announce(TxSubmission2Message.RequestTxIds request) {
    // POOLCRY-2: ackNo/reqNo are Word16; an out-of-range value is malformed, not a huge request.
    if (request.ackNo() < 0
        || request.ackNo() > MAX_WORD16
        || request.reqNo() < 0
        || request.reqNo() > MAX_WORD16) {
      throw new ProtocolException(
          "RequestTxIds ack/req out of Word16 range: ack="
              + request.ackNo()
              + " req="
              + request.reqNo());
    }
    if ((request.blocking() && request.reqNo() == 0)
        || (!request.blocking() && request.reqNo() == 0 && request.ackNo() == 0)) {
      throw new ProtocolException(
          "TxSubmission2 peer sent invalid RequestTxIds(blocking="
              + request.blocking()
              + ", ackNo="
              + request.ackNo()
              + ", reqNo="
              + request.reqNo()
              + ")");
    }
    if (request.ackNo() > outstandingSlots.size()) {
      throw new ProtocolException(
          "TxSubmission2 peer acknowledged "
              + request.ackNo()
              + " txids with only "
              + outstandingSlots.size()
              + " outstanding");
    }
    for (int i = 0; i < request.ackNo(); i++) {
      AnnouncementSlot acked = outstandingSlots.removeFirst();
      // NET4-2: an acked announcement slot leaves the unacknowledged window; if it was never
      // requested its unrequested copy is gone with it (a served slot already left the per-txid
      // queue when it was served).
      if (!acked.served) {
        removeUnrequestedSlot(acked);
      }
      // The map entry lives while any announcement slot for the id remains (duplicate
      // announcements of the same txid preserve per-announcement accounting); the counts drop
      // it in O(1) when the last slot goes, instead of scanning the queue for a survivor.
      if (decOutstandingCount(acked.txId)) {
        outstanding.remove(acked.txId);
      }
    }
    if (request.blocking() && !outstandingSlots.isEmpty()) {
      throw new ProtocolException(
          "TxSubmission2 blocking request with "
              + outstandingSlots.size()
              + " unacknowledged txids");
    }
    if (!request.blocking() && outstandingSlots.isEmpty()) {
      throw new ProtocolException(
          "TxSubmission2 non-blocking request with empty unacknowledged queue");
    }
    if (outstandingSlots.size() + request.reqNo() > MAX_OUTSTANDING) {
      throw new ProtocolException(
          "TxSubmission2 peer requested "
              + request.reqNo()
              + " txids with "
              + outstandingSlots.size()
              + " already outstanding (max "
              + MAX_OUTSTANDING
              + ")");
    }
    List<TxProvider.Entry> fresh =
        request.reqNo() == 0 ? List.of() : provider.entriesFrom(cursor, request.reqNo());
    if (request.blocking() && fresh.isEmpty()) {
      // A blocking request means the peer will wait for a reply. Our mempool has nothing new, so
      // hold the reply open — the protocol-correct behavior — polling until a transaction arrives
      // (e.g. one submitted over N2C) or the connection closes. Ending with Done here would mean a
      // tx submitted later on this same connection is never announced (no diffusion).
      // PERF-ALLOC-4-3: guard the concatenation so no argument is evaluated when off.
      if (TXSUB_TRACE) {
        trace(
            "[txsub] peer RequestTxIds(ack="
                + request.ackNo()
                + " req="
                + request.reqNo()
                + " blocking) — mempool empty; holding the reply open until a tx arrives");
      }
      while (channel.isOpen() && fresh.isEmpty()) {
        // Event-driven: capture the change-version, re-check, then block on the mempool's change
        // signal. A tx accepted after the check bumps the version, so awaitChange returns at once
        // (no poll latency); the timeout only bounds how often we re-check that the channel is
        // open.
        long version = provider.changeVersion();
        fresh = provider.entriesFrom(cursor, request.reqNo());
        if (!fresh.isEmpty()) {
          break;
        }
        provider.awaitChange(version, MEMPOOL_RECHECK);
      }
      if (fresh.isEmpty()) {
        return false; // the connection closed while waiting — end quietly (a send would fail)
      }
    }
    List<TxSubmission2Message.TxIdAndSize> announced = new ArrayList<>(fresh.size());
    int announcedEra = eraIndex.getAsInt();
    for (TxProvider.Entry e : fresh) {
      int position = cursor++;
      // An entry that arrived under a known era arm (a relay forwarding a Dijkstra tx) is
      // announced and later served under ITS arm, not the session era: the peer decodes the body
      // with that era's decoder (2026-12-18, tx 4c9349b8). Unknown (-1) keeps the session era.
      int entryEra = e.arm() >= 0 ? e.arm() : announcedEra;
      TxKey k = TxKey.of(entryEra, e.txId());
      AnnouncementSlot slot = new AnnouncementSlot(k, position);
      outstandingSlots.addLast(slot);
      outstandingCounts.merge(k, 1, Integer::sum);
      // NET4-2: every fresh announcement is servable until requested or acknowledged.
      unrequestedSlots.computeIfAbsent(k, x -> new ArrayDeque<>()).addLast(slot);
      outstanding.put(k, e);
      announced.add(new TxSubmission2Message.TxIdAndSize(e.txId(), e.size(), entryEra));
    }
    // POOLCRY-2: the consumer must acknowledge as it pulls; if it keeps requesting fresh txids
    // without acking, `outstanding` (each entry pinning a transaction's bytes) would grow without
    // bound. Cap it — exceeding the window is a protocol violation that tears the connection down.
    if (outstandingSlots.size() > MAX_OUTSTANDING) {
      throw new ProtocolException(
          "peer left "
              + outstandingSlots.size()
              + " txids unacknowledged, exceeding "
              + MAX_OUTSTANDING);
    }
    // PERF-ALLOC-4-3: guard the idList hex rendering so it runs only when traced.
    if (!announced.isEmpty() && TXSUB_TRACE) {
      // Debug: the peer pulled tx ids and we announced our mempool tx(s) for diffusion.
      trace(
          "[txsub] peer RequestTxIds(ack="
              + request.ackNo()
              + " req="
              + request.reqNo()
              + (request.blocking() ? " blocking" : "")
              + ") → announcing "
              + announced.size()
              + ":"
              + idListEntries(announced));
    }
    channel.send(
        TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(announced), announcedEra));
    return true;
  }

  private void serve(TxSubmission2Message.RequestTxs request) {
    // N2N-4: bound the reply. A hostile consumer can otherwise repeat one known txid hundreds of
    // thousands of times in a single RequestTxs (bounded only by the 16 MiB mux message), forcing
    // us to materialise that many copies of the (multi-KB) tx — an amplification OOM. Refuse an
    // absurdly large request outright.
    //
    // NET4-2: every requested id must be announced and not yet requested, counting multiplicity:
    // each announcement is servable at most once, so an unknown id — or more copies of an id than
    // are currently unrequested — is a protocol violation. Mark each served announcement so a
    // re-request without an intervening ack fails instead of re-transmitting the body.
    //
    // #5458 (ouroboros-network 7732e7ec5, Outbound.hs recvMsgRequestTxs): a txid twice in one
    // RequestTxs is itself a protocol violation (ProtocolErrorDuplicateTxIds) — the server stops
    // at the first duplicate instead of answering it. bean must do the same: answering a repeated
    // id would put a duplicate body in our own MsgReplyTxs, and a #5458 peer bans us for it
    // (Inbound/V2.hs handleReply: Map.size received == length txs). So a repeated id fails here
    // even when two announcement slots exist for it.
    if (request.txIds().size() > MAX_REQUEST_TXIDS) {
      throw new ProtocolException(
          "RequestTxs names " + request.txIds().size() + " ids, exceeding " + MAX_REQUEST_TXIDS);
    }
    // Wrap each requested id once: the validation pass below keys on these probes and the serving
    // pass reuses them, instead of wrapping the same id twice.
    TxKey[] probes = new TxKey[request.txIds().size()];
    int pi = 0;
    Set<TxKey> seen = new HashSet<>(request.txIds().size() * 2);
    for (byte[] txId : request.txIds()) {
      TxKey probe = TxKey.wrap(request.eraOf(pi), txId);
      probes[pi++] = probe;
      if (!seen.add(probe)) {
        throw new ProtocolException(
            "RequestTxs repeats txid "
                + HexFormat.of().formatHex(probe.bytes())
                + " in one request (ProtocolErrorDuplicateTxIds)");
      }
    }
    // The duplicate loop above already rejected repeats, so every probe is distinct; walking the
    // probes keeps the refusal deterministic in request order.
    for (TxKey want : probes) {
      ArrayDeque<AnnouncementSlot> queue = unrequestedSlots.get(want);
      int have = queue == null ? 0 : queue.size();
      if (have < 1) {
        throw new ProtocolException(
            "RequestTxs for txid "
                + HexFormat.of().formatHex(want.bytes())
                + " with nothing announced-and-unrequested");
      }
    }
    List<byte[]> txs = new ArrayList<>(request.txIds().size());
    List<Integer> eras = new ArrayList<>(request.txIds().size());
    List<byte[]> servedIds = new ArrayList<>(request.txIds().size());
    long bytes = 0;
    List<byte[]> ids = request.txIds();
    int i = 0;
    boolean truncated = false;
    for (; i < ids.size(); i++) {
      TxKey k = probes[i];
      TxProvider.Entry e = outstanding.get(k);
      if (e == null) {
        // Unreachable: validated above (an unrequested copy implies a live announcement slot,
        // which implies a map entry). Stop rather than serve a phantom body.
        break;
      }
      bytes += e.tx().length;
      if (bytes > MAX_REPLY_BYTES) {
        truncated = true; // bound the reply; the tail below is withdrawn and re-served
        break;
      }
      txs.add(e.tx());
      markOneServed(k);
      eras.add(k.era());
      servedIds.add(e.txId());
    }
    if (truncated) {
      // NET29-1: the consumer treats requested-but-omitted ids as dropped and acknowledges the
      // whole batch, so a truncated tail left announced-but-unserved would never be re-announced.
      // Withdraw each omitted id so the provider re-announces it, and rewind the mempool cursor
      // so a positional provider re-serves it on the next round.
      // HC80: rewind to the POSITION of the earliest omitted announcement. Subtracting the omitted
      // count assumed the omitted ids were the last ones announced, in request order; a request
      // naming them in any other order re-served the wrong entries and lost the omitted one. This
      // may also re-offer entries announced after it — a duplicate announcement is legal and the
      // consumer skips a txid it already holds; a lost one is not recoverable.
      int rewind = cursor;
      for (int j = i; j < ids.size(); j++) {
        provider.unannounce(ids.get(j));
        ArrayDeque<AnnouncementSlot> queue = unrequestedSlots.get(probes[j]);
        AnnouncementSlot omitted = queue == null ? null : queue.peekFirst();
        if (omitted != null) {
          rewind = Math.min(rewind, omitted.position);
        }
      }
      cursor = Math.max(0, rewind);
    }
    // Debug: the peer requested the full transaction bytes — the definitive diffusion hand-off.
    // PERF-ALLOC-4-3: guard the idList hex rendering so it runs only when traced.
    if (TXSUB_TRACE) {
      trace(
          "[txsub] peer RequestTxs("
              + request.txIds().size()
              + ") → serving "
              + txs.size()
              + ":"
              + idList(request.txIds()));
    }
    // LF-8 (#187): confirm the exact diffused wire form — inner-tx arity + the era arm we tag it
    // with + the raw hex — so a live capture proves a Dijkstra-tip producer serves a 3-element tx
    // under the Dijkstra arm (7), not Conway (6). Gated (off by default) to avoid per-pull hex
    // spam.
    if (DIFFUSE_HEX) {
      HexFormat hex = HexFormat.of();
      for (int j = 0; j < txs.size(); j++) {
        byte[] tx = txs.get(j);
        LOG.log(
            System.Logger.Level.INFO,
            "[txdiffuse-hex] eraArm="
                + eras.get(j)
                + " arity="
                + standaloneArity(tx)
                + " len="
                + tx.length
                + " tx="
                + hex.formatHex(tx));
      }
    }
    channel.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(txs, eras)));
    // A failed bearer write must never mark an undelivered body as diffused.
    for (byte[] txId : servedIds) {
      provider.markServed(txId);
    }
  }

  /** Mark the earliest unrequested announcement slot for {@code k} as served (O(1)). */
  private void markOneServed(TxKey k) {
    ArrayDeque<AnnouncementSlot> queue = unrequestedSlots.get(k);
    AnnouncementSlot slot = queue == null ? null : queue.pollFirst();
    if (slot == null) {
      // Unreachable: serve validates the unrequested count before serving, single-threaded.
      throw new ProtocolException(
          "RequestTxs for txid "
              + HexFormat.of().formatHex(k.bytes())
              + " has no unrequested announcement");
    }
    slot.served = true;
    if (queue.isEmpty()) {
      unrequestedSlots.remove(k);
    }
  }

  /**
   * Drop an acked-but-never-served slot from its txid's unrequested queue (O(1)). The acked slot is
   * the queue head: per-txid queues preserve announce order, acks drain in announce order, and
   * serve consumes from the head — so the first unserved slot acked for a txid is its earliest
   * unserved announcement.
   */
  private void removeUnrequestedSlot(AnnouncementSlot acked) {
    ArrayDeque<AnnouncementSlot> queue = unrequestedSlots.get(acked.txId);
    if (queue == null) {
      return;
    }
    if (queue.peekFirst() == acked) {
      queue.removeFirst();
    } else {
      queue.remove(acked);
    }
    if (queue.isEmpty()) {
      unrequestedSlots.remove(acked.txId);
    }
  }

  /**
   * Decrement the live announcement-slot multiplicity for {@code k}; returns true when no slot for
   * it remains, so the caller can drop the txid from {@link #outstanding} in O(1).
   */
  private boolean decOutstandingCount(TxKey k) {
    Integer have = outstandingCounts.get(k);
    if (have == null || have <= 1) {
      outstandingCounts.remove(k);
      return true;
    }
    outstandingCounts.put(k, have - 1);
    return false;
  }

  /** Render a list of tx ids as space-separated hex, for the diffusion debug log. */
  private static String idList(List<byte[]> txIds) {
    HexFormat hex = HexFormat.of();
    StringBuilder sb = new StringBuilder(txIds.size() * 65);
    for (int i = 0; i < txIds.size(); i++) {
      sb.append(' ');
      hex.formatHex(sb, txIds.get(i));
    }
    return sb.toString();
  }

  /**
   * {@link #idList(List)} over announced entries — renders the ids without the intermediate mapped
   * id list the announce trace used to allocate.
   */
  private static String idListEntries(List<TxSubmission2Message.TxIdAndSize> entries) {
    HexFormat hex = HexFormat.of();
    StringBuilder sb = new StringBuilder(entries.size() * 65);
    for (int i = 0; i < entries.size(); i++) {
      sb.append(' ');
      hex.formatHex(sb, entries.get(i).txId());
    }
    return sb.toString();
  }
}
