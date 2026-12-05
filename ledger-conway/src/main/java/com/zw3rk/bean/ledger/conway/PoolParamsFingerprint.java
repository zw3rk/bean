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
package com.zw3rk.bean.ledger.conway;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;

/**
 * A canonical text form of a pool's {@code StakePoolParams} <em>without its BLS key</em>, so that
 * two parameter sets compare equal exactly when upstream's {@code withoutBlsKey a == withoutBlsKey
 * b} does ({@code poolOwnersWitnessRequired}, cardano-ledger {@code 7e72138b} {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:187-202}). {@code StakePoolParams} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:508-520}) is {@code (id, vrf,
 * blsKey, pledge, cost, margin, accountAddress, owners, relays, metadata)} with a derived {@code
 * Eq}; the id is the map key here.
 *
 * <p>Both sides are reduced to decoded values before they are written out, never compared as wire
 * bytes: the margin as a reduced rational, the owners as a set, the relays as the decoded {@code
 * StakePoolRelay} sequence (order matters, it is a {@code StrictSeq}), the metadata as {@code (url,
 * hash)}. The account address is compared by credential: its network id is judged by its own rule
 * and cannot differ in a transaction that is otherwise valid.
 *
 * <p>Every method answers {@code null} when a side lacks what the comparison needs (a pool seeded
 * from a snapshot without its relays, a hand-built certificate). A {@code null} never equals
 * anything, so the caller keeps the conservative answer: the owners must sign.
 */
public final class PoolParamsFingerprint {

  /** Recorded for parameters that cannot be compared; equals no fingerprint. */
  public static final String UNKNOWN = "?";

  private static final HexFormat HEX = HexFormat.of();

  private PoolParamsFingerprint() {}

  /** The parameters a registration certificate proposes (VRF included, BLS key excluded). */
  public static String of(Cert.PoolRegister cert) {
    if (cert.wireRelays() == null || cert.marginExact() == null) {
      return null;
    }
    byte[] account = cert.rewardAccount();
    if (account.length != 29) {
      return null;
    }
    boolean script =
        (account[0] & 0x10) != 0; // reward account header: 0b1110_xxxx key, 1111 script
    byte[] hash = java.util.Arrays.copyOfRange(account, 1, 29);
    List<String> owners = new ArrayList<>();
    for (byte[] owner : cert.owners()) {
      owners.add(HEX.formatHex(owner));
    }
    Optional<Cert.PoolRegister.MetadataRef> metadata = Optional.ofNullable(cert.metadata());
    return canonical(
        HEX.formatHex(cert.vrfKeyHash()),
        cert.pledge(),
        cert.cost(),
        cert.marginExact(),
        script,
        hash,
        owners,
        cert.wireRelays(),
        metadata);
  }

  /** The parameters a pool holds in state (its VRF key hash and its {@link PoolParameters}). */
  public static String of(String vrfHex, PoolParameters params) {
    if (params.rawRelays().isEmpty()) {
      return null; // no verbatim relays: the lossy model cannot answer exactly
    }
    List<String> owners = new ArrayList<>();
    for (Credential owner : params.owners()) {
      owners.add(HEX.formatHex(owner.hash()));
    }
    List<Cert.PoolRelay> relays;
    Optional<Cert.PoolRegister.MetadataRef> metadata;
    try {
      relays = ConwayTx.decodeWireRelays(params.rawRelays().get());
      metadata =
          Optional.ofNullable(params.rawMetadata().map(ConwayTx::decodeRawMetadata).orElse(null));
    } catch (RuntimeException undecodable) {
      return null;
    }
    return canonical(
        vrfHex,
        params.pledge(),
        params.cost(),
        params.margin(),
        params.rewardAccount().isScript(),
        params.rewardAccount().hash(),
        owners,
        relays,
        metadata);
  }

  private static String canonical(
      String vrfHex,
      long pledge,
      long cost,
      Ratio margin,
      boolean accountIsScript,
      byte[] accountHash,
      List<String> owners,
      List<Cert.PoolRelay> relays,
      Optional<Cert.PoolRegister.MetadataRef> metadata) {
    StringBuilder out = new StringBuilder(256);
    out.append(vrfHex)
        .append('|')
        .append(Long.toUnsignedString(pledge))
        .append('|')
        .append(Long.toUnsignedString(cost))
        .append('|')
        .append(margin.numerator())
        .append('/')
        .append(margin.denominator())
        .append('|')
        .append(accountIsScript ? 's' : 'k')
        .append(HEX.formatHex(accountHash))
        .append('|')
        .append(String.join(",", new TreeSet<>(owners)))
        .append('|');
    for (Cert.PoolRelay relay : relays) {
      out.append(relayText(relay)).append(';');
    }
    out.append('|');
    metadata.ifPresent(m -> out.append(m.url()).append('#').append(HEX.formatHex(m.hash())));
    return out.toString();
  }

  private static String relayText(Cert.PoolRelay relay) {
    return switch (relay) {
      case Cert.PoolRelay.SingleHostAddr a ->
          "A:"
              + a.port().orElse(-1)
              + ":"
              + (a.ipv4() == null ? "-" : HEX.formatHex(a.ipv4()))
              + ":"
              + (a.ipv6() == null ? "-" : HEX.formatHex(a.ipv6()));
      case Cert.PoolRelay.SingleHostName h -> "N:" + h.port().orElse(-1) + ":" + h.dnsName();
      case Cert.PoolRelay.MultiHostName m -> "M:" + m.dnsName();
    };
  }
}
