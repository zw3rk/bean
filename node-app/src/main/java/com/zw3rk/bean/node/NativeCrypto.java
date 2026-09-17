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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.crypto.sodium.SodiumBlake2b;
import com.zw3rk.bean.crypto.sodium.SodiumBlsVote;
import com.zw3rk.bean.crypto.sodium.SodiumEd25519;
import com.zw3rk.bean.crypto.sodium.SodiumVrfBackend;

/**
 * Startup wiring for the native crypto backends a node uses. Kept in node-app (the composition
 * root) so the {@code crypto} module stays BouncyCastle-only and native access stays confined to
 * {@code crypto-ffi-sodium} (ADR-0008).
 */
public final class NativeCrypto {

  private static final System.Logger LOG = System.getLogger(NativeCrypto.class.getName());

  private NativeCrypto() {}

  /**
   * Install the libsodium Ed25519 verifier so bean's signature accept set matches cardano-node's
   * exactly (CRY-1) — closing the BouncyCastle-cofactored vs. libsodium-cofactorless divergence on
   * adversarial torsion signatures. Best-effort: if libsodium cannot be loaded, log and keep the
   * BouncyCastle default. Use only on non-consensus paths (tests/tools); a node that verifies
   * network signatures must use {@link #requireLibsodiumEd25519()} instead.
   *
   * @return {@code true} if the libsodium backend was installed, {@code false} on fallback.
   */
  public static boolean installLibsodiumEd25519() {
    try {
      Ed25519.setBackend(new SodiumEd25519());
      LOG.log(
          System.Logger.Level.INFO,
          "Ed25519 verification: libsodium (matches cardano-node accept set)");
      return true;
    } catch (Throwable t) {
      LOG.log(
          System.Logger.Level.WARNING,
          "Ed25519 verification: libsodium unavailable, using BouncyCastle (" + t + ")");
      return false;
    }
  }

  /**
   * Install the libsodium Ed25519 verifier, aborting startup if it cannot be loaded (POOLCRY-1). A
   * node that verifies transaction/block signatures off the network <em>must</em> match
   * cardano-node's accept set exactly; silently falling back to BouncyCastle's cofactored verify
   * would re-open the CRY-1 divergence (BC accepts some small-order/torsion signatures libsodium
   * rejects) — a network-split lever — and on a non-forging follower no VRF call would expose the
   * missing native library. So fail loudly rather than run the wrong accept set. Call once at
   * startup, before any verification.
   */
  public static void requireLibsodiumEd25519() {
    if (!installLibsodiumEd25519()) {
      throw new IllegalStateException(
          "libsodium Ed25519 is required for consensus-correct signature verification "
              + "(CRY-1/POOLCRY-1) but could not be loaded; refusing to run on the BouncyCastle "
              + "fallback, whose accept set diverges from cardano-node. Ensure libsodium is on the "
              + "native library path (the nix dev shell provides it).");
    }
  }

  /**
   * Install the libsodium Blake2b backend — byte-identical to BouncyCastle, ~1.5× faster on the
   * from-genesis replay's per-tx txid hashing. Best-effort: keeps the BouncyCastle default on
   * failure. (Safe to install process-wide because the output is identical; only the speed
   * changes.)
   *
   * @return {@code true} if installed, {@code false} on fallback.
   */
  public static boolean installLibsodiumBlake2b() {
    try {
      Blake2b.setBackend(new SodiumBlake2b());
      return true;
    } catch (Throwable t) {
      LOG.log(
          System.Logger.Level.WARNING,
          "Blake2b: libsodium unavailable, using BouncyCastle (" + t + ")");
      return false;
    }
  }

  /**
   * Install the libsodium VRF backend. Unlike Ed25519 and Blake2b, {@link Vrf} has no pure-JVM
   * default to fall back on, so this is not "choose the faster/stricter of two implementations" —
   * it is the only implementation there is. Calling it here, at the composition root, makes the
   * choice explicit and pre-empts the {@link java.util.ServiceLoader} discovery {@code Vrf}
   * otherwise performs on first use; the outcome is the same backend either way.
   *
   * @return {@code true} if installed, {@code false} if libsodium could not be loaded.
   */
  public static boolean installLibsodiumVrf() {
    try {
      Vrf.setBackend(new SodiumVrfBackend());
      return true;
    } catch (Throwable t) {
      LOG.log(System.Logger.Level.WARNING, "VRF: libsodium unavailable (" + t + ")");
      return false;
    }
  }

  /**
   * Install the libsodium VRF backend, aborting startup if it cannot be loaded. A node that
   * validates headers or forges blocks cannot proceed without a VRF, and the failure would
   * otherwise surface at the first header — mid-sync, as an unexplained validation error.
   */
  public static void requireLibsodiumVrf() {
    if (!installLibsodiumVrf()) {
      throw new IllegalStateException(
          "the libsodium Praos VRF is required to validate headers and to forge (ADR-0003) but "
              + "could not be loaded; there is no pure-JVM fallback. Ensure libsodium is on the "
              + "native library path (the nix dev shell provides it).");
    }
  }

  /**
   * Install the blst-backed Leios BLS backend. Same shape as {@link #installLibsodiumVrf()}: the
   * pure-JVM {@link BlsVote} facade carries the scheme, this supplies its curve arithmetic.
   *
   * @return {@code true} if installed, {@code false} if blst could not be loaded.
   */
  public static boolean installLibsodiumBls() {
    try {
      BlsVote.setBackend(new SodiumBlsVote());
      return true;
    } catch (Throwable t) {
      LOG.log(System.Logger.Level.WARNING, "BLS12-381: blst unavailable (" + t + ")");
      return false;
    }
  }
}
