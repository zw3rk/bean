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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.HeaderValidator;
import com.zw3rk.bean.consensus.LeaderElection;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.StakeSnapshots;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.HeaderMonitor;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HexFormat;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Gate 1 of lode/plan/leadership-enforcement-flip.md, on the <b>real mainnet header</b> that wedged
 * node-1's follow for 9.5 days (#156): slot {@code 193280677}, epoch 645, issuer {@code
 * d679d78b…}, rejected 446 769 times by {@code PeerHeaderValidator} until the {@code
 * -Dcardano.bean.peer.leadership.off=true} kill-switch was applied on 2026-08-02.
 *
 * <p><b>What this decides.</b> The kill-switch short-circuits the reject before {@code [hdr-diag]}
 * can print, so no live diagnostic of the failing sub-check was ever captured. This test recovers
 * the same information offline and answers the question Gate 1 exists for — <em>was the wedge a
 * marginal σ miss (the σ-1…σ-6 class, which the σ-6 fix would move) or something else?</em> — by
 * pinning, from the header bytes alone:
 *
 * <ol>
 *   <li>the σ-independent trust chain (op-cert → KES → VRF certificate) <b>passes</b> against the
 *       epoch-645 η the node itself logged, which exonerates η, the KES/op-cert state and the VRF
 *       proof, and localises the reject to step 4 — the leader-stake threshold;
 *   <li>the exact {@code leaderValue}, hence the <b>critical σ*</b> — the smallest relative stake
 *       that admits this header. Every σ ≥ σ* admits, every σ &lt; σ* rejects
 *       ({@code 1−(1−f)^σ} is strictly increasing in σ), so σ* is the whole leadership verdict
 *       reduced to one number that can be compared against the issuing pool's real mainnet stake.
 * </ol>
 *
 * <p><b>Evidence, not fixtures.</b> The header is real mainnet chain data read out of a copy of
 * node-1's own {@link com.zw3rk.bean.storage.ImmutableDb} segments, so it is <em>not</em>
 * committed here — captures and raw evidence never enter the repository. Point {@code
 * -Dbean.evidence.dir=<dir>} at a directory holding the segment files and the test runs; without
 * it, it skips. Reproduce the directory with:
 *
 * <pre>{@code
 * rsync -a node.example.com:/srv/bean-db/node/immutable/ ~/bean-156-evidence/immutable/
 * ./gradlew :node-app:test --tests '*Regression_156_mainnet_wedge_header_leadership' \
 *     -Dbean.evidence.dir=$HOME/bean-156-evidence
 * }</pre>
 *
 * <p>The two non-evidence assertions below (σ* bracketing, monotonicity) are pure and always run.
 */
final class Regression_156_mainnet_wedge_header_leadership {

  /** The mainnet header node-1 rejected 446 769 times, freezing the follow at tip 193280643. */
  private static final long WEDGE_SLOT = 193_280_677L;

  /** The last header node-1 accepted before the wedge — the positive control. */
  private static final long LAST_ACCEPTED_SLOT = 193_280_643L;

  /**
   * η for mainnet epoch 645, as node-1 logged it itself ({@code 📅 epoch 645 leadership inputs}, on
   * 2026-07-23T21:45:25Z and again on 2026-08-02T10:05:32Z — identical across the wedge, i.e. the
   * node never disagreed with itself about η). Independently confirmed by this test: the header's
   * VRF certificate only verifies against the correct epoch nonce.
   */
  private static final byte[] ETA_645 =
      HexFormat.of()
          .parseHex("d11338ca62d2ca9720bbe7277b75fcb40eb9ff0015b44170e637642dcef7614f");

  /** Mainnet active-slot coefficient. */
  private static final Ratio F = Ratio.of(1, 20);

  @Test
  @DisplayName("the wedged mainnet header's crypto chain passes — the reject was the σ threshold")
  void cryptoChainPassesSoTheRejectWasLeadership() throws IOException {
    BlockHeader header = evidenceHeader(WEDGE_SLOT);
    Assumptions.assumeTrue(header != null, "no -Dbean.evidence.dir with mainnet segments");

    // Steps 1-3 (op-cert / KES / VRF certificate) with the logged η, σ irrelevant. Passing here
    // means η, the KES key, the op-cert and the VRF proof were all correct at the moment of the
    // wedge — so the only check left that could have rejected the header is step 4, leadership.
    assertTrue(
        HeaderValidator.verify(
            header.rawHeader(),
            ETA_645,
            Ratio.ZERO,
            F,
            HeaderMonitor.SLOTS_PER_KES_PERIOD,
            HeaderMonitor.MAX_KES_EVOLUTIONS,
            /* checkLeadership= */ false),
        "op-cert/KES/VRF must verify against the epoch-645 η the node logged");

    // Same for the last header the node DID accept: the two differ only in the leadership step.
    BlockHeader accepted = evidenceHeader(LAST_ACCEPTED_SLOT);
    assertTrue(
        HeaderValidator.verify(
            accepted.rawHeader(),
            ETA_645,
            Ratio.ZERO,
            F,
            HeaderMonitor.SLOTS_PER_KES_PERIOD,
            HeaderMonitor.MAX_KES_EVOLUTIONS,
            /* checkLeadership= */ false),
        "the accepted predecessor verifies under the same η — the two are not distinguished by η");
  }

  @Test
  @DisplayName("the wedged header's critical σ* is recovered exactly from the header bytes")
  void criticalSigmaIsRecoverable() throws IOException {
    BlockHeader header = evidenceHeader(WEDGE_SLOT);
    Assumptions.assumeTrue(header != null, "no -Dbean.evidence.dir with mainnet segments");

    BigInteger leaderValue = LeaderElection.leaderValue(header.vrfOutput());
    long critical = criticalSigmaNumerator(leaderValue, F);

    // The bracket IS the verdict: just below σ* the header is rejected, at σ* it is admitted.
    assertFalse(
        LeaderElection.isLeader(leaderValue, Ratio.of(critical - 1, SIGMA_SCALE), F),
        "σ just below σ* must reject — σ* is the exact flip point");
    assertTrue(
        LeaderElection.isLeader(leaderValue, Ratio.of(critical, SIGMA_SCALE), F),
        "σ* itself must admit the header");

    // Pinned: this is the whole leadership verdict for the wedge header, over real mainnet bytes.
    // It is also a from-real-data regression on the leader-value + NonIntegral/FixedPoint threshold
    // arithmetic — a change to either moves this number.
    assertEquals(2_554_142_138L, critical, "σ* for the #156 wedge header (0.2554142138 %% of stake)");

    System.out.printf(
        "[gate1] slot %d leaderValue=%s critical σ* = %d/%d = %.12f%n",
        WEDGE_SLOT, leaderValue.toString(16), critical, SIGMA_SCALE, (double) critical / SIGMA_SCALE);
  }

  @Test
  @DisplayName("the issuing pool's real mainnet σ is compared against σ* — marginal or gross?")
  void realSigmaVersusCriticalSigma() throws IOException {
    BlockHeader header = evidenceHeader(WEDGE_SLOT);
    Assumptions.assumeTrue(header != null, "no -Dbean.evidence.dir with mainnet segments");
    byte[] state = evidenceMithrilState();
    Assumptions.assumeTrue(state != null, "no mithril-state-* in -Dbean.evidence.dir");

    String issuer = HexFormat.of().formatHex(header.issuerVkeyHash());
    long critical = criticalSigmaNumerator(LeaderElection.leaderValue(header.vrfOutput()), F);

    // nesPd — cardano-node's OWN σ for the snapshot's epoch. Authoritative, not bean's arithmetic.
    PoolDistribution nesPd = SnapshotLoader.loadPoolDistr(state);
    // ssStakeMark (index 0) — the snapshot frozen at the boundary INTO the state's epoch, i.e. the
    // σ that governs leadership one epoch later. The closest to epoch 645 this snapshot can offer:
    // σ(645) itself is frozen at the 644 boundary, ~1898 slots after this state was taken.
    PoolDistribution mark =
        StakeSnapshots.distributionOf(
            SnapshotLoader.loadStakeSnapshot(state, 0), SnapshotLoader.loadStakePoolVrfKeys(state));

    System.out.printf(
        "[gate1] snapshot epoch %d, issuer %s: σ(nesPd)=%s σ(mark)=%s | σ* = %.12f%n",
        SnapshotLoader.loadEpoch(state),
        issuer,
        describe(nesPd, issuer),
        describe(mark, issuer),
        (double) critical / SIGMA_SCALE);

    // THE Gate 1 finding. The issuer is a large mainnet pool whose σ sits a few parts in 10 000
    // BELOW σ*, on both epoch-643 snapshots — the numerator (54 629 264 107 418 lovelace) is
    // identical in both, so what decides this header is the TOTAL ACTIVE STAKE DENOMINATOR, to
    // ~0.03 % precision. The network admitted the block, so the real σ at the 644 boundary (which
    // no snapshot on disk carries — bean froze it itself, 1898 slots after this state was taken)
    // must have risen just past σ*. That makes #156 a marginal-win false-reject of exactly the
    // σ-1…σ-6 family, and localises it to the shared denominator rather than to η or the crypto.
    double nesPdSigma = sigmaOf(nesPd, issuer);
    double markSigma = sigmaOf(mark, issuer);
    assertTrue(nesPdSigma > 0, "the wedge header's issuer must be a real, staked mainnet pool");
    assertTrue(
        nesPdSigma < (double) critical / SIGMA_SCALE && markSigma < (double) critical / SIGMA_SCALE,
        "both epoch-643 σ values sit below σ*: the header is marginal, not grossly under-stake");
    assertTrue(
        markSigma > 0.999 * (double) critical / SIGMA_SCALE,
        "and within 0.1 % of σ* — the verdict turns on the denominator's 4th significant digit");
  }

  /** This pool's relative stake in {@code pd}, or 0 when absent. */
  private static double sigmaOf(PoolDistribution pd, String poolIdHex) {
    return pd.pools().stream()
        .filter(p -> HexFormat.of().formatHex(p.poolId()).equals(poolIdHex))
        .mapToDouble(p -> (double) p.stakeNumerator() / p.stakeDenominator())
        .findFirst()
        .orElse(0.0);
  }

  /** {@code numerator/denominator = value} for the log, or {@code absent}. */
  private static String describe(PoolDistribution pd, String poolIdHex) {
    return pd.pools().stream()
        .filter(p -> HexFormat.of().formatHex(p.poolId()).equals(poolIdHex))
        .map(p -> p.stakeNumerator() + "/" + p.stakeDenominator() + "=" + sigmaOf(pd, poolIdHex))
        .findFirst()
        .orElse("absent");
  }

  /** The cardano-node ledger-state bytes in the evidence dir ({@code mithril-state-*}), or null. */
  private static byte[] evidenceMithrilState() throws IOException {
    String dir = System.getProperty("bean.evidence.dir");
    if (dir == null || dir.isBlank()) {
      return null;
    }
    try (var files = Files.list(Path.of(dir))) {
      Path state =
          files
              .filter(p -> p.getFileName().toString().startsWith("mithril-state"))
              .findFirst()
              .orElse(null);
      return state == null ? null : Files.readAllBytes(state);
    }
  }

  @Test
  @DisplayName("bean's σ aggregation reproduces cardano-node's own nesPd denominator bit-exactly")
  void beansAggregationMatchesUpstreamNesPd() throws IOException {
    byte[] state = evidenceMithrilState();
    Assumptions.assumeTrue(state != null, "no mithril-state-* in -Dbean.evidence.dir");

    // A real-data oracle for the WHOLE σ aggregation path, and the sharpest one available offline.
    // nesPd is the distribution cardano-node itself computed and stored; bean re-derives one from
    // the stored `set` snapshot through the same StakeSnapshots.distributionOf every self-frozen
    // mark goes through. Gate 1 showed #156 turns on the total-active-stake denominator to its
    // FOURTH significant digit, so this equality is what separates an aggregation defect from a
    // live-fold-input defect (σ-7) — with no replay at all.
    PoolDistribution nesPd = SnapshotLoader.loadPoolDistr(state);
    java.util.Map<String, byte[]> vrfs = SnapshotLoader.loadStakePoolVrfKeys(state);
    PoolDistribution fromSet =
        StakeSnapshots.distributionOf(SnapshotLoader.loadStakeSnapshot(state, 1), vrfs);

    assertEquals(
        nesPd.totalActiveStake(),
        fromSet.totalActiveStake(),
        "bean's aggregation of the stored `set` snapshot must reproduce cardano-node's own"
            + " ssTotalActiveStake exactly — this also pins the rotation convention (nesPd, the"
            + " distribution leadership uses in the snapshot's epoch, IS `set`) against real data");
    assertEquals(
        sigmaOf(nesPd, HexFormat.of().formatHex(evidenceHeader(WEDGE_SLOT).issuerVkeyHash())),
        sigmaOf(fromSet, HexFormat.of().formatHex(evidenceHeader(WEDGE_SLOT).issuerVkeyHash())),
        "and the wedge issuer's σ agrees between the two");

    // bean lists fewer pools than nesPd (2700 vs 2851 on this snapshot) because distributionOf
    // skips a pool absent from the freeze's own pool set.
    //
    // CORRECTION (σ-7, task #33). This comment used to read "that the TOTALS still match exactly
    // proves the omitted pools carry zero stake". That inference is INVALID and the conclusion was
    // false: distributionOf sums the denominator over ALL pools BEFORE it filters
    // (StakeSnapshots.java), so an omitted pool's stake stays in the total no matter what it is —
    // the totals match either way. Checked directly against nesPd's own per-pool
    // individualTotalPoolStake, 4 of the then-155 omitted pools carried real stake (up to
    // 215 000 573 476 lovelace) and therefore had σ = 0 in bean. Fixed by loading the snapshot's
    // own frozen pool set (SnapshotLoader.loadStakeSnapshot); the per-pool check now lives in
    // Regression_156_sigma7_selffrozen_vs_certified_distribution and
    // Regression_156_snapshot_frozen_pool_set_keeps_sigma.
    assertTrue(fromSet.pools().size() <= nesPd.pools().size(), "bean never invents a pool");
  }

  @Test
  @DisplayName("leadership is monotone in σ, so σ* is well defined (pure — no evidence needed)")
  void leadershipIsMonotoneInSigma() {
    // 1 − (1−f)^σ is strictly increasing in σ, so admission is monotone: this is what makes the
    // single number σ* a complete description of the leadership verdict for a fixed header. It is
    // also what makes two leadership SCHEDULES for the same epoch and η NESTED rather than
    // disjoint (see Regression_201_leadership_schedule_eta_freeze_gate).
    BigInteger leaderValue = BigInteger.TWO.pow(256).divide(BigInteger.valueOf(100)); // ~1 %
    boolean seenLeader = false;
    for (int permille = 1; permille <= 1000; permille++) {
      boolean led = LeaderElection.isLeader(leaderValue, Ratio.of(permille, 1000), F);
      if (seenLeader) {
        assertTrue(led, "admission must never revert as σ grows (σ=" + permille + "/1000)");
      }
      seenLeader |= led;
    }
    assertTrue(seenLeader, "a pool with σ=1 must lead a leader value at the 1 % quantile");
  }

  // --- helpers ---------------------------------------------------------------------------------

  /** σ is bisected over {@code n/SIGMA_SCALE}, i.e. to a resolution of 1e-12 relative stake. */
  private static final long SIGMA_SCALE = 1_000_000_000_000L;

  /**
   * The numerator (over {@link #SIGMA_SCALE}) of the smallest σ that admits {@code leaderValue}
   * under {@code f} — a bisection over {@link LeaderElection#isLeader}, which is monotone in σ (see
   * {@link #leadershipIsMonotoneInSigma}).
   */
  private static long criticalSigmaNumerator(BigInteger leaderValue, Ratio f) {
    long low = 0; // rejects (σ=0 never leads)
    long high = SIGMA_SCALE; // admits (σ=1 always leads for f>0)
    assertTrue(LeaderElection.isLeader(leaderValue, Ratio.of(high, SIGMA_SCALE), f), "σ=1 leads");
    while (high - low > 1) {
      long mid = low + (high - low) / 2;
      if (LeaderElection.isLeader(leaderValue, Ratio.of(mid, SIGMA_SCALE), f)) {
        high = mid;
      } else {
        low = mid;
      }
    }
    return high;
  }

  /**
   * The raw header bytes stored at {@code slot} in a copy of node-1's immutable segments, or {@code
   * null} when {@code -Dbean.evidence.dir} is unset/absent. Reads the {@link
   * com.zw3rk.bean.storage.ImmutableDb} record format directly ({@code [u64 blockNo, u64
   * slotNo, u32 hashLen, hash, u32 headerLen, header, u32 bodyLen, body]}) so the test needs no
   * writable store and never opens the live node's database. The stored bytes are the n2n-framed
   * header, so they are handed to {@link BlockHeader#decode} rather than {@code decodeConway}.
   */
  private static BlockHeader evidenceHeader(long slot) throws IOException {
    String dir = System.getProperty("bean.evidence.dir");
    if (dir == null || dir.isBlank()) {
      return null;
    }
    Path immutable = Path.of(dir).resolve("immutable");
    if (!Files.isDirectory(immutable)) {
      return null;
    }
    try (var segments = Files.list(immutable)) {
      for (Path segment : segments.sorted().toList()) {
        if (!segment.getFileName().toString().endsWith(".dat")) {
          continue;
        }
        byte[] found = headerInSegment(segment, slot);
        if (found != null) {
          // The store keeps the n2n-framed header ([era, tag-24 bytes]); decode() unwraps it.
          return BlockHeader.decode(found);
        }
      }
    }
    return null;
  }

  /** Scan one segment for {@code slot}'s record, returning its header bytes or {@code null}. */
  private static byte[] headerInSegment(Path segment, long slot) throws IOException {
    try (FileChannel channel = FileChannel.open(segment, StandardOpenOption.READ)) {
      long size = channel.size();
      long position = 0;
      while (position + 20 <= size) {
        ByteBuffer prefix = read(channel, position, 20);
        prefix.getLong(); // blockNo — unused, the slot is the key
        long recordSlot = prefix.getLong();
        int hashLength = prefix.getInt();
        if (hashLength != 32) {
          return null; // not a well-formed record boundary — stop rather than guess
        }
        long headerLengthAt = position + 20 + hashLength;
        int headerLength = read(channel, headerLengthAt, 4).getInt();
        long headerAt = headerLengthAt + 4;
        int bodyLength = read(channel, headerAt + headerLength, 4).getInt();
        if (recordSlot == slot) {
          return read(channel, headerAt, headerLength).array();
        }
        position = headerAt + headerLength + 4 + bodyLength;
      }
    }
    return null;
  }

  private static ByteBuffer read(FileChannel channel, long at, int length) throws IOException {
    ByteBuffer buffer = ByteBuffer.allocate(length);
    while (buffer.hasRemaining()) {
      if (channel.read(buffer, at + buffer.position()) < 0) {
        throw new IOException("short read at " + at);
      }
    }
    return buffer.flip();
  }

}
