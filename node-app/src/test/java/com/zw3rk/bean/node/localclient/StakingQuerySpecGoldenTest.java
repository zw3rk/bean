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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.n2c.StakingLsqQueries;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Spec-derived golden assertions for the staking-query <b>reply</b> CBOR — the byte-for-byte gate
 * the harness can assert <em>before</em> any stock-node capture (n2c-staking-queries I6, TDD
 * anchor). Each golden here is hand-derived from the CBOR major-type rules + the
 * ouroboros-consensus / cardano-ledger reply serialisers (the HardFork QueryIfCurrent success
 * {@code encodeEitherMismatch Right} = a one-element list {@code [result]}, i.e. {@code 0x81
 * <result>}, NOT {@code [1, result]}; cardano-ledger {@code encodeSet} = a {@code 258} set tag then
 * a definite-length array — confirmed against the stock-node 11.0.1 goldens, #98 I6; maps as
 * definite ≤23 / indefinite otherwise; pool key hashes in unsigned lexicographic order), so the
 * assertion is independent of bean's own encoder being "self-consistent" — a regression in the
 * encoder fails this test against a literal byte string.
 *
 * <p>This is driven through the <b>production path</b>: the bytes are built by {@link
 * LocalStateQueryDispatcher#answer} over a {@link SnapshotNodeQueryState} seeded with the exact
 * fixture, so the test exercises the same code the live N2C server runs.
 */
final class StakingQuerySpecGoldenTest {

  private static final long MAGIC = 42;
  private static final int ERA = StakingLsqQueries.conwayEra();
  private static final HexFormat HEX = HexFormat.of();

  private static byte[] h28(int b) {
    byte[] out = new byte[28];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  private static byte[] pparams() {
    CborWriter w = new CborWriter().writeArrayHeader(15);
    for (int i = 0; i < 15; i++) {
      w.writeUInt(i == 5 ? 2_000_000L : 0);
    }
    return w.toByteArray();
  }

  private static ChainReader stubReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  private static LocalStateQueryDispatcher dispatcher(LedgerState ledger) {
    SnapshotNodeQueryState state = new SnapshotNodeQueryState(pparams(), null, stubReader(), true);
    if (ledger != null) {
      state.bindLedgerState(() -> ledger);
    }
    return new LocalStateQueryDispatcher(MAGIC, state);
  }

  // ---- GetStakePools (16) — hand-derived golden ------------------------------------------------

  @Test
  void getStakePoolsTwoPoolsMatchesSpecGolden() {
    // Two registered pools 0x07 and 0x09. The QueryIfCurrent success envelope is the HardFork
    // `encodeEitherMismatch Right` = a ONE-element list (no era mismatch): `encodeListLen 1 <>
    // result` → 0x81 <result> (NOT [1, result]). The result is set<bytes28>, an `encodeSet` =
    // a 258 set tag (d90102) then a 2-element definite array, pool ids in unsigned lexicographic
    // order (0x07 before 0x09). Hand-derived bytes:
    //   81                # [result]            (QueryIfCurrent Right success = 1-element list)
    //     d9 0102         #   258 set tag
    //       82            #     set<bytes28> as a 2-element definite array
    //         58 1c 07*28 #       pool id 0x07…
    //         58 1c 09*28 #       pool id 0x09…
    String hex = "81" + "d90102" + "82" + "581c" + "07".repeat(28) + "581c" + "09".repeat(28);
    byte[] expected = HEX.parseHex(hex);

    LedgerState ls = new LedgerState();
    ls.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new StakeDelegationCerts.PoolRegistration(h28(0x09), new byte[32], poolParams()),
                new StakeDelegationCerts.PoolRegistration(h28(0x07), new byte[32], poolParams())),
            List.of()));

    byte[] reply = dispatcher(ls).answer(StakingLsqQueries.getStakePools(ERA));
    assertArrayEquals(
        expected, reply, "GetStakePools reply must equal the hand-derived spec golden");
  }

  @Test
  void getStakePoolsEmptyMatchesSpecGolden() {
    // No registered pools (no ledger bound → dispatcher empties): success envelope [empty-set].
    // encodeSet emits the 258 tag + a definite empty array even when empty:
    //   81 d9 0102 80   # [result] where result = 258([]) (empty set)
    byte[] expected = HEX.parseHex("81d9010280");
    byte[] reply = dispatcher(null).answer(StakingLsqQueries.getStakePools(ERA));
    assertArrayEquals(expected, reply, "GetStakePools empty reply = [258([])]");
  }

  // ---- GetProposals (31) — hand-derived golden ------------------------------------------------

  @Test
  void getProposalsEmptyMatchesSpecGolden() {
    // No proposals tabled (no ledger / no proposals bound): the empty Seq.
    //   81 80   # [result] where result = [] (empty Seq)
    byte[] expected = HEX.parseHex("8180");
    byte[] reply =
        dispatcher(null)
            .answer(StakingLsqQueries.getProposals(ERA, StakingLsqQueries.emptyGovActionIdSet()));
    assertArrayEquals(expected, reply, "GetProposals empty reply = [[]]");
  }

  // ---- GetFilteredDelegationsAndRewardAccounts (10) — hand-derived golden ----------------------

  @Test
  void delegationsAndRewardsEmptyMatchesSpecGolden() {
    // No ledger bound → [[{}, {}]] (1-element success list wrapping [delegations, rewards]):
    //   81 82 a0 a0
    byte[] expected = HEX.parseHex("8182a0a0");
    byte[] reply =
        dispatcher(null)
            .answer(
                StakingLsqQueries.getFilteredDelegationsAndRewards(
                    ERA, StakingLsqQueries.credentialSet(List.of())));
    assertArrayEquals(expected, reply, "Delegations+Rewards empty reply = [[{}, {}]]");
  }

  @Test
  void delegationsAndRewardsForOneCredMatchesSpecGolden() {
    // Cred keyHash(0xaa) registered + delegated to pool 0x07 with reward 1_000_000 (0x0f4240).
    // Reply = [1, [delegations, rewards]]:
    //   delegations = { [0, b28(0xaa)] : b28(0x07) }
    //   rewards     = { [0, b28(0xaa)] : 1000000 }
    // credential key = [0, hash]: 82 00 581c aa*28
    // 81                         # [result]  (QueryIfCurrent Right success = 1-element list)
    //   82                       #   [delegations, rewards]
    //     a1                     #     map(1) delegations
    //       82 00 581c aa*28     #       key cred [0, 0xaa…]
    //       581c 07*28           #       val pool 0x07…
    //     a1                     #     map(1) rewards
    //       82 00 581c aa*28     #       key cred [0, 0xaa…]
    //       1a 000f4240          #       val 1_000_000
    String cred = "8200" + "581c" + "aa".repeat(28);
    String pool = "581c" + "07".repeat(28);
    String hex = "81" + "82" + "a1" + cred + pool + "a1" + cred + "1a000f4240";
    byte[] expected = HEX.parseHex(hex);

    LedgerState ls = new LedgerState();
    ls.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(
                new StakeDelegationCerts.PoolDelegation(Credential.keyHash(h28(0xaa)), h28(0x07))),
            List.of(Credential.keyHash(h28(0xaa))),
            List.of(),
            List.of(
                new StakeDelegationCerts.PoolRegistration(h28(0x07), new byte[32], poolParams())),
            List.of()));
    ls.seedRewards(Map.of(Credential.keyHash(h28(0xaa)), 1_000_000L));

    byte[] reply =
        dispatcher(ls)
            .answer(
                StakingLsqQueries.getFilteredDelegationsAndRewards(
                    ERA,
                    StakingLsqQueries.credentialSet(
                        List.of(StakingLsqQueries.Credential.keyHash(h28(0xaa))))));
    assertArrayEquals(
        expected,
        reply,
        "Delegations+Rewards reply for one registered+delegated cred (spec golden)");
  }

  private static PoolParameters poolParams() {
    return new PoolParameters(
        0, 0, new Ratio(BigInteger.ZERO, BigInteger.ONE), Credential.keyHash(h28(0x55)), List.of());
  }
}
