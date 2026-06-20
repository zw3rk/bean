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
package com.zw3rk.bean.index.cnt;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Render a raw CIP-19 address to its CIP-5 bech32 form ({@code addr1…} / {@code addr_test1…} /
 * {@code stake1…} / {@code stake_test1…}) for human-facing APIs (ADR-0011 — Kupo's match {@code
 * address}, Cardanoscan-style explorer output). Byron/bootstrap addresses (which are base58, not
 * bech32) and malformed bytes fall back to plain hex.
 */
public final class CardanoAddress {

  private static final int MAINNET = 1;

  private CardanoAddress() {}

  /** The bech32 (CIP-5) form of {@code address}, or its hex if Byron/malformed. */
  public static String toBech32(byte[] address) {
    if (address.length < 1) {
      return HexFormat.of().formatHex(address);
    }
    // CIP-19 header: high nibble = address type, low nibble = network id. (Reward types 14/15 have
    // header bit 7 set like Byron, so the type must be read directly, not inferred from bit 7.)
    int header = address[0] & 0xFF;
    int type = header >>> 4;
    int network = header & 0x0F;
    return switch (type) {
      case 0, 1, 2, 3, 4, 5, 6, 7 ->
          Bech32.encode(network == MAINNET ? "addr" : "addr_test", address);
      case 14, 15 -> Bech32.encode(network == MAINNET ? "stake" : "stake_test", address);
      default -> HexFormat.of().formatHex(address); // type 8 = Byron (base58), or malformed
    };
  }

  /**
   * The payment credential (28-byte hash) hex of a CIP-19 payment address (types 0–7), or empty for
   * a reward/Byron/malformed address. The credential occupies bytes 1..29 (after the header), and —
   * for a base/pointer/enterprise address — identifies the spending key or script independent of
   * the staking part. It is the robust key for "is this one of protocol X's script outputs", since
   * a DEX or marketplace deploys one payment-script credential but its outputs carry many staking
   * parts (Minswap's per-pool batching credential, jpg.store listings, …).
   */
  public static Optional<String> paymentCredentialHex(byte[] address) {
    if (address.length < 29) {
      return Optional.empty();
    }
    int type = (address[0] & 0xFF) >>> 4;
    if (type > 7) {
      return Optional.empty(); // reward (14/15), Byron (8), or malformed — no payment credential
    }
    return Optional.of(HexFormat.of().formatHex(Arrays.copyOfRange(address, 1, 29)));
  }
}
