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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A pool may hold MORE THAN ONE operator BLS key — {@code prototype-2026w38}'s "a producer can vote
 * with more than one BLS key at once".
 *
 * <p><b>The failure this removes.</b> Since {@code prototype-2026w36} a registered Leios key
 * EXPIRES and has to be rotated like a KES key, and a pool's committee seat is keyed by whichever
 * verification key is <em>currently registered on-chain</em>. bean carried exactly one signing
 * scalar per pool, and {@code LeiosProducerService} drops a pool whose loaded key does not match
 * its seat's registered key — correctly, because signing under the wrong key emits votes nobody can
 * verify. So at the boundary where a pool's key is rotated, the old key alone goes dark: the pool
 * keeps its committee weight, cannot vote with it, and the seat is not reallocated. Holding the
 * rotation PAIR lets the node keep voting across that boundary with whichever key the seat names.
 *
 * <p><b>The file shape follows upstream.</b> {@code --shelley-bls-key} now "also accepts a file
 * holding a JSON array of key envelopes, in addition to a single one", so bean reads the same
 * {@code leios-bls.skey} and takes every envelope in it. A single-envelope file is unchanged, which
 * is why no existing key material or deployment has to move.
 */
final class LeiosOperatorBlsKeyRotationPairTest {

  private static final HexFormat HEX = HexFormat.of();

  private static BigInteger sk(int seed) {
    byte[] ikm = new byte[32];
    ikm[31] = (byte) seed;
    ikm[0] = (byte) (seed * 13 + 7);
    return BlsVote.secretKeyFromIetfKeygen(ikm);
  }

  /** One cardano-style TextEnvelope for a scalar, as {@code cardano-cli} writes it. */
  private static String envelope(BigInteger secret) {
    byte[] scalar = new byte[32];
    byte[] be = secret.toByteArray();
    int from = Math.max(0, be.length - 32);
    System.arraycopy(be, from, scalar, 32 - (be.length - from), be.length - from);
    return "{\"type\":\"BlsSigningKey_bls12381\",\"description\":\"\",\"cborHex\":\"5820"
        + HEX.formatHex(scalar)
        + "\"}";
  }

  private static Path single(Path dir, BigInteger secret) throws IOException {
    Path f = dir.resolve(LeiosOperatorBlsKey.FILE_NAME);
    Files.writeString(f, envelope(secret));
    return f;
  }

  /** The upstream array form: a JSON array of key envelopes in one file. */
  private static Path array(Path dir, BigInteger... secrets) throws IOException {
    StringBuilder sb = new StringBuilder("[\n");
    for (int i = 0; i < secrets.length; i++) {
      sb.append("  ").append(envelope(secrets[i]));
      if (i < secrets.length - 1) {
        sb.append(',');
      }
      sb.append('\n');
    }
    sb.append("]\n");
    Path f = dir.resolve(LeiosOperatorBlsKey.FILE_NAME);
    Files.writeString(f, sb.toString());
    return f;
  }

  // ---- the loader -------------------------------------------------------------------------

  /** (+) A single-envelope file keeps loading as exactly one key — the unchanged deployed shape. */
  @Test
  void aSingleEnvelopeLoadsAsOneKey(@TempDir Path dir) throws Exception {
    BigInteger only = sk(1);
    single(dir, only);

    List<LeiosOperatorBlsKey> keys = LeiosOperatorBlsKey.loadAllFromPoolDir(dir);

    assertEquals(1, keys.size());
    assertEquals(only, keys.get(0).secretKey());
  }

  /** (−) An array of envelopes loads as EVERY key in it, in file order. */
  @Test
  void anArrayOfEnvelopesLoadsAsEveryKey(@TempDir Path dir) throws Exception {
    BigInteger previous = sk(2);
    BigInteger current = sk(3);
    array(dir, previous, current);

    List<LeiosOperatorBlsKey> keys = LeiosOperatorBlsKey.loadAllFromPoolDir(dir);

    assertEquals(2, keys.size(), "both halves of the rotation pair must load");
    assertEquals(previous, keys.get(0).secretKey());
    assertEquals(current, keys.get(1).secretKey());
  }

  /** Absence stays the only tolerated failure: no file at all is an empty list, not a throw. */
  @Test
  void anAbsentFileIsAnEmptyList(@TempDir Path dir) throws Exception {
    assertTrue(LeiosOperatorBlsKey.loadAllFromPoolDir(dir).isEmpty());
  }

  /**
   * A malformed member of the array is still FATAL. The contract that one bad key must never
   * degrade to a silent non-voting pool does not weaken just because the file may hold several.
   */
  @Test
  void aMalformedMemberOfTheArrayIsFatal(@TempDir Path dir) throws Exception {
    Path f = dir.resolve(LeiosOperatorBlsKey.FILE_NAME);
    Files.writeString(
        f,
        "[\n"
            + envelope(sk(4))
            + ",\n"
            + "{\"type\":\"BlsSigningKey_bls12381\",\"description\":\"\",\"cborHex\":\"5821"
            + "00".repeat(33)
            + "\"}\n"
            + "]\n");

    assertThrows(IOException.class, () -> LeiosOperatorBlsKey.loadAllFromPoolDir(dir));
  }

  /** The single-key accessor still answers the FIRST key, so the registration tool is unchanged. */
  @Test
  void theSingleKeyAccessorAnswersTheFirstKey(@TempDir Path dir) throws Exception {
    BigInteger first = sk(5);
    array(dir, first, sk(6));

    assertEquals(first, LeiosOperatorBlsKey.loadFromPoolDir(dir).orElseThrow().secretKey());
  }

  // ---- the credentials --------------------------------------------------------------------

  /** (−) Both keys of a rotation pair reach the credentials, keyed by the pool that owns them. */
  @Test
  void bothKeysOfARotationPairReachTheCredentials(@TempDir Path root) throws Exception {
    Path dir = Files.createDirectories(root.resolve("pool"));
    BigInteger previous = sk(7);
    BigInteger current = sk(8);
    array(dir, previous, current);

    byte[] poolId = new byte[28];
    poolId[27] = 9;
    LeiosPoolCredentials c = LeiosPoolCredentials.load(List.of(dir), d -> poolId, m -> {});

    assertEquals(
        List.of(previous, current), c.operatorSecretsByPoolIdHex().get(HEX.formatHex(poolId)));
  }
}
