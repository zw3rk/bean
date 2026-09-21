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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link LeiosPoolCredentials} — {@code BEAN-ADR-20260817-23}.
 *
 * <p>{@link LeiosOperatorBlsKey#loadFromPoolDir} promises that "absence is the only tolerated
 * failure", because "silently downgrading a misconfigured producer to non-voting would look exactly
 * like the missing-key case an operator is trying to fix". Its original caller in {@code
 * FullNodeMain} inverted that: one {@code catch (Exception e) { print }} around both the pool-key
 * load and the BLS load, entered <em>after</em> {@code localPoolIds.add(poolId)} had already run. A
 * malformed {@code leios-bls.skey} therefore produced exactly the forbidden outcome — the pool
 * seated, absent from the secrets map, permanently mute.
 *
 * <p>These tests pin the contract at the seam the caller now goes through: which failure is fatal,
 * which is tolerated, and — critically — that a pool whose key file is present but broken is never
 * returned as seated.
 */
final class LeiosPoolCredentialsTest {

  /** A pool id derived from the directory name, so tests need no real four-file key set. */
  private static byte[] poolIdFor(Path dir) {
    byte[] id = new byte[28];
    Arrays.fill(id, (byte) dir.getFileName().toString().charAt(0));
    return id;
  }

  private static String hex(Path dir) {
    return HexFormat.of().formatHex(poolIdFor(dir));
  }

  private static final LeiosPoolCredentials.PoolIdResolver RESOLVES =
      LeiosPoolCredentialsTest::poolIdFor;

  /** A resolver that fails for directories whose name starts with {@code x} (not a producer). */
  private static final LeiosPoolCredentials.PoolIdResolver RESOLVES_UNLESS_X =
      dir -> {
        if (dir.getFileName().toString().startsWith("x")) {
          throw new IOException("no opcert.cert in " + dir);
        }
        return poolIdFor(dir);
      };

  /** Writes a valid {@code leios-bls.skey} into {@code dir} and returns the scalar it holds. */
  private static BigInteger writeValidKey(Path dir, long scalar) throws IOException {
    LeiosOperatorBlsKey key = new LeiosOperatorBlsKey(BigInteger.valueOf(scalar));
    key.writeTo(dir.resolve(LeiosOperatorBlsKey.FILE_NAME));
    return key.secretKey();
  }

  // ---- (-) a PRESENT but unloadable key is fatal, and never seats the pool
  // ---------------------

  /**
   * (-) The finding itself. A {@code leios-bls.skey} that exists and does not load must fail
   * loudly, and the pool must not come back seated. Before the fix this printed a line and returned
   * the pool as local with no operator secret — a seated, silently mute producer.
   */
  @Test
  @DisplayName("(-) a malformed leios-bls.skey is fatal and the pool is not seated")
  void aMalformedOperatorKeyIsFatalAndNeverSeatsThePool(@TempDir Path root) throws IOException {
    Path dir = Files.createDirectory(root.resolve("a-pool"));
    Files.write(
        dir.resolve(LeiosOperatorBlsKey.FILE_NAME),
        "{ \"type\": \"LeiosBlsSigningKey_bls12381\", \"cborHex\": \"not-hex\" }"
            .getBytes(StandardCharsets.UTF_8));

    IOException thrown =
        assertThrows(
            IOException.class,
            () -> LeiosPoolCredentials.load(List.of(dir), RESOLVES, m -> {}),
            "a present-but-unloadable operator BLS key must not be swallowed");
    assertTrue(
        thrown.getMessage().contains(dir.toString()),
        "the message must name the directory an operator has to fix");
  }

  /**
   * (-) The same for a structurally valid envelope carrying an out-of-range scalar — the zero
   * scalar, which cardano-base's {@code scalarFromBS} rejects. A wrong-but-parseable key is the
   * case most likely to be produced by feeding the wrong file in (for instance a {@code
   * LeiosVotingKey} ikm rather than a 32-byte big-endian scalar), so it must be just as fatal.
   */
  @Test
  @DisplayName("(-) an out-of-range scalar is fatal too, not a downgrade to non-voting")
  void anOutOfRangeScalarIsFatalToo(@TempDir Path root) throws IOException {
    Path dir = Files.createDirectory(root.resolve("b-pool"));
    Files.write(
        dir.resolve(LeiosOperatorBlsKey.FILE_NAME),
        ("{ \"type\": \"LeiosBlsSigningKey_bls12381\", \"cborHex\": \"5820"
                + "0".repeat(64)
                + "\" }")
            .getBytes(StandardCharsets.UTF_8));

    assertThrows(
        IOException.class,
        () -> LeiosPoolCredentials.load(List.of(dir), RESOLVES, m -> {}),
        "the zero scalar is not a key; it must not become a silent non-voting pool");
  }

  /**
   * (-) One broken directory must not let an earlier good one through as a partial result: the
   * whole load fails, so no caller can act on a half-configured producer set.
   */
  @Test
  @DisplayName("(-) one broken key fails the whole load, no partial credential set escapes")
  void oneBrokenKeyFailsTheWholeLoad(@TempDir Path root) throws IOException {
    Path good = Files.createDirectory(root.resolve("g-pool"));
    writeValidKey(good, 0x5eed_1111L);
    Path bad = Files.createDirectory(root.resolve("h-pool"));
    Files.write(bad.resolve(LeiosOperatorBlsKey.FILE_NAME), "{}".getBytes(StandardCharsets.UTF_8));

    assertThrows(
        IOException.class, () -> LeiosPoolCredentials.load(List.of(good, bad), RESOLVES, m -> {}));
  }

  // ---- (+) the tolerated failures stay tolerated
  // -----------------------------------------------

  /**
   * (+) A pool with no {@code leios-bls.skey} at all is local and non-voting — upstream's behaviour
   * for a producer started without {@code --shelley-bls-key}. This must NOT become fatal; the fix
   * distinguishes absent from broken, it does not make absence an error.
   */
  @Test
  @DisplayName("(+) an absent key leaves the pool seated and non-voting, with no error")
  void anAbsentKeyIsToleratedAndLeavesThePoolSeated(@TempDir Path root) throws IOException {
    Path dir = Files.createDirectory(root.resolve("c-pool"));

    LeiosPoolCredentials c = LeiosPoolCredentials.load(List.of(dir), RESOLVES, m -> {});

    assertEquals(1, c.localPoolIds().size(), "the pool is still a local producer");
    assertTrue(c.operatorSecretsByPoolIdHex().isEmpty(), "but it has no voting key");
  }

  /** (+) A valid key seats the pool and carries its scalar, keyed by pool-id hex. */
  @Test
  @DisplayName("(+) a valid key seats the pool and is carried under its pool-id hex")
  void aValidKeySeatsThePoolAndCarriesItsScalar(@TempDir Path root) throws IOException {
    Path dir = Files.createDirectory(root.resolve("d-pool"));
    BigInteger expected = writeValidKey(dir, 0x5eed_1234L);

    LeiosPoolCredentials c = LeiosPoolCredentials.load(List.of(dir), RESOLVES, m -> {});

    assertEquals(1, c.localPoolIds().size());
    assertEquals(
        List.of(expected),
        c.operatorSecretsByPoolIdHex().get(hex(dir)),
        "the 32-byte big-endian scalar BlsVote.publicKey consumes directly");
  }

  /**
   * (+) A directory that is not a producer at all (its pool keys do not load) is reported and
   * skipped, exactly as before — the pool is not local, which is honest, and Leios is not the place
   * to fail the node over it. Pinned so the fix is not mistaken for "make everything fatal".
   */
  @Test
  @DisplayName("(+) a non-producer directory is reported and skipped, not fatal")
  void aNonProducerDirectoryIsSkipped(@TempDir Path root) throws IOException {
    Path notAProducer = Files.createDirectory(root.resolve("x-pool"));
    Path real = Files.createDirectory(root.resolve("e-pool"));
    BigInteger expected = writeValidKey(real, 0x5eed_2222L);
    List<String> reported = new ArrayList<>();

    LeiosPoolCredentials c =
        LeiosPoolCredentials.load(List.of(notAProducer, real), RESOLVES_UNLESS_X, reported::add);

    assertEquals(1, c.localPoolIds().size(), "only the real producer is local");
    assertEquals(List.of(expected), c.operatorSecretsByPoolIdHex().get(hex(real)));
    assertEquals(1, reported.size(), "the skipped directory is reported, not silent");
    assertTrue(reported.get(0).contains("x-pool"));
    assertFalse(
        c.operatorSecretsByPoolIdHex().containsKey(hex(notAProducer)),
        "a skipped directory contributes no key");
  }

  /** (+) Several pools each keep their own key — the map is per-pool, not global. */
  @Test
  @DisplayName("(+) per-pool keys stay independent across directories")
  void perPoolKeysStayIndependent(@TempDir Path root) throws IOException {
    Path one = Files.createDirectory(root.resolve("p-pool"));
    Path two = Files.createDirectory(root.resolve("q-pool"));
    Path none = Files.createDirectory(root.resolve("r-pool"));
    BigInteger first = writeValidKey(one, 0x5eed_3333L);
    BigInteger second = writeValidKey(two, 0x5eed_4444L);

    LeiosPoolCredentials c = LeiosPoolCredentials.load(List.of(one, two, none), RESOLVES, m -> {});

    assertEquals(3, c.localPoolIds().size(), "all three are local producers");
    assertEquals(2, c.operatorSecretsByPoolIdHex().size(), "only two can vote");
    assertEquals(List.of(first), c.operatorSecretsByPoolIdHex().get(hex(one)));
    assertEquals(List.of(second), c.operatorSecretsByPoolIdHex().get(hex(two)));
    assertFalse(c.operatorSecretsByPoolIdHex().containsKey(hex(none)));
  }
}
