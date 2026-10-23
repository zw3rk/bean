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

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Relay;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Defect STO5-1: {@code GetPoolState} must serve each pool's <em>historical</em> paid deposit
 * ({@link LedgerState#poolDepositOf}) instead of the current {@code poolDeposit} protocol
 * parameter.
 *
 * <p>Before the fix, after a governance change to {@code poolDeposit}, every pool's deposits entry
 * reported the new parameter, disagreeing with both {@code cardano-ledger} and {@code
 * W42LedgerQueries}.
 */
final class Regression_sto5_1_pool_state_serves_historical_deposit {

  private static final long OLD_DEPOSIT = 500_000_000L;
  private static final long NEW_DEPOSIT = 700_000_000L;

  /**
   * (−) A pool registered before the governance change still reports the deposit it paid, while a
   * pool registered after the change reports the new one.
   */
  @Test
  void poolStateServesTheDepositPaidAtRegistration() {
    LedgerState ls = new LedgerState();
    ls.seedPoolDeposit(OLD_DEPOSIT);
    ls.applyStakeCerts(registration(h28(0x07)));
    // The governance change: the parameter moves, the recorded deposit must not.
    ls.seedPoolDeposit(NEW_DEPOSIT);
    ls.applyStakeCerts(registration(h28(0x08)));

    Map<String, Long> deposits = depositsOf(queryState(ls, NEW_DEPOSIT).poolStateCbor(null));

    assertEquals(
        OLD_DEPOSIT,
        deposits.get(HexFormat.of().formatHex(h28(0x07))),
        "a pre-change pool reports the deposit it paid, not the current pparam");
    assertEquals(
        NEW_DEPOSIT,
        deposits.get(HexFormat.of().formatHex(h28(0x08))),
        "a post-change pool reports the current pparam");
  }

  /** (+) The control: without a parameter change every pool reports the current deposit. */
  @Test
  void poolStateServesTheCurrentDepositWhenNothingChanged() {
    LedgerState ls = new LedgerState();
    ls.seedPoolDeposit(OLD_DEPOSIT);
    ls.applyStakeCerts(registration(h28(0x07)));

    Map<String, Long> deposits = depositsOf(queryState(ls, OLD_DEPOSIT).poolStateCbor(null));

    assertEquals(OLD_DEPOSIT, deposits.get(HexFormat.of().formatHex(h28(0x07))));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  /** A {@code GetPoolState} query-state bound to {@code ledger} with pparam poolDeposit set. */
  private static SnapshotNodeQueryState queryState(LedgerState ledger, long poolDeposit) {
    SnapshotNodeQueryState s =
        new SnapshotNodeQueryState(pparamsWithPoolDeposit(poolDeposit), null, stubReader(), true);
    s.bindLedgerState(() -> ledger);
    return s;
  }

  /** A 15-field Conway PParams positional array with idx-5 keyDeposit and idx-6 poolDeposit. */
  private static byte[] pparamsWithPoolDeposit(long poolDeposit) {
    CborWriter w = new CborWriter().writeArrayHeader(15);
    for (int i = 0; i < 15; i++) {
      w.writeUInt(i == 5 ? 2_000_000L : i == 6 ? poolDeposit : 0);
    }
    return w.toByteArray();
  }

  /** A pool-registration certificate batch for one pool. */
  private static StakeDelegationCerts.TxStakeCerts registration(byte[] poolId) {
    PoolParameters params =
        new PoolParameters(
            1_000_000L,
            340L,
            new Ratio(BigInteger.ONE, BigInteger.valueOf(50)),
            Credential.keyHash(h28(0x55)),
            List.of(Credential.keyHash(h28(0xaa))),
            List.of(new Relay.Host("relay.bean", 3001)));
    return new StakeDelegationCerts.TxStakeCerts(
        List.of(),
        List.of(),
        List.of(),
        List.of(new StakeDelegationCerts.PoolRegistration(poolId, h32(0x99), params)),
        List.of());
  }

  /** The deposits map of a {@code GetPoolState} reply, keyed by pool-id hex. */
  private static Map<String, Long> depositsOf(byte[] cbor) {
    CborReader outer = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(24, outer.readTag(), "GetCBOR result is CBOR tag 24");
    byte[] inner = outer.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    CborReader r = new CborReader(MemorySegment.ofArray(inner));
    assertEquals(4, r.readArrayHeader(), "[registered, future, retiring, deposits]");
    r.skipValue(); // registered
    r.skipValue(); // future
    r.skipValue(); // retiring
    long n = r.readMapHeader();
    Map<String, Long> out = new HashMap<>();
    for (long i = 0; i < n; i++) {
      byte[] id = r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
      out.put(HexFormat.of().formatHex(id), r.readUInt());
    }
    return out;
  }

  /** A 28-byte hash whose bytes are all {@code b}. */
  private static byte[] h28(int b) {
    byte[] out = new byte[28];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  /** A 32-byte hash whose bytes are all {@code b}. */
  private static byte[] h32(int b) {
    byte[] out = new byte[32];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  /** A ChainReader whose tip is unused by the staking queries. */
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
}
