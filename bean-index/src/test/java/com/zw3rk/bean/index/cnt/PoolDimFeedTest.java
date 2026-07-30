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
package com.zw3rk.bean.index.cnt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.ledger.conway.Cert;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link PoolDimFeed} projects the ledger projection's registered pools into {@code pool_dim} rows:
 * the operator key-hash bech32-encoded to a {@code pool1…} id, the economic params, and a
 * JSONEachRow rendering with a {@code null} (or set) {@code retired_epoch} (rules 4/8).
 */
final class PoolDimFeedTest {

  private final byte[] poolId = Fixtures.hash28(0x0B);
  private final byte[] vrf = Fixtures.hash32(0x0C);
  private final byte[] reward = Fixtures.bytes(29, 0x44);
  private final String idHex = HexFormat.of().formatHex(poolId);

  private LedgerProjection withPool() {
    LedgerProjection p = new LedgerProjection();
    Cert reg =
        new Cert.PoolRegister(
            poolId,
            vrf,
            new Cert.PoolRegister.MetadataRef(
                "https://pool.example/meta.json", Fixtures.hash32(0x0F)),
            1_000_000L,
            340L,
            0.03,
            reward,
            List.of(),
            List.of("1.2.3.4:3001", "relay.example"));
    p.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(Fixtures.btxStateEvents(Fixtures.txCerts(0x10, List.of(reg))))));
    return p;
  }

  @Test
  void projectsBech32IdAndParamsAndRendersJson() {
    List<PoolDimFeed.PoolDimRecord> rows =
        PoolDimFeed.fromProjection(withPool(), "preview", 530L, 1_700_000_000L);
    assertEquals(1, rows.size(), "one row per registered pool");
    PoolDimFeed.PoolDimRecord r = rows.get(0);

    assertEquals("preview", r.network());
    assertEquals(idHex, r.poolId(), "hex operator key-hash");
    assertEquals(Bech32.encode("pool", poolId), r.poolIdBech32());
    assertTrue(r.poolIdBech32().startsWith("pool1"), "CIP-5 pool id");
    assertEquals(530L, r.validFromEpoch());
    assertEquals(1_000_000L, r.pledge());
    assertEquals(340L, r.fixedCost());
    assertEquals(0.03, r.margin(), 1e-12);
    assertEquals("https://pool.example/meta.json", r.metadataUrl());
    assertEquals(List.of("1.2.3.4:3001", "relay.example"), r.relays());
    assertTrue(r.retiredEpoch().isEmpty());

    String json = r.toJson();
    assertTrue(json.contains("\"network\":\"preview\""), json);
    assertTrue(json.contains("\"pool_id\":\"" + idHex + "\""), json);
    assertTrue(json.contains("\"pool_id_bech32\":\"pool1"), json);
    assertTrue(json.contains("\"valid_from_epoch\":530"), json);
    assertTrue(json.contains("\"pledge\":1000000"), json);
    assertTrue(json.contains("\"margin\":0.03"), json);
    assertTrue(
        json.contains("\"relays\":[\"1.2.3.4:3001\",\"relay.example\"]"), "relays as a JSON array");
    assertTrue(json.contains("\"metadata_url\":\"https://pool.example/meta.json\""), json);
    assertTrue(json.contains("\"retired_epoch\":null"), "unretired → null");
    assertTrue(json.contains("\"updated_at\":1700000000"), json);
  }

  @Test
  void retiredPoolRendersTheRetirementEpoch() {
    LedgerProjection p = new LedgerProjection();
    Cert reg = new Cert.PoolRegister(poolId, vrf, null, 0L, 0L, 0.0, reward, List.of(), List.of());
    p.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(Fixtures.btxStateEvents(Fixtures.txCerts(0x10, List.of(reg))))));
    p.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(0x20, List.of(new Cert.PoolRetire(poolId, 412L)))))));

    PoolDimFeed.PoolDimRecord r =
        PoolDimFeed.fromProjection(p, "preview", 411L, 1_700_000_000L).get(0);
    assertEquals(java.util.Optional.of(412L), r.retiredEpoch());
    assertTrue(r.toJson().contains("\"retired_epoch\":412"), r.toJson());
  }
}
