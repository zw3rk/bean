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
package com.zw3rk.bean.crypto.sodium;

import com.zw3rk.bean.crypto.Vrf;
import java.util.Optional;

/**
 * The libsodium-backed {@link Vrf.Backend} — the production VRF, and the only implementation that
 * is byte-compatible with the network (ADR-0003: the IOG {@code libsodium-vrf} fork's {@code
 * crypto_vrf_ietfdraft03_*}).
 *
 * <p>A thin adapter over {@link SodiumVrf} rather than a second binding: the FFM downcalls, the ABI
 * size pinning and the secret-buffer wiping all stay in one place.
 *
 * <p>Registered as a {@link java.util.ServiceLoader} provider ({@code
 * META-INF/services/com.zw3rk.bean.crypto.Vrf$Backend}), so putting this module on the
 * classpath is enough to arm {@link Vrf}; the composition root may also install it explicitly
 * ({@code NativeCrypto.installLibsodiumVrf()}), which pre-empts discovery. Constructing this class
 * is inert — it performs no native initialization; {@link SodiumVrf} loads libsodium on its first
 * active use — which is exactly why {@link Vrf} resolves it lazily and why a test that installs a
 * fake first never touches native code.
 */
public final class SodiumVrfBackend implements Vrf.Backend {

  /** Public no-arg constructor: required by {@link java.util.ServiceLoader}. */
  public SodiumVrfBackend() {}

  @Override
  public Vrf.KeyPair keypairFromSeed(byte[] seed) {
    return SodiumVrf.keypairFromSeed(seed);
  }

  @Override
  public byte[] prove(byte[] secretKey, byte[] message) {
    return SodiumVrf.prove(secretKey, message);
  }

  @Override
  public Optional<byte[]> verify(byte[] verificationKey, byte[] message, byte[] proof) {
    return SodiumVrf.verify(verificationKey, message, proof);
  }

  @Override
  public Optional<byte[]> proofToHash(byte[] proof) {
    return SodiumVrf.proofToHash(proof);
  }
}
