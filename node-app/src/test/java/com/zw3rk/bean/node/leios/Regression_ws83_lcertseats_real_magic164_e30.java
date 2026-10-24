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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosBlsStake;
import com.zw3rk.bean.consensus.leios.LeiosCertVerifier;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosPopDst;
import com.zw3rk.bean.consensus.leios.LeiosSeatCommittee;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.StakeSnapshots;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * L-CERT-SEATS (WS83) on real magic-164 data — the same epoch-30 extraction WS72 built for
 * L-CERT-C4 (`G/data/ws72/`, `reports/WS72.md` §3: 142 pools registered for this epoch, 4 with no
 * delegated stake; bean's own committee, built from {@code nesPd}'s shape, verified 5 of the
 * epoch's 196 real certificates).
 *
 * <p><b>The candidate set and the seating are the real production code.</b> The {@link
 * PoolDistribution} under test comes from the actual fix ({@link
 * StakeSnapshots#leiosCandidateDistributionOf}, contrasted against the unfixed {@link
 * StakeSnapshots#distributionOf}), and seat order/truncation comes from the actual production
 * selector ({@link LeiosSeatCommittee#selectTopByCount}, the same rule {@code
 * LeiosProducerService.buildW32CommitteeState} uses for both the certificate verifier and the
 * producer's vote committee). Only the KEY for each seat is resolved outside that selector: the
 * fixture's {@code S} rows carry bean's own seats' {@code leios_pubkey} <em>after</em> the proof of
 * possession was already checked by the node that produced this extraction (TSV header: "key =
 * leios_pubkey after the PoP check") — there is no PoP left to re-verify for them. Only the {@code
 * X} rows (the unstaked pools this fix newly seats) carry the raw {@code vk‖PoP}, PoP-checked here
 * exactly as upstream's {@code mkLeiosCommittee} does. This mirrors the WS72 fixture's own {@code
 * upstreamSeats}/{@code committee} split, now driven by the fixed candidate source instead of a
 * hand-written pool list.
 *
 * <p>Upstream (cardano-ledger {@code d93c6546}): {@code mkSetSnapShot} seats the committee from
 * {@code leiosCandidates (ssStakePoolsSnapShot msSnapShot)} — EVERY registered pool, zero stake
 * included ({@code State/SnapShots.hs:506-516,600-605,619-631}); {@code calculatePoolDistr'} (the
 * source of {@code nesPd}/{@link StakeSnapshots#distributionOf}) instead guards {@code
 * spssNumDelegators > 0} ({@code :654}) — the asymmetry bean's committee construction had missed.
 */
final class Regression_ws83_lcertseats_real_magic164_e30 {

  private static final long EPOCH = 30;
  private static final String TSV = "/leios/magic164-e" + EPOCH + "-committee.tsv";
  private static final HexFormat HEX = HexFormat.of();

  /**
   * {@code dijkstra-genesis.json} {@code leiosCommitteeSize} (WS72 report §3; prototype-2026w36).
   */
  private static final long COMMITTEE_SIZE = 900;

  private record Cert(byte[] parent, byte[] bytes) {}

  private record Fixture(
      long tauNum,
      long tauDen,
      long total,
      Map<String, Long> stakes,
      Map<String, byte[]> keys,
      List<Cert> certs) {}

  private static Fixture load() throws IOException {
    long[] t = null;
    Map<String, Long> stakes = new HashMap<>();
    Map<String, byte[]> keys = new HashMap<>();
    List<Cert> certs = new ArrayList<>();
    for (String line : resource(TSV).split("\n")) {
      if (line.isBlank() || line.startsWith("#")) {
        continue;
      }
      String[] f = line.split("\t");
      switch (f[0]) {
        case "T" ->
            t = new long[] {Long.parseLong(f[1]), Long.parseLong(f[2]), Long.parseLong(f[3])};
        case "S" -> {
          stakes.put(f[2], Long.parseLong(f[3]));
          if (!f[4].equals("-")) {
            keys.put(f[2], HEX.parseHex(f[4])); // already the PoP-checked leios_pubkey (96 B)
          }
        }
        case "X" -> {
          stakes.put(f[1], 0L); // registered, no delegated stake — the L-CERT-SEATS pools
          if (!f[2].equals("-")) {
            keys.put(f[1], HEX.parseHex(f[2])); // raw vk‖PoP (144 B), unverified
          }
        }
        case "R" -> certs.add(new Cert(HEX.parseHex(f[1]), HEX.parseHex(f[2])));
        default -> throw new AssertionError("unknown fixture row: " + line);
      }
    }
    return new Fixture(t[0], t[1], t[2], stakes, keys, certs);
  }

  private static String resource(String name) throws IOException {
    try (InputStream in =
        Regression_ws83_lcertseats_real_magic164_e30.class.getResourceAsStream(name)) {
      assertTrue(in != null, "missing fixture " + name);
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /**
   * One credential per pool, delegating exactly the fixture's stake to it (none for the X rows).
   */
  private static StakeSnapshot snapshotOf(Fixture fx) {
    Map<Credential, Long> stake = new HashMap<>();
    Map<Credential, byte[]> delegations = new HashMap<>();
    Map<String, byte[]> poolVrfs = new HashMap<>();
    for (Map.Entry<String, Long> e : fx.stakes().entrySet()) {
      byte[] poolId = HEX.parseHex(e.getKey());
      poolVrfs.put(e.getKey(), new byte[32]); // VRF key hash is irrelevant to the Leios path
      if (e.getValue() > 0) {
        // Reusing the pool id as the delegating credential's hash: it only needs to be a unique
        // map key, one per pool, and every pool id in this fixture is already unique.
        stake.put(Credential.keyHash(poolId), e.getValue());
        delegations.put(Credential.keyHash(poolId), poolId);
      }
    }
    return new StakeSnapshot(stake, delegations, poolVrfs);
  }

  /**
   * The seat's verification key: bean's own seats carry an already-PoP-checked 96-byte {@code
   * leios_pubkey} directly (used as-is); the newly-seated unstaked pools carry a raw 144-byte
   * {@code vk‖PoP}, checked here under the w36 PoP tag — upstream's {@code mkLeiosCommittee} keys a
   * seat only if its proof verifies, and leaves it keyless (the all-zero point) otherwise.
   */
  private static byte[] resolveKey(byte[] poolId, Fixture fx) {
    byte[] raw = fx.keys().get(HEX.formatHex(poolId));
    if (raw == null) {
      return new byte[BlsVote.PUBLIC_KEY_SIZE];
    }
    if (raw.length == BlsVote.PUBLIC_KEY_SIZE) {
      return raw;
    }
    byte[] vk = Arrays.copyOf(raw, BlsVote.PUBLIC_KEY_SIZE);
    byte[] pop = Arrays.copyOfRange(raw, BlsVote.PUBLIC_KEY_SIZE, raw.length);
    BlsVote.PopDst dst = LeiosPopDst.forPrototype(LeiosPrototype.W42);
    return BlsVote.verifyPossessionProof(vk, pop, dst) ? vk : new byte[BlsVote.PUBLIC_KEY_SIZE];
  }

  /**
   * Seat {@code pd}'s candidates with the real production selector ({@link
   * LeiosSeatCommittee#selectTopByCount}: descending stake, ascending pool id, {@code
   * min(committeeSize, n)}) and verify every one of the epoch's real certificates against the
   * result.
   */
  private static int countVerified(Fixture fx, PoolDistribution pd) {
    List<LeiosBlsStake> candidates = new ArrayList<>();
    for (PoolDistribution.PoolStake p : pd.pools()) {
      // Keyless here: PoP resolution happens once per RESULTING seat below, from the fixture
      // (see resolveKey) — not from LeiosBlsStake, which selectTopByCount would otherwise re-check
      // against a PoP this trimmed fixture does not carry for bean's own, already-verified seats.
      candidates.add(
          LeiosBlsStake.keyless(
              p.poolId(), p.totalStake(), p.stakeNumerator(), p.stakeDenominator()));
    }
    LeiosSeatCommittee order = LeiosSeatCommittee.selectTopByCount(candidates, COMMITTEE_SIZE);

    List<LeiosCommittee.Member> members = new ArrayList<>(order.size());
    List<byte[]> keys = new ArrayList<>(order.size());
    long committeeStake = 0;
    for (int seat = 0; seat < order.size(); seat++) {
      LeiosSeatCommittee.Seat s = order.seats().get(seat);
      members.add(new LeiosCommittee.Member(s.poolId(), s.weightNumerator(), seat));
      committeeStake = Math.addExact(committeeStake, s.weightNumerator());
      keys.add(resolveKey(s.poolId(), fx));
    }
    LeiosCommittee committee =
        LeiosCommittee.ofSeats(List.copyOf(members), pd.totalActiveStake(), committeeStake);

    int verified = 0;
    for (Cert c : fx.certs()) {
      if (LeiosCertVerifier.verify(
          c.bytes(), c.parent(), committee, keys, fx.tauNum(), fx.tauDen())) {
        verified++;
      }
    }
    return verified;
  }

  @Test
  @DisplayName(
      "(-) distributionOf's candidate set (nesPd's shape) misses the 4 unstaked pools: most real"
          + " certificates fail")
  void nesPdShapedCandidatesFailMostRealCertificates() throws IOException {
    Fixture fx = load();
    PoolDistribution nesPdShaped = StakeSnapshots.distributionOf(snapshotOf(fx), Map.of());

    assertEquals(
        fx.stakes().values().stream().filter(v -> v > 0).count(),
        nesPdShaped.pools().size(),
        "distributionOf never visits a pool with no delegated credential");
    assertEquals(fx.total(), nesPdShaped.totalActiveStake(), "matches the fixture's own total");

    int verified = countVerified(fx, nesPdShaped);
    assertEquals(
        5,
        verified,
        "bean's own committee (as the node built it, pre-WS83) verified exactly 5 of 196 real"
            + " certificates of this epoch (WS72 report table, epoch 30: B verified=5)");
  }

  @Test
  @DisplayName(
      "(+) L-CERT-SEATS: leiosCandidateDistributionOf seats all 142 registered pools; every real"
          + " certificate verifies")
  void leiosCandidateDistributionVerifiesEveryRealCertificate() throws IOException {
    Fixture fx = load();
    PoolDistribution leiosCandidates =
        StakeSnapshots.leiosCandidateDistributionOf(snapshotOf(fx), Map.of());

    assertEquals(
        fx.stakes().size(), leiosCandidates.pools().size(), "every registered pool is a candidate");
    assertEquals(fx.total(), leiosCandidates.totalActiveStake());

    int verified = countVerified(fx, leiosCandidates);
    assertEquals(
        fx.certs().size(), verified, "every one of the epoch's real certificates verifies");
    assertEquals(196, verified);
  }
}
