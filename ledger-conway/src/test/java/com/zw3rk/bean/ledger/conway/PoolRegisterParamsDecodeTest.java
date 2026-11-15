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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The {@code pool_registration} cert's economic + topology params (pledge, cost, margin, reward
 * account, owners, relays) are decoded onto {@link Cert.PoolRegister} — the body of a {@code
 * pool_dim} row (Workstream A). The three relay variants and nil fields decode to best-effort host
 * strings; an unexpected relay shape is tolerated rather than crashing the fold. Rules 4/8.
 */
final class PoolRegisterParamsDecodeTest {

  @Test
  void decodesEconomicParamsAndAllRelayVariants() {
    byte[] reward = new byte[29];
    reward[0] = (byte) 0xE1;
    Arrays.fill(reward, 1, 29, (byte) 0x44);
    byte[] owner1 = fill(28, 0x71);
    byte[] owner2 = fill(28, 0x72);

    byte[] relays =
        new CborWriter()
            .writeArrayHeader(3)
            // single_host_addr: [0, port, ipv4, ipv6/nil]
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeUInt(3001)
            .writeBytes(new byte[] {1, 2, 3, 4})
            .writeNull()
            // single_host_name: [1, port/nil, dns]
            .writeArrayHeader(3)
            .writeUInt(1)
            .writeNull()
            .writeText("relay.example")
            // multi_host_name: [2, dns]
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeText("_svc.example")
            .toByteArray();

    Cert.PoolRegister reg =
        decode(1_000_000L, 340L, /* margin */ 1, 50, reward, List.of(owner1, owner2), relays);

    assertEquals(1_000_000L, reg.pledge(), "pledge");
    assertEquals(340L, reg.cost(), "fixed cost");
    assertEquals(0.02, reg.margin(), 1e-12, "margin = num/den");
    assertArrayEquals(reward, reg.rewardAccount(), "reward account");
    assertEquals(2, reg.owners().size(), "owner count");
    assertArrayEquals(owner1, reg.owners().get(0));
    assertArrayEquals(owner2, reg.owners().get(1));
    assertEquals(
        List.of("1.2.3.4:3001", "relay.example", "_svc.example"),
        reg.relays(),
        "all three relay variants decode to host strings");
  }

  @Test
  void toleratesNilFieldsAndRefusesAnUnknownRelayVariant() {
    byte[] reward = new byte[29];
    reward[0] = (byte) 0xE1;
    byte[] relays =
        new CborWriter()
            .writeArrayHeader(1)
            // single_host_addr with everything nil → empty host string (not a crash)
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeNull()
            .writeNull()
            .writeNull()
            .toByteArray();

    Cert.PoolRegister reg = decode(0L, 0L, 0, 1, reward, List.of(), relays);

    assertEquals(List.of(""), reg.relays(), "nil host is the empty string");
    assertEquals(0.0, reg.margin(), 1e-12, "den 1 num 0 → 0.0 margin");

    // decodeRecordSum "StakePoolRelay" accepts the tags 0, 1 and 2 only (State/StakePool.hs:
    // 435-449 at a8202cd7f3): an unknown variant fails the decode of the whole block.
    byte[] unknown =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(3)
            .writeUInt(9)
            .writeText("ignored")
            .writeUInt(123)
            .toByteArray();
    org.junit.jupiter.api.Assertions.assertThrows(
        TxFieldRefused.class, () -> decode(0L, 0L, 0, 1, reward, List.of(), unknown));
  }

  @Test
  void toleratesAnExtraTrailingPoolParamAndStillReadsTheNextCert() {
    // Forward-compat (era-agnostic, ADR-0012): a future era could append a 10th pool param. The
    // decoder must drain it and stay positioned for the NEXT cert in the set — exactly the
    // defensive
    // skip every other cert-case already does. Here a pool_registration array carries 11 elements
    // (tag + 9 params + 1 unknown trailing), followed by a pool_retirement; both must decode.
    byte[] reward = new byte[29];
    reward[0] = (byte) 0xE1;

    CborWriter poolReg =
        new CborWriter()
            .writeArrayHeader(11) // tag + 9 params + 1 extra trailing field
            .writeUInt(3)
            .writeBytes(fill(28, 0xAA)) // operator
            .writeBytes(fill(32, 0xBB)) // vrf
            .writeUInt(7L) // pledge
            .writeUInt(8L) // cost
            .writeTag(30)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeUInt(10) // margin 0.1
            .writeBytes(reward)
            .writeArrayHeader(0) // owners
            .writeArrayHeader(0) // relays
            .writeNull() // metadata
            .writeUInt(999); // ← the unknown trailing param a future era might add

    byte[] retirePoolId = fill(28, 0xCC);
    byte[] certs =
        new CborWriter()
            .writeArrayHeader(2)
            .writeEncoded(poolReg.toByteArray())
            // pool_retirement = [4, pool_keyhash, epoch]
            .writeArrayHeader(3)
            .writeUInt(4)
            .writeBytes(retirePoolId)
            .writeUInt(42)
            .toByteArray();

    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(fill(32, 0x0A))
            .writeUInt(0) // inputs
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(1_000) // outputs
            .writeUInt(2)
            .writeUInt(0) // fee
            .writeUInt(4)
            .writeEncoded(certs) // certs
            .toByteArray();

    List<Cert> all = ConwayTx.decodeBody(body).certificates().certs();
    Cert.PoolRegister reg =
        all.stream()
            .filter(Cert.PoolRegister.class::isInstance)
            .map(Cert.PoolRegister.class::cast)
            .findFirst()
            .orElseThrow();
    assertEquals(7L, reg.pledge(), "params decode despite the extra trailing field");
    assertEquals(0.1, reg.margin(), 1e-12);

    // The decisive assertion: the cert AFTER the over-long pool_registration still decodes —
    // proving
    // the reader was left correctly positioned (the trailing field was drained, not leaked).
    Cert.PoolRetire retire =
        all.stream()
            .filter(Cert.PoolRetire.class::isInstance)
            .map(Cert.PoolRetire.class::cast)
            .findFirst()
            .orElseThrow();
    assertArrayEquals(retirePoolId, retire.poolId(), "the following pool_retirement decoded");
    assertEquals(42L, retire.epoch(), "retirement epoch");
  }

  /** Decode a standalone tx whose only cert is a pool_registration with the given params. */
  private static Cert.PoolRegister decode(
      long pledge,
      long cost,
      int marginNum,
      int marginDen,
      byte[] reward,
      List<byte[]> owners,
      byte[] relaysField) {
    CborWriter cw =
        new CborWriter()
            .writeArrayHeader(10)
            .writeUInt(3) // pool_registration
            .writeBytes(fill(28, 0xAA)) // operator
            .writeBytes(fill(32, 0xBB)) // vrf
            .writeUInt(pledge)
            .writeUInt(cost)
            .writeTag(30)
            .writeArrayHeader(2)
            .writeUInt(marginNum)
            .writeUInt(marginDen)
            .writeBytes(reward)
            .writeArrayHeader(owners.size());
    for (byte[] o : owners) {
      cw.writeBytes(o);
    }
    byte[] cert =
        cw.writeEncoded(relaysField).writeNull().toByteArray(); // relays, then nil metadata

    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(fill(32, 0x0A))
            .writeUInt(0) // inputs
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(1_000) // outputs
            .writeUInt(2)
            .writeUInt(0) // fee
            .writeUInt(4)
            .writeArrayHeader(1)
            .writeEncoded(cert) // certs
            .toByteArray();
    return ConwayTx.decodeBody(body).certificates().certs().stream()
        .filter(Cert.PoolRegister.class::isInstance)
        .map(Cert.PoolRegister.class::cast)
        .findFirst()
        .orElseThrow();
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
