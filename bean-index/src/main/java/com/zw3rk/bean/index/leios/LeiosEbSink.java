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
package com.zw3rk.bean.index.leios;

import java.util.List;

/**
 * The <b>event sink</b> the EB-layer follower ({@link LeiosEbFollower}) feeds. Everything crossing
 * this seam is already {@link LeiosWireAdapter}-normalized — the follower converts the demo wire,
 * the sink (e.g. {@link LeiosEbIndex}) only sees {@link EbRecord} / {@link VoteRecord} — except the
 * gated EB-tx decode, which needs the <b>raw</b> transaction bytes ({@link #onEbTxs}) so the index
 * can attempt {@code ConwayTx.decodeTransaction} itself and surface the decode rate.
 *
 * <p>The EB layer is <b>off-chain</b> and not {@code k}-rollback-coupled (plan §7): there is no
 * rollback callback here. Re-delivery <b>is</b> expected (the relay seeds late subscribers with
 * everything it holds), so every {@code on*} method must be idempotent in the implementation
 * (dedupe by {@code ebHash} / {@code (ebHash, voterId)}).
 */
public interface LeiosEbSink {

  /**
   * An EB body was observed (offered, fetched, and — in the follower — hash-verified) together with
   * its transaction references. Idempotent: a re-delivery of the same {@link EbRecord#ebHash} is a
   * no-op.
   */
  void onEb(EbRecord eb, EbTxRefs refs);

  /** Committee votes were observed. Idempotent per {@code (ebHash, voterId)}. */
  void onVotes(List<VoteRecord> votes);

  /**
   * The raw transaction bodies of an EB were fetched (in EB-reference order). The sink attempts a
   * gated Conway decode of each and records the {@code decodedTxs/totalTxs} rate; it must
   * <b>never</b> throw on an undecodable body (the prototype's synthetic load decodes {@code 0/N}).
   *
   * @param ebHash the 32-byte EB hash these bodies belong to
   * @param txBodies the raw transaction CBOR bytes, in EB-reference order
   */
  void onEbTxs(byte[] ebHash, List<byte[]> txBodies);
}
