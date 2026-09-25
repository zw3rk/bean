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

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L-ENVREGEX — a malformed envelope must FAIL the load, not be skipped.
 *
 * <p>{@code loadAllFile} used to find envelopes with the regex {@code
 * "cborHex"\s*:\s*"([0-9a-fA-F]+)"} and loop {@code while (m.find())}. A member whose payload holds
 * one non-hex character, whose payload is empty, or whose key is misspelled produces <b>no match</b>
 * — so it was silently dropped and the remaining members loaded fine. The javadoc, the {@code
 * d479294ce} commit message and the runbook all state the opposite: "one malformed member fails the
 * load rather than half-configuring the pool".
 *
 * <p>That claim is what an operator relies on when writing a rotation pair. A half-loaded pair means
 * the pool holds only one of the two keys it needs, so it goes dark at exactly the boundary the pair
 * exists to cover — and nothing says so, because the load succeeded. The pinning test that existed
 * only ever used valid hex, so it exercised the length check, never the matcher.
 *
 * <p>The loader now parses the file as JSON, so every member is seen whether or not its payload
 * happens to match a hex pattern.
 */
final class Regression_l_envregex_every_envelope_must_load {

  private static final HexFormat HEX = HexFormat.of();

  /** (−) One non-hex character in a member's payload. The regex saw no member at all. */
  @Test
  void aNonHexPayloadFailsTheLoadInsteadOfVanishing(@TempDir Path dir) throws Exception {
    Path f = write(dir, "[\n" + envelope(cborHex(7)) + ",\n" + envelope(cborHex(8) + "z") + "\n]\n");

    assertThrows(IOException.class, () -> LeiosOperatorBlsKey.loadAllFile(f));
  }

  /** (−) An empty payload: {@code ([0-9a-fA-F]+)} needs one character, so the member vanished. */
  @Test
  void anEmptyPayloadFailsTheLoadInsteadOfVanishing(@TempDir Path dir) throws Exception {
    Path f = write(dir, "[\n" + envelope(cborHex(9)) + ",\n" + envelope("") + "\n]\n");

    assertThrows(IOException.class, () -> LeiosOperatorBlsKey.loadAllFile(f));
  }

  /** (−) A misspelled key. The member is structurally present but carries no usable payload. */
  @Test
  void aMisspelledCborHexKeyFailsTheLoadInsteadOfVanishing(@TempDir Path dir) throws Exception {
    Path f =
        write(
            dir,
            "[\n"
                + envelope(cborHex(10))
                + ",\n"
                + "{\"type\":\"BlsSigningKey_bls12381\",\"description\":\"\",\"cbor_hex\":\""
                + cborHex(11)
                + "\"}\n"
                + "]\n");

    assertThrows(IOException.class, () -> LeiosOperatorBlsKey.loadAllFile(f));
  }

  /** (−) A member that is not an object at all is a hard failure, not a skip. */
  @Test
  void aNonObjectMemberFailsTheLoad(@TempDir Path dir) throws Exception {
    Path f = write(dir, "[\n" + envelope(cborHex(12)) + ",\n" + "\"not an envelope\"\n]\n");

    assertThrows(IOException.class, () -> LeiosOperatorBlsKey.loadAllFile(f));
  }

  /** (−) A file that is not JSON at all fails closed rather than being scraped for hex. */
  @Test
  void aFileThatIsNotJsonFailsTheLoad(@TempDir Path dir) throws Exception {
    Path f = write(dir, "cborHex: " + cborHex(13) + "\n");

    assertThrows(IOException.class, () -> LeiosOperatorBlsKey.loadAllFile(f));
  }

  /** (+) The good cases are unchanged: one envelope is one key. */
  @Test
  void aSingleEnvelopeStillLoads(@TempDir Path dir) throws Exception {
    Path f = write(dir, envelope(cborHex(14)));

    List<LeiosOperatorBlsKey> keys = LeiosOperatorBlsKey.loadAllFile(f);

    assertEquals(1, keys.size());
    assertEquals(BigInteger.valueOf(14), keys.get(0).secretKey());
  }

  /** (+) And a well-formed rotation pair still loads BOTH keys, in file order. */
  @Test
  void aWellFormedPairStillLoadsBothKeys(@TempDir Path dir) throws Exception {
    Path f = write(dir, "[\n" + envelope(cborHex(15)) + ",\n" + envelope(cborHex(16)) + "\n]\n");

    List<LeiosOperatorBlsKey> keys = LeiosOperatorBlsKey.loadAllFile(f);

    assertEquals(
        List.of(BigInteger.valueOf(15), BigInteger.valueOf(16)),
        keys.stream().map(LeiosOperatorBlsKey::secretKey).toList());
  }

  // ---- fixtures ------------------------------------------------------------------------------

  private static Path write(Path dir, String json) throws IOException {
    Path f = dir.resolve(LeiosOperatorBlsKey.FILE_NAME);
    Files.writeString(f, json);
    return f;
  }

  private static String envelope(String cborHexPayload) {
    return "{\"type\":\"BlsSigningKey_bls12381\",\"description\":\"\",\"cborHex\":\""
        + cborHexPayload
        + "\"}";
  }

  /** The CBOR byte string of a 32-byte big-endian scalar, as {@code cardano-cli} writes it. */
  private static String cborHex(long secret) {
    byte[] scalar = new byte[LeiosOperatorBlsKey.SCALAR_LENGTH];
    byte[] be = BigInteger.valueOf(secret).toByteArray();
    int from = Math.max(0, be.length - scalar.length);
    int len = be.length - from;
    System.arraycopy(be, from, scalar, scalar.length - len, len);
    return "5820" + HEX.formatHex(scalar);
  }
}
