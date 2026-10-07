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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.consensus.HeaderValidator;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * AR2-09 (2026-08-18 adversarial review, second pass) — <b>a wrong-size operational-cert hot KES
 * key must produce a VERDICT, not an exception.</b>
 *
 * <p>{@code HeaderValidator.verify} built an {@code OperationalCert} straight from the decoded wire
 * bytes, and that record's compact constructor throws {@link IllegalArgumentException} for anything
 * other than 32 bytes. Every other crypto input on the same path was already length-guarded to
 * {@code false} ({@code Ed25519.verify}, {@code Vrf.verify}, {@code Sum6Kes.verify}), so this one
 * field was the only way an unauthenticated peer could make the header path raise instead of
 * decide. An escaping exception is not a stricter verdict — it is <em>no</em> verdict, and both
 * production callers are written around a boolean:
 *
 * <ul>
 *   <li><b>multi-peer</b> — {@code CandidateFragment.extend} returning false is what reaches {@code
 *       MultiPeerFollower.failOpenOrBan} (ban a lone adversary, or trip the #77 quorum fail-open
 *       for a suspected bean bug). The throw unwound past both, to {@code runPeer}'s {@code catch
 *       (RuntimeException disconnect)}: no ban entry, no reject evidence, just a reconnect — so one
 *       registered peer could replay the same header forever at backoff rate;
 *   <li><b>single-peer</b> — {@code PeerHeaderValidator.verify} evolves its epoch nonce to the
 *       header's epoch BEFORE the crypto chain and restores it on a rejection ("a rejected header
 *       must not advance the nonce", PeerHeaderValidator.java:493-494); {@code HeaderMonitor.check}
 *       evolves the same way at :423-426, ahead of the crypto at :534/:552. A throw skips the
 *       restore, so a header that was never validated leaves the maintained η — and a monotone
 *       {@code currentEpoch} — advanced, and every later legitimate header is scored against the
 *       wrong epoch nonce.
 * </ul>
 *
 * <p>The fix is the structural rule and nothing broader: {@code operational_cert = [hot_vkey :
 * kes_vkey, …]} with {@code kes_vkey = bytes .size 32} (golden {@code dijkstra.cddl:80-87}; {@code
 * Sum6Kes.VERIFICATION_KEY_SIZE} on bean's encode side). A 32-byte key is admitted whatever it
 * contains — {@link #theOnlyStructuralRuleIsTheSizeAValidHeaderIsUnaffected()} pins that direction,
 * because rejecting a header the network accepts is a chain split.
 */
final class Regression_ar2_09_malformed_ocert_hot_kes_vkey {

  private static final long SLOTS_PER_KES_PERIOD = 129_600L; // Preview
  private static final long SLOT = 5_000L;
  private static final Ratio ALWAYS_LEADS = Ratio.of(1, 1);

  /** The parent this header links to — a real hash, so the fragment vector exercises admission. */
  private static final byte[] PREV_HASH = bytes(0x70, 32);

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /**
   * The forge fixture {@code HeaderValidatorTest} uses, with the operational cert written field by
   * field so a vector can name a hot KES key of any size — or of the wrong CBOR type — which {@code
   * BlockForge.headerBody} cannot express (it takes an {@code OperationalCert}, whose own invariant
   * rejects those). Everything else stays a genuinely valid header.
   */
  private static final class Fixture {
    final Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    final byte[] kesVkey = Sum6Kes.verificationKey(kes);
    final byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    final byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    final Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    final byte[] nonce = bytes(4, 32);
    final BlockForge.VrfCert vrfCert = BlockForge.evaluateVrf(SLOT, nonce, vrf.secretKey());

    /**
     * The cold key's authorization of the real 32-byte hot key, reused verbatim by every vector.
     */
    final byte[] coldSignature = OperationalCert.issue(coldSecret, kesVkey, 0, 0).coldSignature();

    /** A header whose ocert names a {@code size}-byte hot KES key. {@code size == 32} is valid. */
    byte[] headerWithHotVkeyOfSize(int size) {
      return header(w -> w.writeBytes(bytes(0x40, size)), w -> w.writeBytes(vrf.verificationKey()));
    }

    /**
     * A header whose ocert hot key is a CBOR {@code uint} — a type {@code readPraosFields} skips.
     */
    byte[] headerWithHotVkeyAsUint() {
      return header(w -> w.writeUInt(42), w -> w.writeBytes(vrf.verificationKey()));
    }

    /** Same escape one field earlier: {@code vrf_vkey} is skipped by the network decode too. */
    byte[] headerWithVrfVkeyAsUint() {
      return header(w -> w.writeBytes(kesVkey), w -> w.writeUInt(42));
    }

    /** The 10-field Conway {@code header_body}, KES-signed — {@code BlockForge}'s encoding. */
    private byte[] header(
        java.util.function.Consumer<CborWriter> hotVkey,
        java.util.function.Consumer<CborWriter> vrfVkey) {
      CborWriter w = new CborWriter();
      w.writeArrayHeader(10);
      w.writeUInt(1); // 0 block_number
      w.writeUInt(SLOT); // 1 slot
      w.writeBytes(PREV_HASH); // 2 prev_hash
      w.writeBytes(coldVkey); // 3 issuer cold vkey
      vrfVkey.accept(w); // 4 vrf_vkey
      w.writeArrayHeader(2).writeBytes(vrfCert.output()).writeBytes(vrfCert.proof()); // 5 vrf_cert
      w.writeUInt(4); // 6 block_body_size
      w.writeBytes(bytes(0, 32)); // 7 block_body_hash
      w.writeArrayHeader(4); // 8 operational_cert
      hotVkey.accept(w); //   hot_vkey
      w.writeUInt(0); //   sequence_number
      w.writeUInt(0); //   kes_period
      w.writeBytes(coldSignature); //   sigma
      w.writeArrayHeader(2).writeUInt(10).writeUInt(0); // 9 protocol_version
      return BlockForge.forgeHeader(w.toByteArray(), kes, 0);
    }
  }

  private static boolean verify(byte[] header, byte[] nonce) {
    // Deliberately NOT wrapped in a try/catch: an escaping exception is the defect under test, so
    // it must fail the test rather than be collapsed into a reject.
    return HeaderValidator.verify(header, nonce, ALWAYS_LEADS, Ratio.ONE, SLOTS_PER_KES_PERIOD);
  }

  /**
   * The direction that matters most: the rule is the SIZE and only the size. A conforming header —
   * one every honest peer serves — must still verify, or the check is a chain split.
   */
  @Test
  void theOnlyStructuralRuleIsTheSizeAValidHeaderIsUnaffected() {
    Fixture f = new Fixture();
    byte[] valid =
        BlockForge.forgeHeader(
            BlockForge.headerBody(
                1,
                SLOT,
                PREV_HASH,
                f.coldVkey,
                f.vrf.verificationKey(),
                f.vrfCert,
                4,
                bytes(0, 32),
                OperationalCert.issue(f.coldSecret, f.kesVkey, 0, 0),
                10,
                0),
            f.kes,
            0);
    assertTrue(verify(valid, f.nonce), "the baseline forged header must still verify");

    // The hand-written encoder above reproduces those bytes exactly, so the vectors below differ
    // from a valid header in the ocert key alone.
    assertArrayEquals(
        valid,
        f.header(w -> w.writeBytes(f.kesVkey), w -> w.writeBytes(f.vrf.verificationKey())),
        "the vector encoder must be byte-identical to BlockForge for a well-formed ocert");

    // A 32-byte key that is simply the WRONG key is still a cryptographic verdict, not a decode
    // refusal — the size rule must not swallow the checks that follow it.
    assertFalse(
        verify(f.headerWithHotVkeyOfSize(32), f.nonce),
        "a well-sized but unauthorized hot KES key is rejected by the crypto chain, not the size"
            + " rule");
  }

  /**
   * Every wrong size yields a verdict. Before the fix each of these raised out of the validator.
   */
  @Test
  void aWrongSizedHotKesKeyIsRejectedRatherThanRaised() {
    Fixture f = new Fixture();
    for (int size : new int[] {0, 1, 31, 33, 64, 256}) {
      assertFalse(
          verify(f.headerWithHotVkeyOfSize(size), f.nonce),
          "a " + size + "-byte ocert hot KES vkey must be REJECTED, not raise");
    }
  }

  /**
   * The same escape through the fields the network decode skips rather than types. {@code
   * BlockHeader.readPraosFields} — which runs first, and whose success is why the validator is
   * reached at all — uses {@code skipValue()} for {@code vrf_vkey}, the VRF proof, {@code
   * hot_vkey}, {@code kes_period} and {@code sigma}, so a wrong CBOR major type in any of them
   * survives the network layer and reaches the header decode.
   */
  @Test
  void aWrongCborTypeInASkippedHeaderFieldIsRejectedRatherThanRaised() {
    Fixture f = new Fixture();
    byte[] hotVkeyAsUint = f.headerWithHotVkeyAsUint();
    byte[] vrfVkeyAsUint = f.headerWithVrfVkeyAsUint();

    // The network decode now types every field (PraosHeaderCodec), so it refuses these two itself;
    // the validator must still answer false on its own, for any caller that reaches it.
    assertThrows(RuntimeException.class, () -> BlockHeader.decodeConway(hotVkeyAsUint));
    assertThrows(RuntimeException.class, () -> BlockHeader.decodeConway(vrfVkeyAsUint));

    assertFalse(verify(hotVkeyAsUint, f.nonce), "a uint where hot_vkey belongs must be rejected");
    assertFalse(verify(vrfVkeyAsUint, f.nonce), "a uint where vrf_vkey belongs must be rejected");
  }

  /**
   * The multi-peer half: the follow path's admission decision must come back as {@code false}, so
   * {@code MultiPeerFollower} reaches {@code failOpenOrBan(peer, header)} — ban the lone adversary,
   * or trip the #77 quorum fail-open. A throw skips that call entirely and lands in {@code
   * runPeer}'s reconnect catch, which neither bans nor records the reject: unbounded churn from one
   * registered peer, with the header never attributed to it.
   */
  @Test
  void theFragmentReturnsAnAdmissionVerdictSoTheCallerCanBanOrFailOpen() {
    Fixture f = new Fixture();
    // A well-sized but unauthorized hot key: the network decode admits it, the crypto chain refuses
    // it. (A 31-byte key is refused by the network decode now, so it never reaches the fragment.)
    byte[] malformed = f.headerWithHotVkeyOfSize(32);
    BlockHeader header = BlockHeader.decodeConway(malformed);
    assertTrue(
        header.isParsed(), "the network layer parses it — the validator is genuinely reached");

    AtomicInteger verifierCalls = new AtomicInteger();
    CandidateFragment fragment =
        new CandidateFragment(
            PREV_HASH,
            h -> {
              verifierCalls.incrementAndGet();
              return HeaderValidator.verify(
                  h.rawHeader(), f.nonce, ALWAYS_LEADS, Ratio.ONE, SLOTS_PER_KES_PERIOD);
            },
            100);

    assertFalse(fragment.extend(header), "the fragment must REFUSE the header, not raise past it");
    assertEquals(
        1, verifierCalls.get(), "the verifier was entered — this is a verdict, not a skip");
    assertTrue(fragment.isEmpty(), "nothing was admitted");
  }

  /**
   * The single-peer half, asserted on STATE: after a malformed header the maintained nonce and
   * epoch must be exactly what they were before it arrived.
   *
   * <p>The body below is the shape both node-app validators share — snapshot, evolve to the
   * header's epoch, run the crypto chain, and on a rejection put the snapshot back ({@code
   * PeerHeaderValidator.verify}: {@code tickTo} at :391, {@code nonces = prevNonces; currentEpoch =
   * prevEpoch;} at :493-494; {@code HeaderMonitor.check} ticks at :423-426 ahead of the crypto at
   * :534/:552). The restore is the only thing standing between a peer-chosen slot and a permanently
   * skewed η, and an exception thrown by the crypto step walks straight past it. So the
   * discriminating assertion is not the verdict's type but that η and the epoch are untouched.
   */
  @Test
  void aMalformedOcertKeyLeavesTheMaintainedNonceAndEpochUntouched() {
    Fixture f = new Fixture();
    byte[] malformed = f.headerWithHotVkeyOfSize(31);

    PraosNonces seeded =
        new PraosNonces(
            new Nonce(bytes(0x10, 32)), // epoch η — the value a leader-election scores against
            new Nonce(bytes(0x20, 32)), // evolving
            new Nonce(bytes(0x30, 32)), // candidate
            new Nonce(bytes(0x40, 32)), // lab
            new Nonce(bytes(0x50, 32))); // lastEpochBlock
    final PraosNonces beforeNonces = seeded;
    final long beforeEpoch = 100L;

    PraosNonces nonces = beforeNonces;
    long epoch = beforeEpoch;
    // Evolve to the epoch the header's slot names — ahead of every signature check, as both
    // validators do. A peer picks this slot, so it picks how far this runs.
    while (epoch < beforeEpoch + 3) {
      nonces = nonces.tickEpoch();
      epoch++;
    }
    assertNotEquals(
        beforeEpoch, epoch, "precondition: the pre-crypto evolution really did move the state");

    boolean ok =
        HeaderValidator.verify(
            malformed, nonces.epoch().value(), ALWAYS_LEADS, Ratio.ONE, SLOTS_PER_KES_PERIOD);
    if (!ok) {
      nonces = beforeNonces; // PeerHeaderValidator.java:493-494 — the restore a throw skips
      epoch = beforeEpoch;
    }

    assertFalse(ok, "the malformed header is rejected");
    assertEquals(
        beforeEpoch, epoch, "a header that was never validated must not advance the epoch");
    assertArrayEquals(
        beforeNonces.epoch().value(),
        nonces.epoch().value(),
        "η must be byte-identical to its value before the malformed header arrived");
    assertArrayEquals(beforeNonces.candidate().value(), nonces.candidate().value());
    assertArrayEquals(beforeNonces.lastEpochBlock().value(), nonces.lastEpochBlock().value());
  }
}
