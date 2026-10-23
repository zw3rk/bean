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

import java.time.Duration;

/**
 * A Cardano network target: where to connect and which network magic to use. Shared by the node's
 * client and full-node entry points to eliminate duplication.
 */
public record NetworkTarget(String host, int port, long magic) {

  /**
   * Slots per epoch (the Shelley genesis {@code epochLength}) — used to resolve epoch-unit
   * retention / chunk specs (ADR-0020). Preview runs 1-day epochs (86 400 × 1 s slots); Preprod and
   * Mainnet run 5-day epochs (432 000 slots).
   */
  public long epochLengthSlots() {
    return magic == 764824073L || magic == 1L ? 432_000L : 86_400L;
  }

  /** Slot length — 1 second on every Shelley-onward network we support (all of them). */
  public Duration slotLength() {
    return Duration.ofSeconds(1);
  }

  /** Public Cardano networks where producer snapshots must be cryptographically verified. */
  public boolean publicCardanoNetwork() {
    return isPublicCardanoMagic(magic);
  }

  /** Public Cardano network magics, including custom {@code --target host:port:magic} specs. */
  public static boolean isPublicCardanoMagic(long magic) {
    return magic == 2L || magic == 1L || magic == 764824073L;
  }

  /** Resolve a named network to its default relay. */
  public static NetworkTarget resolve(String network) {
    return switch (network) {
      case "preview" -> new NetworkTarget("preview-node.play.dev.cardano.org", 3001, 2L);
      case "preprod" -> new NetworkTarget("preprod-node.play.dev.cardano.org", 3001, 1L);
      case "mainnet" -> new NetworkTarget("backbone.cardano.iog.io", 3001, 764824073L);
      // magic-164 Leios test network. The 2026-10-18 respin kept this relay and magic. A --target
      // host:port:164 spec overrides host/port, but --network leios must still resolve (the B3
      // refactor dropped it, crashing the launch).
      case "leios" -> new NetworkTarget("leios-node.play.dev.cardano.org", 3001, 164L);
      default -> throw new IllegalArgumentException("unknown network: " + network);
    };
  }

  /**
   * A custom target from a {@code host:port:magic} spec — for a relay or local devnet that is not
   * one of the named networks (e.g. {@code 127.0.0.1:3001:42} for the Conway devnet, used by the
   * multi-node perf-cluster harness). Magic must be given explicitly, since it is not implied by an
   * arbitrary host.
   */
  public static NetworkTarget fromSpec(String spec) {
    String[] parts = spec.split(":");
    if (parts.length != 3) {
      throw new IllegalArgumentException("expected host:port:magic, got: " + spec);
    }
    try {
      return new NetworkTarget(parts[0], Integer.parseInt(parts[1]), Long.parseLong(parts[2]));
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(
          "expected host:port:magic with numeric port+magic: " + spec);
    }
  }
}
