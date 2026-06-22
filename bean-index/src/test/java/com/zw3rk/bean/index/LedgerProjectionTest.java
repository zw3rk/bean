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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Tier-2 ledger projection: pools, delegations, DReps, governance + rollback (rules 4/8). */
final class LedgerProjectionTest {

  private final byte[] poolId = Fixtures.hash28(0x0B);
  private final byte[] vrf = Fixtures.hash32(0x0C);
  private final Credential drep = Credential.keyHash(Fixtures.hash28(0x0D));
  private final Credential staker = Credential.keyHash(Fixtures.hash28(0x0E));

  private LedgerProjection withRegistrations() {
    LedgerProjection p = new LedgerProjection();
    p.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.txCerts(
                        0x10,
                        List.of(
                            new Cert.PoolRegister(poolId, vrf),
                            new Cert.RegDRep(drep, 500L),
                            new Cert.DelegStaking(staker, new Cert.Delegatee.Stake(poolId))))))));
    return p;
  }

  @Test
  void tracksPoolsDelegationsAndDReps() {
    LedgerProjection p = withRegistrations();
    assertEquals(1, p.registeredPoolCount());
    assertTrue(p.isRegisteredPool(poolId));
    assertArrayEquals(vrf, p.poolVrf(poolId).orElseThrow());
    assertEquals(1, p.drepCount());
    assertTrue(p.isRegisteredDRep(drep));
    assertEquals(1, p.delegatorCount());
    assertArrayEquals(poolId, p.delegationOf(staker).orElseThrow());
    assertEquals(GovState.EMPTY, p.governance());
  }

  @Test
  void retirementAndDeregistrationThenRollback() {
    LedgerProjection p = withRegistrations();
    p.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btx(
                    Fixtures.txCerts(
                        0x20,
                        List.of(
                            new Cert.PoolRetire(poolId, 300L), new Cert.UnRegDRep(drep, 500L)))))));
    assertEquals(0, p.registeredPoolCount());
    assertFalse(p.isRegisteredDRep(drep));

    // Roll back block 2: pool re-registered, DRep re-registered.
    p.rollbackTo(Fixtures.point(100, 0xA1));
    assertEquals(1, p.registeredPoolCount());
    assertTrue(p.isRegisteredDRep(drep));
    assertArrayEquals(poolId, p.delegationOf(staker).orElseThrow());

    p.rollbackToOrigin();
    assertEquals(0, p.registeredPoolCount());
    assertEquals(0, p.delegatorCount());
    assertEquals(0, p.drepCount());
    assertTrue(p.tip().isEmpty());
  }

  @Test
  void tracksPoolMetadataAnchorAcrossRetireAndRollback() {
    byte[] hash = Fixtures.hash32(0x0F);
    Cert.PoolRegister.MetadataRef ref =
        new Cert.PoolRegister.MetadataRef("https://pool.example/meta.json", hash);
    LedgerProjection p = new LedgerProjection();
    p.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.txCerts(0x10, List.of(new Cert.PoolRegister(poolId, vrf, ref)))))));
    assertEquals("https://pool.example/meta.json", p.poolMetadata(poolId).orElseThrow().url());
    assertArrayEquals(hash, p.poolMetadata(poolId).orElseThrow().hash());

    // Retire clears the anchor; rolling back the retirement restores it.
    p.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btx(Fixtures.txCerts(0x20, List.of(new Cert.PoolRetire(poolId, 300L)))))));
    assertTrue(p.poolMetadata(poolId).isEmpty(), "retirement clears the metadata anchor");
    p.rollbackTo(Fixtures.point(100, 0xA1));
    assertEquals(
        "https://pool.example/meta.json",
        p.poolMetadata(poolId).orElseThrow().url(),
        "rollback restores the anchor");

    assertTrue(new LedgerProjection().poolMetadata(poolId).isEmpty(), "unknown pool → no anchor");
  }

  @Test
  void seedPoolMetadataSeedsAnchorsAndTipThenApplyContinues() {
    Cert.PoolRegister.MetadataRef ref =
        new Cert.PoolRegister.MetadataRef("https://snapshot-pool/meta.json", Fixtures.hash32(0x0F));
    String poolHex = HexFormat.of().formatHex(poolId);
    LedgerProjection p = new LedgerProjection();
    IndexPoint snap = Fixtures.point(5_000, 0xEE);

    // Settled seed from a snapshot's pool set: the anchor is present and the tip is set, with no
    // undo entry (a rollback into the prefix is refused).
    p.seedPoolMetadata(Map.of(poolHex, ref), snap);
    assertEquals(1, p.poolAnchors().size());
    assertEquals("https://snapshot-pool/meta.json", p.poolMetadata(poolId).orElseThrow().url());
    assertEquals(snap, p.tip().orElseThrow(), "seed sets the tip");

    // A later block folds the post-snapshot tail on top of the seeded prefix.
    p.apply(
        new IngestBlock(
            Fixtures.point(6_000, 0xB6),
            1,
            List.of(Fixtures.btx(Fixtures.txCerts(0x30, List.of(new Cert.RegDRep(drep, 500L)))))));
    assertEquals(6_000, p.tip().orElseThrow().slot());
    assertEquals(1, p.poolAnchors().size(), "the seeded pool anchor survives a follow-on apply");
  }

  @Test
  void invalidTransactionAppliesNoCertificates() {
    LedgerProjection p = new LedgerProjection();
    p.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.txCerts(0x10, List.of(new Cert.PoolRegister(poolId, vrf))),
                    Fixtures.emptyWits(),
                    null,
                    false))));
    assertEquals(0, p.registeredPoolCount(), "phase-2-failed tx registers no pool");
  }
}
