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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * HDR27-1 — upstream's {@code HeaderSizeTooLarge} envelope check ({@code ehvHeaderSize <=
 * ccMaxBHSize}, {@code EnvelopeChecks.hs:74-91}).
 *
 * <p>{@code SnapshotLoader} skipped {@code maxBlockHeaderSize} at positional pparams index 4 and
 * neither {@link PeerHeaderValidator} nor {@link HeaderMonitor} measured the header against it, so
 * an oversized header was admitted and folded. Both now refuse an over-bound header before any
 * state mutation.
 */
final class Regression_hdr27_1_max_block_header_size_enforced {

  private static final byte[] ISSUER = filled(32, 0xAB);

  // ---- (-) the served array decodes maxBlockHeaderSize at index 4 -------------------------------

  @Test
  void minus_protocolParamsFromArrayDecodesMaxBlockHeaderSizeAtIndex4() {
    byte[] pparamsArray =
        new CborWriter()
            .writeArrayHeader(15)
            .writeUInt(44) // 0 minFeeA
            .writeUInt(155_381) // 1 minFeeB
            .writeUInt(90_112) // 2 maxBlockBodySize
            .writeUInt(16_384) // 3 maxTxSize
            .writeUInt(1_100) // 4 maxBlockHeaderSize (was skipped)
            .writeUInt(2_000_000) // 5 keyDeposit
            .writeUInt(500_000_000) // 6 poolDeposit
            .writeUInt(0) // 7 EMax
            .writeUInt(0) // 8 NOpt
            .writeUInt(0) // 9 A0
            .writeUInt(0) // 10 Rho
            .writeUInt(0) // 11 Tau
            .writeUInt(0) // 12 protocolVersion
            .writeUInt(0) // 13 minPoolCost
            .writeUInt(4_310) // 14 coinsPerUTxOByte
            .toByteArray();

    ProtocolParams pp = SnapshotLoader.protocolParamsFromArray(pparamsArray);

    assertEquals(1_100, pp.maxBlockHeaderSize(), "positional index 4 must decode");
    assertEquals(90_112, pp.maxBlockBodySize(), "the neighbouring field still decodes");
    assertEquals(
        ProtocolParams.MAX_BLOCK_HEADER_SIZE_UNSET,
        new ProtocolParams(0, 0).maxBlockHeaderSize(),
        "constructor forms default the bound to unset (fail-open)");
  }

  // ---- (-) PeerHeaderValidator refuses an oversize header without touching state ----------------

  @Test
  void minus_oversizeHeaderRefusedWithoutStateMutation() {
    PeerHeaderValidator v = validator(counters(ISSUER, 5));
    v.setMaxBlockHeaderSize(() -> 100L);

    byte[] epochNonceBefore = v.praosNonces().epoch().value().clone();

    assertFalse(
        v.verify(header(5, 6, new byte[200])),
        "a header of 200 bytes against a 100-byte bound must be refused");

    assertEquals(
        Map.of(HexFormat.of().formatHex(Blake2b.hash224(ISSUER)), 5L),
        v.opcertCountersSnapshot(),
        "the refused header must not advance the issuer's opcert counter");
    assertEquals(0L, v.currentEpoch(), "the refused header must not tick the epoch");
    assertTrue(
        Arrays.equals(epochNonceBefore, v.praosNonces().epoch().value()),
        "the refused header must not evolve the nonce");

    // The validator is still usable: a within-bound header at the next counter is admitted.
    assertTrue(
        v.verify(header(6, 6, new byte[50])),
        "after the refusal the original counter baseline still holds");
  }

  // ---- (-) HeaderMonitor throws in enforce mode, counts in monitor mode -------------------------

  @Test
  void minus_enforceModeThrowsHeaderSizeTooLarge() {
    byte[] raw = header(100, ISSUER, 6, 9);
    HeaderMonitor monitor = monitor(counters(ISSUER, 5), Set.of());
    monitor.setMaxBlockHeaderSize(() -> (long) raw.length - 1);
    monitor.setEnforce(true);

    HeaderValidationException refused =
        assertThrows(
            HeaderValidationException.class,
            () -> monitor.check(raw),
            "an oversize header must be refused in enforce mode");
    assertEquals(100, refused.slot());
    assertTrue(
        refused.getMessage().contains("HeaderSizeTooLarge"),
        "the refusal names the envelope rule: " + refused.getMessage());
    assertEquals(
        0, monitor.currentEpoch(), "the refusal happens before the epoch tick — nothing unwinds");
    assertEquals(1, monitor.divergenceCount(), "the refusal is counted as a divergence");
  }

  @Test
  void minus_monitorModeCountsAndRejectsTheVerdict() {
    byte[] raw = header(100, ISSUER, 6, 9);
    java.util.concurrent.atomic.AtomicLong bound =
        new java.util.concurrent.atomic.AtomicLong(raw.length - 1);
    HeaderMonitor monitor = monitor(counters(ISSUER, 5), Set.of());
    monitor.setMaxBlockHeaderSize(bound::get);

    assertFalse(monitor.check(raw), "an oversize header fails the verdict even in monitor mode");
    assertEquals(1, monitor.divergenceCount(), "the oversize header is counted as a divergence");

    // Monitor mode follows the adopted chain: a within-bound follow-up is still validated.
    bound.set(raw.length);
    assertTrue(
        monitor.check(header(200, ISSUER, 7, 9)),
        "monitor mode keeps following the adopted chain after counting the divergence");
  }

  // ---- (+) boundary and unset pass in both paths
  // -------------------------------------------------

  @Test
  void plus_exactSizeAndUnsetPassInBothValidators() {
    byte[] raw = header(100, ISSUER, 6, 9);

    // PeerHeaderValidator: length == max passes; max == 0 (unset) fails open.
    PeerHeaderValidator exact = validator(counters(ISSUER, 5));
    exact.setMaxBlockHeaderSize(() -> (long) raw.length);
    assertTrue(exact.verify(header(5, 6, new byte[raw.length])), "length == max must pass");

    // CN49 revised (the 2026-12-08 from-genesis wedge): a WIRED source that answers 0 fails
    // open for PeerHeaderValidator too — see cn49_* below — matching HeaderMonitor
    // (observe-only), asserted further down. Only a KNOWN exceeded bound refuses.

    PeerHeaderValidator unwired = validator(counters(ISSUER, 5));
    assertTrue(
        unwired.verify(header(5, 6, new byte[raw.length + 1])),
        "an unwired bound must fail open, as before this fix");

    // HeaderMonitor: length == max passes; unset passes.
    HeaderMonitor exactMonitor = monitor(counters(ISSUER, 5), Set.of());
    exactMonitor.setMaxBlockHeaderSize(() -> (long) raw.length);
    exactMonitor.setEnforce(true);
    assertTrue(exactMonitor.check(raw), "length == max must pass in enforce mode");
    assertEquals(0, exactMonitor.divergenceCount());

    HeaderMonitor unsetMonitor = monitor(counters(ISSUER, 5), Set.of());
    unsetMonitor.setMaxBlockHeaderSize(() -> 0L);
    unsetMonitor.setEnforce(true);
    assertTrue(unsetMonitor.check(raw), "an unset (0) bound must fail open in enforce mode");
  }

  // ---- CN49: a wired-but-unreadable bound refuses; a fully unwired validator still passes -------

  /**
   * CN49 revised (the 2026-12-08 from-genesis wedge): a wired source answering 0 — or throwing —
   * means the bound is UNKNOWN, not zero, and fails open (counted, logged once), exactly like an
   * unwired source and like the HeaderMonitor. Refusing on unknown wedged the header-first
   * from-genesis follow on every header (a snapshot-less boot whose genesis files are unreadable
   * leaves the BlockValidator on the shelley scalars, whose maxBlockHeaderSize is 0). A KNOWN
   * bound the header exceeds still refuses — see minus_oversizeHeaderRefusedWithoutStateMutation.
   */
  @Test
  void cn49_wiredSourceAnsweringZeroFailsOpen() {
    PeerHeaderValidator v = validator(counters(ISSUER, 5));
    v.setMaxBlockHeaderSize(() -> 0L);
    assertTrue(
        v.verify(header(5, 6, new byte[200])),
        "an unknown bound must fail open (the header is admitted, counted below)");
    assertEquals(1L, v.headerSizeUnknownCount(), "the unknown bound is counted, not silent");
    // The admission is real: the header folds (its counter is recorded under the header's
    // issuer identity, which this unit-test constructor carries verbatim).
    assertEquals(
        6L,
        v.opcertCountersSnapshot().get(HexFormat.of().formatHex(ISSUER)),
        "the admitted header advances the issuer's opcert counter");
  }

  /** CN49 revised: a wired source that throws fails open, as does a throwing per-slot schedule. */
  @Test
  void cn49_wiredSourceThatThrowsFailsOpen() {
    PeerHeaderValidator flat = validator(counters(ISSUER, 5));
    flat.setMaxBlockHeaderSize(
        () -> {
          throw new IllegalStateException("pparams unreadable");
        });
    assertTrue(flat.verify(header(5, 6, new byte[10])), "a throwing source fails open");
    assertEquals(1L, flat.headerSizeUnknownCount());
    PeerHeaderValidator perSlot = validator(counters(ISSUER, 5));
    perSlot.setMaxBlockHeaderSizeAt(
        slot -> {
          throw new IllegalStateException("schedule unreadable");
        });
    assertTrue(perSlot.verify(header(5, 6, new byte[10])), "a throwing schedule fails open");
    assertEquals(1L, perSlot.headerSizeUnknownCount());
  }

  /** CN49 (+): fully unwired (fixture) validators and readable bounds still admit. */
  @Test
  void cn49_unwiredAndReadableStillAdmit() {
    assertTrue(validator(counters(ISSUER, 5)).verify(header(5, 6, new byte[500])), "unwired");
    PeerHeaderValidator readable = validator(counters(ISSUER, 5));
    readable.setMaxBlockHeaderSizeAt(slot -> 1_100L);
    assertTrue(readable.verify(header(5, 6, new byte[1_100])), "length == bound");
    assertEquals(
        HeaderValidationSources.BOUND_UNAVAILABLE,
        HeaderValidationSources.strictMaxBlockHeaderSizeAt(1L, null, () -> 0L));
    assertEquals(0L, HeaderValidationSources.strictMaxBlockHeaderSizeAt(1L, null, null));
  }

  // ---- harness
  // -----------------------------------------------------------------------------------

  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);

  private static PeerHeaderValidator validator(Map<String, Long> seedOcert) {
    return new PeerHeaderValidator(
        new PraosNonces(
            new Nonce(filled(32, 0x01)),
            new Nonce(filled(32, 0x02)),
            new Nonce(filled(32, 0x03)),
            new Nonce(filled(32, 0x04)),
            new Nonce(filled(32, 0x05))),
        0L,
        seedOcert,
        -1L,
        Map.of(),
        TEN_SLOT_EPOCHS,
        2L,
        (r, n, s, l, k) -> true, // scripted crypto: accept (the size gate runs before it)
        100);
  }

  private static BlockHeader header(long slot, long opcert, byte[] rawHeader) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        slot,
        slot,
        new byte[0],
        ISSUER,
        filled(64, 0x20),
        1L,
        filled(32, 0x44),
        opcert,
        9L,
        0L,
        rawHeader);
  }

  private static HeaderMonitor monitor(Map<String, Long> ocertCounters, Set<Long> failingSlots) {
    PraosNonces nonces =
        new PraosNonces(
            new Nonce(filled(32, 0x0E)), // epoch
            Nonce.NEUTRAL, // evolving
            Nonce.NEUTRAL, // candidate
            Nonce.NEUTRAL, // lab
            Nonce.NEUTRAL); // lastEpochBlock
    return new HeaderMonitor(
        nonces,
        0,
        EpochSchedule.forNetwork("preview"),
        distrWith(ISSUER, 1, 100),
        ocertCounters,
        Ratio.of(1, 20),
        HeaderMonitor.randomnessStabilisationWindow(432), // Preview k = 432
        129_600,
        62,
        (raw, nonce, sigma, f, kesPeriod, maxKes, leadership, vrfHash) ->
            !failingSlots.contains(slotOf(raw)));
  }

  private static long slotOf(byte[] raw) {
    return BlockHeader.decodeConway(raw).slot();
  }

  private static PoolDistribution distrWith(byte[] issuerVkey, long num, long den) {
    byte[] poolId = Blake2b.hash224(issuerVkey); // poolId = Blake2b-224(cold vkey)
    return new PoolDistribution(
        List.of(new PoolDistribution.PoolStake(poolId, filled(32, 0x01), num, den, 1_000_000)),
        1_000_000);
  }

  private static Map<String, Long> counters(byte[] issuerVkey, long counter) {
    return Map.of(HexFormat.of().formatHex(Blake2b.hash224(issuerVkey)), counter);
  }

  /**
   * A Conway header [header_body, kes_sig] with the given slot, issuer, operational-cert counter
   * and protocol major version (other fields filler).
   */
  private static byte[] header(
      long slot, byte[] issuerVkey, long opcertCounter, long protocolMajor) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1) // 0 block_number
        .writeUInt(slot) // 1 slot
        .writeNull() // 2 prev_hash
        .writeBytes(issuerVkey) // 3 issuer cold vkey
        .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44)) // 5 vrf_cert [output, proof]
        .writeUInt(4) // 6 block_body_size
        .writeBytes(filled(32, 0x55)) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x66))
        .writeUInt(opcertCounter) // 8 operational_cert: [hot_vkey, counter, kes_period, sigma]
        .writeUInt(0)
        .writeBytes(filled(64, 0x77))
        .writeArrayHeader(2)
        .writeUInt(protocolMajor)
        .writeUInt(0) // 9 [protocol_version major, minor]
        .writeBytes(filled(448, 0x88)) // body_signature (KES)
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
