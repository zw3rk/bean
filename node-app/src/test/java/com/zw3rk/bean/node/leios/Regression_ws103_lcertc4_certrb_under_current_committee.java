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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.consensus.leios.DijkstraBlock;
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
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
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
 * L-CERT-C4 on the real magic-164 CertRB (WS103), verified under bean's <b>current</b> (WS83)
 * committee — not the pre-fix 138-seat committee the WS72/WS102 fixture test pinned.
 *
 * <p>WS102 (reports/WS102.md, owner decision 2) found {@code magic164-certrb-664674.cbor} already
 * in the integration head with no test exercising it, because the only test that did ({@code
 * fix/l-voteid-replay}'s {@code 827fc58c6}) hard-codes bean's superseded committee from the TSV's
 * {@code S} rows (138 seats — the pre-{@link StakeSnapshots#leiosCandidateDistributionOf} shape)
 * and was dropped as stale. This test decodes the same real CertRB and builds the committee the
 * current production code actually builds:
 *
 * <ul>
 *   <li>the candidate set is every registered pool of the epoch (the fixture's {@code S} AND {@code
 *       X} rows, 142 pools — {@link StakeSnapshots#leiosCandidateDistributionOf}, the L-CERT-SEATS
 *       fix), not just the 138 bean used to seat before WS83;
 *   <li>seat order/truncation is the real selector ({@link LeiosSeatCommittee#selectTopByCount},
 *       {@code min(leiosCommitteeSize, n)} — the same rule {@code LeiosSeatCommittee#select(List,
 *       LeiosParams, LeiosPrototype)} dispatches to for {@code prototype-2026w36} and {@code
 *       LeiosProducerService.buildW32CommitteeState} uses for both the certificate verifier and the
 *       producer's own vote committee).
 * </ul>
 *
 * <p>Only each seat's verification key is resolved outside that selector, from the fixture: bean's
 * own (former) seats carry their {@code leios_pubkey} already PoP-checked by the node that produced
 * the extraction (TSV header: "key = leios_pubkey after the PoP check"); the 4 previously-unseated
 * pools carry the raw {@code vk‖PoP}, checked here exactly as upstream's {@code mkLeiosCommittee}
 * does. This mirrors {@code Regression_ws83_lcertseats_real_magic164_e30}'s fixture handling,
 * applied to one real on-chain CertRB instead of a replayed aggregate count.
 *
 * <p>Data used, all already in the repository and none fetched live: {@code
 * node-app/src/test/resources/leios/magic164-certrb-664674.cbor} (the real CertRB, block 30708,
 * slot 664674) and {@code node-app/src/test/resources/leios/magic164-e30-committee.tsv} (epoch 30's
 * {@code T}/{@code S}/{@code X} rows: quorum params and every registered pool's stake + key). The
 * TSV's one {@code R} row naming this CertRB's hash is used only as an independent cross-check that
 * the decoded parent/certificate match what WS72's extraction separately recorded for this block —
 * the verdict itself comes from decoding the CBOR fixture directly, not from that row's bytes.
 */
final class Regression_ws103_lcertc4_certrb_under_current_committee {

  private static final long EPOCH = 30;
  private static final String TSV = "/leios/magic164-e" + EPOCH + "-committee.tsv";
  private static final String CERT_RB = "/leios/magic164-certrb-664674.cbor";
  private static final String CERT_RB_HASH =
      "0a31d4d6da34c8860f41fb1a8a098e470a20e1a8150a70f784a4adf30e94d328";

  /** {@code dijkstra-genesis.json} {@code leiosCommitteeSize} (prototype-2026w36). */
  private static final long COMMITTEE_SIZE = 900;

  private static final HexFormat HEX = HexFormat.of();

  private record TargetCert(byte[] parent, byte[] bytes, long certRbSlot) {}

  private record Fixture(
      long tauNum,
      long tauDen,
      long total,
      Map<String, Long> stakes,
      Map<String, byte[]> keys,
      TargetCert target) {}

  private static Fixture load() throws IOException {
    long[] t = null;
    Map<String, Long> stakes = new HashMap<>();
    Map<String, byte[]> keys = new HashMap<>();
    TargetCert target = null;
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
        case "R" -> {
          if (f.length > 3 && CERT_RB_HASH.equals(f[3])) {
            target = new TargetCert(HEX.parseHex(f[1]), HEX.parseHex(f[2]), Long.parseLong(f[4]));
          }
        }
        default -> throw new AssertionError("unknown fixture row: " + line);
      }
    }
    assertTrue(target != null, "the fixture must list the row for CertRB hash " + CERT_RB_HASH);
    return new Fixture(t[0], t[1], t[2], stakes, keys, target);
  }

  private static String resource(String name) throws IOException {
    return new String(bytes(name), StandardCharsets.UTF_8);
  }

  private static byte[] bytes(String name) throws IOException {
    try (InputStream in =
        Regression_ws103_lcertc4_certrb_under_current_committee.class.getResourceAsStream(name)) {
      assertTrue(in != null, "missing fixture " + name);
      return in.readAllBytes();
    }
  }

  /**
   * One credential per registered pool, delegating exactly the fixture's stake to it (zero for the
   * {@code X} rows) — the shape {@link StakeSnapshots#leiosCandidateDistributionOf} needs: a {@code
   * poolVrfs} entry for EVERY registered pool (staked or not) is what makes it, unlike the pre-WS83
   * {@link StakeSnapshots#distributionOf}, visit the 4 unstaked pools too.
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
   * The seat's verification key: bean's own (former) seats carry an already-PoP-checked 96-byte
   * {@code leios_pubkey} directly; the previously-unseated pools carry a raw 144-byte {@code
   * vk‖PoP}, checked here under the w36 PoP tag — exactly as upstream's {@code mkLeiosCommittee}
   * keys a seat only if its proof verifies, leaving it keyless (the all-zero point) otherwise.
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
    BlsVote.PopDst dst = LeiosPopDst.forPrototype(LeiosPrototype.W36);
    return BlsVote.verifyPossessionProof(vk, pop, dst) ? vk : new byte[BlsVote.PUBLIC_KEY_SIZE];
  }

  /**
   * Bean's committee as the CURRENT production code would build it for this epoch: every registered
   * pool is a candidate ({@link StakeSnapshots#leiosCandidateDistributionOf}), seated by the real
   * selector ({@link LeiosSeatCommittee#selectTopByCount}).
   */
  private static LeiosCommittee currentCommittee(Fixture fx, List<byte[]> keysOut) {
    PoolDistribution candidates =
        StakeSnapshots.leiosCandidateDistributionOf(snapshotOf(fx), Map.of());
    assertEquals(
        fx.stakes().size(),
        candidates.pools().size(),
        "every registered pool (S + X rows) is a seating candidate under the current code");

    List<LeiosBlsStake> blsCandidates = new ArrayList<>();
    for (PoolDistribution.PoolStake p : candidates.pools()) {
      // Keyless here: PoP resolution happens once per RESULTING seat below (resolveKey), from the
      // fixture — not from LeiosBlsStake, which selectTopByCount would otherwise re-check against a
      // PoP this trimmed fixture does not carry for bean's own, already-verified former seats.
      blsCandidates.add(
          LeiosBlsStake.keyless(
              p.poolId(), p.totalStake(), p.stakeNumerator(), p.stakeDenominator()));
    }
    LeiosSeatCommittee order = LeiosSeatCommittee.selectTopByCount(blsCandidates, COMMITTEE_SIZE);
    assertEquals(
        fx.stakes().size(),
        order.size(),
        "committeeSize (900) exceeds the pool count, so every candidate is seated");

    List<LeiosCommittee.Member> members = new ArrayList<>(order.size());
    long committeeStake = 0;
    for (int seat = 0; seat < order.size(); seat++) {
      LeiosSeatCommittee.Seat s = order.seats().get(seat);
      members.add(new LeiosCommittee.Member(s.poolId(), s.weightNumerator(), seat));
      committeeStake = Math.addExact(committeeStake, s.weightNumerator());
      keysOut.add(resolveKey(s.poolId(), fx));
    }
    return LeiosCommittee.ofSeats(
        List.copyOf(members), candidates.totalActiveStake(), committeeStake);
  }

  @Test
  @DisplayName(
      "(+) the real CertRB decodes to the parent/certificate WS72's extraction independently"
          + " recorded for it")
  void theRealCertRbDecodesToTheRecordedParentAndCertificate() throws IOException {
    Fixture fx = load();
    BlockView view = BlockView.decode(bytes(CERT_RB));
    PraosHeader header = PraosHeader.decode(view.headerCbor());

    assertEquals(CERT_RB_HASH, HEX.formatHex(view.headerHash()), "the CertRB's own header hash");
    assertTrue(header.leiosCertified(), "the header carries a Leios certificate");
    assertEquals(fx.target().certRbSlot(), header.slot(), "the recorded slot");
    assertEquals(EPOCH, header.slot() / 21_600, "and it sits in the fixture's epoch");
    assertArrayEquals(
        fx.target().parent(), header.prevHash().orElseThrow(), "the recorded announced parent");
    assertArrayEquals(
        fx.target().bytes(),
        DijkstraBlock.extractLeiosCert(view).orElseThrow(),
        "the recorded certificate bytes");
  }

  @Test
  @DisplayName(
      "(+) L-CERT-C4: the real CertRB's certificate is VALID under bean's CURRENT (WS83) committee")
  void theRealCertificateVerifiesUnderTheCurrentCommittee() throws IOException {
    Fixture fx = load();
    BlockView view = BlockView.decode(bytes(CERT_RB));
    byte[] parent = PraosHeader.decode(view.headerCbor()).prevHash().orElseThrow();
    byte[] cert = DijkstraBlock.extractLeiosCert(view).orElseThrow();

    List<byte[]> keys = new ArrayList<>();
    LeiosCommittee current = currentCommittee(fx, keys);

    assertTrue(
        LeiosCertVerifier.verify(cert, parent, current, keys, fx.tauNum(), fx.tauDen()),
        "bean's CURRENT production committee (every registered pool seated by stake, WS83) verifies"
            + " the network's real certificate");
    assertFalse(
        LeiosCertVerifier.verify(cert, new byte[32], current, keys, fx.tauNum(), fx.tauDen()),
        "and the check is real: the same certificate over another parent does not verify");
  }
}
