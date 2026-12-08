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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainExtension;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The 2026-12-08 {@code ci-test-30m} from-genesis wedge: {@code node-0}, following from origin with
 * an empty store, connected to {@code node-1} and rejected {@code node-1}'s slot-10 first header
 * inside {@code MultiPeerFollower} ({@code state.fragment.extend(header)} returned {@code false}),
 * so the follow held + retried forever while {@code node-1} forged 49 blocks cleanly.
 *
 * <p>Root cause: the exact predicate that returned {@code false} was the HDR27-1 envelope gate in
 * {@link PeerHeaderValidator#verify} — a wired header-size source that answers 0 (or throws)
 * refused every header (CN49). On that boot the genesis files were unreadable from the staged
 * {@code db/bean/config.json} (relative {@code *GenesisFile} pointers, see the compat shim), so
 * the {@code BlockValidator} never received network parameters and stayed on the shelley-genesis
 * scalars, whose {@code maxBlockHeaderSize} is 0. The per-peer validator is wired to that source
 * ({@code withPerSlotHeaderBound}), so every header read as {@code BOUND_UNAVAILABLE} and was
 * refused — before any crypto ran.
 *
 * <p>The reference reads {@code ccMaxBHSize} unconditionally, but it always <em>has</em> ledger
 * state when it validates headers; bean's header-first from-genesis follow validates headers before
 * any parameters exist. Refusing on <em>unknown</em> wedges the follow on every header, so the
 * gate fails open (counted, logged once) when the bound is unavailable — exactly like the
 * single-peer {@code HeaderMonitor} already did. A <em>known</em> bound the header exceeds still
 * refuses, pinned below.
 */
final class Regression_from_genesis_origin_header_extension {

  private static final byte[] ISSUER = filled(32, 0xAB);

  /**
   * The origin anchor of a snapshot-less genesis boot: the verified anchor placeholder {@code
   * Parent(-1, -1, empty)} ({@code FullNodeMain.openChainDb}), which {@code
   * MultiPeerFollower.openFragment} resolves for the offered Origin point.
   */
  private static ChainExtension.Parent originAnchor() {
    return new ChainExtension.Parent(-1L, -1L, new byte[0]);
  }

  /** The genesis-first header: block 0 at slot 10, extending the empty origin prev-hash. */
  private static BlockHeader firstHeader(byte[] rawHeader) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        0L, // blockNo: the first block extends the -1 origin anchor
        10L, // slot: node-1's first header in the ci-test-30m run
        new byte[0], // prevHash: the empty origin anchor
        ISSUER,
        filled(64, 0x20),
        1L,
        filled(32, 0x44),
        0L, // opcert counter: the P4a fallback seed carries no counters (first-seen admits)
        9L,
        0L,
        rawHeader);
  }

  /**
   * A per-peer validator wired as the from-genesis boot wires it: genesis seed nonces at epoch 0,
   * an empty opcert baseline (the P4a volatile-tip fallback seed), scripted-accept crypto (the
   * η₀ seed matches the producer's, so the real chain passes), and — the incident shape — a
   * header-size source that answers 0 (a {@code BlockValidator} that never received network
   * parameters and sits on the shelley scalars).
   */
  private static PeerHeaderValidator fromGenesisValidator() {
    PeerHeaderValidator v =
        new PeerHeaderValidator(
            new PraosNonces(
                new Nonce(filled(32, 0x01)),
                new Nonce(filled(32, 0x02)),
                new Nonce(filled(32, 0x03)),
                new Nonce(filled(32, 0x04)),
                new Nonce(filled(32, 0x05))),
            0L,
            new HashMap<>(), // from-genesis fallback seed: no opcert counters (first-seen admits)
            0L,
            Map.of(),
            new EpochSchedule(10, 0, 0, 10),
            2L,
            (r, n, s, l, k) -> true, // scripted crypto: accept (the size gate runs before it)
            100);
    v.setMaxBlockHeaderSizeAt(slot -> 0L); // BlockValidator on shelley scalars: no bound known
    return v;
  }

  @Test
  void fromGenesisFirstHeaderExtendsTheOriginFragmentWithAnUnknownBound() {
    PeerHeaderValidator validator = fromGenesisValidator();
    // An empty store: nothing committed yet, so the catch-up anchor hold never engages.
    CandidateFragment fragment =
        new CandidateFragment(originAnchor(), validator, 3, hash -> false, false);

    assertTrue(
        fragment.extend(firstHeader(new byte[200])),
        "the genesis-first header (block 0, slot 10, empty prev) must extend the origin"
            + " fragment even when no header-size bound is known (fail open, not wedge)");
    assertEquals(1, fragment.size());
    assertEquals(0L, fragment.tip().orElseThrow().blockNo());
    assertEquals(10L, fragment.tip().orElseThrow().slot());
    assertEquals(
        1L, validator.headerSizeUnknownCount(), "the unknown bound is counted, not silent");
  }

  @Test
  void aKnownBoundTheHeaderExceedsStillRefuses() {
    PeerHeaderValidator validator = fromGenesisValidator();
    validator.setMaxBlockHeaderSizeAt(slot -> 100L);

    assertFalse(
        validator.verify(firstHeader(new byte[200])),
        "a header exceeding a KNOWN bound must still be refused (the genuine check is intact)");
    assertEquals(0L, validator.headerSizeUnknownCount(), "a known bound is not the unknown path");
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
