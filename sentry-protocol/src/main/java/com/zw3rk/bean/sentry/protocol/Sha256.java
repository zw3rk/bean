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
package com.zw3rk.bean.sentry.protocol;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * A thread-local SHA-256 reused per thread — the spool content-address / body hash is computed once
 * per fetched body on the hot capture path, so we avoid a {@code MessageDigest.getInstance} per
 * body (P2). {@code MessageDigest} is not thread-safe, hence the {@link ThreadLocal}; {@code
 * digest(..)} resets the instance for the next use.
 */
final class Sha256 {

  private static final ThreadLocal<MessageDigest> DIGEST =
      ThreadLocal.withInitial(
          () -> {
            try {
              return MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
              throw new IllegalStateException("SHA-256 unavailable", e);
            }
          });

  private Sha256() {}

  static byte[] of(byte[] data) {
    return DIGEST.get().digest(data);
  }
}
