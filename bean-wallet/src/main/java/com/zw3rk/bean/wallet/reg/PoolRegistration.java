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
package com.zw3rk.bean.wallet.reg;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.List;
import java.util.Optional;

/**
 * Builds a Conway/Dijkstra {@code pool_registration} certificate ({@code [3, pool_params...]}) —
 * the only certificate a stake pool re-registration (metadata/parameter update) needs.
 * Re-registering an already-registered pool charges <b>no</b> deposit; the certificate alone
 * updates the pool's on-chain parameters, including its metadata anchor (which is what makes an
 * explorer resolve the ticker).
 *
 * <p>CDDL ({@code cardano-ledger} conway.cddl):
 *
 * <pre>
 *   pool_registration = (3, pool_params)
 *   pool_params =
 *     ( operator:       pool_keyhash          ; bstr .size 28
 *     , vrf_keyhash:    vrf_keyhash           ; bstr .size 32
 *     , pledge:         coin
 *     , cost:           coin
 *     , margin:         unit_interval         ; #6.30([num, den])
 *     , reward_account: reward_account        ; bstr .size 29 (network byte ‖ stake keyhash)
 *     , pool_owners:    set&lt;addr_keyhash&gt;      ; #6.258([* bstr .size 28])
 *     , relays:         [* relay]
 *     , pool_metadata:  pool_metadata / null  ; [url, metadata_hash]
 *     )
 *   relay = single_host_addr // single_host_name // multi_host_name
 *   single_host_name = (1, port / null, dns_name)   ; the shape zw3rk pool relays use
 * </pre>
 *
 * <p>This encoder is validated byte-for-byte against a {@code cardano-cli}-produced certificate in
 * {@code PoolRegistrationTest} (a synthetic ground truth per CLAUDE.md — no external oracle
 * needed).
 */
public final class PoolRegistration {

  private PoolRegistration() {}

  /**
   * The CBOR tag for a rational number ({@code unit_interval} margin): {@code #6.30([num, den])}.
   */
  private static final int TAG_UNIT_INTERVAL = 30;

  /** The CBOR tag for a set ({@code #6.258}) — how cardano-ledger encodes {@code pool_owners}. */
  private static final int TAG_SET = 258;

  /** A {@code single_host_name} relay: an optional port and a DNS name (A/AAAA record). */
  public record Relay(int port, String dns) {
    public Relay {
      if (dns == null || dns.isBlank()) {
        throw new IllegalArgumentException("relay dns must be non-empty");
      }
      if (port < 0 || port > 65535) {
        throw new IllegalArgumentException("relay port out of range: " + port);
      }
    }
  }

  /** The pool metadata anchor: a URL (≤128 bytes) and the Blake2b-256 hash of its content. */
  public record Metadata(String url, byte[] hash) {
    public Metadata {
      if (url == null || url.isBlank()) {
        throw new IllegalArgumentException("metadata url must be non-empty");
      }
      if (url.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 128) {
        throw new IllegalArgumentException("metadata url exceeds 128 bytes: " + url);
      }
      if (hash == null || hash.length != 32) {
        throw new IllegalArgumentException("metadata hash must be 32 bytes (Blake2b-256)");
      }
      hash = hash.clone();
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }
  }

  /**
   * Encode a {@code pool_registration} certificate.
   *
   * @param operator the pool's cold-key hash (Blake2b-224, 28 bytes) — also the pool id
   * @param vrfKeyHash the VRF verification-key hash (Blake2b-256, 32 bytes)
   * @param pledge the pledge in lovelace
   * @param cost the fixed operating cost in lovelace (≥ minPoolCost)
   * @param marginNum the margin numerator
   * @param marginDen the margin denominator (margin = num/den, e.g. 1/1 = 100%)
   * @param rewardAccount the reward account (29 bytes: network byte ‖ stake keyhash)
   * @param owners the pool owners' stake-key hashes (each 28 bytes); at least one
   * @param relays the pool relays (single_host_name entries)
   * @param metadata the metadata anchor, or empty for none ({@code null} on the wire)
   * @return the CBOR-encoded certificate bytes
   */
  public static byte[] cert(
      byte[] operator,
      byte[] vrfKeyHash,
      long pledge,
      long cost,
      long marginNum,
      long marginDen,
      byte[] rewardAccount,
      List<byte[]> owners,
      List<Relay> relays,
      Optional<Metadata> metadata) {
    if (operator == null || operator.length != 28) {
      throw new IllegalArgumentException("operator (pool key hash) must be 28 bytes");
    }
    if (vrfKeyHash == null || vrfKeyHash.length != 32) {
      throw new IllegalArgumentException("vrf key hash must be 32 bytes");
    }
    if (rewardAccount == null || rewardAccount.length != 29) {
      throw new IllegalArgumentException("reward account must be 29 bytes");
    }
    if (owners == null || owners.isEmpty()) {
      throw new IllegalArgumentException("pool must have at least one owner");
    }

    CborWriter w = new CborWriter();
    w.writeArrayHeader(
        10); // [3, operator, vrf, pledge, cost, margin, reward, owners, relays, meta]
    w.writeUInt(3); // pool_registration tag
    w.writeBytes(operator);
    w.writeBytes(vrfKeyHash);
    w.writeUInt(pledge);
    w.writeUInt(cost);

    // margin = #6.30([num, den])
    w.writeTag(TAG_UNIT_INTERVAL).writeArrayHeader(2).writeUInt(marginNum).writeUInt(marginDen);

    w.writeBytes(rewardAccount);

    // pool_owners = #6.258([* addr_keyhash])
    w.writeTag(TAG_SET).writeArrayHeader(owners.size());
    for (byte[] owner : owners) {
      if (owner == null || owner.length != 28) {
        throw new IllegalArgumentException("owner key hash must be 28 bytes");
      }
      w.writeBytes(owner);
    }

    // relays = [* single_host_name]
    w.writeArrayHeader(relays.size());
    for (Relay r : relays) {
      w.writeArrayHeader(3).writeUInt(1).writeUInt(r.port()).writeText(r.dns());
    }

    // pool_metadata = [url, metadata_hash] / null
    if (metadata.isPresent()) {
      Metadata m = metadata.get();
      w.writeArrayHeader(2).writeText(m.url()).writeBytes(m.hash());
    } else {
      w.writeNull();
    }

    return w.toByteArray();
  }
}
