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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.crypto.BlsVote.PopDst;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Crypto-review follow-up to L-POPDST: the tag-19 registration tool must take the Leios generation
 * — and with it the proof-of-possession tag — from the network, not default to W35.
 *
 * <p>Before this, {@code LeiosKeyRegistrationMain} never armed a generation, so {@code
 * LeiosPrototype.active()} was W35 and the proof was made under SIGNING_SUITE unless the operator
 * remembered {@code -Dcardano.bean.leios.pop.dst=pop}. On the W36 chain that registers a proof the
 * network rejects and seats the pool KEYLESS, with no error anywhere.
 *
 * <p>Now: {@code --prototype w42}, {@code --dijkstra-genesis FILE}, or {@code --shelley-genesis
 * FILE} (its sibling {@code dijkstra-genesis.json}, the node's own convention) decide it. A
 * Dijkstra genesis that names no generation the tool knows, or that is corrupt, is refused rather
 * than defaulted to W35; an explicit {@code --prototype} that contradicts the genesis is refused.
 * With no Leios context at all the tool behaves as before.
 */
final class Regression_keyreg_generation_from_genesis {

  private static final HexFormat HEX = HexFormat.of();
  private static final BigInteger KEY = BigInteger.valueOf(0x7f4a7c15L);
  private static final Pattern PROOF = Pattern.compile("bls_possession_proof  ([0-9a-f]{96})");
  private static final Pattern PUBKEY = Pattern.compile("bls_pubkey            ([0-9a-f]{192})");

  @BeforeEach
  void noOverrides() {
    assumeTrue(System.getProperty(BlsVote.POP_DST_PROPERTY) == null, "no pop.dst override");
    assumeTrue(System.getProperty(LeiosPrototype.PROPERTY) == null, "no prototype override");
  }

  // ---- (+) the generation decides the tag -------------------------------------------------------

  @Test
  void explicitW36IsRefused(@TempDir Path root) throws Exception {
    Run r = run(poolDir(root, 11), "--prototype", "w36");
    assertNotEquals(0, r.status(), r.out());
    assertTrue(r.err().contains("must be w42"), r.err());
    assertFalse(r.out().contains("certificate           "), r.out());
  }

  @Test
  void a16KeyDijkstraGenesisIsRefused(@TempDir Path root) throws Exception {
    Path genesis = resource(root, "synthetic-dijkstra-genesis-w36.json", "dijkstra-genesis.json");
    Run r = run(poolDir(root, 13), "--dijkstra-genesis", genesis.toString());
    assertNotEquals(0, r.status(), r.out());
    assertTrue(r.err().contains("24 top-level keys is W42"), r.err());
    assertFalse(r.out().contains("certificate           "), r.out());
  }

  @Test
  void aFourKeyDijkstraGenesisIsRefused(@TempDir Path root) throws Exception {
    Path genesis = resource(root, "leios-164-dijkstra-genesis-w35.json", "dijkstra-genesis.json");
    Run r = run(poolDir(root, 17), "--dijkstra-genesis", genesis.toString());
    assertNotEquals(0, r.status(), r.out());
    assertFalse(r.out().contains("certificate           "), r.out());
  }

  @Test
  void theShelleyGenesisSiblingIsRead(@TempDir Path root) throws Exception {
    resource(root, "synthetic-dijkstra-genesis-w41.json", "dijkstra-genesis.json");
    Path shelley = Files.writeString(root.resolve("shelley-genesis.json"), "{}");
    Run r = run(poolDir(root, 19), "--shelley-genesis", shelley.toString());
    assertEquals(0, r.status(), r.err());
    assertProofUnder(r, PopDst.POP_SUITE);
  }

  // ---- (-) no silent W35 on a Leios network ---------------------------------------------------

  @Test
  void aDijkstraGenesisNamingNoKnownGenerationIsRefused(@TempDir Path root) throws Exception {
    Path genesis = Files.writeString(root.resolve("dijkstra-genesis.json"), "{\"foo\": 1}");
    Run r = run(poolDir(root, 23), "--dijkstra-genesis", genesis.toString());
    assertNotEquals(0, r.status(), "must not default to W35:\n" + r.out());
    assertFalse(r.out().contains("certificate           "), r.out());
  }

  @Test
  void aCorruptDijkstraGenesisIsRefused(@TempDir Path root) throws Exception {
    Path genesis =
        Files.writeString(root.resolve("dijkstra-genesis.json"), "{\"leiosCommitteeSize\": 5}");
    Run r = run(poolDir(root, 29), "--dijkstra-genesis", genesis.toString());
    assertNotEquals(0, r.status(), r.out());
    assertFalse(r.out().contains("certificate           "), r.out());
  }

  @Test
  void aMissingGivenGenesisIsRefused(@TempDir Path root) throws Exception {
    Run r = run(poolDir(root, 31), "--dijkstra-genesis", root.resolve("absent.json").toString());
    assertNotEquals(0, r.status(), r.out());
  }

  @Test
  void aPrototypeContradictingTheGenesisIsRefused(@TempDir Path root) throws Exception {
    Path genesis = resource(root, "synthetic-dijkstra-genesis-w36.json", "dijkstra-genesis.json");
    Run r = run(poolDir(root, 37), "--prototype", "w42", "--dijkstra-genesis", genesis.toString());
    assertNotEquals(0, r.status(), r.out());
    assertFalse(r.out().contains("certificate           "), r.out());
  }

  /** The usage names both generations the flag parses; only W42 registers here. */
  @Test
  void theUsageNamesBothGenerations(@TempDir Path root) throws Exception {
    Run r = run(poolDir(root, 43), "--prototype", "bogus");
    assertNotEquals(0, r.status(), r.out());
    assertTrue(r.err().contains("[--prototype w42|w49]"), r.err());
    assertTrue(r.err().contains("must be w42|w49"), r.err());
  }

  /**
   * (−) W49 is parsed but refused: this tool emits the tag-19 certificate, which does not exist on
   * the leios-main line — the operator is pointed at {@code bean-wallet
   * bls-registration-certificate}, which builds the W49 pool re-registration.
   */
  @Test
  void w49IsRefusedWithAPointerToBeanWallet(@TempDir Path root) throws Exception {
    Run r = run(poolDir(root, 45), "--prototype", "w49");
    assertNotEquals(0, r.status(), r.out());
    assertTrue(r.err().contains("bean-wallet bls-registration-certificate"), r.err());
    assertFalse(r.out().contains("certificate           "), r.out());
  }

  // ---- (+) no Leios context: unchanged ----------------------------------------------------------

  @Test
  void withNoLeiosContextTheToolBehavesAsBefore(@TempDir Path root) throws Exception {
    Run r = run(poolDir(root, 41));
    assertEquals(0, r.status(), r.err());
    assertProofUnder(r, PopDst.SIGNING_SUITE);
  }

  // ---- harness -------------------------------------------------------------------------------

  private static void assertProofUnder(Run r, PopDst dst) {
    Matcher proof = PROOF.matcher(r.out());
    Matcher pubkey = PUBKEY.matcher(r.out());
    assertTrue(proof.find() && pubkey.find(), r.out());
    byte[] pk = HEX.parseHex(pubkey.group(1));
    byte[] pop = HEX.parseHex(proof.group(1));
    assertTrue(BlsVote.verifyPossessionProof(pk, pop, dst), "proof must verify under " + dst);
    PopDst other = dst == PopDst.POP_SUITE ? PopDst.SIGNING_SUITE : PopDst.POP_SUITE;
    assertFalse(BlsVote.verifyPossessionProof(pk, pop, other), "and not under " + other);
    assertTrue(r.out().contains("pop_dst               " + dst), r.out());
  }

  private record Run(int status, String out, String err) {}

  private static Run run(Path poolDir, String... extra) throws IOException {
    String[] args = new String[extra.length + 2];
    args[0] = "--pool-keys";
    args[1] = poolDir.toString();
    System.arraycopy(extra, 0, args, 2, extra.length);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int status;
    try (PrintStream o = new PrintStream(out, true, StandardCharsets.UTF_8);
        PrintStream e = new PrintStream(err, true, StandardCharsets.UTF_8)) {
      status = LeiosKeyRegistrationMain.run(args, o, e);
    }
    return new Run(
        status, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  private static Path resource(Path root, String name, String as) throws IOException {
    try (InputStream in =
        Regression_keyreg_generation_from_genesis.class.getResourceAsStream("/genesis/" + name)) {
      Path file = root.resolve(as);
      Files.write(file, in.readAllBytes());
      return file;
    }
  }

  /** A synthetic pool key directory (kes/vrf/opcert + cold vkey) holding one Leios BLS key. */
  private static Path poolDir(Path root, int seedBase) throws IOException {
    Path dir = Files.createDirectories(root.resolve("pool-" + seedBase));
    Sum6Kes.SignKey kes = Sum6Kes.genKey(seedBytes(seedBase, Sum6Kes.SEED_SIZE));
    byte[] coldSecret = seedBytes(seedBase + 1, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(seedBytes(seedBase + 2, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, Sum6Kes.verificationKey(kes), 7, 3);
    writeEnvelope(dir.resolve("kes.skey"), Sum6Kes.serialize(kes));
    writeEnvelope(dir.resolve("vrf.skey"), vrf.secretKey());
    Files.writeString(
        dir.resolve("opcert.cert"),
        "{\"cborHex\":\""
            + HEX.formatHex(
                new CborWriter()
                    .writeArrayHeader(2)
                    .writeArrayHeader(4)
                    .writeBytes(opcert.hotKesVKey())
                    .writeUInt(opcert.counter())
                    .writeUInt(opcert.kesPeriod())
                    .writeBytes(opcert.coldSignature())
                    .writeBytes(coldVkey)
                    .toByteArray())
            + "\"}");
    new LeiosOperatorBlsKey(KEY).writeTo(dir.resolve(LeiosOperatorBlsKey.FILE_NAME));
    return dir;
  }

  private static void writeEnvelope(Path file, byte[] raw) throws IOException {
    Files.writeString(
        file,
        "{\"cborHex\":\"" + HEX.formatHex(new CborWriter().writeBytes(raw).toByteArray()) + "\"}");
  }

  private static byte[] seedBytes(int base, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (base + i);
    }
    return a;
  }
}
