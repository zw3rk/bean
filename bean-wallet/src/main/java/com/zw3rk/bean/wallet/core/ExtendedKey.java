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
package com.zw3rk.bean.wallet.core;

import java.util.Arrays;

/**
 * An extended Ed25519 key: 32-byte private key scalar + 32-byte chain code.
 * The public key is derivable from the private key via Ed25519 derivation.
 */
public record ExtendedKey(byte[] key, byte[] chainCode) {

  public ExtendedKey {
    if (key.length != 32 || chainCode.length != 32) {
      throw new IllegalArgumentException("key and chainCode must be 32 bytes each");
    }
    key = key.clone();
    chainCode = chainCode.clone();
  }

  public byte[] key() {
    return key.clone();
  }

  public byte[] chainCode() {
    return chainCode.clone();
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof ExtendedKey ek
        && Arrays.equals(key, ek.key)
        && Arrays.equals(chainCode, ek.chainCode);
  }

  @Override
  public int hashCode() {
    return 31 * Arrays.hashCode(key) + Arrays.hashCode(chainCode);
  }
}
