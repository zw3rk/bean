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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * The capture seam (design §3.1): a {@link TxConsumer} (the tx-submission responder/consumer role)
 * that <em>observes</em> a peer's transactions instead of admitting them. It mirrors node-app's
 * 14-line {@code MempoolTxConsumer}, but emits {@code tx_id_seen}/{@code tx_body_seen} and spools the
 * raw bytes rather than validating and re-diffusing.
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

  public CapturingTxConsumer(
      SentryEventSink sink,
      PeerContext peer,
      CapturePolicy policy,
      SeenCache seen,
      boolean computeTxId) {
    this.sink = sink;
    this.peer = peer;
    this.policy = policy;
    this.seen = seen;
    this.computeTxId = computeTxId;
  }

  /**
   * Called once per announced txid. Emits {@code tx_id_seen} for the observation, then returns
   * whether the body is already "held" — {@code true} tells the server to skip the body request,
   * {@code false} to fetch it. We map "fetch" to {@code !shouldFetch} so the policy drives bandwidth.
   */
  @Override
  public boolean hasTx(byte[] txId) {
    boolean fetch;
    try {
      fetch = policy.fetchBody(txId, seen);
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

  /** Called per fetched body (inner standalone Conway tx CBOR). Spools it and emits tx_body_seen. */
  @Override
  public void receive(byte[] tx) {
    try {
      byte[] sha = sha256(tx);
      String ref = sink.publishRawObject(new RawObject(RawObject.Kind.TX, sha, tx));
      byte[] txId = computeTxId ? TxId.cardanoTxIdOrEmpty(tx) : EMPTY;
      String decodeStatus = computeTxId && txId.length == 0 ? "undecodable" : "raw";
      sink.publish(
          new SentryPayload.TxBodySeen(
              txId, sha, tx.length, VerifyStatus.UNKNOWN, ref, decodeStatus),
          peer);
    } catch (RuntimeException ignored) {
      // Exhaustive capture: never throw out of receive (it would tear the connection down).
    }
  }

  private static byte[] sha256(byte[] data) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(data);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }
}
