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
package com.zw3rk.bean.sentry.protocol;

import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.sentry.event.RawObject;
import com.zw3rk.bean.sentry.event.SentryPayload;
import com.zw3rk.bean.sentry.event.SentryPayload.VerifyStatus;
import java.util.HexFormat;

/**
 * The capture seam (design §3.1): a {@link TxConsumer} (the tx-submission responder/consumer role)
 * that <em>observes</em> a peer's transactions instead of admitting them. It mirrors node-app's
 * 14-line {@code MempoolTxConsumer}, but emits {@code tx_id_seen}/{@code tx_body_seen} and spools
 * the raw bytes rather than validating and re-diffusing.
 *
 * <p><b>Non-contamination:</b> there is no path from here back onto the wire — no mempool, no
 * provider. A captured tx physically cannot be re-emitted.
 *
 * <p><b>Exhaustive + decode-tolerant:</b> we capture <em>every</em> announced txid (the per-
 * announcement {@link #hasTx} hook) and every fetched body — valid, malformed, conflicting, or
 * adversarial alike (that is the point: those are the transactions whose origin we most want to
 * trace, §0). Neither method ever throws: an exception here would abort the tx-submission loop and
 * tear the connection down, dropping ongoing capture and the adversarial sample with it.
 */
public final class CapturingTxConsumer implements TxConsumer {

  private static final byte[] EMPTY = new byte[0];

  private final SentryEventSink sink;
  private final PeerContext peer;
  private final CapturePolicy policy;
  private final SeenCache seen;
  private final boolean computeTxId;

  // GLOBAL_DEDUP wiring — all null on the default (spool-to-ingest) path.
  private final String network;
  private final KnownSet knownSet;
  private final BodyCaptureCoordinator bodyCoordinator;

  public CapturingTxConsumer(
      SentryEventSink sink,
      PeerContext peer,
      CapturePolicy policy,
      SeenCache seen,
      boolean computeTxId) {
    this(sink, peer, policy, seen, computeTxId, null, null, null);
  }

  /**
   * Full constructor for the GLOBAL_DEDUP path: {@code knownSet} drives the fetch decision (bloom
   * pre-filter) and fetched bodies are routed to {@code bodyCoordinator} (claim → direct-R2 PUT)
   * instead of the ingest spool. Pass nulls for the default behaviour.
   */
  public CapturingTxConsumer(
      SentryEventSink sink,
      PeerContext peer,
      CapturePolicy policy,
      SeenCache seen,
      boolean computeTxId,
      String network,
      KnownSet knownSet,
      BodyCaptureCoordinator bodyCoordinator) {
    this.sink = sink;
    this.peer = peer;
    this.policy = policy;
    this.seen = seen;
    this.computeTxId = computeTxId;
    this.network = network;
    this.knownSet = knownSet;
    this.bodyCoordinator = bodyCoordinator;
  }

  /**
   * Called once per announced txid. Emits {@code tx_id_seen} for the observation, then returns
   * whether the body is already "held" — {@code true} tells the server to skip the body request,
   * {@code false} to fetch it. We map "fetch" to {@code !shouldFetch} so the policy drives
   * bandwidth.
   */
  @Override
  public boolean hasTx(byte[] txId) {
    boolean fetch;
    try {
      fetch = policy.fetchBody(network, txId, seen, knownSet);
    } catch (RuntimeException e) {
      fetch = false; // never let a policy hiccup abort capture
    }
    try {
      sink.publish(new SentryPayload.TxIdSeen(txId, 0, "n2n_tx_submission", fetch), peer);
    } catch (RuntimeException ignored) {
      // capture is best-effort; never propagate a sink error into the protocol loop
    }
    return !fetch;
  }

  /**
   * Called per fetched body (inner standalone Conway tx CBOR). Default: spool to the ingest. Under
   * GLOBAL_DEDUP (a {@code bodyCoordinator} is wired): route the body to the coordinator (claim →
   * direct-R2 PUT) keyed by its Cardano tx-id; an undecodable body falls back to the spool so the
   * adversarial sample is still captured. The {@code tx_body_seen} metadata always goes to the
   * ingest.
   */
  @Override
  public boolean enforceReturnedTxBinding() {
    // Capture opts OUT of the FAD-13 returned-tx binding: adversarial / malformed / spoofed-txid bodies
    // are exactly what this consumer exists to record, so they must reach receive() (logged as
    // undecodable) rather than the binding ending the tx-submission responder before we see them.
    return false;
  }

  @Override
  public void receive(byte[] tx) {
    try {
      byte[] sha = Sha256.of(tx);
      // The GLOBAL_DEDUP path needs the Cardano tx-id to key R2 — compute it even if computeTxId is
      // off.
      byte[] txId = (computeTxId || bodyCoordinator != null) ? TxId.cardanoTxIdOrEmpty(tx) : EMPTY;
      String ref;
      String decodeStatus;
      if (bodyCoordinator != null && txId.length > 0) {
        bodyCoordinator.submit(network, RawObject.Kind.TX, txId, tx);
        ref = "raw/" + network + "/tx/" + HexFormat.of().formatHex(txId);
        decodeStatus = "raw";
      } else {
        // default path, and the GLOBAL_DEDUP undecodable fallback (no tx-id to key R2 by)
        ref = sink.publishRawObject(new RawObject(RawObject.Kind.TX, sha, tx));
        decodeStatus =
            (computeTxId || bodyCoordinator != null) && txId.length == 0 ? "undecodable" : "raw";
      }
      sink.publish(
          new SentryPayload.TxBodySeen(
              txId, sha, tx.length, VerifyStatus.UNKNOWN, ref, decodeStatus),
          peer);
    } catch (RuntimeException ignored) {
      // Exhaustive capture: never throw out of receive (it would tear the connection down).
    }
  }
}
