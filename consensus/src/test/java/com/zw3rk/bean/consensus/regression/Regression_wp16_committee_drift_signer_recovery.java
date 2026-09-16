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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.CastVote;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression (WP16, live cert blocker 2026-07-15, epoch 14) — <b>bean's Leios committee ORDERING
 * diverges from the network's, permuting 9 of 42 seats; positional {@code voter_id} then made bean
 * verify received votes against the wrong seat's key and drop them, capping the tally at ~64% &lt;
 * τ=75% so bean never assembled a cert even while it tracked the exact certified RB.</b>
 *
 * <p>The live discriminator (rb {@code c183b0a2…}, certified on-chain as h52926): bean's committee
 * MEMBERSHIP matched the network's exactly (same 42 pools), but its per-pool active stake — the
 * frozen {@code set} snapshot σ — drifts from the network's {@code nesPd} by up to ~0.6% on the
 * reward-bearing 1.01–1.03T pools. Committee seating is stake-ascending, so those tiny drifts
 * permute adjacent near-equal-weight pools: seats {@code {26,27,31,32,33,34,35,36,37}} sort
 * differently in bean than on the network. The 30 on-chain signers, mapped naively onto bean's
 * order, summed to 63.95% (matching the live {@code best-tally=64.0%}); the network reached 76.13%.
 *
 * <p>This is NOT adoption-latency fragmentation (bean tracked the exact rb) and NOT a
 * weight-arithmetic bug (the totals agree within 0.44%). It is the σ-exactness (reward-drift) lever
 * — the same one that caps marginal leadership and landing. Because the committee membership is
 * identical, WP16 recovers the dropped votes by <b>signer identity</b>: verify each received vote
 * against whichever committee key actually signs it (not bean's possibly-mis-ordered {@code
 * seat[voter_id]}), charge the weight to that pool, and keep the network {@code voter_id} for the
 * cert bitfield — so bean reaches quorum (76.0%) AND assembles a certificate that verifies against
 * the network's committee.
 *
 * <p>The fixture is the live epoch-14 committee (the testnet explorer's Leios committee API) —
 * network seat order + weights — paired with bean's drifted per-pool stakes from the node log.
 */
final class Regression_wp16_committee_drift_signer_recovery {

  /** One committee pool: 28-byte id, the network's frozen stake, and bean's drifted stake. */
  private record Row(byte[] poolId, long networkStake, long beanStake) {}

  private static Row p(String idHex, long networkStake, long beanStake) {
    return new Row(HexFormat.of().parseHex(idHex), networkStake, beanStake);
  }

  /**
   * The live magic-164 epoch-14 committee in <b>network seat order</b> (seat = index). Column 2 is
   * the network's frozen active stake (weight × total); column 3 is bean's drifted stake for the
   * same pool. Where the two disagree on the ORDER, the ascending sort seats the pool differently.
   */
  private static final List<Row> ROWS =
      List.of(
          p("e5bcaeaa25850bb1cab338c81801fb76d29c5c3a63262983a452b7f1", 9497615538L, 9497615538L),
          p("00ed161c10e082ed8e27da68088aa3dc0db417c5bfccf276f7caa59a", 9497621654L, 9497621654L),
          p("7e03af9bfc3a29def06f87e00b5a1e1fd956dd49113ee232deeed2bb", 9525450088L, 9540945042L),
          p(
              "0505176ec91c5e6a804c9f14336b01c16e1a8b9f2394dc3d012676b9",
              1000000000000L,
              1000000000000L),
          p(
              "2737cf556265253a8728d2629f76f31d493e9e565b2aa82f4b8b2e3e",
              1000000000000L,
              1000000000000L),
          p(
              "346e2b467b956b99923920bb76b0302947d7988da33c4e7bdbcae310",
              1000000000000L,
              1000000000000L),
          p(
              "4e858b44437ff128adbf2c05f20dd141d934509690c30ca119f7b3d3",
              1000000000000L,
              1000000000000L),
          p(
              "4fd9c6dddfe7e58f84150d5ce6967b17a7fe72085d40bae21a28125a",
              1000000000000L,
              1000000000000L),
          p(
              "83232a31a7f369620d6102f0b4aab06a7d057f655f0e60d843cca00b",
              1000000000000L,
              1000000000000L),
          p(
              "98c8abb2d4bc2f2d0c2dfb1428a04d9a9722451096e9c4d6cab3e07c",
              1000000000000L,
              1000000000000L),
          p(
              "d5854d7bc2e5cc0389a502dbbbb1f56be51ac7cae5c90747374ceb18",
              1000000000000L,
              1000000000000L),
          p(
              "e28eb38204b5a1d7e71baa488ebdf3e46bb26f22a58430394222dd20",
              1000000000000L,
              1000000000000L),
          p(
              "e5344c3cc284d69a9eba9f047e396cae1f7143890fd7b787f95858ab",
              1000000000000L,
              1000000000000L),
          p(
              "f1944857489a40408aecc127c9615c97c626b56d8ae6043cd7b68170",
              1000000000000L,
              1000000000000L),
          p(
              "ffb834aa4065620b65e9089a69fd9f2f26442f8cb48ff3fc231d0265",
              1000000000000L,
              1000000000000L),
          p(
              "322b39c8dd36f5b8cd2ea36aeaad6271367d512c44d96b78d3d84206",
              1009497400000L,
              1009497400000L),
          p(
              "57d50f08d8c3013a019c1ad2603204689f7dc129f03d51245ceee1d1",
              1009497600000L,
              1009497600000L),
          p(
              "6ed7ab8dedf4c66c02f643716e8e3162c91968e2facb1d2f91c05eec",
              1009497600000L,
              1009497600000L),
          p(
              "d869f0d352b1641d2629bbc309d6af368205d9b488d7363a0ffe0ef7",
              1009497600000L,
              1009497600000L),
          p(
              "7a8cb6ab5728fcd73f4713714d5683f475e2c7fc91bc90a309df6572",
              1010000000000L,
              1010000000000L),
          p(
              "60ef195358e577827f9501a2ef6d49e035335d41eaeda3ad33ddd3d1",
              1010292509682L,
              1010583044159L),
          p(
              "6f33bff1fdbef90d5e27185fa7ba77c6a8d138ac38696e6d06630e6c",
              1010333053814L,
              1010609061979L),
          p(
              "e61db0da5b9f353ac5dd83d1d5d66da439f6b03ae4466b4ca35dd076",
              1010505614968L,
              1010856727800L),
          p(
              "f35e9f18fdbfbce58ce09ba6c97494db0dc52f84deedc6168330a684",
              1011261386015L,
              1011917102139L),
          p(
              "c04edb4af41268b4762819c1019e5a9a8bc98dc4ab9256ecb0bde343",
              1011663527287L,
              1012638300295L),
          p(
              "2645bda8875dd702992c516649527053de3afcda77f07c584a1f7c5b",
              1011976231561L,
              1013208377803L),
          p(
              "58e1895dccb7ef22bdb04f47137efd0a7ce00989872f18d1a450c466",
              1012941038046L,
              1014590842237L),
          p(
              "1bbe3375d1d596618c7292bc3db5680061d080e5c8d5d5c87216c9f9",
              1014497445329L,
              1014497445329L),
          p(
              "10a0d547c8561b7ee97ad61d103951dc2c81213c2ee8781757da3db9",
              1019497616858L,
              1019497616858L),
          p(
              "cd97dfc120535622c4b341770a90527c38d22cd08fb40acb66de33dd",
              1019506091922L,
              1019509735213L),
          p(
              "f6b5f481ff81c111c1b08c60f6932ffb970ccd7822e7af577a18507b",
              1019573854090L,
              1019606643706L),
          p(
              "2469a397ba70fe30207b3954c8aa94e7f7b539d38d8c86ebe1aff216",
              1021256386598L,
              1021926450405L),
          p(
              "164386bb41b25620e9d8f319f471de16bc4247bff2f1c012281dbd15",
              1022304789142L,
              1023782736983L),
          p(
              "56502e90973b3d4eee168452592b0f85bd3bfb1a9156c257353f7ef0",
              1022769635256L,
              1020638449282L),
          p(
              "371a035c227549000ba2f02e5def44b8153511625634b25f62aa4ef0",
              1027853749215L,
              1029529492941L),
          p(
              "8dcc6316b8b86fe111a492481d10ae6fa9199ba49e47456668a75a42",
              1029516197033L,
              1029522653389L),
          p(
              "fd55f34f192e7c7ce23059bfdf3b2e87fcb2e477ad2dff94485817cc",
              1030399902006L,
              1030698509101L),
          p(
              "fda73bbba534fae36ffbdccc69e42aa9e8d7b982877c5a9078614717",
              1033022438766L,
              1030121395438L),
          p(
              "ad4be4905c10962b4a314771128fe03d5309c4dccdd7d0591a2517e7",
              1049492039789L,
              1049492039789L),
          p(
              "1e9a862e5d54647b9213aa57acd9b1040851f8d61928d30d016352cd",
              2009129809993L,
              2010933260777L),
          p(
              "2e683140e10c99577fb84eed0ee3016e9b3e9bf29a9f84db162009aa",
              2011316017005L,
              2013939328549L),
          p(
              "e96bc034ebe00024109a6ff28c3e2063631f48a015e31630d38dfe1c",
              2220105593843L,
              2024162719349L));

  /** Network seats that signed on-chain cert h52926 (6-byte bitfield {@code 3fffb7a05fc0}). */
  private static final int[] SIGNER_NETWORK_SEATS = {
    2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 18, 19, 21, 22, 23, 24, 26, 33, 35, 36, 37,
    38, 39, 40, 41
  };

  private static final byte[] RB_HASH =
      HexFormat.of().parseHex("c183b0a2f2ab161297100217e88dfea0fba3bc8ae1f7df8f9d1dfcae2b2f1718");

  private static LeiosCommittee committee(java.util.function.ToLongFunction<Row> stakeOf) {
    List<PoolStake> dist = new ArrayList<>(ROWS.size());
    for (Row r : ROWS) {
      dist.add(new PoolStake(r.poolId(), stakeOf.applyAsLong(r)));
    }
    return LeiosCommittee.select(dist, 1, 1);
  }

  private static List<byte[]> keys(LeiosCommittee c) {
    List<byte[]> keys = new ArrayList<>(c.size());
    for (LeiosCommittee.Member m : c.members()) {
      keys.add(BlsVote.publicKey(BlsVote.demoVoteSecretKeyFromPoolId(m.poolId())));
    }
    return keys;
  }

  /** The signer at network seat {@code s} (the pool at ROWS[s]) signs the RB preimage. */
  private static CastVote networkVote(int networkSeat) {
    byte[] poolId = ROWS.get(networkSeat).poolId();
    byte[] sig =
        BlsVote.signDemoVote(
            BlsVote.demoVoteSecretKeyFromPoolId(poolId), LeiosVoteTally.preimage(RB_HASH));
    return new CastVote(RB_HASH, networkSeat, sig);
  }

  /** The committee code is correct: given the network's exact stakes, it reproduces its order. */
  @Test
  void beanCommitteeOrderMatchesNetworkGivenExactStakes() {
    LeiosCommittee network = committee(Row::networkStake);
    assertEquals(ROWS.size(), network.size());
    for (int i = 0; i < ROWS.size(); i++) {
      assertEquals(
          HexFormat.of().formatHex(ROWS.get(i).poolId()),
          HexFormat.of().formatHex(network.member(i).orElseThrow().poolId()),
          "seat " + i + " must match the network's nesPd order");
    }
  }

  /** The bug: bean's drifted stakes permute exactly 9 seats vs the network's order. */
  @Test
  void beanDriftedStakesPermuteNineSeats() {
    LeiosCommittee network = committee(Row::networkStake);
    LeiosCommittee bean = committee(Row::beanStake);
    List<Integer> permuted = new ArrayList<>();
    for (int i = 0; i < ROWS.size(); i++) {
      if (!java.util.Arrays.equals(
          network.member(i).orElseThrow().poolId(), bean.member(i).orElseThrow().poolId())) {
        permuted.add(i);
      }
    }
    assertEquals(List.of(26, 27, 31, 32, 33, 34, 35, 36, 37), permuted, "the σ-drift permutation");
  }

  /**
   * WP16 acceptance: fed the 30 on-chain signers' votes (each carrying its NETWORK seat), bean's
   * tally — over its DRIFTED committee — recovers every signer by identity, crosses τ=3/4, and
   * assembles a certificate that VERIFIES against the network's committee. Before the fix bean
   * verified against {@code seat[voter_id]}, dropped the 5 permuted signers, and capped at 63.95%
   * (&lt; 75%) → no cert.
   */
  @Test
  void driftedBeanTallyRecoversSignersAndAssemblesANetworkValidCert() {
    LeiosCommittee network = committee(Row::networkStake);
    List<byte[]> networkKeys = keys(network);
    LeiosCommittee bean = committee(Row::beanStake);
    List<byte[]> beanKeys = keys(bean);

    LeiosVoteTally tally = new LeiosVoteTally(bean, beanKeys, RB_HASH, 3, 4);
    int accepted = 0;
    for (int seat : SIGNER_NETWORK_SEATS) {
      if (tally.offer(networkVote(seat))) {
        accepted++;
      }
    }
    assertEquals(
        SIGNER_NETWORK_SEATS.length,
        accepted,
        "every on-chain signer is recovered by identity despite the seat permutation");
    // WP16-instr: exactly the 5 signed-but-permuted seats (26,33,35,36,37) needed recovery; the
    // other 25 took the fast path; none was too weight-distant to place.
    assertEquals(5, tally.recoveredCount(), "the 5 signed permuted seats recovered by identity");
    assertEquals(0, tally.unrecoverableCount(), "no signer was too weight-distant to place");
    assertEquals(0, tally.invalidCount(), "every offered vote verified against a committee key");
    assertTrue(tally.hasQuorum(), "recovered weight crosses τ=3/4 (was 63.95% without recovery)");
    assertTrue(
        tally.signedWeightFraction() >= 0.75,
        "bean's own quorum decision: " + tally.signedWeightFraction());

    Optional<LeiosCert> cert = tally.certificate();
    assertTrue(cert.isPresent(), "a certificate is assembled");
    assertTrue(
        LeiosVoteTally.verify(network, networkKeys, RB_HASH, cert.get(), 3, 4),
        "the assembled cert VERIFIES against the network committee — it is network-valid");
  }

  /**
   * Pins the pre-fix cap: a naive seat-indexed tally (no identity recovery) over bean's drifted
   * order counts only the non-permuted signers — 63.95% of weight, below τ — reproducing the live
   * {@code best-tally=64.0%} plateau. This is the exact quantity WP16 removes.
   */
  @Test
  void naiveSeatIndexedTallyCapsAt64Percent() {
    LeiosCommittee bean = committee(Row::beanStake);
    long total = bean.totalActiveStake();
    // Naive: a signer counts only if bean's seat[voter_id] IS the signer (no permutation).
    List<Integer> countedSeats = new ArrayList<>();
    for (int seat : SIGNER_NETWORK_SEATS) {
      byte[] networkPool = ROWS.get(seat).poolId();
      if (java.util.Arrays.equals(networkPool, bean.member(seat).orElseThrow().poolId())) {
        countedSeats.add(seat);
      }
    }
    double naive = (double) bean.signedStake(countedSeats) / total;
    assertTrue(naive < 0.75, "the naive tally is sub-quorum: " + naive);
    assertEquals(0.640, naive, 0.001, "≈64.0% — the live plateau this WP fixes");
  }
}
