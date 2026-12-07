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
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;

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
    // The IOG libsodium-vrf fork symbols (crypto_vrf_ietfdraft03_*): stock libsodium (e.g.
    // Ubuntu's) loads fine for Blake2b above but has no VRF entry points, so without this the
    // smoke passes and the node crashes at the first VRF use. Seed deterministically from the
    // distribution digest so the check is stable across runs and hosts.
    checkSodiumVrf(digest, "cardano-bean-node-distribution".getBytes(StandardCharsets.UTF_8));
    System.load(secp256k1.toString());

    System.out.printf(
        "NODE_DISTRIBUTION_NATIVE_OK libsodium=%s blst=%s secp256k1=%s%n",
        sodium.getFileName(), blst.getFileName(), secp256k1.getFileName());
  }

  /**
   * Resolve every {@code crypto_vrf_ietfdraft03_*} symbol the node binds (keypair-from-seed,
   * prove, verify, proof-to-hash) and round-trip a proof over {@code message}. Returns the 64-byte
   * VRF output. Package-visible so the unit test exercises the exact smoke path.
   */
  static byte[] checkSodiumVrf(byte[] seed, byte[] message) {
    if (seed == null || seed.length != SodiumVrf.SEED_SIZE) {
      throw new IllegalStateException(
          "VRF smoke seed must be " + SodiumVrf.SEED_SIZE + " bytes");
    }
    var keys = SodiumVrf.keypairFromSeed(seed);
    byte[] proof = SodiumVrf.prove(keys.secretKey(), message);
    if (proof.length != SodiumVrf.PROOF_SIZE) {
      throw new IllegalStateException("unexpected libsodium-vrf proof width: " + proof.length);
    }
    Optional<byte[]> output = SodiumVrf.verify(keys.verificationKey(), message, proof);
    if (output.isEmpty()) {
      throw new IllegalStateException("libsodium-vrf round-trip verify failed");
    }
    byte[] hash = SodiumVrf.proofToHash(proof).orElseThrow(
        () -> new IllegalStateException("libsodium-vrf proof_to_hash failed"));
    if (hash.length != SodiumVrf.OUTPUT_SIZE) {
      throw new IllegalStateException("unexpected libsodium-vrf output width: " + hash.length);
    }
    if (!Arrays.equals(output.get(), hash)) {
      throw new IllegalStateException("libsodium-vrf verify/proof_to_hash outputs disagree");
    }
    return hash;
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
