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
package com.zw3rk.bean.consensus;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.BlockBody;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RawTx;
import java.util.List;

/**
 * Forges a Conway block header: decide slot leadership with the VRF, then assemble and KES-sign the
 * {@code header_body}. The block-producer's core, tying together the VRF ({@link Vrf} / {@link
 * LeaderElection}), the operational certificate ({@link OperationalCert}) and the KES key ({@link
 * Sum6Kes}). (Placed with the Praos pieces in ledger-conway; a consensus module is the eventual
 * home. The mempool-fed block body and network diffusion are the surrounding forge loop.)
 *
 * <p>Layout per conway.cddl: {@code header_body} is the 10-field array {@code [block_number, slot,
 * prev_hash/null, issuer_vkey, vrf_vkey, vrf_cert=[output, proof], block_body_size,
 * block_body_hash, operational_cert=[hot_vkey, seq_no, kes_period, sigma], [protocol_version]]};
 * {@code header = [header_body, kes_signature]}, and the KES key signs the CBOR of the {@code
 * header_body} (Praos/Header.hs). Byte-exact agreement with a stock node (the vrf_cert field order,
 * the signed representation) is the M3.5 devnet cross-check.
 */
public final class BlockForge {

  private BlockForge() {}

  /**
   * The default {@code protocol_version} <b>minor</b> cardano-bean stamps into the header of every
   * block it forges (header_body idx 9 = {@code [major, minor]}); the producer reads the effective
   * value through {@link #protocolMinor()}, which the {@value #PROTOCOL_MINOR_PROPERTY} system
   * property overrides. It is a producer-software
   * <em>fingerprint</em>, not a governance value: the header minor is consensus-irrelevant (only
   * the <b>major</b> is validated, by the obsolete-node check), so an observer can read it off the
   * chain to tell which implementation forged a block. cardano-node stamps {@code 0}; Dingo
   * deliberately stamps {@code 69} (blinklabs-io/dingo {@code BlockHeaderProtocolMinor}, PR #1968 —
   * "to identify Dingo easily on preview"); bean stamps {@code 67}. The {@code major} is taken from
   * the chain's enacted protocol version, never from this constant.
   *
   * <p>This is an <b>interim</b> marker. The forward-looking, expressive mechanism is CIP-0180
   * "Block Producer Identification" (cardano-foundation/CIPs#1157): an optional ≤32-byte free-form
   * "user-agent"/graffiti field in the <em>block body</em> (Dijkstra era), which bean should adopt
   * when it lands. {@code 67} is an informal, unregistered choice (no CIP reserves these minors).
   */
  public static final int BEAN_PROTOCOL_MINOR = 67;

  /**
   * System property that overrides {@link #BEAN_PROTOCOL_MINOR}: an integer in {@code
   * 0..Integer.MAX_VALUE}.
   */
  public static final String PROTOCOL_MINOR_PROPERTY = "cardano.bean.forge.protocolMinor";

  /**
   * The effective header {@code protocol_version} minor: the {@value #PROTOCOL_MINOR_PROPERTY}
   * system property when set, otherwise {@link #BEAN_PROTOCOL_MINOR}. A producer operator who sets
   * the property expects it to apply, so a value that is not an integer in {@code
   * 0..Integer.MAX_VALUE} is rejected, never replaced by the default. Call it once at startup so a
   * bad value fails the boot.
   *
   * @throws IllegalArgumentException if the property is set to an invalid value
   */
  public static int protocolMinor() {
    String raw = System.getProperty(PROTOCOL_MINOR_PROPERTY);
    if (raw == null) {
      return BEAN_PROTOCOL_MINOR;
    }
    try {
      int v = Integer.parseInt(raw.trim());
      if (v >= 0) {
        return v;
      }
    } catch (NumberFormatException e) {
      // fall through to the uniform message below
    }
    throw new IllegalArgumentException(
        "invalid -D"
            + PROTOCOL_MINOR_PROPERTY
            + "="
            + raw
            + ": expected an integer in 0.."
            + Integer.MAX_VALUE);
  }

  /** A slot's VRF certificate: the 64-byte output and the 80-byte draft-03 proof. */
  public record VrfCert(byte[] output, byte[] proof) {
    /** Defensively copy the cert bytes; accessors return the internal (read-only) arrays. */
    public VrfCert {
      output = output.clone();
      proof = proof.clone();
    }
  }

  /**
   * Assemble a Conway block body from transactions: the bodies and witness sets become parallel
   * arrays (in order), the auxiliary data a map keyed by transaction index (ascending, hence
   * canonical — only for transactions that carry aux), and the phase-2-invalid transactions an
   * array of their indices. An empty list yields the empty body ({@code [] [] {} []}).
   */
  public static BlockBody body(List<RawTx> txs) {
    // PERF-ALLOC-4-1: size every segment writer exactly (heads + spliced bytes) so none resizes.
    int n = txs.size();
    int withAux = 0;
    int invalidCount = 0;
    long bodiesBytes = 0;
    long witnessBytes = 0;
    long auxBytes = 0;
    long invalidBytes = 0;
    for (int i = 0; i < n; i++) {
      RawTx tx = txs.get(i);
      bodiesBytes += tx.body().length;
      witnessBytes += tx.witnessSet().length;
      if (tx.auxiliaryData() != null) {
        withAux++;
        auxBytes += (long) cborHeadBytes(i) + tx.auxiliaryData().length;
      }
      if (!tx.valid()) {
        invalidCount++;
        invalidBytes += cborHeadBytes(i);
      }
    }
    CborWriter bodies =
        new CborWriter(capacity((long) cborHeadBytes(n) + bodiesBytes)).writeArrayHeader(n);
    CborWriter witnessSets =
        new CborWriter(capacity((long) cborHeadBytes(n) + witnessBytes)).writeArrayHeader(n);
    CborWriter auxiliary =
        new CborWriter(capacity((long) cborHeadBytes(withAux) + auxBytes)).writeMapHeader(withAux);
    CborWriter invalid =
        new CborWriter(capacity((long) cborHeadBytes(invalidCount) + invalidBytes))
            .writeArrayHeader(invalidCount);
    for (int i = 0; i < txs.size(); i++) {
      RawTx tx = txs.get(i);
      bodies.writeEncoded(tx.body());
      witnessSets.writeEncoded(tx.witnessSet());
      if (tx.auxiliaryData() != null) {
        auxiliary.writeUInt(i).writeEncoded(tx.auxiliaryData());
      }
      if (!tx.valid()) {
        invalid.writeUInt(i);
      }
    }
    return new BlockBody(
        bodies.toByteArray(),
        witnessSets.toByteArray(),
        auxiliary.toByteArray(),
        invalid.toByteArray());
  }

  /**
   * The canonical shortest-form CBOR head length of a non-negative {@code int} (array/map headers
   * and {@code writeUInt} indexes in {@link #body} all encode this way): 1, 2, 3 or 5 bytes.
   */
  static int cborHeadBytes(int v) {
    return v < 24 ? 1 : v < 0x100 ? 2 : v < 0x10000 ? 3 : 5;
  }

  /** A writer capacity as an {@code int}, saturating past {@code 2^31 - 1} (never in practice). */
  private static int capacity(long bytes) {
    return (int) Math.min(Integer.MAX_VALUE, bytes);
  }

  /**
   * Evaluate the slot's VRF: prove over {@code Blake2b256(word64BE(slot) ‖ epochNonce)} and derive
   * the output. Deterministic.
   */
  public static VrfCert evaluateVrf(long slot, byte[] epochNonce, byte[] vrfSecretKey) {
    byte[] input = LeaderElection.vrfInput(slot, epochNonce);
    byte[] proof = Vrf.prove(vrfSecretKey, input);
    // A proof this node just produced always has an output; upstream's evalVRF errors the same way
    // ("Invalid Proof", cardano-crypto-praos Cardano/Crypto/VRF/Praos.hs:554) if it ever does not.
    byte[] output =
        Vrf.proofToHash(proof)
            .orElseThrow(() -> new IllegalStateException("VRF output of a fresh proof: invalid"));
    return new VrfCert(output, proof);
  }

  /**
   * Whether {@code cert} wins the slot for a pool of relative stake {@code sigma} at coefficient
   * {@code f}.
   */
  public static boolean isLeader(VrfCert cert, Ratio sigma, Ratio f) {
    return LeaderElection.isLeader(LeaderElection.leaderValue(cert.output()), sigma, f);
  }

  /**
   * A leadership decision together with the slot's {@link VrfCert} it was decided from — so a
   * caller that already paid the (native, ~0.7 ms) VRF prove to decide leadership can <b>keep</b>
   * the cert instead of discarding it. The forge needs exactly this cert for the header, so a
   * precomputed schedule can hand its already-proved cert back to the forge rather than have {@link
   * ForgeLoop#forgeSlot} re-prove the identical VRF on the announce-critical path.
   */
  public record LeaderCheck(boolean led, VrfCert cert) {}

  /**
   * As {@link #leadsSlot} but also returns the slot's {@link VrfCert} the decision was made from.
   * The verdict is <em>identical</em> to {@code leadsSlot}; the extra return is the cert {@link
   * #evaluateVrf} produced, which the forge needs verbatim for the header. Lets the per-epoch
   * leadership schedule ({@code LeadershipSchedule}) retain the cert it proved while deciding
   * leadership so the elected pool's forge reuses it (see {@link ForgeLoop.LeaderVrfCache}) instead
   * of re-proving the same VRF — the schedule and the forge share η/slot/key, so the cert is
   * byte-identical either way.
   */
  public static LeaderCheck evaluateLeadership(
      long slot, byte[] epochNonce, byte[] vrfSecretKey, Ratio sigma, Ratio f) {
    VrfCert cert = evaluateVrf(slot, epochNonce, vrfSecretKey);
    return new LeaderCheck(isLeader(cert, sigma, f), cert);
  }

  /**
   * Whether the pool holding {@code vrfSecretKey} leads {@code slot} under epoch nonce η, relative
   * stake {@code sigma} and active-slot coefficient {@code f} — the <em>exact</em> leadership
   * predicate {@link ForgeLoop#forgeSlot} decides with (it computes the same {@link #evaluateVrf}
   * cert, then the same {@link #isLeader}). Composed as a single call so the decision can be
   * evaluated <b>off the forge path</b> — precomputing a per-epoch leadership schedule ({@code
   * LeadershipSchedule}) that the producer consults each slot instead of re-running every pool's
   * VRF leader check on every slot (#75/#104). Because it reuses these two functions verbatim, the
   * schedule's verdict is bit-identical to the live one for the same η/σ/slot; {@code
   * LeadershipScheduleTest} pins that equivalence, and {@code BlockForgeTest} pins that this
   * composition equals the raw {@code isLeader(evaluateVrf(...))} forgeSlot uses.
   *
   * <p>Deterministic (the slot VRF is): the same inputs always yield the same verdict, which is
   * what makes an ahead-of-time schedule safe. Delegates to {@link #evaluateLeadership} so the two
   * cannot drift.
   */
  public static boolean leadsSlot(
      long slot, byte[] epochNonce, byte[] vrfSecretKey, Ratio sigma, Ratio f) {
    return evaluateLeadership(slot, epochNonce, vrfSecretKey, sigma, f).led();
  }

  /** Encode the 10-field Conway {@code header_body} — the bytes the KES key signs. */
  public static byte[] headerBody(
      long blockNumber,
      long slot,
      byte[] prevHash,
      byte[] issuerVkey,
      byte[] vrfVkey,
      VrfCert vrf,
      long blockBodySize,
      byte[] blockBodyHash,
      OperationalCert opcert,
      int protocolMajor,
      int protocolMinor) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(10);
    writeHeaderBodyPrefix(
        w,
        blockNumber,
        slot,
        prevHash,
        issuerVkey,
        vrfVkey,
        vrf,
        blockBodySize,
        blockBodyHash,
        opcert,
        protocolMajor,
        protocolMinor);
    return w.toByteArray();
  }

  /**
   * Encode the <b>12-field</b> Dijkstra Leios {@code header_body} (task #167 / LX1) — the 10 Conway
   * fields plus the two trailing Leios-extension fields introduced by cardano-ledger #5889 +
   * ouroboros-consensus #2102:
   *
   * <pre>
   *   … , protocol_version=[major, minor]
   *     , leios_certified     : bool
   *     , leios_announcement  : [announced_eb(hash32), announced_eb_size(uint32)] / nil
   * </pre>
   *
   * <p>These bytes are what the KES key signs, so a 12-field header hashes differently from the
   * 10-field one — an upgraded network node <em>rejects</em> a 10-field forge, and bean cannot
   * forge a 12-field header a still-10-field node would accept. This encoder is therefore selected
   * by the {@code --leios-header-mode} gate ({@link ForgeLoop#setLeiosHeaderMode}, #168): in {@code
   * auto} the {@link LeiosHeaderFormatDetector} switches to it only once the network has
   * definitively adopted the new format; {@code v1}/{@code v2} force it. Byte-exact against the
   * #2102 {@code Header_Dijkstra} golden.
   *
   * <p>{@code leiosAnnouncement} is the <b>raw CBOR</b> of a present {@code [announced_eb, size]}
   * array, or {@code empty} for the {@code / nil} arm — spliced verbatim (no re-encode), matching
   * {@code encodeNullStrictMaybe encodeEbAnnouncement} upstream. bean's no-EB, non-certifying RBs
   * pass {@code leiosCertified = false} and {@code Optional.empty()} (⇒ trailing {@code 0xf4
   * 0xf6}).
   */
  public static byte[] headerBodyV2(
      long blockNumber,
      long slot,
      byte[] prevHash,
      byte[] issuerVkey,
      byte[] vrfVkey,
      VrfCert vrf,
      long blockBodySize,
      byte[] blockBodyHash,
      OperationalCert opcert,
      int protocolMajor,
      int protocolMinor,
      boolean leiosCertified,
      java.util.Optional<byte[]> leiosAnnouncement) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(12);
    writeHeaderBodyPrefix(
        w,
        blockNumber,
        slot,
        prevHash,
        issuerVkey,
        vrfVkey,
        vrf,
        blockBodySize,
        blockBodyHash,
        opcert,
        protocolMajor,
        protocolMinor);
    // leios_certified (bool) then leios_announcement ([announced_eb, size] / nil).
    w.writeBool(leiosCertified);
    if (leiosAnnouncement.isEmpty()) {
      w.writeNull(); // the / nil arm — bean's no-EB RBs
    } else {
      w.writeEncoded(leiosAnnouncement.get()); // present announcement, verbatim
    }
    return w.toByteArray();
  }

  /**
   * Write the 10 shared {@code header_body} fields (block_no … protocol_version) into {@code w}
   * after its array header has been written. Shared by {@link #headerBody} (10-field) and {@link
   * #headerBodyV2} (12-field), so the two encoders can never drift on the common prefix.
   */
  private static void writeHeaderBodyPrefix(
      CborWriter w,
      long blockNumber,
      long slot,
      byte[] prevHash,
      byte[] issuerVkey,
      byte[] vrfVkey,
      VrfCert vrf,
      long blockBodySize,
      byte[] blockBodyHash,
      OperationalCert opcert,
      int protocolMajor,
      int protocolMinor) {
    w.writeUInt(blockNumber);
    w.writeUInt(slot);
    if (prevHash == null || prevHash.length == 0) {
      w.writeNull(); // genesis predecessor
    } else {
      w.writeBytes(prevHash);
    }
    w.writeBytes(issuerVkey);
    w.writeBytes(vrfVkey);
    w.writeArrayHeader(2).writeBytes(vrf.output()).writeBytes(vrf.proof()); // vrf_cert
    w.writeUInt(blockBodySize);
    w.writeBytes(blockBodyHash);
    w.writeArrayHeader(4) // operational_cert
        .writeBytes(opcert.hotKesVKey())
        .writeUInt(opcert.counter())
        .writeUInt(opcert.kesPeriod())
        .writeBytes(opcert.coldSignature());
    w.writeArrayHeader(2).writeUInt(protocolMajor).writeUInt(protocolMinor); // [protocol_version]
  }

  /**
   * Forge the header: KES-sign the {@code headerBody} and assemble {@code [header_body,
   * kes_signature]}.
   */
  public static byte[] forgeHeader(byte[] headerBody, Sum6Kes.SignKey kesKey, int kesPeriod) {
    byte[] kesSignature = Sum6Kes.sign(kesKey, kesPeriod, headerBody);
    return new CborWriter()
        .writeArrayHeader(2)
        .writeEncoded(headerBody)
        .writeBytes(kesSignature)
        .toByteArray();
  }

  /**
   * The Conway block body hash ({@code hashAlonzoTxSeq}): {@code Blake2b256} over the concatenation
   * of the four body segments' hashes (each segment's CBOR hashed with Blake2b256). This is the
   * {@code block_body_hash} the header commits to. Each argument is the CBOR of a body segment.
   */
  public static byte[] bodyHash(
      byte[] txBodies, byte[] txWitnessSets, byte[] auxiliaryData, byte[] invalidTransactions) {
    byte[] parts =
        concat(
            Blake2b.hash256(txBodies),
            Blake2b.hash256(txWitnessSets),
            Blake2b.hash256(auxiliaryData),
            Blake2b.hash256(invalidTransactions));
    return Blake2b.hash256(parts);
  }

  /** {@link #bodyHash(byte[], byte[], byte[], byte[])} over an assembled {@link BlockBody}. */
  public static byte[] bodyHash(BlockBody body) {
    return bodyHash(
        body.transactionBodies(),
        body.transactionWitnessSets(),
        body.auxiliaryDataSet(),
        body.invalidTransactions());
  }

  /**
   * Assemble the full Conway block: {@code [header, transaction_bodies, transaction_witness_sets,
   * auxiliary_data_set, invalid_transactions]} (each body segment spliced in verbatim). The header
   * must already commit to these segments' {@link #bodyHash} and total size.
   */
  public static byte[] assembleBlock(
      byte[] header,
      byte[] txBodies,
      byte[] txWitnessSets,
      byte[] auxiliaryData,
      byte[] invalidTransactions) {
    return new CborWriter(
            1
                + header.length
                + txBodies.length
                + txWitnessSets.length
                + auxiliaryData.length
                + invalidTransactions.length)
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeEncoded(txBodies)
        .writeEncoded(txWitnessSets)
        .writeEncoded(auxiliaryData)
        .writeEncoded(invalidTransactions)
        .toByteArray();
  }

  /** {@link #assembleBlock(byte[], byte[], byte[], byte[], byte[])} with an assembled body. */
  public static byte[] assembleBlock(byte[] header, BlockBody body) {
    return assembleBlock(
        header,
        body.transactionBodies(),
        body.transactionWitnessSets(),
        body.auxiliaryDataSet(),
        body.invalidTransactions());
  }

  private static byte[] concat(byte[]... parts) {
    int total = 0;
    for (byte[] p : parts) {
      total += p.length;
    }
    byte[] out = new byte[total];
    int offset = 0;
    for (byte[] p : parts) {
      System.arraycopy(p, 0, out, offset, p.length);
      offset += p.length;
    }
    return out;
  }
}
