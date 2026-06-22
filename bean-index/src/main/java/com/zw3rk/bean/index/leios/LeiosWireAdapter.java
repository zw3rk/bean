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

import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import java.util.ArrayList;
import java.util.List;

/**
 * The <b>one place</b> that knows the Leios demo wire ({@code DemoLeiosNotify.Vote}, {@code
 * EndorserBlock} / {@code DemoLeiosFetch.Block}, {@code DemoPoint}). It converts those types into
 * the normalized {@link EbRecord} / {@link VoteRecord} / {@link EbTxRefs} the index stores and
 * queries — so the index, its queries and its storage never reference a {@code DemoLeios*} type. A
 * future CIP-0164 wire migration (mux renumber, CDDL freeze, the RbHash-vote PR #2086) re-pins this
 * adapter alone (plan §1, §7, §8).
 *
 * <p>Pure, stateless, side-effect-free: every method maps a wire value to a record. Re-pin triggers
 * to watch: the demo mux ids 18/19, the EB-body CBOR ordering freeze, and PR&nbsp;#2086 (the vote
 * binding to an RB hash rather than an EB hash).
 */
public final class LeiosWireAdapter {

  private LeiosWireAdapter() {}

  /**
   * Normalize an EB (its {@link DemoPoint} key + its body) into an {@link EbRecord}. {@code
   * firstSeenSlot} is set to the EB's own slot at observation time — the index keeps the original on
   * a re-delivery (dedupe by {@code ebHash}), so this value is the first-seen slot for that hash.
   */
  public static EbRecord toEbRecord(DemoPoint point, EndorserBlock eb) {
    return new EbRecord(
        point.ebHash(), point.slot(), eb.referenceCount(), eb.totalTxBytes(), point.slot());
  }

  /**
   * Normalize an EB (its {@link DemoPoint} key + the fetched {@link DemoLeiosFetch.Block} body) into
   * an {@link EbRecord}. Same as {@link #toEbRecord(DemoPoint, EndorserBlock)} but reads the
   * reference count / total bytes straight off the fetch-protocol block.
   */
  public static EbRecord toEbRecord(DemoPoint point, DemoLeiosFetch.Block eb) {
    return new EbRecord(
        point.ebHash(), point.slot(), eb.references().size(), eb.totalTxBytes(), point.slot());
  }

  /**
   * Normalize a committee vote. {@code sigValidShape} is the cheap structural check (a prototype BLS
   * G1 signature is 48 bytes) — the full on-curve check is deferred to avoid pulling {@code
   * crypto-ffi-sodium} into this leaf (see {@link VoteRecord}).
   */
  public static VoteRecord toVoteRecord(DemoLeiosNotify.Vote vote) {
    boolean validShape = vote.signature().length == VoteRecord.BLS_G1_COMPRESSED_LEN;
    return new VoteRecord(vote.ebHash(), vote.voterId(), vote.slot(), vote.signature(), validShape);
  }

  /** Normalize an EB's transaction references (hashes, in reference order) from its body. */
  public static EbTxRefs toEbTxRefs(DemoPoint point, EndorserBlock eb) {
    List<byte[]> hashes = new ArrayList<>(eb.references().size());
    for (EndorserBlock.TxRef r : eb.references()) {
      hashes.add(r.txHash());
    }
    return new EbTxRefs(point.ebHash(), hashes);
  }

  /** Normalize an EB's transaction references from a fetched {@link DemoLeiosFetch.Block} body. */
  public static EbTxRefs toEbTxRefs(DemoPoint point, DemoLeiosFetch.Block eb) {
    List<byte[]> hashes = new ArrayList<>(eb.references().size());
    for (DemoLeiosFetch.TxRef r : eb.references()) {
      hashes.add(r.txHash());
    }
    return new EbTxRefs(point.ebHash(), hashes);
  }
}
