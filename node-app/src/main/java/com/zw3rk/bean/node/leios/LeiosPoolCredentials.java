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
package com.zw3rk.bean.node.leios;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The per-pool credentials a Leios producer starts with, resolved from the {@code --pool-keys}
 * directories: which pools are <b>local</b> (this bean produces for them) and, for each, the
 * operator BLS signing scalar that lets it <b>vote</b>.
 *
 * <h2>Why this is its own type</h2>
 *
 * The two halves fail differently, and conflating their failures is what {@code
 * BEAN-ADR-20260817-23} was. {@link LeiosOperatorBlsKey#loadFromPoolDir} states its contract
 * explicitly:
 *
 * <blockquote>
 *
 * Absence is the only tolerated failure. A file that exists but is malformed, the wrong length, or
 * out of range is a hard {@link IOException}: silently downgrading a misconfigured producer to
 * non-voting would look exactly like the missing-key case an operator is trying to fix.
 *
 * </blockquote>
 *
 * The original caller wrapped <em>both</em> the pool-key load and the BLS load in one {@code catch
 * (Exception e) { print }}, and did so <em>after</em> the pool had already been added to the local
 * set. So a malformed {@code leios-bls.skey} produced precisely the outcome the contract forbids:
 * the pool seated, absent from the secrets map, and permanently mute — indistinguishable from a
 * pool that simply has no key file.
 *
 * <h2>The two failures, kept apart</h2>
 *
 * <ul>
 *   <li><b>The pool keys do not load</b> ({@code kes.skey} / {@code vrf.skey} / {@code opcert.cert}
 *       / {@code cold.vkey}) — the directory is not a producer at all. Reported and skipped; the
 *       pool is not local, which is honest, and Leios is not the right place to fail the node over
 *       it.
 *   <li><b>{@code leios-bls.skey} is ABSENT</b> — the pool is local and non-voting. Tolerated, and
 *       exactly upstream's behaviour for a producer started without {@code --shelley-bls-key}.
 *   <li><b>{@code leios-bls.skey} is PRESENT but does not load</b> — a configuration error the
 *       operator is trying to fix. Fatal: propagated as {@link IOException}, and the pool is
 *       <b>not</b> added to the local set, so no partially-configured pool can be seated and mute.
 * </ul>
 *
 * <p>The scalar carried here is {@link LeiosOperatorBlsKey#secretKey()} — a 32-byte big-endian BLS
 * scalar, the value {@code BlsVote.publicKey} consumes directly. It is <b>not</b> a {@code
 * LeiosVotingKey} IETF {@code KeyGen} ikm, which would still need hashing into a scalar.
 *
 * @param localPoolIds this bean's pool ids (cold-key Blake2b-224 hashes), in directory order
 * @param operatorSecretsByPoolIdHex the operator BLS signing scalars per pool-id hex, in file
 *     order; a pool absent from this map is local but non-voting. Since {@code
 *     prototype-2026w38} a pool may hold MORE THAN ONE key — the rotation pair that keeps it
 *     voting across the boundary where its on-chain {@code leios_key} changes. The consumer picks
 *     whichever key the pool's committee seat actually names; see {@link
 *     LeiosOperatorBlsKey#loadAllFromPoolDir}.
 */
public record LeiosPoolCredentials(
    List<byte[]> localPoolIds, Map<String, List<BigInteger>> operatorSecretsByPoolIdHex) {

  /**
   * Resolves a {@code --pool-keys} directory to its pool id — normally {@code
   * Blake2b.hash224(PoolKeys.loadFrom(dir).coldVerificationKey())}. Injected so this class can be
   * tested without materialising a full four-file producer key set.
   */
  public interface PoolIdResolver {
    byte[] poolIdOf(Path poolKeysDir) throws Exception;
  }

  /** Where a skipped or failed directory is reported. */
  public interface Reporter {
    void report(String message);
  }

  public LeiosPoolCredentials {
    localPoolIds = List.copyOf(localPoolIds);
    // Deep copy: Map.copyOf alone would freeze the map but leave each key LIST aliased to the
    // caller's, so a later mutation there would silently change which key a pool votes with.
    Map<String, List<BigInteger>> frozen = new LinkedHashMap<>();
    operatorSecretsByPoolIdHex.forEach((pool, keys) -> frozen.put(pool, List.copyOf(keys)));
    operatorSecretsByPoolIdHex = Map.copyOf(frozen);
  }

  /**
   * Resolve the credentials for every {@code --pool-keys} directory.
   *
   * @throws IOException if any directory has a {@code leios-bls.skey} that exists but cannot be
   *     loaded — see the class doc for why that is fatal rather than a downgrade to non-voting
   */
  public static LeiosPoolCredentials load(
      List<Path> poolKeysDirs, PoolIdResolver resolver, Reporter reporter) throws IOException {
    Objects.requireNonNull(poolKeysDirs, "poolKeysDirs");
    Objects.requireNonNull(resolver, "resolver");
    Objects.requireNonNull(reporter, "reporter");

    List<byte[]> localPoolIds = new ArrayList<>(poolKeysDirs.size());
    Map<String, List<BigInteger>> secrets = new LinkedHashMap<>();

    for (Path dir : poolKeysDirs) {
      final byte[] poolId;
      try {
        poolId = resolver.poolIdOf(dir);
      } catch (Exception notAProducer) {
        // Not a producer directory. The pool is simply not local — no Leios consequence.
        reporter.report("🌿 --leios-produce: pool keys in " + dir + " not loaded: " + notAProducer);
        continue;
      }

      // Load the BLS key BEFORE seating the pool. If this throws, the pool must not end up in
      // localPoolIds: a seated pool with no loadable key is the silent non-voting downgrade
      // LeiosOperatorBlsKey's contract exists to prevent.
      final List<LeiosOperatorBlsKey> operatorKeys;
      try {
        operatorKeys = LeiosOperatorBlsKey.loadAllFromPoolDir(dir);
      } catch (IOException | RuntimeException unloadable) {
        throw new IOException(
            "Leios operator BLS key in "
                + dir
                + " exists but cannot be loaded — refusing to seat "
                + LeiosOperatorBlsKey.FILE_NAME
                + "'s pool as silently non-voting; fix or remove the file",
            unloadable);
      }

      localPoolIds.add(poolId);
      if (!operatorKeys.isEmpty()) {
        secrets.put(
            HexFormat.of().formatHex(poolId),
            operatorKeys.stream().map(LeiosOperatorBlsKey::secretKey).toList());
      }
    }
    return new LeiosPoolCredentials(localPoolIds, secrets);
  }
}
