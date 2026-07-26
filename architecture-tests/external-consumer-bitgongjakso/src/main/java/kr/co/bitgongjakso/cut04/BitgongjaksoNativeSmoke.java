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
package kr.co.bitgongjakso.cut04;

import com.zw3rk.bean.crypto.sodium.SodiumBlake2b;
import java.nio.charset.StandardCharsets;

/** Proves the Bitgongjakso distribution can load and call the published native crypto closure. */
public final class BitgongjaksoNativeSmoke {

  private BitgongjaksoNativeSmoke() {}

  public static void main(String[] args) {
    byte[] digest =
        new SodiumBlake2b().hash("bitgongjakso-cut04".getBytes(StandardCharsets.UTF_8), 256);
    if (digest.length != 32) {
      throw new IllegalStateException("unexpected native Blake2b width: " + digest.length);
    }
    System.out.println("BITGONGJAKSO_NATIVE_OK");
  }
}
