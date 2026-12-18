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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;

/**
 * The closure <b>commitment check</b> of one {@code MsgLeiosBlockTxs} reply: every transaction a
 * pending request position receives must hash (Blake2b-256) to the reference its EB commits to.
 *
 * <h2>Closure-failure policy: REJECT_REPLY_END_CONNECTION (fail closed, upstream-aligned)</h2>
 *
 * <p>A reply in which any still-pending transaction does not hash to its reference is rejected
 * <b>whole</b>: none of its transactions is kept, the pull it belongs to deposits nothing, and the
 * connection to that peer ends ({@link Mismatch} is an {@link LeiosEbFollower.EbBodyRejected}, so
 * every caller already closes the connection and counts it under WS81). The EB itself is NOT
 * condemned: it stays unacquired — never voted on, never applied — and the ordinary fetch paths
 * keep trying other sources, so a correct copy from an honest peer still completes it.
 *
 * <p><b>Upstream</b> (cardano-node {@code abef1282d} → ouroboros-consensus {@code e77b540d0},
 * {@code ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/LeiosFetch/
 * Client/Replies.hs}):
 *
 * <ul>
 *   <li>{@code processLeiosBlockTxs} ({@code :979}) hashes only the jobs still pending ({@code
 *       :1027-1046}); {@code checkJobCommitment} ({@code :1232-1241}) fails the whole reply with
 *       {@code ExnLeiosBlockTxsJobMismatch point jid JobCommitmentMismatch}, before anything of it
 *       is written ({@code invalidReply}, {@code :1103-1106});
 *   <li>the request is released for retry ({@code releaseSubmission} → {@code settleTxRequest peer
 *       req IntSet.empty}, {@code :1003-1007}; {@code Decision.hs:600-634} unpicks the jobs, it
 *       does not {@code abandonClosure}), so another peer may still serve the same jobs;
 *   <li>the exception ends the peer's connection: {@code RethrowPolicy.hs:135} maps {@code
 *       ExnLeiosFetchInvalidReply} to {@code theyBuggyOrEvil = ShutdownPeer} (a disconnect, no
 *       ban);
 *   <li>the voter acts only on {@code AcquiredEbTxs} ({@code Leios/Voting.hs:230}), emitted once no
 *       job of the point remains — a rejected reply never makes an EB votable.
 * </ul>
 *
 * <p>Bean pairs bodies per transaction rather than per job, which accepts exactly the same bytes; a
 * reply position whose body this pull already holds, or a reply for a closure another source
 * already completed, is not judged — the analogue of upstream hashing only pending jobs.
 *
 * <p>Before this class a mismatching body was silently left missing and re-requested from the same
 * peer: never applied, but never named either (LEIOS-W51 Q5 saw only {@code CLOSURE_INCOMPLETE}).
 */
final class ClosureCommitment {

  private ClosureCommitment() {}

  private static final System.Logger LOG = System.getLogger(ClosureCommitment.class.getName());

  private static final LongAdder MISMATCHES = new LongAdder();

  /** Replies rejected for a commitment mismatch since start (cumulative). */
  static long mismatches() {
    return MISMATCHES.sum();
  }

  /**
   * A peer's closure reply carried a transaction that does not hash to its EB reference: the reply
   * is rejected whole and the connection ends (upstream {@code JobCommitmentMismatch}).
   */
  static final class Mismatch extends LeiosEbFollower.EbBodyRejected {
    private final int refIndex;

    Mismatch(String message, int refIndex) {
      super(message, new ProtocolException("LeiosFetch: " + message));
      this.refIndex = refIndex;
    }

    /** The EB reference index of the first mismatching transaction. */
    int refIndex() {
      return refIndex;
    }
  }

  /**
   * How many reply positions name a reference this pull does not hold yet — the positions the
   * commitment check judges. Position {@code k} pairs {@code indices[k]} with the reply's {@code
   * k}-th body, for the first {@code min(indices.length, txCount)} positions (the pairing every
   * accept uses). Call before the reply is accepted.
   */
  static int pending(int[] indices, int txCount, byte[][] bodies) {
    int pairs = Math.min(indices.length, txCount);
    int pending = 0;
    for (int k = 0; k < pairs; k++) {
      int idx = indices[k];
      if (idx >= 0 && idx < bodies.length && bodies[idx] == null) {
        pending++;
      }
    }
    return pending;
  }

  /**
   * Judge a reply after it was accepted into {@code bodies}: the accept keeps exactly the pending
   * positions whose body hashes to its reference, so {@code accepted < pendingBefore} means at
   * least one pending body did not. Then the reply is rejected whole: this throws, and the caller's
   * {@code bodies} (local to the pull) is never deposited.
   *
   * @param accepted what the accept returned ({@code < 0}: a shape refusal, not judged here)
   * @throws Mismatch on a commitment mismatch
   */
  static void judge(
      String peer,
      DemoPoint point,
      int[] indices,
      int pendingBefore,
      int accepted,
      List<byte[]> txs,
      List<DemoLeiosFetch.TxRef> refs,
      byte[][] bodies,
      LeiosRelayStore store) {
    if (accepted < 0 || accepted >= pendingBefore || store.hasTxs(point)) {
      return; // shape refusal, every pending body matched, or the closure is already complete
    }
    int pairs = Math.min(indices.length, txs.size());
    for (int k = 0; k < pairs; k++) {
      int idx = indices[k];
      if (idx >= 0 && idx < bodies.length && bodies[idx] == null) {
        throw convict(peer, point, k, idx, txs.get(k), refs.get(idx), refs.size());
      }
    }
  }

  private static Mismatch convict(
      String peer,
      DemoPoint point,
      int position,
      int refIndex,
      byte[] tx,
      DemoLeiosFetch.TxRef ref,
      int refCount) {
    MISMATCHES.increment();
    HexFormat hex = HexFormat.of();
    String message =
        "closure commitment mismatch (upstream JobCommitmentMismatch) from "
            + peer
            + " for EB "
            + hex.formatHex(point.ebHash())
            + " announce slot "
            + point.slot()
            + ": reference #"
            + refIndex
            + " of "
            + refCount
            + " (reply position "
            + position
            + ") commits to "
            + hex.formatHex(ref.txHash())
            + " size "
            + ref.txSize()
            + ", the served body hashes to "
            + hex.formatHex(Blake2b.hash256(tx))
            + " size "
            + tx.length;
    LOG.log(
        System.Logger.Level.WARNING,
        "🌿 LeiosFetch: "
            + message
            + " — reply rejected whole, nothing deposited, connection ended; the EB stays"
            + " unacquired (no vote, no apply) and other sources may serve it"
            + " [policy=REJECT_REPLY_END_CONNECTION, total="
            + MISMATCHES.sum()
            + "]");
    return new Mismatch(message, refIndex);
  }
}
