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
import java.util.ArrayList;
import java.util.List;

/**
 * The <b>producer side</b> of the testnet Leios EB layer (CIP-0164; participation Level 3) — forges
 * an Endorser Block from transactions on the live <b>demo wire</b>, the byte-exact mirror of what
 * {@link LeiosEbFollower} consumes. A VRF-elected producer packs its mempool transactions into an
 * EB ({@code {tx_hash => size}} with fixed 4-byte sizes), then announces + serves it.
 *
 * <p>This is the freeze-independent, bean-code half of "forge RB+EB": the EB body (and its
 * byte-exact hash) and serving it over {@code LeiosNotify}/{@code LeiosFetch} via a {@link
 * LeiosRelayStore}. Each tx's reference is {@code (Blake2b256(tx_bytes), size)} — IOG's {@code
 * tx_hash} convention that {@link LeiosEbFollower} verifies on the way in, so a forged EB is
 * byte-identical to one the live relay would serve and a peer fetching it recomputes the same hash.
 *
 * <p><b>Gated (not bean code).</b> Embedding the EB in an on-chain RB — VRF leader election + KES
 * signing the Dijkstra header, writing the {@code announced_eb} segment ({@code [eb_hash,
 * eb_size]}, observed) and the {@code certificate} segment ({@code trustNoVerify}/null on every
 * sample, format <em>unobserved</em>) — needs registered stake and the frozen CDDL. The
 * vote-aggregation half of a certificate is built + tested ({@code EbCertifier}/{@code
 * EbCertVerifier}) but cannot run against the live prototype (no committee key registry). See
 * {@code lode/plan/leios-participation.md} and {@code lode/research/leios/testnet-wire.md}.
 */
public final class LeiosEbProducer {

  private LeiosEbProducer() {}

  /**
   * A forged EB: the point that addresses it, the EB block, and its packed tx bodies (ref order).
   */
  public record ForgedEb(DemoPoint point, DemoLeiosFetch.Block eb, List<byte[]> txBodies) {
    public ForgedEb {
      List<byte[]> copy = new ArrayList<>(txBodies.size());
      for (byte[] t : txBodies) {
        copy.add(t.clone());
      }
      txBodies = List.copyOf(copy);
    }

    /** WARNING: returns the internal arrays by reference; do not mutate. */
    @Override
    public List<byte[]> txBodies() {
      return txBodies;
    }
  }

  /**
   * Forge an EB from {@code txBodies} (in priority order) within {@code maxEbTxBytes}, addressed at
   * {@code slot}. Greedily packs in order until the next body would exceed the budget (keeping
   * mempool order — never reorders to squeeze in a smaller later tx), then builds the EB and its
   * point ({@code slot}, byte-exact EB hash).
   */
  public static ForgedEb forge(List<byte[]> txBodies, long slot, long maxEbTxBytes) {
    if (maxEbTxBytes < 0) {
      throw new IllegalArgumentException("maxEbTxBytes must be non-negative: " + maxEbTxBytes);
    }
    List<DemoLeiosFetch.TxRef> refs = new ArrayList<>();
    List<byte[]> packed = new ArrayList<>();
    long total = 0;
    for (byte[] body : txBodies) {
      if (total + (long) body.length > maxEbTxBytes) {
        break; // budget exhausted; preserve mempool order
      }
      refs.add(new DemoLeiosFetch.TxRef(Blake2b.hash256(body), body.length));
      packed.add(body);
      total += body.length;
    }
    DemoLeiosFetch.Block eb = new DemoLeiosFetch.Block(refs);
    // `eb` was built from the references alone, so its bytes are already the canonical encoding
    // `computeEbHash` would re-encode: hash them directly.
    return new ForgedEb(new DemoPoint(slot, Blake2b.hash256(eb.ebBytes())), eb, packed);
  }

  /**
   * Forge an EB (see {@link #forge}) and deposit it into {@code store} so it is <b>announced</b> (a
   * {@code BlockOffer}/{@code BlockTxsOffer} to downstream peers) and <b>served</b> (EB body + tx
   * bodies over {@code LeiosFetch}) — bean diffusing an EB it produced.
   */
  public static ForgedEb forgeInto(
      LeiosRelayStore store, List<byte[]> txBodies, long slot, long maxEbTxBytes) {
    ForgedEb forged = forge(txBodies, slot, maxEbTxBytes);
    store.putEb(forged.point(), forged.eb());
    store.putTxs(forged.point(), forged.txBodies());
    return forged;
  }
}
