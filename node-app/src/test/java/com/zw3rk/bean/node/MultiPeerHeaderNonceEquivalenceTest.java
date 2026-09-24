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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * <b>Permanent η-equivalence gate</b> between the two production Praos-nonce folders: the
 * known-good single-peer {@link HeaderMonitor} (from-genesis, 0 crypto divergences — the oracle)
 * and the multi-peer {@link PeerHeaderValidator} (both its {@link
 * PeerHeaderValidator#fastForwardThrough fast-forward re-derivation} and its incremental {@link
 * PeerHeaderValidator#verify} path). They must derive <b>byte-identical</b> epoch nonces η when
 * folding the <em>same</em> chain across <em>multiple</em> epoch boundaries — otherwise the
 * multi-peer follow could VRF-false-reject a canonical header the single-peer follow accepts, and
 * wedge.
 *
 * <p><b>Why this gate exists.</b> The multi-peer follow wedge (a Preview producer, fresh cold fold
 * from a Mithril snapshot, false-rejecting the canonical block after a long 1342→1345 catch-up) was
 * <em>hypothesised</em> to be a wrong-η boundary-fold bug. This gate is the falsification: it
 * drives both folders over a chain that mirrors that catch-up — a snapshot seeded <b>inside</b> the
 * epoch's randomness-stabilisation freeze window, then three epoch boundaries — and pins the two η
 * byte-for- byte. It is GREEN because the fold is <b>correct and structurally identical</b> across
 * the paths (the wedge is therefore not a nonce-fold divergence; see the RCA in the commit). Any
 * <em>future</em> change that makes the multi-peer nonce evolution diverge from the oracle fails CI
 * here — the durable regression that the first (checkpoint-only) fix's tests, which validated the
 * hypothesised cause rather than the multi-boundary equivalence, did not provide.
 *
 * <p>Structural + cheap: a synthetic linked chain of real decodable Conway headers, no live db.
 * {@link HeaderMonitor} runs its real crypto in <b>monitor</b> mode: the synthetic VRF/KES fails,
 * so it logs a divergence but still evolves the nonce exactly as in production — which is precisely
 * the evolution under test.
 */
final class MultiPeerHeaderNonceEquivalenceTest {

  // Preview parameters: 86 400-slot epochs, randomness-stabilisation window 4k/f = 80·432 = 34 560.
  private static final long EPOCH = 86_400L;
  private static final long W = 34_560L;
  private static final EpochSchedule PREVIEW = new EpochSchedule(EPOCH, 0, 0, EPOCH);
  private static final long SNAP_EPOCH = 1342L;
  // The real snapshot slot the wedge started from — already PAST the 1342 freeze point
  // (1343·86400 − 34560 = 116 000 640), so the seed's candidate nonce is frozen exactly as in prod.
  private static final long SNAP_SLOT = 116_022_269L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A snapshot-like seed: five distinct non-neutral nonces, as a real {@code PraosState} carries.
   */
  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  /**
   * A real, decodable bare Conway header {@code [header_body(10), kes_sig]} with the given slot,
   * prev-hash and VRF output — decodable by both {@link BlockHeader#decodeConway} (the follower's
   * decode, feeding the nonce fold) and {@code HeaderValidator} (the crypto chain). The crypto is
   * intentionally invalid (fixed vkeys / proof), so a real {@link HeaderMonitor} verify returns
   * false without throwing and still evolves η.
   */
  private static byte[] bareHeader(long blockNo, long slot, byte[] prevHash, byte[] vrfOut) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(blockNo)
            .writeUInt(slot);
    if (prevHash == null || prevHash.length == 0) {
      w.writeNull(); // genesis-successor prev-hash → neutral lab
    } else {
      w.writeBytes(prevHash);
    }
    return w.writeBytes(filled(32, 0x11)) // issuer_vkey
        .writeBytes(filled(32, 0x22)) // vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(vrfOut)
        .writeBytes(filled(80, 0x44)) // vrf_cert [output(64), proof(80)]
        .writeUInt(4)
        .writeBytes(filled(32, 0x77)) // body_size, body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66)) // operational_cert
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0) // [protocol_version]
        .writeBytes(filled(448, 0x88)) // kes_signature
        .toByteArray();
  }

  /**
   * A linked chain (each block's prev-hash = its parent's header hash — so the {@code lab} nonce is
   * exercised, not masked by a constant own-hash) from the mid-freeze snapshot slot across three
   * epoch boundaries: 1342 → 1343 → 1344 → 1345. Blocks land both before and inside each epoch's
   * freeze window, and each carries a distinct VRF output, so every branch of {@code applyBlock}
   * (candidate tracking vs frozen) and the boundary roll are all folded.
   */
  private static List<BlockHeader> linkedChain() {
    long[] slots = {
      SNAP_SLOT + 100,
      SNAP_SLOT + 5_000, // epoch 1342 (already in the freeze window)
      1343L * EPOCH + 10,
      1343L * EPOCH + 40_000,
      1343L * EPOCH + 80_000, // epoch 1343
      1344L * EPOCH + 20,
      1344L * EPOCH + 45_000,
      1344L * EPOCH + 85_000, // epoch 1344
      1345L * EPOCH + 30,
      1345L * EPOCH + 90 // epoch 1345 (the 4430110 / 4430111 analogues)
    };
    List<BlockHeader> chain = new ArrayList<>();
    byte[] prev =
        filled(32, 0x66); // a non-empty prev for the first block, distinct from its own hash
    int vrf = 0x20;
    long blockNo = 4_430_100L;
    for (long s : slots) {
      chain.add(BlockHeader.decodeConway(bareHeader(blockNo++, s, prev, filled(64, vrf++))));
      prev = chain.get(chain.size() - 1).headerHash();
    }
    return chain;
  }

  private static PeerHeaderValidator peerValidator() {
    return new PeerHeaderValidator(
        seed(),
        SNAP_EPOCH,
        new HashMap<>(),
        -1L, // no static-stake leadership gate: this gate isolates the NONCE fold
        Map.<String, PoolDistribution.PoolStake>of(),
        PREVIEW,
        W,
        (raw, epochNonce, sigma, checkLeadership, registeredVrfKeyHash) -> true, // crypto is not under test here
        2160);
  }

  private static HeaderMonitor monitor() {
    return new HeaderMonitor(
        seed(),
        SNAP_EPOCH,
        PREVIEW,
        new PoolDistribution(List.of(), 0),
        new HashMap<>(),
        Ratio.of(1, 20),
        W,
        HeaderMonitor.SLOTS_PER_KES_PERIOD,
        HeaderMonitor.MAX_KES_EVOLUTIONS);
  }

  /**
   * The oracle: fold the seed over {@code chain} tick-then-applyBlock, returning the final state.
   */
  private static PraosNonces referenceFold(List<BlockHeader> chain) {
    PraosNonces n = seed();
    long epoch = SNAP_EPOCH;
    for (BlockHeader h : chain) {
      while (epoch < PREVIEW.epochOf(h.slot())) {
        n = n.tickEpoch();
        epoch++;
      }
      byte[] prev = h.prevHash();
      Nonce lab = (prev == null || prev.length == 0) ? Nonce.NEUTRAL : new Nonce(prev);
      n = n.applyBlock(h.vrfOutput(), lab, h.slot(), PREVIEW.firstSlotOf(epoch + 1), W);
    }
    return n;
  }

  @Test
  void allFoldersDeriveTheIdenticalPraosStateAcrossThreeBoundaries() {
    List<BlockHeader> chain = linkedChain();

    PeerHeaderValidator ff = peerValidator();
    ff.fastForwardThrough(chain); // the multi-peer RE-DERIVATION path (fresh validator per connect)

    PeerHeaderValidator inc = peerValidator();
    for (BlockHeader h : chain) {
      inc.verify(h); // the multi-peer INCREMENTAL path (live candidate suffix)
    }

    HeaderMonitor hm = monitor();
    for (BlockHeader h : chain) {
      hm.check(
          h); // the single-peer ORACLE (monitor mode: evolves η even as synthetic crypto fails)
    }

    PraosNonces reference = referenceFold(chain);

    assertEquals(1345L, ff.currentEpoch(), "the chain crossed into epoch 1345 (three boundaries)");
    // The whole Praos tuple — epoch/evolving/candidate/lab/lastEpochBlock — not just the epoch
    // nonce.
    assertEquals(reference, ff.praosNonces(), "fast-forward re-derivation == the reference fold");
    assertEquals(reference, inc.praosNonces(), "incremental verify == the reference fold");
    assertEquals(
        reference,
        hm.nonces(),
        "the single-peer HeaderMonitor oracle == the reference fold (byte-identical η)");
    // Transitively equal, stated directly: the multi-peer path == the known-good oracle.
    assertArrayEquals(
        hm.nonces().epoch().value(),
        ff.epochNonce(),
        "PeerHeaderValidator and HeaderMonitor derive BYTE-IDENTICAL epoch nonces across"
            + " boundaries");
  }

  @Test
  void epochNonceMatchesTheOracleAtEveryBoundary() {
    List<BlockHeader> chain = linkedChain();

    Map<Long, String> monEta = etaByEpoch(chain, true);
    Map<Long, String> peerEta = etaByEpoch(chain, false);

    assertEquals(
        List.of(1342L, 1343L, 1344L, 1345L).toString(),
        peerEta.keySet().toString(),
        "the fold visited epochs 1342..1345 in order");
    for (long epoch : peerEta.keySet()) {
      assertEquals(
          monEta.get(epoch),
          peerEta.get(epoch),
          "epoch nonce for epoch " + epoch + " matches the oracle at that boundary");
    }
  }

  /**
   * The epoch nonce first seen in each epoch, folding incrementally through the oracle / the peer.
   */
  private static Map<Long, String> etaByEpoch(List<BlockHeader> chain, boolean oracle) {
    Map<Long, String> byEpoch = new LinkedHashMap<>();
    if (oracle) {
      HeaderMonitor hm = monitor();
      for (BlockHeader h : chain) {
        hm.check(h);
        byEpoch.putIfAbsent(hm.currentEpoch(), hex(hm.nonces().epoch().value()));
      }
    } else {
      PeerHeaderValidator v = peerValidator();
      for (BlockHeader h : chain) {
        v.verify(h);
        byEpoch.putIfAbsent(v.currentEpoch(), hex(v.epochNonce()));
      }
    }
    return byEpoch;
  }

  @Test
  void duplicateAndOutOfOrderRedeliveryDoesNotDivergeTheNonce() {
    // The one adversarial live-delivery pattern invisible to an in-order replay (the G1 double-fold
    // class): re-feed each block, and occasionally the previous one. Both folders' lastFoldedSlot
    // guard must neutralise it, so η still equals the clean fold — and the two paths stay equal.
    List<BlockHeader> chain = linkedChain();
    PraosNonces clean = referenceFold(chain);

    PeerHeaderValidator peer = peerValidator();
    HeaderMonitor hm = monitor();
    BlockHeader prev = null;
    int i = 0;
    for (BlockHeader h : chain) {
      peer.verify(h);
      hm.check(h);
      if (i % 2 == 0) { // duplicate re-delivery
        peer.verify(h);
        hm.check(h);
      }
      if (prev != null && i % 3 == 0) { // out-of-order re-delivery of the parent
        peer.verify(prev);
        hm.check(prev);
      }
      prev = h;
      i++;
    }
    assertEquals(clean, peer.praosNonces(), "duplicates do not double-fold the multi-peer nonce");
    assertEquals(clean, hm.nonces(), "duplicates do not double-fold the oracle nonce");
  }

  @Test
  void theGateHasTeeth_aSingleSkippedBlockDivergesTheNonce() {
    // A control proving the equivalence assertions are not vacuously green: a fold that SKIPS one
    // mid-chain block (the #78 store-gap shape — tick advances but a VRF contribution is dropped)
    // yields a DIFFERENT η. So a real divergence WOULD be caught by the assertions above.
    List<BlockHeader> chain = linkedChain();
    List<BlockHeader> gapped = new ArrayList<>(chain);
    gapped.remove(4); // drop a block in epoch 1343

    PeerHeaderValidator whole = peerValidator();
    whole.fastForwardThrough(chain);
    PeerHeaderValidator withGap = peerValidator();
    withGap.fastForwardThrough(gapped);

    assertFalse(
        Arrays.equals(whole.epochNonce(), withGap.epochNonce()),
        "skipping a block's VRF contribution must change η — the gate can detect a real"
            + " divergence");
  }

  private static String hex(byte[] b) {
    return java.util.HexFormat.of().formatHex(b);
  }
}
