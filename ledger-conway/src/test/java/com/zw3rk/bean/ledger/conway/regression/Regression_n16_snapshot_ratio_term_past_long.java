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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * N16: a bounded ratio of a ledger snapshot whose numerator or denominator is in {@code [2^63,
 * 2^64)} is restored as that positive ratio.
 *
 * <p>The rule (cardano-ledger {@code a8202cd7f3}). A pool margin is a {@code UnitInterval} in the
 * frozen row ({@code spssMargin}, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:182}), in the current pool state
 * ({@code spsMargin}, {@code libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:165})
 * and in the future parameters ({@code sppMargin}, {@code :459}); the reward ratios, the prices and
 * the reference script cost of the protocol parameters are bounded ratios too ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:664-668, :678, :708}). Each is a {@code
 * BoundedRatio b Word64} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:295,
 * :469-470, :544-545}): its two reduced terms are each within {@code [0, 2^64 - 1]} ({@code
 * fromRationalBoundedRatio}, {@code :349-361}) and its value within the interval of the type
 * ({@code :366-379}; {@code [0, 1]} at {@code :559-561}, {@code [0, maxBound]} at {@code
 * :484-486}). The snapshot writes it as tag 30 over the two {@code Word64} terms, each an unsigned
 * integer of up to eight bytes ({@code BaseTypes.hs:381-385, :405}; {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:173-178}), and the decoder reads
 * the same terms back ({@code BaseTypes.hs:396-403, :419-428}). So {@code 2^62 % (2^63 + 1)} is a
 * margin the ledger holds, and the reward of the pool is paid from it ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:100-128}).
 *
 * <p>{@code cardano-ledger-conway-1.22.1.0} has the same types, bounds and codec ({@code
 * SnapShots.hs:173}; {@code StakePool.hs:142, :426}; {@code BaseTypes.hs:279, :333-345, :365-369,
 * :380-387, :389, :509-510, :524-526}; {@code Plain.hs:173-178}; {@code Rewards.hs:100-128}). Its
 * frozen row has ten fields where the pin's has eleven ({@code SnapShots.hs:239-252} against {@code
 * :259-273}); both shapes are read here.
 *
 * <p>The snapshot bytes are hand-built: the smallest ledger state the loaders walk.
 */
final class Regression_n16_snapshot_ratio_term_past_long {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] POOL = filled(28, 0x11);
  private static final String POOL_HEX = HEX.formatHex(POOL);
  private static final byte[] VRF = filled(32, 0xAA);
  private static final byte[] STAKER = filled(28, 0x01);

  private static final BigInteger TWO_POW_62 = BigInteger.ONE.shiftLeft(62);
  private static final BigInteger TWO_POW_63 = BigInteger.ONE.shiftLeft(63);
  private static final BigInteger WORD64_MAX =
      BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

  /** {@code 30([2^62, 2^63 + 1])}: coprime, about one half, the denominator one past 2^63. */
  private static final String ABOUT_HALF = "d81e 82 1b4000000000000000 1b8000000000000001";

  private static final Ratio ABOUT_HALF_VALUE =
      new Ratio(TWO_POW_62, TWO_POW_63.add(BigInteger.ONE));

  /** {@code 30([2^64 - 2, 2^64 - 1])}: the widest unit interval below one, both terms past Long. */
  private static final String WIDEST = "d81e 82 1bfffffffffffffffe 1bffffffffffffffff";

  private static final Ratio WIDEST_VALUE =
      new Ratio(WORD64_MAX.subtract(BigInteger.ONE), WORD64_MAX);

  /** {@code 30([1, 50])}. */
  private static final String ONE_IN_50 = "d81e 82 01 1832";

  /** {@code 30([1, 2^63 - 1])}: the widest term a {@code Long} holds. */
  private static final String WITHIN_LONG = "d81e 82 01 1b7fffffffffffffff";

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static byte[] hex(String s) {
    return HEX.parseHex(s.replace(" ", ""));
  }

  /**
   * The failing half, the frozen rows the reward update pays from. Before the fix both terms were
   * narrowed to a signed {@code long}: {@code 2^63 + 1} became negative, the sign moved to the
   * numerator, and the margin was restored as about minus one half; {@code (2^64 - 2) % (2^64 - 1)}
   * was restored as two.
   */
  @Test
  void aFrozenPoolRowKeepsAMarginWithATermPastLong() {
    for (int rowFields : new int[] {10, 11}) {
      for (int snapshot = 0; snapshot < 3; snapshot++) {
        assertEquals(
            ABOUT_HALF_VALUE,
            SnapshotLoader.loadStakeSnapshot(state(ABOUT_HALF, rowFields), snapshot)
                .poolParams()
                .get(POOL_HEX)
                .margin(),
            "row of " + rowFields + " fields, snapshot " + snapshot);
        assertEquals(
            WIDEST_VALUE,
            SnapshotLoader.loadPoolParameters(state(WIDEST, rowFields), snapshot)
                .get(POOL_HEX)
                .margin(),
            "row of " + rowFields + " fields, snapshot " + snapshot);
      }
    }
  }

  /** The failing half, the registered pool and its parameters awaiting the next epoch. */
  @Test
  void theCurrentAndTheFuturePoolParametersKeepAMarginWithATermPastLong() {
    byte[] state = state(ABOUT_HALF, 10);

    assertEquals(
        ABOUT_HALF_VALUE, SnapshotLoader.loadCurrentPoolParameters(state).get(POOL_HEX).margin());
    assertEquals(
        ABOUT_HALF_VALUE,
        SnapshotLoader.loadFutureStakePoolParams(state).get(POOL_HEX).params().margin());
  }

  /**
   * The failing half, the protocol parameters of the snapshot: pool pledge influence {@code (2^64 -
   * 1) % 1}, the upper bound of its type ({@code BaseTypes.hs:484-486}), expansion rate {@code 1 %
   * 2^63}, treasury growth rate {@code 2^62 % (2^63 + 1)}, memory price {@code 2^63 % 1}, step
   * price {@code 1 % (2^64 - 1)}, reference script cost {@code (2^64 - 1) % 1}.
   */
  @Test
  void theProtocolParametersOfTheSnapshotKeepTermsPastLong() {
    byte[] state =
        state(
            ONE_IN_50,
            10,
            "d81e 82 1bffffffffffffffff 01",
            "d81e 82 01 1b8000000000000000",
            ABOUT_HALF,
            "82 d81e 82 1b8000000000000000 01 d81e 82 01 1bffffffffffffffff",
            "d81e 82 1bffffffffffffffff 01");

    assertEquals(
        new RewardParams(
            new Ratio(BigInteger.ONE, TWO_POW_63),
            ABOUT_HALF_VALUE,
            new Ratio(WORD64_MAX, BigInteger.ONE),
            500),
        SnapshotLoader.loadRewardParams(state));
    ProtocolParams read = SnapshotLoader.loadProtocolParams(state);
    assertEquals(new Ratio(TWO_POW_63, BigInteger.ONE), read.priceMem());
    assertEquals(new Ratio(BigInteger.ONE, WORD64_MAX), read.priceSteps());
    assertEquals(new Ratio(WORD64_MAX, BigInteger.ONE), read.minFeeRefScriptCostPerByte());
  }

  /**
   * The valid neighbours, restored the same before and after: an ordinary margin and the widest
   * term a {@code Long} holds, through every loader and both row shapes.
   */
  @Test
  void aMarginWithinLongIsRestoredAsBefore() {
    for (int rowFields : new int[] {10, 11}) {
      byte[] ordinary = state(ONE_IN_50, rowFields);
      assertEquals(
          Ratio.of(1, 50),
          SnapshotLoader.loadStakeSnapshot(ordinary, 2).poolParams().get(POOL_HEX).margin());
      assertEquals(
          Ratio.of(1, 50), SnapshotLoader.loadPoolParameters(ordinary, 2).get(POOL_HEX).margin());
      assertEquals(
          Ratio.of(1, Long.MAX_VALUE),
          SnapshotLoader.loadStakeSnapshot(state(WITHIN_LONG, rowFields), 2)
              .poolParams()
              .get(POOL_HEX)
              .margin());
    }
    byte[] ordinary = state(ONE_IN_50, 10);
    assertEquals(
        Ratio.of(1, 50), SnapshotLoader.loadCurrentPoolParameters(ordinary).get(POOL_HEX).margin());
    assertEquals(
        Ratio.of(1, 50),
        SnapshotLoader.loadFutureStakePoolParams(ordinary).get(POOL_HEX).params().margin());
    assertEquals(
        new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500),
        SnapshotLoader.loadRewardParams(ordinary));
    assertEquals(Ratio.of(577, 10_000), SnapshotLoader.loadProtocolParams(ordinary).priceMem());
  }

  /**
   * The bound that stays: {@code 30([1, 2^64])}, the denominator a bignum, is past {@code maxBound
   * :: Word64} ({@code fromRationalBoundedRatio} gives {@code Nothing}, {@code BaseTypes.hs:355}).
   * It is not a margin, before and after: the row loaders refuse it, and the stake snapshot falls
   * back to the live parameters as it does for any unreadable row set.
   */
  @Test
  void aMarginPastWord64StaysRefused() {
    byte[] state = state("d81e 82 01 c249010000000000000000", 10);

    assertThrows(RuntimeException.class, () -> SnapshotLoader.loadPoolParameters(state, 2));
    assertThrows(RuntimeException.class, () -> SnapshotLoader.loadCurrentPoolParameters(state));
    assertThrows(RuntimeException.class, () -> SnapshotLoader.loadFutureStakePoolParams(state));
    assertNull(SnapshotLoader.loadStakeSnapshot(state, 2).poolParams());
  }

  /**
   * The shape the decoder asserts, which the earlier row reader did not: it consumed any tag, so a
   * margin written {@code 31([1, 50])} was restored as one fiftieth. A bounded ratio is {@code
   * assertTag 30} at every decoder version ({@code Plain.hs:161, :180-188}; {@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:263-265}) and the
   * encoder writes tag 30 ({@code Plain.hs:173-178}), so no ledger snapshot holds another tag. It
   * is refused like any other unreadable row.
   */
  @Test
  void aMarginUnderAnotherTagIsRefused() {
    byte[] state = state("d81f 82 01 1832", 10);

    assertThrows(RuntimeException.class, () -> SnapshotLoader.loadPoolParameters(state, 2));
    assertThrows(RuntimeException.class, () -> SnapshotLoader.loadCurrentPoolParameters(state));
    assertThrows(RuntimeException.class, () -> SnapshotLoader.loadFutureStakePoolParams(state));
    assertNull(SnapshotLoader.loadStakeSnapshot(state, 2).poolParams());
  }

  // --- the smallest ledger state the loaders walk ------------------------------------------------

  private static byte[] state(String margin, int rowFields) {
    return state(
        margin,
        rowFields,
        "d81e 82 03 0a",
        "d81e 82 03 1903e8",
        "d81e 82 01 05",
        "82 d81e 82 190241 192710 d81e 82 1902d1 1a00989680",
        "d81e 82 0f 01");
  }

  /**
   * {@code [1, [telescope]]} down to the {@code NewEpochState} whose {@code EpochState} is {@code
   * [AccountState, LedgerState, Snapshots]}: the certificate state holds one registered pool and
   * its future parameters, the governance state the protocol parameters, and each of mark, set and
   * go one staker and the pool's frozen row of {@code rowFields} fields.
   */
  private static byte[] state(
      String margin,
      int rowFields,
      String a0,
      String rho,
      String tau,
      String prices,
      String refCost) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1) // snapshot encoding version
            .writeArrayHeader(1) // [ledgerState] (the header state is never read)
            .writeArrayHeader(1) // telescope: one arm, the current era
            .writeArrayHeader(2) // current era = [bound, versioned]
            .writeUInt(0)
            .writeArrayHeader(2) // versioned = [2, shelleyLedgerState]
            .writeUInt(2)
            .writeArrayHeader(2) // shelleyLedgerState = [tip, NewEpochState]
            .writeUInt(0)
            .writeArrayHeader(4) // NewEpochState = [nesEL, nesBprev, nesBcur, EpochState]
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(3) // EpochState = [AccountState, LedgerState, Snapshots]
            .writeUInt(0);
    w.writeArrayHeader(2); // LedgerState = [CertState, UTxOState]
    w.writeArrayHeader(3).writeUInt(0); // CertState = [VState, PState, DState]
    w.writeArrayHeader(4).writeMapHeader(0); // PState; psVRFKeyHashes
    w.writeMapHeader(1).writeBytes(POOL); // psStakePools = {poolId => StakePoolState}
    w.writeArrayHeader(8).writeBytes(VRF).writeUInt(7).writeUInt(340_000_000L);
    w.writeEncoded(hex(margin));
    credential(w).writeArrayHeader(0).writeArrayHeader(0).writeNull();
    w.writeMapHeader(1).writeBytes(POOL); // psFutureStakePoolParams = {poolId => StakePoolParams}
    w.writeArrayHeader(9).writeBytes(POOL).writeBytes(VRF).writeUInt(7).writeUInt(340_000_000L);
    w.writeEncoded(hex(margin));
    credential(w).writeArrayHeader(0).writeArrayHeader(0).writeNull();
    w.writeMapHeader(0); // psRetiring
    w.writeUInt(0); // DState
    w.writeArrayHeader(4).writeUInt(0).writeUInt(0).writeUInt(0); // UTxOState, to the gov state
    w.writeArrayHeader(4).writeUInt(0).writeUInt(0).writeUInt(0); // ConwayGovState, to the pparams
    protocolParameters(w, a0, rho, tau, prices, refCost);
    w.writeArrayHeader(4); // Snapshots = [mark, set, go, fee]
    for (int snapshot = 0; snapshot < 3; snapshot++) {
      w.writeArrayHeader(2).writeMapHeader(1); // SnapShot; {credential => [coin, poolId]}
      credential(w).writeArrayHeader(2).writeUInt(1_000_000L).writeBytes(POOL);
      w.writeMapHeader(1).writeBytes(POOL); // {poolId => frozen row}
      w.writeArrayHeader(rowFields).writeUInt(0).writeUInt(0).writeArrayHeader(0).writeUInt(0);
      w.writeBytes(VRF);
      if (rowFields == 11) {
        w.writeArrayHeader(0); // spssBlsKey = SNothing
      }
      w.writeUInt(7).writeUInt(340_000_000L).writeEncoded(hex(margin)).writeUInt(1);
      credential(w);
    }
    return w.writeUInt(0).toByteArray(); // fee
  }

  /** {@code [0, key hash]}. */
  private static CborWriter credential(CborWriter w) {
    return w.writeArrayHeader(2).writeUInt(0).writeBytes(STAKER);
  }

  /** The Conway positional array of 31 fields with the given ratio slots; {@code n_opt} is 500. */
  private static void protocolParameters(
      CborWriter w, String a0, String rho, String tau, String prices, String refCost) {
    w.writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      switch (i) {
        case 8 -> w.writeUInt(500);
        case 9 -> w.writeEncoded(hex(a0));
        case 10 -> w.writeEncoded(hex(rho));
        case 11 -> w.writeEncoded(hex(tau));
        case 12 -> w.writeArrayHeader(2).writeUInt(10).writeUInt(0); // protocol version
        case 15 -> w.writeMapHeader(0); // cost models
        case 16 -> w.writeEncoded(hex(prices));
        case 17, 18 -> w.writeArrayHeader(2).writeUInt(1).writeUInt(2); // execution units
        case 30 -> w.writeEncoded(hex(refCost));
        default -> w.writeUInt(i);
      }
    }
  }
}
