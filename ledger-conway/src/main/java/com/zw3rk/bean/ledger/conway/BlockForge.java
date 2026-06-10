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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.crypto.Sum6Kes;
import java.util.List;

/**
 * Forges a Conway block header: decide slot leadership with the VRF, then assemble and KES-sign the
 * {@code header_body}. The block-producer's core, tying together the VRF ({@link SodiumVrf} /
 * {@link LeaderElection}), the operational certificate ({@link OperationalCert}) and the KES key
 * ({@link Sum6Kes}). (Placed with the Praos pieces in ledger-conway; a consensus module is the
 * eventual home. The mempool-fed block body and network diffusion are the surrounding forge loop.)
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

  /** A slot's VRF certificate: the 64-byte output and the 80-byte draft-03 proof. */
  public record VrfCert(byte[] output, byte[] proof) {}

  /**
   * A transaction ready for block inclusion, as the raw CBOR of its three parts plus its phase-2
   * validity flag. The forge splices these bytes verbatim — it never re-encodes — so a block body
   * is byte-exact regardless of how the transaction was decoded for validation. {@code
   * auxiliaryData} is {@code null} when the transaction carries none.
   */
  public record RawTx(byte[] body, byte[] witnessSet, byte[] auxiliaryData, boolean valid) {}

  /**
   * The four parallel segments of a Conway block body, each already CBOR-encoded: {@code
   * transaction_bodies} and {@code transaction_witness_sets} (arrays, one entry per transaction in
   * order), {@code auxiliary_data_set} (a map {@code index → aux} for the transactions that carry
   * aux) and {@code invalid_transactions} (the array of phase-2-invalid indices). These feed {@link
   * #bodyHash(BlockBody)} and {@link #assembleBlock(byte[], BlockBody)} directly.
   */
  public record BlockBody(
      byte[] transactionBodies,
      byte[] transactionWitnessSets,
      byte[] auxiliaryDataSet,
      byte[] invalidTransactions) {

    /** The total serialized size of the four segments — the header's {@code block_body_size}. */
    public long size() {
      return (long) transactionBodies.length
          + transactionWitnessSets.length
          + auxiliaryDataSet.length
          + invalidTransactions.length;
    }
  }

  /**
   * Assemble a Conway block body from transactions: the bodies and witness sets become parallel
   * arrays (in order), the auxiliary data a map keyed by transaction index (ascending, hence
   * canonical — only for transactions that carry aux), and the phase-2-invalid transactions an
   * array of their indices. An empty list yields the empty body ({@code [] [] {} []}).
   */
  public static BlockBody body(List<RawTx> txs) {
    CborWriter bodies = new CborWriter().writeArrayHeader(txs.size());
    CborWriter witnessSets = new CborWriter().writeArrayHeader(txs.size());
    int withAux = 0;
    int invalidCount = 0;
    for (RawTx tx : txs) {
      if (tx.auxiliaryData() != null) {
        withAux++;
      }
      if (!tx.valid()) {
        invalidCount++;
      }
    }
    CborWriter auxiliary = new CborWriter().writeMapHeader(withAux);
    CborWriter invalid = new CborWriter().writeArrayHeader(invalidCount);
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
   * Evaluate the slot's VRF: prove over {@code Blake2b256(word64BE(slot) ‖ epochNonce)} and derive
   * the output. Deterministic.
   */
  public static VrfCert evaluateVrf(long slot, byte[] epochNonce, byte[] vrfSecretKey) {
    byte[] input = LeaderElection.vrfInput(slot, epochNonce);
    byte[] proof = SodiumVrf.prove(vrfSecretKey, input);
    return new VrfCert(SodiumVrf.proofToHash(proof), proof);
  }

  /**
   * Whether {@code cert} wins the slot for a pool of relative stake {@code sigma} at coefficient
   * {@code f}.
   */
  public static boolean isLeader(VrfCert cert, Ratio sigma, Ratio f) {
    return LeaderElection.isLeader(LeaderElection.leaderValue(cert.output()), sigma, f);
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
    return w.toByteArray();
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
    return new CborWriter()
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
