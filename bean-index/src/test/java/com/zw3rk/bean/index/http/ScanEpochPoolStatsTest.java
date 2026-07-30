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
package com.zw3rk.bean.index.http;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.EpochSlots;
import com.zw3rk.bean.index.EpochTime;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerAccountingHistory;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.http.scan.ScanEpochApi;
import com.zw3rk.bean.index.http.scan.ScanPoolApi;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.SlotClock;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The served cardanoscan epoch/pool aggregates from tasks #21/#22: a settled epoch's {@code
 * txCount} and (when a genesis wall-clock is wired) {@code startTime}/{@code endTime}; a pool's
 * {@code currentEpochBlocks} + {@code lifetimeBlocks}. Driven through the real reshapers over a
 * synthetic fold whose counts + issuer are known by construction.
 */
final class ScanEpochPoolStatsTest {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long EPOCH = 86_400; // Preview epoch length (slots)
  private static final byte[] POOL_A = Fixtures.hash28(0x0B);
  private static final byte[] VRF = Fixtures.hash32(0x0C);
  private static final String BYRON_GENESIS =
      """
      {
        "protocolConsts": { "protocolMagic": 2 },
        "nonAvvmBalances": {},
        "avvmDistr": {}
      }
      """;

  /** The Preview epoch wall-clock: 1s slots from 2022-10-25, 86400-slot epochs. */
  private static EpochTime epochTime() {
    return new EpochTime(
        new SlotClock(Instant.parse("2022-10-25T00:00:00Z").toEpochMilli(), 0L, 1_000L, 1_000L),
        EpochSlots.forNetwork("preview"));
  }

  private static ConwayBlockBody.BlockTransaction btx(int txByte) {
    Transaction tx = new Transaction(Fixtures.hash32(txByte), List.of(), List.of(), 0L);
    return new ConwayBlockBody.BlockTransaction(
        tx, new byte[0], new WitnessSet(List.of()), new byte[0], null, true);
  }

  private static IngestBlock block(long slot, int hashByte, long blockNo, byte[] issuer, int nTx) {
    ConwayBlockBody.BlockTransaction[] bts = new ConwayBlockBody.BlockTransaction[nTx];
    for (int i = 0; i < nTx; i++) {
      bts[i] = btx((hashByte << 4) | i);
    }
    return new IngestBlock(
        new IndexPoint(slot, Fixtures.hash32(hashByte)),
        blockNo,
        List.of(bts),
        0,
        0,
        issuer == null ? new byte[0] : issuer);
  }

  private static LedgerAccountingProjection freshAccounting() {
    var schedule = new LedgerAccountingProvider.EpochSchedule(0L, 0L, EPOCH, EPOCH);
    var inputs =
        new LedgerAccountingProvider.GenesisInputs(
            BYRON_GENESIS,
            resource("/genesis/preview-shelley-genesis.json"),
            resource("/genesis/preview-alonzo-genesis.json"),
            resource("/genesis/preview-conway-genesis.json"),
            schedule);
    var configuration = new LedgerAccountingProvider.Configuration(MAX_SUPPLY, 20L, EPOCH, 8);
    var identity = LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
    return new LedgerAccountingProjection(
        LedgerAccountingProvider.fromGenesis(identity, configuration, inputs),
        slot -> slot / EPOCH,
        8);
  }

  private static String resource(String name) {
    try (var in = ScanEpochPoolStatsTest.class.getResourceAsStream(name)) {
      if (in == null) {
        throw new IllegalStateException("missing test resource " + name);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException failure) {
      throw new IllegalStateException("cannot read test resource " + name, failure);
    }
  }

  /**
   * Accounting parked at epoch 301: epoch 300 (retained) had 5 txs and pool A made 2 blocks; pool A
   * makes 1 more block in the current epoch 301.
   */
  private static LedgerAccountingProjection accounting(LedgerAccountingHistory history) {
    LedgerAccountingProjection p =
        freshAccounting().retainHistoryIn(history).withEpochTime(epochTime());
    p.apply(block(300 * EPOCH, 0xA1, 0, POOL_A, 3)); // epoch 300: pool A, 3 txs
    p.apply(block(300 * EPOCH + 10, 0xA2, 1, POOL_A, 2)); // epoch 300: pool A, 2 txs
    p.apply(block(301 * EPOCH, 0xB1, 2, POOL_A, 0)); // cross → retain 300; pool A block in 301
    return p;
  }

  /** A ledger registry with pool A registered, so the pool reshaper resolves. */
  private static LedgerProjection registry() {
    LedgerProjection ledger = new LedgerProjection();
    Cert.PoolRegister reg =
        new Cert.PoolRegister(
            POOL_A,
            VRF,
            new Cert.PoolRegister.MetadataRef("https://pool.example/m.json", Fixtures.hash32(0x0F)),
            1_000_000L,
            340L,
            0.03,
            rewardAccount(),
            List.of(Fixtures.hash28(0x77)),
            List.of("relay.example"));
    ledger.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(Fixtures.btxStateEvents(Fixtures.txCerts(0x10, List.of(reg))))));
    return ledger;
  }

  private static byte[] rewardAccount() {
    byte[] r = new byte[29];
    r[0] = (byte) 0xE0;
    System.arraycopy(Fixtures.hash28(0x77), 0, r, 1, 28);
    return r;
  }

  @Test
  void settledEpochServesTxCountAndGenesisTimes() {
    LedgerAccountingHistory history = new LedgerAccountingHistory(8);
    LedgerAccountingProjection acct = accounting(history);
    ScanEpochApi api = new ScanEpochApi(acct, history);

    String past = api.epoch(300); // strictly below current (301) ⇒ served from history
    assertTrue(past.contains("\"txCount\":5"), past); // 3 + 2 (task #21)
    assertTrue(past.contains("\"blockCount\":2"), past);
    assertTrue(past.contains("\"startTime\":\"" + epochTime().startOf(300) + "\""), past);
    assertTrue(past.contains("\"endTime\":\"" + epochTime().startOf(301) + "\""), past);
  }

  @Test
  void currentEpochStubsTxCountButStillServesTimes() {
    LedgerAccountingHistory history = new LedgerAccountingHistory(8);
    LedgerAccountingProjection acct = accounting(history);
    String cur = new ScanEpochApi(acct, history).epoch(301); // current epoch
    assertTrue(cur.contains("\"isCurrent\":true"), cur);
    assertTrue(cur.contains("\"txCount\":null"), cur); // in-progress totals are not yet settled
    assertTrue(cur.contains("\"startTime\":\"" + epochTime().startOf(301) + "\""), cur);
  }

  @Test
  void epochTimesStubbedWithoutAGenesisWallClock() {
    LedgerAccountingHistory history = new LedgerAccountingHistory(8);
    // Same fold, but no EpochTime installed → start/end null; txCount still served for the past.
    LedgerAccountingProjection acct = freshAccounting().retainHistoryIn(history);
    acct.apply(block(300 * EPOCH, 0xA1, 0, POOL_A, 4));
    acct.apply(block(301 * EPOCH, 0xB1, 1, null, 0));
    String past = new ScanEpochApi(acct, history).epoch(300);
    assertTrue(past.contains("\"txCount\":4"), past);
    assertTrue(past.contains("\"startTime\":null"), past);
    assertTrue(past.contains("\"endTime\":null"), past);
  }

  @Test
  void poolServesCurrentEpochAndLifetimeBlocks() {
    LedgerAccountingHistory history = new LedgerAccountingHistory(8);
    ScanPoolApi api = new ScanPoolApi(registry(), accounting(history));
    String a = api.pool(POOL_A).orElseThrow();
    assertTrue(a.contains("\"currentEpochBlocks\":1"), a); // pool A's epoch-301 block (task #22)
    assertTrue(a.contains("\"lifetimeBlocks\":2"), a); // pool A's 2 epoch-300 blocks accrued
    // task #76: served; 0 here — this σ-rotation fixture computes no reward update.
    assertTrue(a.contains("\"lifetimeRewards\":0"), a);
  }
}
