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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosPopDst;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.PoolRegistrationCert;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.node.Bech32Support;
import com.zw3rk.bean.node.leios.LeiosOperatorBlsKey;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code bean-wallet pool-registration-transaction}: a finished W49 pool certificate wrapped into a
 * signed Dijkstra transaction, offline. Every positive case re-decodes the written bytes with the
 * ledger's own {@code DijkstraTx.decodeTransaction}; the negatives are the refusals that would
 * otherwise cost a fee on the live chain (missing cold witness, wrong owner set, keyless or
 * unverifiable BLS key, compressed W42 key shapes on W49).
 */
final class WalletCliMainW49PoolTxTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final long MIN_FEE_A = 44;
  private static final long MIN_FEE_B = 155_381;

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

  // Fixed Ed25519 seeds: payment (RESERVE stand-in), pool cold, owner stake, a stranger.
  private static final byte[] PAY = hex("11".repeat(32));
  private static final byte[] COLD = hex("22".repeat(32));
  private static final byte[] STAKE = hex("33".repeat(32));
  private static final byte[] STRANGER = hex("44".repeat(32));
  private static final byte[] VRF_VKEY = hex("55".repeat(32));
  private static final String TX_IN = "ab".repeat(32) + "#0=2000000000";

  private record Run(int status, String out, String err) {}

  private Run run(String... args) throws Exception {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    ByteArrayOutputStream e = new ByteArrayOutputStream();
    int status =
        WalletCliMain.run(
            args,
            new PrintStream(o, true, StandardCharsets.UTF_8),
            new PrintStream(e, true, StandardCharsets.UTF_8));
    return new Run(status, o.toString(StandardCharsets.UTF_8), e.toString(StandardCharsets.UTF_8));
  }

  private static byte[] hex(String s) {
    return HEX.parseHex(s);
  }

  private static byte[] pub(byte[] seed) {
    return Ed25519.derivePublicKey(seed);
  }

  private static byte[] hash(byte[] seed) {
    return Blake2b.hash224(pub(seed));
  }

  private Path envelope(String name, String type, byte[] raw32) throws Exception {
    Path f = dir.resolve(name);
    Files.writeString(
        f,
        "{\"type\": \"" + type + "\", \"description\": \"t\", \"cborHex\": \"5820"
            + HEX.formatHex(raw32) + "\"}");
    return f;
  }

  private Path paySkey(byte[] seed) throws Exception {
    return envelope("pay.skey", "PaymentSigningKeyShelley_ed25519", seed);
  }

  private Path coldSkey(byte[] seed) throws Exception {
    return envelope("cold.skey", "StakePoolSigningKey_ed25519", seed);
  }

  private Path stakeSkey(String name, byte[] seed) throws Exception {
    return envelope(name, "StakeSigningKeyShelley_ed25519", seed);
  }

  /** Enterprise testnet address of the payment key, raw bytes. */
  private static byte[] enterpriseAddress(byte[] seed) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    System.arraycopy(hash(seed), 0, a, 1, 28);
    return a;
  }

  private static String bech32(String hrp, byte[] payload) {
    int[] data = Bech32Support.bits8to5(payload);
    int[] chk = Bech32Support.createChecksum(Bech32Support.hrpExpand(hrp), data);
    StringBuilder sb = new StringBuilder(hrp).append('1');
    for (int v : data) {
      sb.append(Bech32Support.CHARSET.charAt(v));
    }
    for (int v : chk) {
      sb.append(Bech32Support.CHARSET.charAt(v));
    }
    return sb.toString();
  }

  /** A W49 BLS pool registration for COLD, owned by STAKE, built by the wallet's own verb. */
  private Path poolCert(BigInteger bls) throws Exception {
    Path cold = dir.resolve("cold.vkey");
    Files.writeString(
        cold,
        "{\"type\": \"StakePoolVerificationKey_ed25519\", \"description\": \"t\", \"cborHex\":"
            + " \"5820" + HEX.formatHex(pub(COLD)) + "\"}");
    Path vrf = dir.resolve("vrf.vkey");
    Files.writeString(
        vrf,
        "{\"type\": \"VrfVerificationKey_PraosVRF\", \"description\": \"t\", \"cborHex\":"
            + " \"5820" + HEX.formatHex(VRF_VKEY) + "\"}");
    Path bls_ = dir.resolve("op.leios-bls.skey");
    Files.write(bls_, new LeiosOperatorBlsKey(bls).toTextEnvelope());
    Path out = dir.resolve("pool.cert");
    Run r =
        run(
            "pool-registration",
            "--cold-verification-key-file", cold.toString(),
            "--vrf-verification-key-file", vrf.toString(),
            "--pledge", "0",
            "--cost", "170000000",
            "--margin", "1/1",
            "--reward-account", "e0" + HEX.formatHex(hash(STAKE)),
            "--pool-owner", HEX.formatHex(hash(STAKE)),
            "--single-host-name", "relay.example.com 3003",
            "--metadata-url", "https://example.com/p.json",
            "--metadata-hash", "dd".repeat(32),
            "--bls-skey-file", bls_.toString(),
            "--out-file", out.toString());
    assertEquals(0, r.status(), r.err());
    return out;
  }

  private List<String> txArgs(Path cert, Path out, boolean owners) throws Exception {
    List<String> a = new ArrayList<>();
    a.addAll(
        List.of(
            "pool-registration-transaction",
            "--pool-cert-file", cert.toString(),
            "--tx-in", TX_IN,
            "--funding-addr", HEX.formatHex(enterpriseAddress(PAY)),
            "--min-fee-a", Long.toString(MIN_FEE_A),
            "--min-fee-b", Long.toString(MIN_FEE_B),
            "--ttl", "123456",
            "--payment-skey", paySkey(PAY).toString(),
            "--cold-skey", coldSkey(COLD).toString(),
            "--out-file", out.toString()));
    if (owners) {
      a.addAll(List.of("--owner-skey", stakeSkey("owner.skey", STAKE).toString()));
    } else {
      a.add("--no-owner-witnesses");
    }
    return a;
  }

  private Run tx(List<String> args) throws Exception {
    return run(args.toArray(String[]::new));
  }

  private static byte[] readTx(Path f) throws Exception {
    return HEX.parseHex(Files.readString(f).trim());
  }

  private static Set<String> witnessHashes(DijkstraTx.DecodedTransaction d) {
    Set<String> hashes = new TreeSet<>();
    for (var w : d.witnessSet().orElseThrow().vkeyWitnesses()) {
      assertTrue(Ed25519.verify(w.vkey(), Blake2b.hash256(d.rawBody()), w.signature()));
      hashes.add(HEX.formatHex(Blake2b.hash224(w.vkey())));
    }
    return hashes;
  }

  /** (+) cold + owner + funding witnesses; the cert is spliced verbatim; the fee is exact. */
  @Test
  void certWrapsIntoSignedDijkstraTxWithColdOwnerAndFundingWitnesses() throws Exception {
    Path cert = poolCert(SECRET_A);
    Path out = dir.resolve("pool.tx");
    Run r = tx(txArgs(cert, out, true));
    assertEquals(0, r.status(), r.err());
    assertTrue(r.out().contains("possession proof VERIFIES"));
    assertTrue(r.out().contains("NOT SUBMITTED"));

    byte[] txBytes = readTx(out);
    DijkstraTx.DecodedTransaction d = DijkstraTx.decodeTransaction(txBytes, LeiosPrototype.W49);
    // The native 3-element envelope: [body, witness_set, nil].
    assertEquals(0x83, txBytes[0] & 0xFF);
    assertEquals(1, d.body().inputs().size());
    assertEquals(1, d.body().outputs().size());
    // Fee = a * size + b over the exact submitted bytes, and one lovelace less would not pay it.
    long minFee = MIN_FEE_A * txBytes.length + MIN_FEE_B;
    assertEquals(minFee, d.body().fee());
    assertEquals(2_000_000_000L - minFee, d.body().outputs().get(0).value().coin());
    // The certificate bytes are in the body untouched.
    String certHex = HEX.formatHex(TextEnvelopes.certBytes(cert));
    assertTrue(HEX.formatHex(d.rawBody()).contains(certHex));
    // Witnesses: exactly funding, cold, owner stake.
    assertEquals(
        new TreeSet<>(
            List.of(
                HEX.formatHex(hash(PAY)), HEX.formatHex(hash(COLD)), HEX.formatHex(hash(STAKE)))),
        witnessHashes(d));
    // The PoP in the embedded certificate verifies (W49 192/96 shape).
    PoolParameters.BlsKey key = poolKeyOf(certHex);
    assertEquals(192, key.publicKey().length);
    assertEquals(96, key.possessionProof().length);
    assertTrue(
        BlsVote.verifyPossessionProofW49(
            key.publicKey(),
            key.possessionProof(),
            LeiosPopDst.forPrototype(LeiosPrototype.W49)));
    assertArrayEquals(BlsVote.publicKeyW49(SECRET_A), key.publicKey());
    // The txid the tool printed is the body hash.
    assertTrue(r.out().contains(HEX.formatHex(Blake2b.hash256(d.rawBody()))));
  }

  private static PoolParameters.BlsKey poolKeyOf(String certHex) {
    byte[] raw = hex(certHex);
    byte[] wrapped = new byte[raw.length + 1];
    wrapped[0] = (byte) 0x81;
    System.arraycopy(raw, 0, wrapped, 1, raw.length);
    var certs =
        com.zw3rk.bean.ledger.conway.StakeDelegationCerts.decodeCertificates(
            new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(wrapped)));
    return PoolRegistrationCert.from(certs.poolRegistrations().get(0), 0).blsKey().orElseThrow();
  }

  /** (+) BLS-only re-registration may omit the owners' witnesses; a bech32 funding address works. */
  @Test
  void noOwnerWitnessesAndBech32FundingAddress() throws Exception {
    Path cert = poolCert(SECRET_A);
    Path out = dir.resolve("pool.tx");
    List<String> args = txArgs(cert, out, false);
    args.set(
        args.indexOf("--funding-addr") + 1, bech32("addr_test", enterpriseAddress(PAY)));
    Run r = tx(args);
    assertEquals(0, r.status(), r.err());
    DijkstraTx.DecodedTransaction d =
        DijkstraTx.decodeTransaction(readTx(out), LeiosPrototype.W49);
    assertEquals(
        new TreeSet<>(List.of(HEX.formatHex(hash(PAY)), HEX.formatHex(hash(COLD)))),
        witnessHashes(d));
  }

  /** (+) A new pool carries the deposit out of the inputs. */
  @Test
  void depositIsTakenFromTheInputs() throws Exception {
    Path out = dir.resolve("pool.tx");
    List<String> args = txArgs(poolCert(SECRET_A), out, true);
    args.addAll(List.of("--deposit", "500000000"));
    assertEquals(0, tx(args).status());
    DijkstraTx.DecodedTransaction d =
        DijkstraTx.decodeTransaction(readTx(out), LeiosPrototype.W49);
    assertEquals(
        2_000_000_000L - 500_000_000L - d.body().fee(), d.body().outputs().get(0).value().coin());
  }

  /** (+) --dijkstra-genesis / --prototype arm W49 for a bare launcher (the stock main never did). */
  @Test
  void globalFlagsArmW49() throws Exception {
    LeiosPrototype.resetForTesting();
    assertEquals(LeiosPrototype.NONE, LeiosPrototype.active());
    Path genesis = dir.resolve("dijkstra-genesis.json");
    try (InputStream in =
        WalletCliMainW49PoolTxTest.class.getResourceAsStream(
            "/genesis/musashi-w49/dijkstra-genesis.json")) {
      Files.write(genesis, in.readAllBytes());
    }
    Run r = run("--dijkstra-genesis", genesis.toString(), "verify", "--cert-file", "/nonexistent");
    assertEquals(LeiosPrototype.W49, LeiosPrototype.active());
    assertFalse(r.err().isEmpty()); // the verify of a missing file fails, but W49 was armed first
    // A conflicting request is refused, not traced.
    Run conflict = run("--prototype", "w42", "verify", "--cert-file", "/nonexistent");
    assertEquals(2, conflict.status());
    assertTrue(conflict.err().contains("already armed"), conflict.err());
  }

  /** (-) A cold key that is not the pool's operator key: the missing-cold-witness case. */
  @Test
  void wrongColdKeyIsRefused() throws Exception {
    Path cert = poolCert(SECRET_A);
    Path out = dir.resolve("pool.tx");
    List<String> args = txArgs(cert, out, true);
    args.set(args.indexOf("--cold-skey") + 1, coldSkey(STRANGER).toString());
    Run r = tx(args);
    assertEquals(2, r.status());
    assertTrue(r.err().contains("cold"), r.err());
    assertFalse(Files.exists(out));
  }

  /** (-) Omitting the cold key entirely is a usage error, never an unsigned-by-cold tx. */
  @Test
  void missingColdKeyFlagIsRefused() throws Exception {
    Path out = dir.resolve("pool.tx");
    List<String> args = txArgs(poolCert(SECRET_A), out, true);
    int i = args.indexOf("--cold-skey");
    args.remove(i);
    args.remove(i);
    Run r = tx(args);
    assertEquals(2, r.status());
    assertTrue(r.err().contains("--cold-skey is required"), r.err());
    assertFalse(Files.exists(out));
  }

  /** (-) Owner keys are all-or-explicit: neither flag, both flags, a missing owner, a stranger. */
  @Test
  void ownerWitnessSetIsExplicitAndComplete() throws Exception {
    Path cert = poolCert(SECRET_A);
    Path out = dir.resolve("pool.tx");
    // neither
    List<String> neither = txArgs(cert, out, false);
    neither.remove("--no-owner-witnesses");
    assertEquals(2, tx(neither).status());
    // both
    List<String> both = txArgs(cert, out, true);
    both.add("--no-owner-witnesses");
    assertEquals(2, tx(both).status());
    // a key that is not an owner
    List<String> stranger = txArgs(cert, out, false);
    stranger.remove("--no-owner-witnesses");
    stranger.addAll(List.of("--owner-skey", stakeSkey("s.skey", STRANGER).toString()));
    Run r = tx(stranger);
    assertEquals(2, r.status());
    assertTrue(r.err().contains("not one of the certificate's pool owners"), r.err());
    assertFalse(Files.exists(out));
  }

  /** (-) The payment key must belong to the funding address. */
  @Test
  void paymentKeyMustOwnTheFundingAddress() throws Exception {
    Path out = dir.resolve("pool.tx");
    List<String> args = txArgs(poolCert(SECRET_A), out, true);
    args.set(args.indexOf("--payment-skey") + 1, paySkey(STRANGER).toString());
    Run r = tx(args);
    assertEquals(2, r.status());
    assertTrue(r.err().contains("--payment-skey does not belong"), r.err());
  }

  /** (-) A W42-shaped (compressed 96/48) key is not a W49 bls_key and is refused. */
  @Test
  void compressedKeyOnW49IsRefused() throws Exception {
    byte[] compressedKey = BlsVote.publicKey(SECRET_A);
    byte[] compressedProof =
        BlsVote.possessionProof(SECRET_A, LeiosPopDst.forPrototype(LeiosPrototype.W42));
    // The encoder itself refuses the compressed shape once W49 is armed, so the file is made
    // under W42 (a certificate somebody else built) and then presented to the W49 builder.
    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W42);
    Path cert = certWithSlot(PoolParameters.encodeLeiosKey(compressedKey, compressedProof));
    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W49);
    Run r = tx(txArgs(cert, dir.resolve("pool.tx"), true));
    assertEquals(2, r.status());
    assertTrue(r.err().contains("must be 192 bytes"), r.err());
    assertFalse(Files.exists(dir.resolve("pool.tx")));
  }

  /** (-) A well-shaped W49 key whose proof is someone else's does not verify and is refused. */
  @Test
  void unverifiableProofIsRefused() throws Exception {
    byte[] proofB =
        BlsVote.possessionProofW49(SECRET_B, LeiosPopDst.forPrototype(LeiosPrototype.W49));
    Path cert =
        certWithSlot(PoolParameters.encodeBlsKeyW49(BlsVote.publicKeyW49(SECRET_A), proofB));
    Run r = tx(txArgs(cert, dir.resolve("pool.tx"), true));
    assertEquals(2, r.status());
    assertTrue(r.err().contains("does not verify"), r.err());
  }

  /** (-) A keyless certificate would seat a mute pool. */
  @Test
  void keylessCertIsRefused() throws Exception {
    Path cert = certWithSlot(null);
    Run r = tx(txArgs(cert, dir.resolve("pool.tx"), true));
    assertEquals(2, r.status());
    assertTrue(r.err().contains("no bls_key"), r.err());
  }

  /** (-) Not armed (or W42): the W49 builder refuses and points at the flags. */
  @Test
  void notW49IsRefused() throws Exception {
    Path cert = poolCert(SECRET_A);
    LeiosPrototype.resetForTesting();
    Run r = tx(txArgs(cert, dir.resolve("pool.tx"), true));
    assertEquals(2, r.status());
    assertTrue(r.err().contains("--prototype w49"), r.err());
  }

  /** (-) Existing output, wrong network, insufficient funds are all refused before writing. */
  @Test
  void outputNetworkAndFundsGuards() throws Exception {
    Path cert = poolCert(SECRET_A);
    Path out = dir.resolve("pool.tx");
    Files.writeString(out, "keep");
    Run exists = tx(txArgs(cert, out, true));
    assertEquals(2, exists.status());
    assertEquals("keep", Files.readString(out));

    Path out2 = dir.resolve("pool2.tx");
    List<String> mainnet = txArgs(cert, out2, true);
    mainnet.addAll(List.of("--network-id", "1"));
    Run net = tx(mainnet);
    assertEquals(2, net.status());
    assertFalse(Files.exists(out2));

    List<String> poor = txArgs(cert, out2, true);
    poor.set(poor.indexOf("--tx-in") + 1, "ab".repeat(32) + "#0=1000000");
    Run funds = tx(poor);
    assertEquals(2, funds.status());
    assertTrue(funds.err().contains("below the minimum"), funds.err());
    assertFalse(Files.exists(out2));
  }

  /** (regression) The existing cert verbs and the tag-19 W42 refusal are unchanged. */
  @Test
  void w42PathUnchanged() throws Exception {
    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W42);
    Path bogus = dir.resolve("none.cert");
    Run r = run("bls-registration-certificate", "--pool-cert", bogus.toString(),
        "--bls-skey-file", dir.resolve("none.skey").toString(),
        "--out-file", dir.resolve("o.cert").toString());
    assertEquals(2, r.status()); // unreadable pool cert: same refusal as before this change
    Run tx = run("pool-registration-transaction");
    assertEquals(2, tx.status());
    assertTrue(tx.err().contains("--pool-cert-file is required") || tx.err().contains("required"));
  }

  /** A certificate for COLD/STAKE with an arbitrary raw {@code bls_key} slot (or none). */
  private Path certWithSlot(byte[] slot) throws Exception {
    PoolRegistrationCert c =
        new PoolRegistrationCert(
            hash(COLD),
            Blake2b.hash256(VRF_VKEY),
            Optional.ofNullable(slot),
            0,
            170_000_000L,
            new Ratio(BigInteger.ONE, BigInteger.ONE),
            Credential.keyHash(hash(STAKE)),
            0,
            List.of(Credential.keyHash(hash(STAKE))),
            new com.zw3rk.bean.cbor.CborWriter().writeArrayHeader(0).toByteArray(),
            Optional.empty());
    Path f = dir.resolve("slot.cert");
    WalletCliMain.writeCertEnvelope(f, c.encode(), "t");
    return f;
  }
}
