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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.util.ArrayDeque;
import org.junit.jupiter.api.Test;

final class ConsensusHeaderProjectionTest {

  @Test
  void projectsTheExistingConwayHeaderFactsWithoutExposingThem() throws IOException {
    byte[] raw = fixture("preview-conway-header.cbor");
    HeaderFacts existing = HeaderFacts.decode(HeaderFacts.Era.CONWAY, raw);

    ConsensusHeaderProjection projection =
        ConsensusHeaderProjection.decodeTelescopeIndex(6, raw);

    assertEquals(ConsensusHeaderProjection.Era.CONWAY, projection.era());
    assertEquals(existing.blockNo(), projection.blockNo());
    assertEquals(existing.slot(), projection.slot());
    assertArrayEquals(existing.headerHash(), projection.headerHash());
    assertArrayEquals(existing.blockBodyHash(), projection.blockBodyHash());
    assertArrayEquals(existing.issuerPoolId(), projection.issuerPoolId());
    assertArrayEquals(
        existing.issuerPoolId(), ConsensusHeaderProjection.issuerPoolId(7, raw));
    assertEquals(existing.protocolMajor(), projection.protocolMajor());
    assertEquals(existing.protocolMinor(), projection.protocolMinor());
    assertArrayEquals(
        existing.praosCrypto().orElseThrow().vrfProof(),
        projection.praosCrypto().orElseThrow().vrfProof());
  }

  @Test
  void recursivePublicSignatureClosureIsJdkOnly() {
    ArrayDeque<Class<?>> pending = new ArrayDeque<>();
    pending.add(ConsensusHeaderProjection.class);
    while (!pending.isEmpty()) {
      Class<?> type = pending.removeFirst();
      for (Class<?> nested : type.getClasses()) {
        if (nested.getName().startsWith(ConsensusHeaderProjection.class.getName() + "$")) {
          pending.addLast(nested);
        }
      }
      for (var constructor : type.getConstructors()) {
        for (Type parameter : constructor.getGenericParameterTypes()) {
          assertAllowed(parameter, constructor.toGenericString());
        }
      }
      for (var method : type.getMethods()) {
        assertAllowed(method.getGenericReturnType(), method.toGenericString());
        for (Type parameter : method.getGenericParameterTypes()) {
          assertAllowed(parameter, method.toGenericString());
        }
      }
    }
  }

  private static void assertAllowed(Type type, String owner) {
    switch (type) {
      case Class<?> value -> {
        if (value.isArray()) {
          assertAllowed(value.componentType(), owner);
        } else {
          assertTrue(
              value.isPrimitive()
                  || value.getName().startsWith("java.")
                  || value.getName().startsWith(ConsensusHeaderProjection.class.getName()),
              () -> owner + " leaks " + value.getName());
        }
      }
      case ParameterizedType value -> {
        assertAllowed(value.getRawType(), owner);
        for (Type argument : value.getActualTypeArguments()) {
          assertAllowed(argument, owner);
        }
      }
      case GenericArrayType value -> assertAllowed(value.getGenericComponentType(), owner);
      case WildcardType value -> {
        for (Type bound : value.getLowerBounds()) {
          assertAllowed(bound, owner);
        }
        for (Type bound : value.getUpperBounds()) {
          assertAllowed(bound, owner);
        }
      }
      case TypeVariable<?> ignored -> {
        // The declaring member has already been checked; its type variable is owner-neutral.
      }
      default -> throw new AssertionError("unhandled public signature type " + type + " in " + owner);
    }
  }

  private static byte[] fixture(String name) throws IOException {
    try (InputStream in =
        ConsensusHeaderProjectionTest.class.getResourceAsStream("/header/" + name)) {
      if (in == null) {
        throw new IllegalStateException("fixture /header/" + name + " not found");
      }
      return in.readAllBytes();
    }
  }
}
