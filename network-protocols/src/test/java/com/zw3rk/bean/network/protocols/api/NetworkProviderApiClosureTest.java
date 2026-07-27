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
package com.zw3rk.bean.network.protocols.api;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.GenericArrayType;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.util.ArrayDeque;
import java.util.List;
import org.junit.jupiter.api.Test;

final class NetworkProviderApiClosureTest {

  @Test
  void recursivePublicSignatureClosureIsOwnerNeutral() {
    List<Class<?>> roots =
        List.of(
            N2nResponderSession.class,
            InboundN2nListener.class,
            PeerDeliveryObserver.class,
            PeerSelectionRuntime.class,
            LeiosObservationSession.class,
            OutboundN2nCaptureTransport.class);
    ArrayDeque<Class<?>> pending = new ArrayDeque<>(roots);
    while (!pending.isEmpty()) {
      Class<?> type = pending.removeFirst();
      for (Class<?> nested : type.getClasses()) {
        if (nested.getName().startsWith("com.zw3rk.bean.network.protocols.api.")) {
          pending.addLast(nested);
        }
      }
      for (var constructor : type.getConstructors()) {
        for (Type parameter : constructor.getGenericParameterTypes()) {
          assertAllowed(parameter, constructor.toGenericString());
        }
        for (Type exception : constructor.getGenericExceptionTypes()) {
          assertAllowed(exception, constructor.toGenericString());
        }
      }
      for (var method : type.getMethods()) {
        assertAllowed(method.getGenericReturnType(), method.toGenericString());
        for (Type parameter : method.getGenericParameterTypes()) {
          assertAllowed(parameter, method.toGenericString());
        }
        for (Type exception : method.getGenericExceptionTypes()) {
          assertAllowed(exception, method.toGenericString());
        }
      }
      for (var field : type.getFields()) {
        assertAllowed(field.getGenericType(), field.toGenericString());
      }
      if (type.isRecord()) {
        for (var component : type.getRecordComponents()) {
          assertAllowed(component.getGenericType(), type.getName() + "." + component.getName());
        }
      }
    }
  }

  @Test
  void captureDeliveryIsAClosedOwnerNeutralOpenOverload() throws ReflectiveOperationException {
    assertTrue(
        OutboundN2nCaptureTransport.CaptureDelivery.class.isAnnotationPresent(
            FunctionalInterface.class));
    OutboundN2nCaptureTransport.class.getMethod(
        "open",
        OutboundN2nCaptureTransport.Settings.class,
        OutboundN2nCaptureTransport.KeepAlivePolicy.class,
        OutboundN2nCaptureTransport.CaptureDelivery.class);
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
                  || value.getName().startsWith("com.zw3rk.bean.network.protocols.api."),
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
        // The declaring public member has already been checked; its variable is owner-neutral.
      }
      default ->
          throw new AssertionError("unhandled public signature type " + type + " in " + owner);
    }
  }
}
