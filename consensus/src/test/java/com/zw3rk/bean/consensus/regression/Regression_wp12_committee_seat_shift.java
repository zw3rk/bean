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

import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.PoolStake;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression (WP12, live cert blocker 2026-07-15) — <b>bean's committee diverged from the
 * network's: sizes AND seat indices</b> (bean 38 seats / JAVA9 at 6 vs the network's 41 / JAVA9 at
 * 7), so the positional {@code voter_id}s named the wrong seats' derived keys in BOTH directions:
 * the network dropped bean's votes, bean dropped the network's, and no tally ever reached τ=3/4 —
 * {@code certs ready=0} chain-wide.
 *
 * <p>One committee-side root cause (the distribution-side snapshot alignment is pinned in
 * ledger-conway): {@code LeiosCommittee.select} <b>excluded zero-stake pools</b>, on the claim
 * "nesPd carries none" — FALSE. The pinned upstream ({@code calculatePoolDistr'},
 * cl-leios {@code Cardano/Ledger/State/SnapShots.hs}) seats every snapshot pool with {@code
 * spssNumDelegators > 0} even at stake 0, and {@code mkCommitteeEveryoneVotes}
 * ({@code LeiosDemoTypes.hs}) applies NO truncation — every {@code nesPd} entry is a voter. The
 * live epoch-13/14 testnet committee proves it: the testnet explorer seats pool
 * {@code 7a8cb6ab…} (BIKES) at seat 0 with {@code active_stake = 0}. Dropping it shifted every
 * equal-stake bean pool down one seat — the observed {@code JAVA9 6→7} class.
 */
final class Regression_wp12_committee_seat_shift {

  private static PoolStake seat(int ignoredSeat, String poolIdHex, long stake) {
    return new PoolStake(HexFormat.of().parseHex(poolIdHex), stake);
  }

  /** The live testnet committee (the explorer's pool list, 41 seats incl. the stake-0 seat 0). */
  private static List<PoolStake> liveDistribution() {
    return List.of(
        seat(0, "7a8cb6ab5728fcd73f4713714d5683f475e2c7fc91bc90a309df6572", 0L),
        seat(1, "e5bcaeaa25850bb1cab338c81801fb76d29c5c3a63262983a452b7f1", 9497615538L),
        seat(2, "00ed161c10e082ed8e27da68088aa3dc0db417c5bfccf276f7caa59a", 9497621654L),
        seat(3, "7e03af9bfc3a29def06f87e00b5a1e1fd956dd49113ee232deeed2bb", 9520563351L),
        seat(4, "0505176ec91c5e6a804c9f14336b01c16e1a8b9f2394dc3d012676b9", 1000000000000L),
        seat(5, "2737cf556265253a8728d2629f76f31d493e9e565b2aa82f4b8b2e3e", 1000000000000L),
        seat(6, "346e2b467b956b99923920bb76b0302947d7988da33c4e7bdbcae310", 1000000000000L),
        seat(7, "4e858b44437ff128adbf2c05f20dd141d934509690c30ca119f7b3d3", 1000000000000L),
        seat(8, "4fd9c6dddfe7e58f84150d5ce6967b17a7fe72085d40bae21a28125a", 1000000000000L),
        seat(9, "83232a31a7f369620d6102f0b4aab06a7d057f655f0e60d843cca00b", 1000000000000L),
        seat(10, "98c8abb2d4bc2f2d0c2dfb1428a04d9a9722451096e9c4d6cab3e07c", 1000000000000L),
        seat(11, "d5854d7bc2e5cc0389a502dbbbb1f56be51ac7cae5c90747374ceb18", 1000000000000L),
        seat(12, "e28eb38204b5a1d7e71baa488ebdf3e46bb26f22a58430394222dd20", 1000000000000L),
        seat(13, "e5344c3cc284d69a9eba9f047e396cae1f7143890fd7b787f95858ab", 1000000000000L),
        seat(14, "f1944857489a40408aecc127c9615c97c626b56d8ae6043cd7b68170", 1000000000000L),
        seat(15, "ffb834aa4065620b65e9089a69fd9f2f26442f8cb48ff3fc231d0265", 1000000000000L),
        seat(16, "60ef195358e577827f9501a2ef6d49e035335d41eaeda3ad33ddd3d1", 1009412898061L),
        seat(17, "322b39c8dd36f5b8cd2ea36aeaad6271367d512c44d96b78d3d84206", 1009497400000L),
        seat(18, "6f33bff1fdbef90d5e27185fa7ba77c6a8d138ac38696e6d06630e6c", 1009497421525L),
        seat(19, "57d50f08d8c3013a019c1ad2603204689f7dc129f03d51245ceee1d1", 1009497600000L),
        seat(20, "6ed7ab8dedf4c66c02f643716e8e3162c91968e2facb1d2f91c05eec", 1009497600000L),
        seat(21, "d869f0d352b1641d2629bbc309d6af368205d9b488d7363a0ffe0ef7", 1009497600000L),
        seat(22, "cd97dfc120535622c4b341770a90527c38d22cd08fb40acb66de33dd", 1009506091922L),
        seat(23, "e61db0da5b9f353ac5dd83d1d5d66da439f6b03ae4466b4ca35dd076", 1009679751244L),
        seat(24, "f35e9f18fdbfbce58ce09ba6c97494db0dc52f84deedc6168330a684", 1010230284185L),
        seat(25, "c04edb4af41268b4762819c1019e5a9a8bc98dc4ab9256ecb0bde343", 1011125985779L),
        seat(26, "2645bda8875dd702992c516649527053de3afcda77f07c584a1f7c5b", 1011702574204L),
        seat(27, "58e1895dccb7ef22bdb04f47137efd0a7ce00989872f18d1a450c466", 1011997898025L),
        seat(28, "1bbe3375d1d596618c7292bc3db5680061d080e5c8d5d5c87216c9f9", 1014497445329L),
        seat(29, "f6b5f481ff81c111c1b08c60f6932ffb970ccd7822e7af577a18507b", 1019573854090L),
        seat(30, "2469a397ba70fe30207b3954c8aa94e7f7b539d38d8c86ebe1aff216", 1020391428733L),
        seat(31, "56502e90973b3d4eee168452592b0f85bd3bfb1a9156c257353f7ef0", 1021915065348L),
        seat(32, "164386bb41b25620e9d8f319f471de16bc4247bff2f1c012281dbd15", 1021918731693L),
        seat(33, "371a035c227549000ba2f02e5def44b8153511625634b25f62aa4ef0", 1027052324096L),
        seat(34, "ad4be4905c10962b4a314771128fe03d5309c4dccdd7d0591a2517e7", 1029492759081L),
        seat(35, "fd55f34f192e7c7ce23059bfdf3b2e87fcb2e477ad2dff94485817cc", 1029495850000L),
        seat(36, "8dcc6316b8b86fe111a492481d10ae6fa9199ba49e47456668a75a42", 1029496650000L),
        seat(37, "fda73bbba534fae36ffbdccc69e42aa9e8d7b982877c5a9078614717", 1032188489145L),
        seat(38, "1e9a862e5d54647b9213aa57acd9b1040851f8d61928d30d016352cd", 2008171994534L),
        seat(39, "2e683140e10c99577fb84eed0ee3016e9b3e9bf29a9f84db162009aa", 2009330500826L),
        seat(40, "e96bc034ebe00024109a6ff28c3e2063631f48a015e31630d38dfe1c", 2217850946488L));
  }

  /**
   * The live 41-seat Leios-testnet committee reproduces EXACTLY (every voter_id == the explorer's
   * committee_seat) from the nesPd-shaped distribution — including the stake-0 seat 0. The 12
   * registered pools with NO delegators have no nesPd entry and are absent from the input (not
   * zero-filtered here).
   */
  @Test
  void liveLeiosTestnet41SeatCommitteeReproducesExactly() {
    List<PoolStake> distribution = liveDistribution();
    // Shuffle the input order (the committee must not depend on it — upstream reads a Map).
    List<PoolStake> shuffled = new ArrayList<>(distribution);
    java.util.Collections.reverse(shuffled);

    LeiosCommittee c = LeiosCommittee.select(shuffled, 1, 1);
    assertEquals(41, c.size(), "every nesPd entry is seated — the stake-0 pool included");
    HexFormat hex = HexFormat.of();
    for (int i = 0; i < distribution.size(); i++) {
      PoolStake expected = distribution.get(i);
      assertEquals(
          i,
          c.voterId(expected.poolId()).orElseThrow(
              () ->
                  new AssertionError(
                      "pool " + hex.formatHex(expected.poolId()).substring(0, 16) + " unseated")),
          "seat of " + hex.formatHex(expected.poolId()).substring(0, 16));
    }
  }

  /** The JAVA9 6→7 class: dropping the stake-0 seat shifted every seat above it down one. */
  @Test
  void zeroStakeSeatZeroShiftsAllHigherSeats() {
    byte[] java9 = HexFormat.of().parseHex("4e858b44437ff128adbf2c05f20dd141d934509690c30ca119f7b3d3");
    LeiosCommittee c = LeiosCommittee.select(liveDistribution(), 1, 1);
    assertEquals(7, c.voterId(java9).orElseThrow(), "JAVA9 is seat 7 with the stake-0 pool seated");
    byte[] bikes = HexFormat.of().parseHex("7a8cb6ab5728fcd73f4713714d5683f475e2c7fc91bc90a309df6572");
    assertEquals(0, c.voterId(bikes).orElseThrow(), "the stake-0 pool holds seat 0 (weight 0 sorts first)");
    assertEquals(0, c.member(0).orElseThrow().stake());
    // Quorum semantics are unchanged by zero-stake seats: they add no signed stake.
    assertTrue(c.reachesQuorum(java.util.stream.IntStream.range(0, 41).boxed().toList(), 3, 4));
  }
}
