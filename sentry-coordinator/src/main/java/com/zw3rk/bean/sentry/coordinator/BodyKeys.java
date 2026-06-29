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
package com.zw3rk.bean.sentry.coordinator;

import com.zw3rk.bean.sentry.event.RawObject;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Shared contract for coordinator body-store keys: {@code raw/<network>/<tx|block>/<64-lc-hex>}.
 */
final class BodyKeys {

  private BodyKeys() {}

  record Key(String network, String kind, String idHex) {
    String storeKey() {
      return "raw/" + network + "/" + kind + "/" + idHex;
    }

    byte[] idBytes() {
      return HexFormat.of().parseHex(idHex);
    }
  }

  static Optional<Key> forClaim(String network, RawObject.Kind kind, byte[] id) {
    if (!validNetwork(network) || id.length != 32) {
      return Optional.empty();
    }
    String kindSegment = kindSegment(kind);
    if (kindSegment.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(new Key(network, kindSegment, HexFormat.of().formatHex(id)));
  }

  static Optional<Key> parsePublicSuffix(String suffix) {
    String[] parts = suffix.split("/", -1);
    if (parts.length != 3
        || !validNetwork(parts[0])
        || !validKind(parts[1])
        || !validIdHex(parts[2])) {
      return Optional.empty();
    }
    return Optional.of(new Key(parts[0], parts[1], parts[2]));
  }

  static Optional<Key> parseStoreKey(String key) {
    String[] parts = key.split("/", -1);
    if (parts.length != 4
        || !parts[0].equals("raw")
        || !validNetwork(parts[1])
        || !validKind(parts[2])
        || !validIdHex(parts[3])) {
      return Optional.empty();
    }
    return Optional.of(new Key(parts[1], parts[2], parts[3]));
  }

  private static String kindSegment(RawObject.Kind kind) {
    return switch (kind) {
      case TX -> "tx";
      case BLOCK -> "block";
      default -> "";
    };
  }

  private static boolean validNetwork(String s) {
    if (s.isEmpty()) {
      return false;
    }
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_')) {
        return false;
      }
    }
    return true;
  }

  private static boolean validKind(String s) {
    return s.equals("tx") || s.equals("block");
  }

  private static boolean validIdHex(String s) {
    if (s.length() != 64) {
      return false;
    }
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
        return false;
      }
    }
    return true;
  }
}
