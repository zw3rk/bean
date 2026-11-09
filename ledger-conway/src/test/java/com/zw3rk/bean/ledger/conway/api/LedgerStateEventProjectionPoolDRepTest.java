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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Contract tests for owner-neutral pool and DRep certificate-state events. */
final class LedgerStateEventProjectionPoolDRepTest {

  @Test
  void projectsSameFamilyLifecycleAndDelegationEventsInCertificateOrder() {
    byte[] pool = filled(28, 0x11);
    byte[] vrfA = filled(32, 0x21);
    byte[] vrfB = filled(32, 0x22);
    byte[] stake = filled(28, 0x31);
    byte[] drep = filled(28, 0x41);
    byte[] anchorA = filled(32, 0x51);
    byte[] anchorB = filled(32, 0x52);

    LedgerStateEventProjection.Events events =
        LedgerStateEventProjection.fromBody(
            body(
                poolRegistration(pool, vrfA, "https://pool.example/a", anchorA, 1),
                poolRetirement(pool, 400),
                poolRegistration(pool, vrfB, "https://pool.example/b", anchorB, 2),
                stakeRegistrationAndDelegation(stake, pool, 2_000_000),
                stakeDelegation(stake, pool),
                drepRegistration(drep, false, 500_000, "https://drep.example/a", anchorA),
                drepUnregistration(drep, false, 400_000),
                drepRegistration(drep, false, 600_000, "https://drep.example/b", anchorB)),
            true);

    assertEquals(3, events.pool().size());
    LedgerStateEventProjection.PoolRegistered firstPool =
        assertInstanceOf(LedgerStateEventProjection.PoolRegistered.class, events.pool().getFirst());
    assertArrayEquals(vrfA, firstPool.vrfKeyHash());
    assertEquals("https://pool.example/a", firstPool.metadata().orElseThrow().url());
    LedgerStateEventProjection.PoolRetired retired =
        assertInstanceOf(LedgerStateEventProjection.PoolRetired.class, events.pool().get(1));
    assertEquals(400, retired.epoch());
    LedgerStateEventProjection.PoolRegistered secondPool =
        assertInstanceOf(LedgerStateEventProjection.PoolRegistered.class, events.pool().get(2));
    assertArrayEquals(vrfB, secondPool.vrfKeyHash());
    assertEquals("https://pool.example/b", secondPool.metadata().orElseThrow().url());
    assertEquals(2, secondPool.pledge());

    assertEquals(3, events.stake().size());
    assertInstanceOf(LedgerStateEventProjection.StakeRegistered.class, events.stake().getFirst());
    LedgerStateEventProjection.StakeDelegated registeredDelegation =
        assertInstanceOf(LedgerStateEventProjection.StakeDelegated.class, events.stake().get(1));
    LedgerStateEventProjection.StakeDelegated plainDelegation =
        assertInstanceOf(LedgerStateEventProjection.StakeDelegated.class, events.stake().get(2));
    assertArrayEquals(pool, registeredDelegation.pool().orElseThrow().id());
    assertArrayEquals(pool, plainDelegation.pool().orElseThrow().id());

    assertEquals(3, events.drep().size());
    LedgerStateEventProjection.DRepRegistered firstDRep =
        assertInstanceOf(LedgerStateEventProjection.DRepRegistered.class, events.drep().getFirst());
    assertEquals(500_000, firstDRep.deposit());
    assertEquals("https://drep.example/a", firstDRep.anchor().orElseThrow().url());
    LedgerStateEventProjection.DRepUnregistered unregistered =
        assertInstanceOf(LedgerStateEventProjection.DRepUnregistered.class, events.drep().get(1));
    assertEquals(400_000, unregistered.refund());
    LedgerStateEventProjection.DRepRegistered secondDRep =
        assertInstanceOf(LedgerStateEventProjection.DRepRegistered.class, events.drep().get(2));
    assertEquals(600_000, secondDRep.deposit());
    assertEquals("https://drep.example/b", secondDRep.anchor().orElseThrow().url());
  }

  @Test
  void preConwaySelectorPreservesShelleyAndBabbageDecodedCertificateSemantics() {
    byte[] pool = filled(28, 0x61);
    byte[] stake = filled(28, 0x62);
    byte[] registration =
        poolRegistration(
            pool, filled(32, 0x63), "https://pool.example/pre-conway", filled(32, 0x64), 7);

    byte[] shelley = bodyWithUpdate(registration, stakeDelegation(stake, pool));
    assertPreConwayParity(shelley);
    assertEquals(
        1,
        LedgerStateEventProjection.fromBody(
                shelley, true, LedgerStateEventProjection.BodyFormat.PRE_CONWAY)
            .pool()
            .size());
    assertThrows(
        IllegalStateException.class,
        () ->
            LedgerStateEventProjection.fromBody(
                shelley, true, LedgerStateEventProjection.BodyFormat.CONWAY));

    byte[] babbage = bodyWithDuplicateInput(registration);
    assertPreConwayParity(babbage);
    assertEquals(
        1,
        LedgerStateEventProjection.fromBody(
                babbage, true, LedgerStateEventProjection.BodyFormat.PRE_CONWAY)
            .pool()
            .size());
    assertThrows(
        IllegalStateException.class, () -> LedgerStateEventProjection.fromBody(babbage, true));
  }

  @Test
  void invalidAndMalformedBodiesStayFailClosedForEveryBodyFormat() {
    byte[] poolOnly =
        body(
            poolRegistration(
                filled(28, 0x71),
                filled(32, 0x72),
                "https://pool.example/invalid",
                filled(32, 0x73),
                1));
    byte[] conwayBody =
        body(
            poolRegistration(
                filled(28, 0x71),
                filled(32, 0x72),
                "https://pool.example/invalid",
                filled(32, 0x73),
                1),
            drepRegistration(
                filled(28, 0x74), true, 500_000, "https://drep.example/invalid", filled(32, 0x75)));

    for (LedgerStateEventProjection.BodyFormat format :
        LedgerStateEventProjection.BodyFormat.values()) {
      // ZD32: certificate tag 16 (reg_drep) is Conway's; a pre-Conway body that carries it does
      // not decode (Shelley/TxCert.hs:524-536), so the pre-Conway format reads the pool only.
      byte[] valid =
          format == LedgerStateEventProjection.BodyFormat.PRE_CONWAY ? poolOnly : conwayBody;
      LedgerStateEventProjection.Events invalid =
          LedgerStateEventProjection.fromBody(valid, false, format);
      assertEquals(List.of(), invalid.stake());
      assertEquals(List.of(), invalid.committee());
      assertEquals(List.of(), invalid.vote());
      assertEquals(List.of(), invalid.pool());
      assertEquals(List.of(), invalid.drep());

      byte[] trailing = Arrays.copyOf(valid, valid.length + 1);
      trailing[trailing.length - 1] = (byte) 0xf6;
      assertThrows(
          IllegalArgumentException.class,
          () -> LedgerStateEventProjection.fromBody(trailing, false, format));
      assertThrows(
          RuntimeException.class,
          () -> LedgerStateEventProjection.fromBody(new byte[] {(byte) 0xa1}, false, format));
    }
    assertThrows(
        NullPointerException.class,
        () -> LedgerStateEventProjection.fromBody(conwayBody, true, null));
  }

  @Test
  void projectedPoolAndAnchorValuesOwnBytesAndUseContentEquality() {
    byte[] pool = filled(28, 0x11);
    byte[] vrf = filled(32, 0x22);
    byte[] metadataHash = filled(32, 0x33);
    byte[] reward = filled(29, 0x44);
    byte[] owner = filled(28, 0x55);

    LedgerStateEventProjection.PoolRegistered projected =
        new LedgerStateEventProjection.PoolRegistered(
            new LedgerStateEventProjection.Pool(pool),
            vrf,
            Optional.of(
                new LedgerStateEventProjection.Anchor("https://pool.example", metadataHash)),
            10,
            20,
            0.25,
            reward,
            List.of(owner),
            List.of("relay.example"));
    LedgerStateEventProjection.PoolRegistered sameValue =
        new LedgerStateEventProjection.PoolRegistered(
            new LedgerStateEventProjection.Pool(filled(28, 0x11)),
            filled(32, 0x22),
            Optional.of(
                new LedgerStateEventProjection.Anchor("https://pool.example", filled(32, 0x33))),
            10,
            20,
            0.25,
            filled(29, 0x44),
            List.of(filled(28, 0x55)),
            List.of("relay.example"));

    pool[0] = 0;
    vrf[0] = 0;
    metadataHash[0] = 0;
    reward[0] = 0;
    owner[0] = 0;
    assertEquals((byte) 0x11, projected.pool().id()[0]);
    assertEquals((byte) 0x22, projected.vrfKeyHash()[0]);
    assertEquals((byte) 0x33, projected.metadata().orElseThrow().hash()[0]);
    assertEquals((byte) 0x44, projected.rewardAccount()[0]);
    assertEquals((byte) 0x55, projected.owners().getFirst()[0]);

    projected.vrfKeyHash()[0] = 0;
    projected.metadata().orElseThrow().hash()[0] = 0;
    projected.rewardAccount()[0] = 0;
    projected.owners().getFirst()[0] = 0;
    assertEquals((byte) 0x22, projected.vrfKeyHash()[0]);
    assertEquals((byte) 0x33, projected.metadata().orElseThrow().hash()[0]);
    assertEquals((byte) 0x44, projected.rewardAccount()[0]);
    assertEquals((byte) 0x55, projected.owners().getFirst()[0]);

    assertEquals(projected, sameValue);
    assertEquals(projected.hashCode(), sameValue.hashCode());
    assertEquals(
        new LedgerStateEventProjection.Anchor("https://pool.example", filled(32, 0x33)),
        projected.metadata().orElseThrow());
  }

  @Test
  void publicProjectionSurfaceContainsOnlyOwnerNeutralTypes() {
    assertOwnerNeutral(LedgerStateEventProjection.class);
  }

  private static void assertPreConwayParity(byte[] body) {
    Transaction decoded = ConwayTx.decodeBody(body, true);
    BlockTransaction trusted =
        new BlockTransaction(
            decoded,
            body,
            new WitnessSet(List.of()),
            new CborWriter().writeMapHeader(0).toByteArray(),
            null,
            true);
    assertEquals(
        LedgerStateEventProjection.fromBlockTransaction(trusted),
        LedgerStateEventProjection.fromBody(
            body, true, LedgerStateEventProjection.BodyFormat.PRE_CONWAY));
  }

  private static void assertOwnerNeutral(Class<?> type) {
    if (Modifier.isPublic(type.getModifiers())) {
      for (Constructor<?> constructor : type.getDeclaredConstructors()) {
        if (Modifier.isPublic(constructor.getModifiers())) {
          for (Type parameter : constructor.getGenericParameterTypes()) {
            assertOwnerNeutral(parameter, constructor.toString());
          }
        }
      }
      for (Method method : type.getDeclaredMethods()) {
        if (Modifier.isPublic(method.getModifiers())) {
          assertOwnerNeutral(method.getGenericReturnType(), method.toString());
          for (Type parameter : method.getGenericParameterTypes()) {
            assertOwnerNeutral(parameter, method.toString());
          }
        }
      }
      for (Field field : type.getDeclaredFields()) {
        if (Modifier.isPublic(field.getModifiers())) {
          assertOwnerNeutral(field.getGenericType(), field.toString());
        }
      }
      if (type.isRecord()) {
        for (RecordComponent component : type.getRecordComponents()) {
          assertOwnerNeutral(component.getGenericType(), component.toString());
        }
      }
    }
    for (Class<?> nested : type.getDeclaredClasses()) {
      assertOwnerNeutral(nested);
    }
  }

  private static void assertOwnerNeutral(Type type, String signature) {
    String external = type.getTypeName().replace(LedgerStateEventProjection.class.getName(), "");
    assertFalse(
        external.contains("com.zw3rk.bean.ledger.conway."),
        () -> "public projection signature leaks a raw ledger type through " + signature);
  }

  private static byte[] body(byte[]... certificates) {
    CborWriter writer =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(4)
            .writeArrayHeader(certificates.length);
    for (byte[] certificate : certificates) {
      writer.writeEncoded(certificate);
    }
    return writer.toByteArray();
  }

  private static byte[] bodyWithUpdate(byte[]... certificates) {
    CborWriter writer =
        new CborWriter()
            .writeMapHeader(5)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(4)
            .writeArrayHeader(certificates.length);
    for (byte[] certificate : certificates) {
      writer.writeEncoded(certificate);
    }
    return writer.writeUInt(6).writeArrayHeader(0).toByteArray();
  }

  private static byte[] bodyWithDuplicateInput(byte[]... certificates) {
    CborWriter writer =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x7a))
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x7a))
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(4)
            .writeArrayHeader(certificates.length);
    for (byte[] certificate : certificates) {
      writer.writeEncoded(certificate);
    }
    return writer.toByteArray();
  }

  private static byte[] poolRegistration(
      byte[] pool, byte[] vrf, String metadataUrl, byte[] metadataHash, long pledge) {
    return new CborWriter()
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(pool)
        .writeBytes(vrf)
        .writeUInt(pledge)
        .writeUInt(340)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(4)
        .writeBytes(rewardAccount())
        .writeArrayHeader(1)
        .writeBytes(filled(28, 0x7c))
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(2)
        .writeText("relay.example")
        .writeArrayHeader(2)
        .writeText(metadataUrl)
        .writeBytes(metadataHash)
        .toByteArray();
  }

  /** A key reward account of the test network: header {@code e0}, then 28 bytes of {@code 7b}. */
  private static byte[] rewardAccount() {
    byte[] account = filled(29, 0x7b);
    account[0] = (byte) 0xe0;
    return account;
  }

  private static byte[] poolRetirement(byte[] pool, long epoch) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(4)
        .writeBytes(pool)
        .writeUInt(epoch)
        .toByteArray();
  }

  private static byte[] stakeRegistrationAndDelegation(byte[] stake, byte[] pool, long deposit) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeUInt(11)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(stake)
        .writeBytes(pool)
        .writeUInt(deposit)
        .toByteArray();
  }

  private static byte[] stakeDelegation(byte[] stake, byte[] pool) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(stake)
        .writeBytes(pool)
        .toByteArray();
  }

  private static byte[] drepRegistration(
      byte[] drep, boolean script, long deposit, String anchorUrl, byte[] anchorHash) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeUInt(16)
        .writeArrayHeader(2)
        .writeUInt(script ? 1 : 0)
        .writeBytes(drep)
        .writeUInt(deposit)
        .writeArrayHeader(2)
        .writeText(anchorUrl)
        .writeBytes(anchorHash)
        .toByteArray();
  }

  private static byte[] drepUnregistration(byte[] drep, boolean script, long refund) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(17)
        .writeArrayHeader(2)
        .writeUInt(script ? 1 : 0)
        .writeBytes(drep)
        .writeUInt(refund)
        .toByteArray();
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
