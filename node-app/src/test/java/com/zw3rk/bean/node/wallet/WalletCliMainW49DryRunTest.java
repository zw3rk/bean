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
package com.zw3rk.bean.node.wallet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.PoolRegistrationCert;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.node.genesis.DijkstraGenesis;
import com.zw3rk.bean.node.leios.LeiosKeyRegistrationMain;
import com.zw3rk.bean.node.leios.LeiosOperatorBlsKey;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The dry run for re-registering pools on the rc-2026w49 chain: against the new testnet's own
 * {@code dijkstra-genesis.json} (vendored at {@code /genesis/musashi-w49/}), {@code bean-wallet}
 * builds a fresh W49 pool registration carrying the verified uncompressed {@code bls_key}, a pool
 * re-registration off that certificate, stake registration/delegation certificates, and {@code
 * verify} judges every one of them — including a mismatched proof (status 3) and the tag-19 tool's
 * W49 refusal (which points at this wallet).
 *
 * <p>The operator BLS keys are generated in-test (the ServiceLoader backend answers the facade, as
 * in the other node-app leios tests); the cold/VRF/stake keys are fixed vectors. Nothing here
 * touches a network.
 */
final class WalletCliMainW49DryRunTest {

  private static final HexFormat HEX = HexFormat.of();

  @TempDir Path dir;

  @BeforeEach
  void armW49() {
    LeiosPrototype.arm(LeiosPrototype.W49);
  }

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
  }

  private static final BigInteger SECRET_A =
      BlsVote.secretKeyFromIetfKeygen(
          hex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"));
  private static final BigInteger SECRET_B =
      BlsVote.secretKeyFromIetfKeygen(
          hex("ffeeddccbbaa99887766554433221100ffeeddccbbaa99887766554433221100"));

  private record Run(int status, String out, String err) {}

  private Run run(String... args) throws Exception {
    ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    int status =
        WalletCliMain.run(
            args,
            new PrintStream(outBytes, true, StandardCharsets.UTF_8),
            new PrintStream(errBytes, true, StandardCharsets.UTF_8));
    return new Run(
        status,
        outBytes.toString(StandardCharsets.UTF_8),
        errBytes.toString(StandardCharsets.UTF_8));
  }

  private Path blsSkeyFile(String name, BigInteger secret) throws Exception {
    Path file = dir.resolve(name);
    Files.write(file, new LeiosOperatorBlsKey(secret).toTextEnvelope());
    return file;
  }

  private static String vkeyEnvelope(String type, byte[] raw32) {
    return "{\"type\": \""
        + type
        + "\", \"description\": \"test\", \"cborHex\": \"5820"
        + HEX.formatHex(raw32)
        + "\"}";
  }

  private Path coldVkeyFile(byte[] cold32) throws Exception {
    Path file = dir.resolve("cold.vkey");
    Files.writeString(file, vkeyEnvelope("StakePoolVerificationKey_ed25519", cold32));
    return file;
  }

  private Path vrfVkeyFile(byte[] vrf32) throws Exception {
    Path file = dir.resolve("vrf.vkey");
    Files.writeString(file, vkeyEnvelope("VrfVerificationKey_PraosVRF", vrf32));
    return file;
  }

  private Path stakeVkeyFile(byte[] stake32) throws Exception {
    Path file = dir.resolve("stake.vkey");
    Files.writeString(file, vkeyEnvelope("StakeVerificationKey_ed25519", stake32));
    return file;
  }

  private static byte[] hex(String hex) {
    return HEX.parseHex(hex);
  }

  private static String fixture(String name) throws Exception {
    try (InputStream in =
        WalletCliMainW49DryRunTest.class.getResourceAsStream("/genesis/" + name)) {
      if (in == null) {
        throw new IllegalStateException("fixture /genesis/" + name + " not found");
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static PoolRegistrationCert decodePoolCert(Path envelope) throws Exception {
    String json = Files.readString(envelope, StandardCharsets.UTF_8);
    String cborHex = json.replaceAll("(?s).*\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\".*", "$1");
    byte[] cert = HEX.parseHex(cborHex);
    byte[] wrapped = new byte[cert.length + 1];
    wrapped[0] = (byte) 0x81;
    System.arraycopy(cert, 0, wrapped, 1, cert.length);
    StakeDelegationCerts.TxStakeCerts certs =
        StakeDelegationCerts.decodeCertificates(new CborReader(MemorySegment.ofArray(wrapped)));
    assertEquals(1, certs.poolRegistrations().size());
    StakeDelegationCerts.PoolRegistration registration = certs.poolRegistrations().get(0);
    return PoolRegistrationCert.from(registration, 0);
  }

  /** (+) The new chain's own genesis declares W49 with the per-multi-asset-byte basis. */
  @Test
  void newChainGenesisDeclaresW49() throws Exception {
    DijkstraGenesis genesis = DijkstraGenesis.parse(fixture("musashi-w49/dijkstra-genesis.json"));
    assertEquals(LeiosPrototype.W49, genesis.prototype());
    assertEquals(0, genesis.w49ParameterEntries().refInputsCostPerMultiAssetByte());
  }

  /** (+) pool-registration builds a fresh W49 cert whose slot verifies; verify says so. */
  @Test
  void poolRegistrationBuildsVerifiableW49Cert() throws Exception {
    byte[] cold = hex("aa".repeat(32));
    byte[] vrf = hex("bb".repeat(32));
    byte[] stake = hex("cc".repeat(32));
    Path bls = blsSkeyFile("operator.leios-bls.skey", SECRET_A);
    Path out = dir.resolve("pool-reg.cert");
    Run built =
        run(
            "pool-registration",
            "--cold-verification-key-file",
            coldVkeyFile(cold).toString(),
            "--vrf-verification-key-file",
            vrfVkeyFile(vrf).toString(),
            "--pledge",
            "2000000",
            "--cost",
            "341000000",
            "--margin",
            "1/20",
            "--reward-account",
            "e1" + HEX.formatHex(Blake2b.hash224(stake)),
            "--pool-owner",
            HEX.formatHex(Blake2b.hash224(stake)),
            "--single-host-address",
            "192.0.2.10 3001",
            "--single-host-name",
            "relay.example.com 3002",
            "--metadata-url",
            "https://example.com/pool.json",
            "--metadata-hash",
            "dd".repeat(32),
            "--bls-skey-file",
            bls.toString(),
            "--out-file",
            out.toString());
    assertEquals(0, built.status(), built.err());

    PoolRegistrationCert decoded = decodePoolCert(out);
    assertEquals(HEX.formatHex(Blake2b.hash224(cold)), HEX.formatHex(decoded.poolId()));
    PoolParameters.BlsKey key = decoded.blsKey().orElseThrow();
    assertEquals(192, key.publicKey().length);
    assertEquals(96, key.possessionProof().length);
    assertTrue(
        BlsVote.verifyPossessionProofW49(
            key.publicKey(),
            key.possessionProof(),
            com.zw3rk.bean.consensus.leios.LeiosPopDst.forPrototype(LeiosPrototype.W49)));

    Run verified = run("verify", "--cert-file", out.toString());
    assertEquals(0, verified.status(), verified.err());
    assertTrue(verified.out().contains("proof VERIFIES"));
    assertTrue(verified.out().contains("generation W49"));
  }

  /** (+) stake-registration and stake-delegation build the Conway-shaped certs. */
  @Test
  void stakeCertsBuildConwayShapes() throws Exception {
    byte[] stake = hex("cc".repeat(32));
    byte[] poolId = hex("11".repeat(28));
    Path regOut = dir.resolve("stake-reg.cert");
    Run reg =
        run(
            "stake-registration",
            "--stake-verification-key-file",
            stakeVkeyFile(stake).toString(),
            "--deposit",
            "2000000",
            "--out-file",
            regOut.toString());
    assertEquals(0, reg.status(), reg.err());

    Path delOut = dir.resolve("stake-del.cert");
    Run del =
        run(
            "stake-delegation",
            "--stake-verification-key-file",
            stakeVkeyFile(stake).toString(),
            "--pool-id",
            HEX.formatHex(poolId),
            "--out-file",
            delOut.toString());
    assertEquals(0, del.status(), del.err());
    // Tag and credential: (2, [0, stakeHash], poolId).
    String delHex = envelopeCborHex(delOut);
    assertTrue(delHex.startsWith("8302"), delHex);
    assertTrue(delHex.contains(HEX.formatHex(Blake2b.hash224(stake))), delHex);
  }

  /** (+) bls-registration-certificate re-registers off a pool cert with a fresh key. */
  @Test
  void blsReRegistrationReplacesTheKey() throws Exception {
    byte[] cold = hex("aa".repeat(32));
    byte[] vrf = hex("bb".repeat(32));
    Path fresh = dir.resolve("fresh.cert");
    assertEquals(
        0,
        run(
                "pool-registration",
                "--cold-verification-key-file",
                coldVkeyFile(cold).toString(),
                "--vrf-verification-key-file",
                vrfVkeyFile(vrf).toString(),
                "--pledge",
                "2000000",
                "--cost",
                "170000000",
                "--margin",
                "0/1",
                "--reward-account",
                "e0" + "ee".repeat(28),
                "--bls-skey-file",
                blsSkeyFile("a.skey", SECRET_A).toString(),
                "--out-file",
                fresh.toString())
            .status());

    Path rotated = dir.resolve("rotated.cert");
    Run rereg =
        run(
            "bls-registration-certificate",
            "--pool-cert",
            fresh.toString(),
            "--bls-skey-file",
            blsSkeyFile("b.skey", SECRET_B).toString(),
            "--out-file",
            rotated.toString());
    assertEquals(0, rereg.status(), rereg.err());

    PoolRegistrationCert base = decodePoolCert(fresh);
    PoolRegistrationCert rotatedCert = decodePoolCert(rotated);
    // Same pool, same economics — only the key moved.
    assertEquals(HEX.formatHex(base.poolId()), HEX.formatHex(rotatedCert.poolId()));
    assertEquals(base.pledge(), rotatedCert.pledge());
    assertEquals(base.cost(), rotatedCert.cost());
    byte[] keyA = base.blsKey().orElseThrow().publicKey();
    byte[] keyB = rotatedCert.blsKey().orElseThrow().publicKey();
    assertEquals(HEX.formatHex(BlsVote.publicKeyW49(SECRET_B)), HEX.formatHex(keyB));
    assertTrue(!java.util.Arrays.equals(keyA, keyB));
    assertEquals(0, run("verify", "--cert-file", rotated.toString()).status());
  }

  /** (+) The online path reads the CLI pool-state dump and carries its economics. */
  @Test
  void poolStateFileYieldsTheDumpEconomics() throws Exception {
    Path state = dir.resolve("pool-state.json");
    Files.writeString(state, fixture("musashi-w49/pool-state.json"));
    // The pool whose future parameters the CLI golden test uses (registration_certificate.json):
    // poolId 4124a0c2..., pledge 2000000, cost 341000000, margin 0.05.
    String poolId = "4124a0c2ba8a7ba05824b3df23f706a1c8b3239446ab16709ae85aa1";
    Path rotated = dir.resolve("from-state.cert");
    Run rereg =
        run(
            "bls-registration-certificate",
            "--pool-state-file",
            state.toString(),
            "--pool-id",
            poolId,
            "--pending-params",
            "--bls-skey-file",
            blsSkeyFile("c.skey", SECRET_A).toString(),
            "--out-file",
            rotated.toString());
    assertEquals(0, rereg.status(), rereg.err());

    PoolRegistrationCert cert = decodePoolCert(rotated);
    assertEquals(poolId, HEX.formatHex(cert.poolId()));
    assertEquals(2000000, cert.pledge());
    assertEquals(341000000, cert.cost());
    assertEquals(1, cert.margin().numerator().intValueExact());
    assertEquals(20, cert.margin().denominator().intValueExact());
    assertEquals(
        HEX.formatHex(BlsVote.publicKeyW49(SECRET_A)),
        HEX.formatHex(cert.blsKey().orElseThrow().publicKey()));
    assertEquals(0, run("verify", "--cert-file", rotated.toString()).status());
  }

  /** (−) A mismatched proof does not verify (status 3); the tag-19 tool refuses W49 (status 2). */
  @Test
  void mismatchedProofAndTag19Refusal() throws Exception {
    byte[] keyA = BlsVote.publicKeyW49(SECRET_A);
    byte[] proofB =
        BlsVote.possessionProofW49(
            SECRET_B, com.zw3rk.bean.consensus.leios.LeiosPopDst.forPrototype(LeiosPrototype.W49));
    byte[] slot = PoolParameters.encodeBlsKeyW49(keyA, proofB);
    PoolRegistrationCert bad =
        new PoolRegistrationCert(
            hex("11".repeat(28)),
            hex("22".repeat(32)),
            java.util.Optional.of(slot),
            0,
            0,
            new com.zw3rk.bean.ledger.conway.Ratio(
                java.math.BigInteger.ZERO, java.math.BigInteger.ONE),
            com.zw3rk.bean.ledger.conway.Credential.keyHash(hex("33".repeat(28))),
            0,
            List.of(),
            new com.zw3rk.bean.cbor.CborWriter().writeArrayHeader(0).toByteArray(),
            java.util.Optional.empty());
    Path badCert = dir.resolve("bad.cert");
    WalletCliMain.writeCertEnvelope(badCert, bad.encode(), "bad");
    Run verified = run("verify", "--cert-file", badCert.toString());
    assertEquals(3, verified.status());
    assertTrue(verified.out().contains("DOES NOT VERIFY"));

    // The tag-19 tool refuses the W49 generation and points at bean-wallet.
    ByteArrayOutputStream tagOut = new ByteArrayOutputStream();
    ByteArrayOutputStream tagErr = new ByteArrayOutputStream();
    int tagStatus =
        LeiosKeyRegistrationMain.run(
            new String[] {"--pool-keys", dir.toString(), "--prototype", "w49"},
            new PrintStream(tagOut, true, StandardCharsets.UTF_8),
            new PrintStream(tagErr, true, StandardCharsets.UTF_8));
    assertEquals(2, tagStatus);
    assertTrue(tagErr.toString(StandardCharsets.UTF_8).contains("bean-wallet"));
  }

  private static String envelopeCborHex(Path envelope) throws Exception {
    String json = Files.readString(envelope, StandardCharsets.UTF_8);
    return json.replaceAll("(?s).*\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\".*", "$1");
  }
}
