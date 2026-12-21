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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.leios.DijkstraBlock;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The slot-driven forge loop: on each led slot it forges a Conway block, chains it onto the current
 * ChainDB tip, and appends it — so a stake pool grows the chain rather than producing a single
 * one-off block. Tests cover leadership gating, prev-hash chaining, KES evolution across a period
 * boundary, that every forged header passes {@link HeaderValidator}, and the negative cases (a slot
 * the pool does not lead; a slot outside the operational cert's KES window).
 */
final class ForgeLoopTest {

  /**
   * The forge-decision log label must be the Blake2b-224 <em>pool id</em> prefix (what the
   * leadership schedule and σ-watch print), not the raw 64-hex cold vkey that the metrics CSV uses
   * — otherwise a diagnostic line cannot be matched back to a scheduled leader slot.
   */
  @Test
  void poolLabelIsBlake2b224PoolIdPrefix() {
    byte[] coldVkey = new byte[32];
    for (int i = 0; i < coldVkey.length; i++) {
      coldVkey[i] = (byte) (i * 7 + 1);
    }
    String label = ForgeLoop.poolLabel(coldVkey);
    assertEquals(
        HexFormat.of().formatHex(Blake2b.hash224(coldVkey)).substring(0, 8),
        label,
        "label is the 8-hex prefix of the Blake2b-224 pool id");
    assertFalse(
        HexFormat.of().formatHex(coldVkey).startsWith(label),
        "label must NOT be the raw cold-vkey hex prefix");
    byte[] other = coldVkey.clone();
    other[0] ^= 0xFF;
    assertFalse(label.equals(ForgeLoop.poolLabel(other)), "distinct cold vkeys ⇒ distinct labels");
  }

  /**
   * KES-expiry surfacing (the preprod no-forge was a SILENT opcert expiry): {@link
   * ForgeLoop#kesStatus} must flag expiring-soon within {@code KES_WARN_PERIODS} of the window end
   * and expired at/after it — the signal the boot + periodic + per-forge logs print so it is never
   * silent again.
   */
  @Test
  void kesStatusFlagsExpiryAgainstTheOpcertWindow(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir); // opcert kesPeriod 0, maxKesEvolutions 64 (Sum6Kes.PERIODS)
    long p = SLOTS_PER_KES_PERIOD;
    ForgeLoop.KesStatus fresh = loop.kesStatus(0);
    assertFalse(fresh.expired());
    assertFalse(fresh.expiringSoon());
    assertEquals(0, fresh.keyPeriod());
    assertEquals(64, fresh.periodsRemaining());
    ForgeLoop.KesStatus soon = loop.kesStatus(p * 60); // period 60/64 → 4 left ≤ KES_WARN_PERIODS
    assertTrue(soon.expiringSoon());
    assertFalse(soon.expired());
    assertEquals(4, soon.periodsRemaining());
    assertTrue(loop.kesStatus(p * 64).expired()); // at the window end
    assertTrue(loop.kesStatus(p * 100).expired()); // far past (the preprod keyPeriod=99 case)
  }

  /**
   * A-LOW (2026-08-17 review) — {@link ForgeLoop#kesStatus} must not narrow the period difference
   * with an unchecked {@code (int)} cast the way it used to, unlike the forge path which keeps it
   * {@code long}. At a period difference of exactly {@code 2^32} the truncation yielded {@code 0}, so
   * the KES health line operators read to catch a stale opcert printed "opcert ok — 0/64 periods
   * used" for a key ~4 billion periods past expiry — the line that exists because the preprod expiry
   * stayed silent for ~55 days.
   */
  @Test
  void kesStatusDoesNotWrapAHugePeriodDifferenceIntoAHealthyWindow(@TempDir Path dir)
      throws IOException {
    ForgeLoop loop = freshLoop(dir); // opcert kesPeriod 0, maxKesEvolutions 64
    long wrapSlot = SLOTS_PER_KES_PERIOD * (1L << 32); // keyPeriod = 2^32; (int) 2^32 == 0
    ForgeLoop.KesStatus wrapped = loop.kesStatus(wrapSlot);
    assertTrue(wrapped.expired(), "a key 2^32 periods past its window is expired, not 'ok'");
    assertFalse(wrapped.expiringSoon());
    assertTrue(wrapped.keyPeriod() > 0, "the reported period saturates high, never back to 0");
    assertTrue(wrapped.periodsRemaining() < 0, "and nothing remains");
    // The honest neighbours still read exactly as before.
    assertFalse(loop.kesStatus(0).expired());
    assertEquals(0, loop.kesStatus(0).keyPeriod());
  }

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /**
   * A fresh loop over an empty ChainDB, with deterministic pool keys (opcert from KES period 0),
   * forging at the Conway protocol major 10.
   */
  private static ForgeLoop freshLoop(Path dir) throws IOException {
    return freshLoop(dir, 10);
  }

  /** As {@link #freshLoop(Path)} but at the given protocol major (selects the forged era). */
  private static ForgeLoop freshLoop(Path dir, int protocolMajor) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    return new ForgeLoop(
        chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, protocolMajor, 0);
  }

  /**
   * The era-union arm of a {@code cardanoBlock} ({@code [arm, era_block]}) — Conway 7, Dijkstra 8.
   */
  private static int blockUnionArm(byte[] cardanoBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(cardanoBlock));
    r.readArrayHeader();
    return (int) r.readUInt();
  }

  /** The era telescope index of an ns8 ChainSync header ({@code [index, #6.24(header)]}). */
  private static int ns8EraIndex(byte[] ns8Header) {
    CborReader r = new CborReader(MemorySegment.ofArray(ns8Header));
    r.readArrayHeader();
    return (int) r.readUInt();
  }

  /** The header_body prev_hash field of a raw {@code [header_body, kes_signature]}, or null. */
  private static byte[] prevHashOf(byte[] header) {
    CborReader r = new CborReader(MemorySegment.ofArray(header));
    r.readArrayHeader();
    byte[] hb = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    CborReader h = new CborReader(MemorySegment.ofArray(hb));
    h.readArrayHeader();
    h.readUInt(); // block_number
    h.readUInt(); // slot
    if (h.peekMajorType() == 7) {
      return null; // genesis predecessor
    }
    return h.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }

  @Test
  void forgesChainsAndVerifiesAcrossKesPeriods(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir);
    byte[] nonce = bytes(4, 32);
    Ratio f = Ratio.of(1, 1); // f = 1 leads every slot
    Ratio sigma = Ratio.of(1, 1);

    // Slots 100 and 200 are in KES period 0; 129_700 is in period 1 (forces one evolution).
    long[] slots = {100, 200, 129_700};
    ForgeLoop.Forged[] forged = new ForgeLoop.Forged[slots.length];
    for (int i = 0; i < slots.length; i++) {
      Optional<ForgeLoop.Forged> r = loop.forgeSlot(slots[i], nonce, sigma, f);
      assertTrue(r.isPresent(), "f = 1 leads slot " + slots[i]);
      forged[i] = r.get();
      assertEquals(i, forged[i].blockNo(), "block numbers increment from 0");
      assertEquals(slots[i], forged[i].slot());
      // Every forged header is internally consistent (opcert, KES sig, VRF, leadership).
      assertTrue(
          HeaderValidator.verify(forged[i].header(), nonce, sigma, f, SLOTS_PER_KES_PERIOD),
          "the forged header verifies at slot " + slots[i]);
    }

    // The header_body prev_hash chains: genesis null, then each parent's hash.
    assertNull(prevHashOf(forged[0].header()), "the first block has no predecessor");
    assertArrayEquals(forged[0].hash(), prevHashOf(forged[1].header()), "block 1 links to block 0");
    assertArrayEquals(forged[1].hash(), prevHashOf(forged[2].header()), "block 2 links to block 1");

    // The ChainDB tip is the last forged block.
    ChainDb chainDb = loop.chainDb();
    assertEquals(2, chainDb.tip().orElseThrow().blockNo());
    assertEquals(129_700, chainDb.tip().orElseThrow().slotNo());
    assertArrayEquals(forged[2].hash(), chainDb.tip().orElseThrow().hash());
  }

  @Test
  void forgesANonEmptyBlockFromBodyTransactions(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir);
    byte[] nonce = bytes(4, 32);
    Ratio f = Ratio.of(1, 1);
    Ratio sigma = Ratio.of(1, 1);

    // Two opaque transactions — the forge splices their raw bytes (content is validated elsewhere).
    byte[] b0 = new CborWriter().writeUInt(111).toByteArray();
    byte[] w0 = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] b1 = new CborWriter().writeUInt(222).toByteArray();
    byte[] w1 = new CborWriter().writeMapHeader(0).toByteArray();
    List<RawTx> txs = List.of(new RawTx(b0, w0, null, true), new RawTx(b1, w1, null, true));

    ForgeLoop.Forged forged = loop.forgeSlot(100, nonce, sigma, f, txs).orElseThrow();

    // The forged header still verifies — the body content does not affect header validity.
    assertTrue(HeaderValidator.verify(forged.header(), nonce, sigma, f, SLOTS_PER_KES_PERIOD));

    // The block carries the transactions: block = [header, tx_bodies, tx_wits, aux, invalid].
    CborReader r = new CborReader(MemorySegment.ofArray(forged.block()));
    r.readArrayHeader();
    r.readRawItem(); // header
    byte[] txBodies = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    byte[] txWits = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    assertArrayEquals(b0, ConwayTx.rawItems(txBodies).get(0), "first tx body spliced verbatim");
    assertArrayEquals(b1, ConwayTx.rawItems(txBodies).get(1), "second tx body spliced verbatim");
    assertArrayEquals(w0, ConwayTx.rawItems(txWits).get(0), "witness sets carried in parallel");
  }

  @Test
  void doesNotForgeWhenNotLeader(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir);
    // Zero relative stake never leads below f = 1 (p = 1 - (1-f)^0 = 0).
    assertFalse(
        loop.forgeSlot(100, bytes(4, 32), Ratio.ZERO, Ratio.of(1, 2)).isPresent(),
        "a zero-stake pool does not forge");
    assertTrue(loop.chainDb().tip().isEmpty(), "the chain stays empty");
  }

  @Test
  void warmKesKeyPreEvolvesOffTheForgePathAndIsIdempotent(@TempDir Path dir) throws IOException {
    // #73: a fresh key sits at internal period 0; the FIRST forge would otherwise evolve it forward
    // to the slot's period (the one-time catch-up that dominates `kes` after a restart). Warming
    // pre-pays it.
    ForgeLoop loop = freshLoop(dir);
    long slot = 3 * SLOTS_PER_KES_PERIOD + 50; // KES period 3
    assertEquals(3, loop.warmKesKey(slot), "warms from period 0 to 3 ⇒ 3 evolutions");
    assertEquals(0, loop.warmKesKey(slot), "idempotent: already warmed ⇒ no further evolution");
    assertEquals(0, loop.warmKesKey(100), "never evolves backwards (period 0 < the warmed 3)");

    // The first forge at that period now does ZERO evolutions (the key is already there) and the
    // header still verifies — warming only pre-paid what forgeSlot's evolveTo would have done.
    byte[] nonce = bytes(4, 32);
    Ratio f = Ratio.of(1, 1);
    ForgeLoop.Forged forged = loop.forgeSlot(slot, nonce, Ratio.of(1, 1), f).orElseThrow();
    assertTrue(
        HeaderValidator.verify(forged.header(), nonce, Ratio.of(1, 1), f, SLOTS_PER_KES_PERIOD),
        "the forged header verifies after a pre-warmed key signs it");
  }

  @Test
  void warmKesKeyClampsAtTheOpcertWindowEnd(@TempDir Path dir) throws IOException {
    // The opcert window is [0, 64); warming to period 64 (or beyond) must be a no-op — that key
    // cannot sign there (KESAfterEndOCERT), and over-evolving would burn the remaining periods.
    ForgeLoop loop = freshLoop(dir);
    assertEquals(
        0, loop.warmKesKey(64 * SLOTS_PER_KES_PERIOD), "no evolution to/ past the window end");
  }

  @Test
  void refusesToForgeOutsideTheKesWindow(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir);
    // KES period 64 is one past the opcert's [0, 64) evolution window: the key cannot sign it.
    long slot = 64 * SLOTS_PER_KES_PERIOD;
    assertFalse(
        loop.forgeSlot(slot, bytes(4, 32), Ratio.of(1, 1), Ratio.of(1, 1)).isPresent(),
        "a slot beyond the KES window is not forged even when the pool leads");
    assertTrue(loop.chainDb().tip().isEmpty(), "the chain stays empty");
  }

  @Test
  void aFalseForgeableGateSkipsTheSlotEvenWhenLeadingAndKesAble(@TempDir Path dir)
      throws IOException {
    // #137: the producer installs its event-driven late-spin as this gate; when it decides "skip"
    // (the tip stayed stale past the window) forgeSlot must not forge, even with f=σ=1 (always
    // leads)
    // and inside the KES window. The gate is consulted after leadership + KES, before building.
    ForgeLoop loop = freshLoop(dir);
    loop.setForgeableGate((slot, tip) -> ForgeLoop.Verdict.skip());
    assertFalse(
        loop.forgeSlot(100, bytes(4, 32), Ratio.of(1, 1), Ratio.of(1, 1)).isPresent(),
        "a skip-verdict forgeable gate skips the slot even though the pool leads and can KES-sign"
            + " it");
    assertTrue(loop.chainDb().tip().isEmpty(), "no block appended");
  }

  @Test
  void theDefaultForgeableGateForgesAsBefore(@TempDir Path dir) throws IOException {
    // The default gate is always-true, so the existing forge path is unchanged (no producer
    // wiring).
    ForgeLoop loop = freshLoop(dir);
    assertTrue(
        loop.forgeSlot(100, bytes(4, 32), Ratio.of(1, 1), Ratio.of(1, 1)).isPresent(),
        "the default (always-true) forgeable gate forges as before");
  }

  // --- leader-VRF cert cache (#75 follow-on: don't re-prove the leader VRF the schedule proved)
  // ---

  /** freshLoop's VRF secret key (same seed), so a test can recompute the expected leader cert. */
  private static byte[] freshLoopVrfSecretKey() {
    return Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE)).secretKey();
  }

  /** The vrf_cert = [output, proof] out of a forged {@code [header_body, kes_signature]} header. */
  private static byte[][] vrfCertOf(byte[] header) {
    CborReader r = new CborReader(MemorySegment.ofArray(header));
    r.readArrayHeader(); // [header_body, kes_signature]
    byte[] hb = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    CborReader h = new CborReader(MemorySegment.ofArray(hb));
    h.readArrayHeader(); // 10-field header_body
    h.readUInt(); // block_number
    h.readUInt(); // slot
    h.readRawItem(); // prev_hash (null at genesis, or bytes)
    h.readByteString(); // issuer_vkey
    h.readByteString(); // vrf_vkey
    h.readArrayHeader(); // vrf_cert = [output, proof]
    byte[] output = h.readByteString().toArray(ValueLayout.JAVA_BYTE);
    byte[] proof = h.readByteString().toArray(ValueLayout.JAVA_BYTE);
    return new byte[][] {output, proof};
  }

  @Test
  void forgeReusesACachedLeaderVrfCertInsteadOfRecomputing(@TempDir Path dir) throws IOException {
    // The #75 schedule already proved this slot's leader VRF to decide leadership; the forge must
    // reuse that cert, not re-prove it. Proof: install a cache that returns a SENTINEL cert (bytes
    // no real prove would produce) — at f=σ=1 the pool leads regardless of the VRF output, so the
    // forge succeeds and, IF it used the cache, the header carries the sentinel. A recompute would
    // instead carry the genuine prove. The cache is also asserted consulted exactly once with the
    // forge's real (slot, epochNonce, vrfSecretKey).
    ForgeLoop loop = freshLoop(dir);
    byte[] nonce = bytes(4, 32);
    Ratio f = Ratio.of(1, 1);
    Ratio sigma = Ratio.of(1, 1); // always leads, so leadership is independent of the cert bytes

    byte[] sentinelOutput = new byte[64];
    Arrays.fill(sentinelOutput, (byte) 0x11);
    byte[] sentinelProof = new byte[80];
    Arrays.fill(sentinelProof, (byte) 0x22);
    BlockForge.VrfCert sentinel = new BlockForge.VrfCert(sentinelOutput, sentinelProof);

    AtomicInteger lookups = new AtomicInteger();
    AtomicReference<long[]> seenSlot = new AtomicReference<>();
    AtomicReference<byte[]> seenNonce = new AtomicReference<>();
    AtomicReference<byte[]> seenKey = new AtomicReference<>();
    loop.setLeaderVrfCache(
        (slot, epochNonce, vrfSecretKey) -> {
          lookups.incrementAndGet();
          seenSlot.set(new long[] {slot});
          seenNonce.set(epochNonce);
          seenKey.set(vrfSecretKey);
          return Optional.of(sentinel);
        });

    ForgeLoop.Forged forged = loop.forgeSlot(100, nonce, sigma, f).orElseThrow();

    assertEquals(1, lookups.get(), "the cache is consulted exactly once for the led slot");
    assertEquals(100, seenSlot.get()[0], "…with the forge's slot");
    assertArrayEquals(nonce, seenNonce.get(), "…the forge's epoch nonce");
    assertArrayEquals(freshLoopVrfSecretKey(), seenKey.get(), "…and the forge's VRF secret key");

    byte[][] headerCert = vrfCertOf(forged.header());
    assertArrayEquals(
        sentinelOutput, headerCert[0], "the header carries the CACHED vrf output ⇒ no re-prove");
    assertArrayEquals(
        sentinelProof, headerCert[1], "the header carries the CACHED vrf proof ⇒ no re-prove");
  }

  @Test
  void forgeFallsBackToAFreshProveOnACacheMiss(@TempDir Path dir) throws IOException {
    // A miss (empty ⇒ no schedule / η rolled / disabled) MUST fall back to a fresh evaluateVrf,
    // byte-identical to the pre-cache behaviour: the header verifies and carries exactly the cert a
    // fresh prove yields.
    ForgeLoop loop = freshLoop(dir);
    byte[] nonce = bytes(4, 32);
    Ratio f = Ratio.of(1, 1);
    Ratio sigma = Ratio.of(1, 1);

    AtomicInteger lookups = new AtomicInteger();
    loop.setLeaderVrfCache(
        (slot, epochNonce, vrfSecretKey) -> {
          lookups.incrementAndGet();
          return Optional.empty(); // simulate a miss: the forge must recompute
        });

    ForgeLoop.Forged forged = loop.forgeSlot(100, nonce, sigma, f).orElseThrow();
    assertEquals(1, lookups.get(), "the cache is consulted (and missed)");
    assertTrue(
        HeaderValidator.verify(forged.header(), nonce, sigma, f, SLOTS_PER_KES_PERIOD),
        "a cache miss forges a header that verifies (the recompute path)");

    BlockForge.VrfCert fresh = BlockForge.evaluateVrf(100, nonce, freshLoopVrfSecretKey());
    byte[][] headerCert = vrfCertOf(forged.header());
    assertArrayEquals(fresh.output(), headerCert[0], "miss ⇒ header carries a fresh prove output");
    assertArrayEquals(fresh.proof(), headerCert[1], "miss ⇒ header carries a fresh prove proof");
  }

  @Test
  void aNullLeaderVrfCacheRestoresTheRecomputeDefault(@TempDir Path dir) throws IOException {
    // Installing null restores the always-recompute default (no NPE), so wiring that clears the
    // cache leaves the forge exactly as it was before the optimization.
    ForgeLoop loop = freshLoop(dir);
    byte[] nonce = bytes(4, 32);
    Ratio f = Ratio.of(1, 1);
    Ratio sigma = Ratio.of(1, 1);
    loop.setLeaderVrfCache(null);
    ForgeLoop.Forged forged = loop.forgeSlot(100, nonce, sigma, f).orElseThrow();
    assertTrue(
        HeaderValidator.verify(forged.header(), nonce, sigma, f, SLOTS_PER_KES_PERIOD),
        "a null cache forges via a fresh prove, exactly as before");
    BlockForge.VrfCert fresh = BlockForge.evaluateVrf(100, nonce, freshLoopVrfSecretKey());
    assertArrayEquals(fresh.output(), vrfCertOf(forged.header())[0], "recompute output unchanged");
  }

  @Test
  void forgesADijkstraRankingBlockAtTheDijkstraMajor(@TempDir Path dir) throws IOException {
    // T1.1 (#47): the enacted protocol major resolves (via the Era registry, not a hard-coded
    // branch) to Dijkstra (major 12), so the forge produces an arm-8 6-segment Leios ranking block
    // — NOT a Conway arm-7 block. The body hash commits over the four Conway segments + the two
    // no-cert placeholder segments (leios_cert = nil (0xf6), peras_cert = nil), and the resulting
    // bytes decode through DijkstraBlock with a valid body-hash binding.
    ForgeLoop loop = freshLoop(dir, Era.DIJKSTRA.protocolMajorLow()); // 12
    byte[] nonce = bytes(4, 32);
    Ratio one = Ratio.of(1, 1);

    long slot = 12_345L;
    ForgeLoop.Forged forged = loop.forgeSlot(slot, nonce, one, one).orElseThrow();
    assertEquals(0, forged.blockNo(), "first block is number 0");
    assertEquals(slot, forged.slot(), "slot round-trips");

    // The cardanoBlock the relay re-serves is the Dijkstra union arm 8, and it decodes as a
    // Dijkstra ranking block whose recomputed body hash binds to the forged header.
    byte[] cardanoBlock = loop.chainDb().tip().orElseThrow().body();
    assertEquals(Era.DIJKSTRA.blockArm(), blockUnionArm(cardanoBlock), "cardanoBlock arm 8");
    DijkstraBlock rb = DijkstraBlock.decode(cardanoBlock);
    assertEquals(forged.blockNo(), rb.header().blockNo(), "block_no round-trips via decode");
    assertEquals(slot, rb.header().slot(), "slot round-trips via decode");
    assertEquals(0, rb.transactionCount(), "an empty Dijkstra block");
    assertFalse(rb.carriesLeiosCert(), "no Leios cert (nil placeholder)");
    assertFalse(rb.carriesPerasCert(), "no Peras cert (nil placeholder)");
    assertTrue(rb.bodyHashValid(), "the forged Dijkstra block's body hash binds to its header");

    // The ChainSync ns8 header is wrapped at the Dijkstra telescope index 7 (not Conway's 6).
    assertEquals(
        Era.DIJKSTRA.telescopeIndex(),
        ns8EraIndex(loop.chainDb().tip().orElseThrow().header()),
        "the ns8 ChainSync header is tagged with the Dijkstra telescope index");
  }

  @Test
  void forgesADijkstraBlockCarryingTransactions(@TempDir Path dir) throws IOException {
    // T1.1 (#47): a non-empty Dijkstra block — the four Conway body segments carry the txs and the
    // body-hash binding still holds over all six segments.
    ForgeLoop loop = freshLoop(dir, Era.DIJKSTRA.protocolMajorLow());
    byte[] nonce = bytes(4, 32);
    Ratio one = Ratio.of(1, 1);

    byte[] b0 = new CborWriter().writeUInt(111).toByteArray();
    byte[] w0 = new CborWriter().writeMapHeader(0).toByteArray();
    List<RawTx> txs = List.of(new RawTx(b0, w0, null, true));
    ForgeLoop.Forged forged = loop.forgeSlot(777, nonce, one, one, txs).orElseThrow();

    DijkstraBlock rb = DijkstraBlock.decode(loop.chainDb().tip().orElseThrow().body());
    assertEquals(1, rb.transactionCount(), "the Dijkstra block carries its one transaction");
    assertArrayEquals(b0, rb.transactionBodies().get(0), "tx body spliced verbatim into the RB");
    assertTrue(rb.bodyHashValid(), "the non-empty Dijkstra block's body hash binds");
    assertEquals(777, forged.slot());
  }

  /**
   * H-7: a REAL {@link ForgeLoop#setPerasCertSource} embedding: the forged Dijkstra block
   * carries the exact Peras segment, {@code header.bodySize} honestly stamps the enlarged body
   * (not the pre-Peras size), the body hash binds, and an oversized segment against a finite
   * {@code maxBlockBodySize} refuses the slot (BLOCK_TOO_LARGE) instead of emitting an
   * over-limit block.
   */
  @Test
  void forgesDijkstraBlockWithPerasCertSegmentAndHonestBodySize(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir, Era.DIJKSTRA.protocolMajorLow()); // 12
    byte[] nonce = bytes(4, 32);
    Ratio one = Ratio.of(1, 1);
    // Synthetic segment in the ledger slot form (byte string wrapping a cert-shaped CBOR item).
    byte[] certBytes = new CborWriter().writeArrayHeader(2).writeUInt(0).writeBytes(bytes(9, 48)).toByteArray();
    byte[] segment = new CborWriter().writeBytes(certBytes).toByteArray();
    loop.setPerasCertSource(slot -> Optional.of(segment));

    ForgeLoop.Forged forged = loop.forgeSlot(4242, nonce, one, one).orElseThrow();
    DijkstraBlock rb = DijkstraBlock.decode(loop.chainDb().tip().orElseThrow().body());
    assertTrue(rb.carriesPerasCert(), "forged block carries the Peras cert segment");
    assertArrayEquals(segment, rb.perasCert().orElseThrow(), "segment spliced verbatim");
    assertTrue(rb.bodyHashValid(), "body hash binds over the Peras segment");
    assertEquals(forged.bodySize(), rb.header().bodySize(), "header.bodySize stamps the real body");
    assertTrue(
        rb.header().bodySize() > DijkstraBlock.absentPerasCertSegment().length + 16,
        "body grew by the segment, not just the 1-byte absent placeholder: " + rb.header().bodySize());

    // Oversized segment vs finite limit: slot refused, no block emitted for it.
    loop.setMaxBlockBodySizeSupplier(() -> 10L);
    assertTrue(
        loop.forgeSlot(4343, nonce, one, one).isEmpty(),
        "oversized Peras segment must refuse the slot (BLOCK_TOO_LARGE)");
    assertEquals(4242, loop.chainDb().tip().orElseThrow().slotNo(), "tip unchanged after refusal");
  }

  @Test
  void keepsForgingConwayBlocksAtAConwayMajor(@TempDir Path dir) throws IOException {
    // T1.1 (#47): at a Conway-window major the forge path is UNCHANGED — an arm-7 conway_block, the
    // ns8 header at Conway's telescope index 6, and a header that passes Conway header validation.
    ForgeLoop loop = freshLoop(dir, Era.CONWAY.protocolMajorHigh()); // 11
    byte[] nonce = bytes(4, 32);
    Ratio one = Ratio.of(1, 1);

    ForgeLoop.Forged forged = loop.forgeSlot(100, nonce, one, one).orElseThrow();
    byte[] cardanoBlock = loop.chainDb().tip().orElseThrow().body();
    assertEquals(Era.CONWAY.blockArm(), blockUnionArm(cardanoBlock), "Conway cardanoBlock arm 7");
    assertEquals(
        Era.CONWAY.telescopeIndex(),
        ns8EraIndex(loop.chainDb().tip().orElseThrow().header()),
        "the ns8 ChainSync header carries the Conway telescope index");
    assertTrue(
        HeaderValidator.verify(forged.header(), nonce, one, one, SLOTS_PER_KES_PERIOD),
        "the forged Conway header still verifies");
  }

  // --- WP2/WP3b telemetry: vrf_cache_status side-channel + the split-stage telescoping ---

  @Test
  void reportsCacheDisabledWhenNoLeaderVrfCacheIsWired(@TempDir Path dir) throws IOException {
    // The default (LeaderVrfCache.NONE, the single-pool / sole-producer path): a forge recomputes
    // the VRF and the status side-channel reports CACHE_DISABLED, not a false HIT.
    ForgeLoop loop = freshLoop(dir);
    loop.forgeSlot(100, bytes(4, 32), Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    assertEquals(
        ForgeLoop.VrfCacheStatus.CACHE_DISABLED,
        loop.lastVrfCacheStatus(),
        "no cache wired ⇒ CACHE_DISABLED");
  }

  @Test
  void reportsHitWhenTheCacheServesACert(@TempDir Path dir) throws IOException {
    // A cache that serves a cert ⇒ the status side-channel is HIT (no second status() probe).
    ForgeLoop loop = freshLoop(dir);
    byte[] nonce = bytes(4, 32);
    BlockForge.VrfCert real = BlockForge.evaluateVrf(100, nonce, freshLoopVrfSecretKey());
    loop.setLeaderVrfCache(
        new ForgeLoop.LeaderVrfCache() {
          @Override
          public Optional<BlockForge.VrfCert> lookup(long s, byte[] n, byte[] k) {
            return Optional.of(real);
          }

          @Override
          public ForgeLoop.VrfCacheStatus status(long s, byte[] n, byte[] k) {
            return ForgeLoop.VrfCacheStatus.HIT;
          }
        });
    loop.forgeSlot(100, nonce, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    assertEquals(ForgeLoop.VrfCacheStatus.HIT, loop.lastVrfCacheStatus(), "cache hit ⇒ HIT");
  }

  @Test
  void aMissRecordsTheProbedReason(@TempDir Path dir) throws IOException {
    // A miss consults the cheap status probe to classify WHY it fell back — the preprod diagnostic.
    ForgeLoop loop = freshLoop(dir);
    loop.setLeaderVrfCache(
        new ForgeLoop.LeaderVrfCache() {
          @Override
          public Optional<BlockForge.VrfCert> lookup(long s, byte[] n, byte[] k) {
            return Optional.empty();
          }

          @Override
          public ForgeLoop.VrfCacheStatus status(long s, byte[] n, byte[] k) {
            return ForgeLoop.VrfCacheStatus.NO_SCHEDULE;
          }
        });
    loop.forgeSlot(100, bytes(4, 32), Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    assertEquals(
        ForgeLoop.VrfCacheStatus.NO_SCHEDULE,
        loop.lastVrfCacheStatus(),
        "a miss records the probe's reason");
  }

  @Test
  void aMissWhoseProbeRacesToHitIsRecordedAsUnknown(@TempDir Path dir) throws IOException {
    // Defensive: if the probe now says HIT on a real miss (an η-settled race), record UNKNOWN
    // rather than claim a hit the forge did not actually use.
    ForgeLoop loop = freshLoop(dir);
    loop.setLeaderVrfCache(
        new ForgeLoop.LeaderVrfCache() {
          @Override
          public Optional<BlockForge.VrfCert> lookup(long s, byte[] n, byte[] k) {
            return Optional.empty();
          }

          @Override
          public ForgeLoop.VrfCacheStatus status(long s, byte[] n, byte[] k) {
            return ForgeLoop.VrfCacheStatus.HIT; // raced
          }
        });
    loop.forgeSlot(100, bytes(4, 32), Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    assertEquals(
        ForgeLoop.VrfCacheStatus.UNKNOWN,
        loop.lastVrfCacheStatus(),
        "a miss whose probe raced to HIT is UNKNOWN, never a false hit");
  }

  @Test
  void stageTimingSplitTelescopesToTheOldKesAggregate(@TempDir Path dir) throws IOException {
    // After a real forge the seven split sub-buckets sum to kesNanos() (the old tSign - tVrf), and
    // every bucket is non-negative — the invariant the old forge-metrics kes_ms column relies on.
    ForgeLoop loop = freshLoop(dir);
    loop.forgeSlot(100, bytes(4, 32), Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    ForgeLoop.StageTiming st = loop.lastStageTiming();
    long sum =
        st.kesEvolveNanos()
            + st.forgeGateNanos()
            + st.tipReadNanos()
            + st.bodyBuildNanos()
            + st.bodyHashOrCertNanos()
            + st.headerBodyNanos()
            + st.kesSignNanos();
    assertEquals(sum, st.kesNanos(), "the split sub-buckets sum to the back-compat kes aggregate");
    assertTrue(st.vrfNanos() >= 0, "vrf non-negative");
    assertTrue(st.kesEvolveNanos() >= 0, "kes_evolve non-negative");
    assertTrue(st.tipReadNanos() >= 0, "tip_read non-negative");
    assertTrue(st.kesSignNanos() >= 0, "kes_sign non-negative");
    assertTrue(st.encNanos() >= 0, "enc non-negative");
    assertTrue(st.appendNanos() >= 0, "append non-negative");
  }
}
