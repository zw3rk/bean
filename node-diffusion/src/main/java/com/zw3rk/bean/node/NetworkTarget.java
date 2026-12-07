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

  /** Largest network magic: a {@code Word32} (cardano-diffusion {@code Version.hs:212-214}). */
  private static final long MAX_NETWORK_MAGIC = 0xFFFF_FFFFL;

  /**
   * CN67: the network magic travels in the handshake version data as a {@code Word32}; upstream
   * fails the decode of anything outside {@code 0..4294967295} ("networkMagic out of bound"), so a
   * {@code host:port:magic} spec outside that range is refused here instead of being proposed.
   */
  public NetworkTarget {
    if (magic < 0 || magic > MAX_NETWORK_MAGIC) {
      throw new IllegalArgumentException(
          "network magic out of bound (expected 0.." + MAX_NETWORK_MAGIC + "): " + magic);
    }
  }

  /** Network magic of the Leios testnet. */
  private static final long LEIOS_TESTNET_MAGIC = 164L;

  /**
   * Slots per epoch (the Shelley genesis {@code epochLength}) — used to resolve epoch-unit
   * retention / chunk specs (ADR-0020). Preview runs 1-day epochs (86 400 × 1 s slots); Preprod and
   * Mainnet run 5-day epochs (432 000 slots); the Leios testnet (magic 164) runs 6-hour epochs
   * (21 600 slots).
   */
  public long epochLengthSlots() {
    if (magic == LEIOS_TESTNET_MAGIC) {
      return 21_600L;
    }
    return magic == 764824073L || magic == 1L ? 432_000L : 86_400L;
  }

  /** Slot length — 1 second on every Shelley-onward network we support (all of them). */
  public Duration slotLength() {
    return Duration.ofSeconds(1);
  }

  /** Public Cardano network magics, including custom {@code --target host:port:magic} specs. */
  public static boolean isPublicCardanoMagic(long magic) {
    return magic == 2L || magic == 1L || magic == 764824073L;
  }

  /**
   * The shared fail-closed refusal for an unrecognised label paired with a public Cardano magic —
   * one builder so the boot's several refusal sites cannot drift apart. Custom labels require a
   * non-public genesis magic; an unknown label on a public magic is a mistyped public network
   * name, never a workbench devnet.
   */
  public static String unknownLabelOnPublicMagicMessage(String network, long genesisMagic) {
    return "refusing to boot: network label '"
        + network
        + "' is not a named network but the genesis magic "
        + genesisMagic
        + " is a public Cardano magic (did you misspell a public network name?)."
        + " Custom labels require a non-public genesis magic.";
  }

  /**
   * Whether this target names no upstream to dial: a magic-only peerless target carries the
   * network magic (for the handshake, the ledger and the forge) but no sync source, so the follow
   * must not open any outbound connection to it — in particular never a self-dial of the local
   * listen endpoint. Only {@link #peerless} and the {@code peerless:<magic>} spec form set this.
   */
  public boolean isPeerless() {
    return host == null;
  }

  /**
   * A magic-only peerless target: the network magic with no upstream host. The host is null (the
   * multi-peer follow already null-guards {@code target.host()} when deriving trust anchors) and
   * the port is -1; only {@link #magic} is meaningful. Dial paths must check {@link #isPeerless}
   * first and skip the dial.
   */
  public static NetworkTarget peerless(long magic) {
    return new NetworkTarget(null, -1, magic);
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
   *
   * <p>A {@code peerless:<magic>} spec (e.g. {@code peerless:42}) resolves to a {@link #peerless
   * magic-only target} with no upstream to dial — the peerless workbench node0 shape. The {@code
   * host:port:magic} form below is unchanged.
   */
  public static NetworkTarget fromSpec(String spec) {
    if (spec.regionMatches(true, 0, "peerless:", 0, "peerless:".length())) {
      try {
        return peerless(Long.parseLong(spec.substring("peerless:".length())));
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException(
            "expected peerless:<magic> with numeric magic: " + spec);
      }
    }
    // AD160: split from the right so a bracketed IPv6 host ("[::1]:3001:42") keeps its colons;
    // validate the host and the port range here instead of failing later at dial.
    int magicAt = spec.lastIndexOf(':');
    int portAt = magicAt <= 0 ? -1 : spec.lastIndexOf(':', magicAt - 1);
    if (portAt <= 0) {
      throw new IllegalArgumentException("expected host:port:magic, got: " + spec);
    }
    String host = spec.substring(0, portAt);
    if (host.startsWith("[") && host.endsWith("]")) {
      host = host.substring(1, host.length() - 1);
    } else if (host.indexOf(':') >= 0) {
      throw new IllegalArgumentException(
          "expected host:port:magic (an IPv6 host must be bracketed), got: " + spec);
    }
    if (host.isBlank()) {
      throw new IllegalArgumentException("expected a non-empty host in host:port:magic: " + spec);
    }
    try {
      int port = Integer.parseInt(spec.substring(portAt + 1, magicAt));
      if (port < 1 || port > 65535) {
        throw new IllegalArgumentException("port out of range 1..65535 in: " + spec);
      }
      return new NetworkTarget(host, port, Long.parseLong(spec.substring(magicAt + 1)));
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(
          "expected host:port:magic with numeric port+magic: " + spec);
    }
  }

  /**
   * Resolve a named network, or — for a custom label no named network covers (a {@code devnet}
   * workbench label) — a {@link #peerless magic-only target} whose magic is the supplied genesis
   * magic. {@link #resolve} itself is unchanged (it still throws {@code unknown network} for the
   * custom label); this is the boot's fallback so a peerless node boots with the genesis magic
   * instead of throwing. An empty genesis magic rethrows the unknown-network refusal fail-closed,
   * and so does a public Cardano magic: an unknown label on a public magic is a mistyped public
   * network name (e.g. {@code mainet}), never a workbench devnet, so falling back to peerless
   * would silently boot the wrong posture instead of refusing.
   */
  public static NetworkTarget resolveOrPeerless(
      String network, java.util.OptionalLong genesisMagic) {
    try {
      return resolve(network);
    } catch (IllegalArgumentException unknown) {
      if (genesisMagic.isPresent() && !isPublicCardanoMagic(genesisMagic.getAsLong())) {
        return peerless(genesisMagic.getAsLong());
      }
      if (genesisMagic.isPresent()) {
        throw new IllegalArgumentException(
            unknownLabelOnPublicMagicMessage(network, genesisMagic.getAsLong()));
      }
      throw unknown;
    }
  }
}
