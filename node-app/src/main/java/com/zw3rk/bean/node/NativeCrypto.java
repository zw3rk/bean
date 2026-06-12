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

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.sodium.SodiumEd25519;

/**
 * Startup wiring for the native crypto backends a node uses. Kept in node-app (the composition
 * root) so the {@code crypto} module stays BouncyCastle-only and native access stays confined to
 * {@code crypto-ffi-sodium} (ADR-0008).
 */
public final class NativeCrypto {

  private NativeCrypto() {}

  /**
   * Install the libsodium Ed25519 verifier so bean's signature accept set matches cardano-node's
   * exactly (CRY-1) — closing the BouncyCastle-cofactored vs. libsodium-cofactorless divergence on
   * adversarial torsion signatures. Best-effort: if libsodium cannot be loaded, log and keep the
   * BouncyCastle default (a real node needs libsodium for VRF anyway, so this only no-ops in a
   * degraded/test environment). Call once at startup, before any verification.
   */
  public static void installLibsodiumEd25519() {
    try {
      Ed25519.setBackend(new SodiumEd25519());
      System.out.println("Ed25519 verification: libsodium (matches cardano-node accept set)");
    } catch (Throwable t) {
      System.err.println(
          "Ed25519 verification: libsodium unavailable, using BouncyCastle (" + t + ")");
    }
  }
}
