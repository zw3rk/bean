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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class LedgerAccountingProviderTest {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  @Test
  void checkpointIsDeterministicVersionedCopySafeAndIdentityBound() {
    LedgerAccountingProvider provider = provider();

    byte[] first = provider.checkpoint();
    byte[] second = provider.checkpoint();
    assertArrayEquals(first, second, "the same state has one deterministic checkpoint");

    first[0] ^= 0x7f;
    assertArrayEquals(second, provider.checkpoint(), "checkpoint access returns an owned copy");

    LedgerAccountingProvider restored =
        LedgerAccountingProvider.restore(identity(), provider.checkpoint());
    assertArrayEquals(provider.checkpoint(), restored.checkpoint(), "restore is byte-stable");

    byte[] truncated = Arrays.copyOf(second, second.length - 1);
    assertThrows(
        RuntimeException.class,
        () -> LedgerAccountingProvider.restore(identity(), truncated),
        "a truncated checkpoint must fail closed");

    byte[] corrupt = second.clone();
    corrupt[corrupt.length / 2] ^= 0x01;
    assertThrows(
        RuntimeException.class,
        () -> LedgerAccountingProvider.restore(identity(), corrupt),
        "the payload hash must reject corruption");

    byte[] trailing = Arrays.copyOf(second, second.length + 1);
    assertThrows(
        RuntimeException.class,
        () -> LedgerAccountingProvider.restore(identity(), trailing),
        "trailing data is not another checkpoint version");

    var wrong = new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, bytes(32, 0x22));
    assertThrows(
        IllegalArgumentException.class,
        () -> LedgerAccountingProvider.restore(wrong, second),
        "a checkpoint is bound to its exact chain identity");

    CborReader reader = new CborReader(MemorySegment.ofArray(second));
    assertEquals(4L, reader.readArrayHeader());
    String magic = reader.readTextString();
    long version = reader.readUInt();
    byte[] payload = reader.readByteString().toArray(ValueLayout.JAVA_BYTE);
    byte[] hash = reader.readByteString().toArray(ValueLayout.JAVA_BYTE);
    byte[] unknownVersion =
        new CborWriter()
            .writeArrayHeader(4)
            .writeText(magic)
            .writeUInt(version + 1)
            .writeBytes(payload)
            .writeBytes(hash)
            .toByteArray();
    assertThrows(
        IllegalStateException.class,
        () -> LedgerAccountingProvider.restore(identity(), unknownVersion),
        "an unknown checkpoint version must fail closed");
  }

  @Test
  void rollbackReplayAndCheckpointRestoreConverge() {
    LedgerAccountingProvider provider = provider();
    var firstPoint = new LedgerAccountingProvider.Point(1_000L, bytes(32, 0x31));
    var secondPoint = new LedgerAccountingProvider.Point(1_001L, bytes(32, 0x32));

    provider.apply(block(1L, firstPoint, 0x41));
    provider.apply(block(2L, secondPoint, 0x42));
    byte[] direct = provider.checkpoint();

    provider.rollbackTo(firstPoint);
    provider.apply(block(2L, secondPoint, 0x42));
    assertArrayEquals(direct, provider.checkpoint(), "rollback then replay is byte-identical");

    LedgerAccountingProvider restored =
        LedgerAccountingProvider.restore(identity(), provider.checkpoint());
    assertArrayEquals(
        direct, restored.checkpoint(), "checkpoint restore preserves the replay frontier");
    assertEquals(secondPoint, restored.state().tip().orElseThrow());
    assertEquals(
        2L, restored.state().blocksThisEpoch().values().stream().mapToLong(Long::longValue).sum());
  }

  @Test
  void identityPointsAndCollectionsAreDefensivelyOwned() {
    byte[] genesis = bytes(32, 0x11);
    var identity = new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, genesis);
    genesis[0] = 0x7f;
    assertEquals(0x11, Byte.toUnsignedInt(identity.genesisHash()[0]));

    byte[] pointHash = bytes(32, 0x51);
    byte[] issuer = bytes(28, 0x61);
    var point = new LedgerAccountingProvider.Point(2_000L, pointHash);
    var block =
        new LedgerAccountingProvider.Block("CONWAY", 1L, point, 42L, issuer, List.of(), List.of());
    pointHash[0] = 0;
    issuer[0] = 0;

    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromLedgerCheckpoint(
            identity, "CONWAY", configuration(), seededLedgerCheckpoint(), null, false);
    provider.apply(block);
    var state = provider.state();
    assertEquals(0x51, Byte.toUnsignedInt(state.tip().orElseThrow().hash()[0]));
    assertEquals(0x61, Byte.toUnsignedInt(block.issuerPoolId()[0]));
    assertThrows(
        UnsupportedOperationException.class, () -> state.blocksThisEpoch().put("mutated", 1L));
  }

  @Test
  void publicContractDoesNotLeakMutableLedgerOrCallbackTypes() {
    List<String> forbidden =
        List.of(
            "LedgerState", "ProtocolParams", "Governance", "Ratify", "Enact", "java.util.function");

    for (Method method : LedgerAccountingProvider.class.getDeclaredMethods()) {
      if (!java.lang.reflect.Modifier.isPublic(method.getModifiers())) {
        continue;
      }
      String signature = method.toGenericString();
      forbidden.forEach(
          name -> assertFalse(signature.contains(name), () -> "leaked from " + signature));
    }
    for (Class<?> nested : LedgerAccountingProvider.class.getDeclaredClasses()) {
      if (!java.lang.reflect.Modifier.isPublic(nested.getModifiers())) {
        continue;
      }
      for (Constructor<?> constructor : nested.getDeclaredConstructors()) {
        if (!java.lang.reflect.Modifier.isPublic(constructor.getModifiers())) {
          continue;
        }
        String signature = constructor.toGenericString();
        forbidden.forEach(
            name -> assertFalse(signature.contains(name), () -> "leaked from " + signature));
      }
      if (nested.isRecord()) {
        for (RecordComponent component : nested.getRecordComponents()) {
          String signature = component.getGenericType().getTypeName();
          forbidden.forEach(
              name -> assertFalse(signature.contains(name), () -> "leaked from " + signature));
        }
      }
    }
  }

  private static LedgerAccountingProvider provider() {
    return LedgerAccountingProvider.fromLedgerCheckpoint(
        identity(), "CONWAY", configuration(), seededLedgerCheckpoint(), null, false);
  }

  private static LedgerAccountingProvider.Configuration configuration() {
    return new LedgerAccountingProvider.Configuration(MAX_SUPPLY, 0L, 0L, 8);
  }

  private static LedgerAccountingProvider.ChainIdentity identity() {
    return new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, bytes(32, 0x11));
  }

  private static LedgerAccountingProvider.Block block(
      long blockNo, LedgerAccountingProvider.Point point, int issuerByte) {
    return new LedgerAccountingProvider.Block(
        "CONWAY", blockNo, point, 42L, bytes(28, issuerByte), List.of(), List.of());
  }

  private static byte[] seededLedgerCheckpoint() {
    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, 42L);
    ledger.seedPots(new Pots(1_000L, MAX_SUPPLY - 1_000L, 0L));
    return LedgerStateCheckpointCodec.encode(ledger.snapshot());
  }

  private static byte[] bytes(int count, int value) {
    byte[] bytes = new byte[count];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
