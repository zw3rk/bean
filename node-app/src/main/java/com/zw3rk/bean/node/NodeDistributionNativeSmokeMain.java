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
package com.zw3rk.bean.node;

import com.zw3rk.bean.crypto.sodium.Bls12381;
import com.zw3rk.bean.crypto.sodium.SodiumBlake2b;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Fail-closed startup smoke for every native library shipped by the pinned node distribution.
 *
 * <p>libsodium-vrf and blst are exercised through the same FFM bindings the node uses. libsecp256k1
 * currently has no production FFM binding (the active Plutus ECDSA/Schnorr path is the reviewed
 * BouncyCastle composition), so the smoke explicitly loads the exact packaged library.
 */
public final class NodeDistributionNativeSmokeMain {

  private NodeDistributionNativeSmokeMain() {}

  public static void main(String[] args) {
    Path sodium = requiredLibrary("cardano.bean.libsodium.path");
    Path blst = requiredLibrary("cardano.bean.libblst.path");
    Path secp256k1 = requiredLibrary("cardano.bean.libsecp256k1.path");

    byte[] digest =
        new SodiumBlake2b()
            .hash("cardano-bean-node-distribution".getBytes(StandardCharsets.UTF_8), 256);
    if (digest.length != 32) {
      throw new IllegalStateException("unexpected libsodium Blake2b width: " + digest.length);
    }
    byte[] generator = Bls12381.g1Generator();
    if (generator.length == 0) {
      throw new IllegalStateException("blst returned an empty G1 generator");
    }
    System.load(secp256k1.toString());

    System.out.printf(
        "NODE_DISTRIBUTION_NATIVE_OK libsodium=%s blst=%s secp256k1=%s%n",
        sodium.getFileName(), blst.getFileName(), secp256k1.getFileName());
  }

  private static Path requiredLibrary(String property) {
    String configured = System.getProperty(property);
    if (configured == null || configured.isBlank()) {
      throw new IllegalStateException("missing required native path property: " + property);
    }
    Path path = Path.of(configured).toAbsolutePath().normalize();
    if (!Files.isRegularFile(path)) {
      throw new IllegalStateException("required native library is absent: " + path);
    }
    return path;
  }
}
