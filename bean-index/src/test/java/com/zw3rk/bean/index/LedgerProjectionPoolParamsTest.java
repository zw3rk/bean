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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The projection captures a {@code pool_registration}'s economic/topology params (for the {@code
 * pool_dim} feed, Workstream A), schedules retirement, and undoes both on rollback (rules 4/8).
 */
final class LedgerProjectionPoolParamsTest {

  private final byte[] poolId = Fixtures.hash28(0x0B);
  private final byte[] vrf = Fixtures.hash32(0x0C);
  private final byte[] reward = Fixtures.bytes(29, 0x44);
  private final byte[] owner = Fixtures.hash28(0x77);
  private final String idHex = HexFormat.of().formatHex(poolId);

  private Cert.PoolRegister registration() {
    return new Cert.PoolRegister(
        poolId,
        vrf,
        new Cert.PoolRegister.MetadataRef("https://pool.example/meta.json", Fixtures.hash32(0x0F)),
        1_000_000L,
        340L,
        0.03,
        reward,
        List.of(owner),
        List.of("1.2.3.4:3001", "relay.example"));
  }

  private LedgerProjection registered() {
    LedgerProjection p = new LedgerProjection();
    p.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(Fixtures.btxStateEvents(Fixtures.txCerts(0x10, List.of(registration()))))));
    return p;
  }

  @Test
  void capturesRegistrationParams() {
    LedgerProjection.PoolParams params = registered().poolParams().get(idHex);
    assertEquals(1_000_000L, params.pledge());
    assertEquals(340L, params.cost());
    assertEquals(0.03, params.margin(), 1e-12);
    assertArrayEquals(reward, params.rewardAccount());
    assertEquals(1, params.owners().size());
    assertArrayEquals(owner, params.owners().get(0));
    assertEquals(List.of("1.2.3.4:3001", "relay.example"), params.relays());
    assertTrue(params.retiredEpoch().isEmpty(), "a fresh registration is not retired");
  }

  @Test
  void retirementSetsEpochButKeepsTheRowThenRollbackRestores() {
    LedgerProjection p = registered();
    p.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(0x20, List.of(new Cert.PoolRetire(poolId, 300L)))))));

    LedgerProjection.PoolParams retired = p.poolParams().get(idHex);
    assertEquals(
        Optional.of(300L), retired.retiredEpoch(), "retirement records the scheduled epoch");
    assertEquals(1_000_000L, retired.pledge(), "params survive retirement for the dim row");

    p.rollbackTo(Fixtures.point(100, 0xA1));
    assertTrue(
        p.poolParams().get(idHex).retiredEpoch().isEmpty(), "rollback undoes the retirement mark");

    p.rollbackToOrigin();
    assertTrue(p.poolParams().isEmpty(), "rollback to origin drops the params");
  }

  @Test
  void reRegistrationClearsAPendingRetirement() {
    LedgerProjection p = registered();
    p.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(0x20, List.of(new Cert.PoolRetire(poolId, 300L)))))));
    p.apply(
        new IngestBlock(
            Fixtures.point(300, 0xC3),
            3,
            List.of(Fixtures.btxStateEvents(Fixtures.txCerts(0x30, List.of(registration()))))));
    assertTrue(
        p.poolParams().get(idHex).retiredEpoch().isEmpty(),
        "a later re-registration cancels the scheduled retirement");
  }

  @Test
  void snapshotPreservesRetiredPoolParams() {
    LedgerProjection p = registered();
    p.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(0x20, List.of(new Cert.PoolRetire(poolId, 300L)))))));

    LedgerProjection restored = new LedgerProjection();
    restored.restore(p.snapshot());

    assertEquals(0, restored.registeredPoolCount());
    assertTrue(restored.poolMetadata(poolId).isEmpty(), "retirement clears active metadata");
    assertEquals(Optional.of(300L), restored.poolParams().get(idHex).retiredEpoch());
    assertEquals(1_000_000L, restored.poolParams().get(idHex).pledge());
  }
}
