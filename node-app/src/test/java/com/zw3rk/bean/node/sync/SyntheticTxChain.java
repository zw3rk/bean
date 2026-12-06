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
package com.zw3rk.bean.node.sync;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Test-only builder for hand-built blocks that carry <b>transactions</b>: a Praos-family block
 * (Babbage arm 6 or Conway arm 7) whose header commits to its body, with transactions signed by
 * real Ed25519 keys, and a Byron main block with Byron transactions. The import store's ledger
 * rules (inputs exist, value conserved, the spent output's key signed) are driven with these.
 *
 * <p>Complements {@link SyntheticConwayChain} and {@link SyntheticByronChain}, whose blocks carry
 * no transaction.
 */
public final class SyntheticTxChain {

  private SyntheticTxChain() {}

  public static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);

  /** The previous hash of a Shelley-family chain's first block: the genesis marker. */
  public static final byte[] GENESIS_MARKER = new byte[0];

  /** A signing key of the test chain; {@code n} picks one of 255 deterministic keys. */
  public record Key(byte[] secret, byte[] vkey) {
    public static Key of(int n) {
      byte[] secret = SyntheticConwayChain.filled(32, n);
      return new Key(secret, Ed25519.derivePublicKey(secret));
    }

    /** The key hash a payment credential names: {@code Blake2b-224(vkey)}. */
    public byte[] hash() {
      return Blake2b.hash224(vkey);
    }

    /** The enterprise address of this key on a test network (header byte {@code 0x60}). */
    public byte[] address() {
      byte[] address = new byte[29];
      address[0] = 0x60;
      System.arraycopy(hash(), 0, address, 1, 28);
      return address;
    }
  }

  /** A spent output reference. */
  public record In(byte[] txId, long index) {}

  /** A produced output: an address and its lovelace. */
  public record Out(byte[] address, long coin) {}

  /** A transaction as it sits in a block: its body and its witness set. */
  public record Tx(byte[] body, byte[] witnessSet) {
    public byte[] id() {
      return ConwayTx.txId(body);
    }
  }

  /** A body {@code {0: inputs, 1: outputs, 2: fee}}. */
  public static byte[] body(List<In> inputs, List<Out> outputs, long fee) {
    return body(inputs, outputs, fee, Map.of());
  }

  /**
   * A body {@code {0: inputs, 1: outputs, 2: fee, ...}} with further fields, each given as its key
   * and its encoded value (for example {@code 4} certificates, {@code 5} withdrawals).
   */
  public static byte[] body(
      List<In> inputs, List<Out> outputs, long fee, Map<Integer, byte[]> furtherFields) {
    CborWriter ins = new CborWriter().writeArrayHeader(inputs.size());
    for (In in : inputs) {
      ins.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    CborWriter outs = new CborWriter().writeArrayHeader(outputs.size());
    for (Out out : outputs) {
      outs.writeArrayHeader(2).writeBytes(out.address()).writeUInt(out.coin());
    }
    TreeMap<Integer, byte[]> fields = new TreeMap<>(furtherFields);
    fields.put(0, ins.toByteArray());
    fields.put(1, outs.toByteArray());
    fields.put(2, new CborWriter().writeUInt(fee).toByteArray());
    CborWriter body = new CborWriter().writeMapHeader(fields.size());
    for (Map.Entry<Integer, byte[]> field : fields.entrySet()) {
      body.writeUInt(field.getKey()).writeEncoded(field.getValue());
    }
    return body.toByteArray();
  }

  /** The encoded list of inputs a body field carries (for example {@code 13}, collateral). */
  public static byte[] inputList(In... inputs) {
    CborWriter w = new CborWriter().writeArrayHeader(inputs.length);
    for (In in : inputs) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    return w.toByteArray();
  }

  /** The encoded output a body field carries (for example {@code 16}, the collateral return). */
  public static byte[] output(Out out) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeBytes(out.address())
        .writeUInt(out.coin())
        .toByteArray();
  }

  /** {@code body} with one vkey witness per signer; no signer gives the empty witness set. */
  public static Tx signed(byte[] body, Key... signers) {
    if (signers.length == 0) {
      return new Tx(body, new CborWriter().writeMapHeader(0).toByteArray());
    }
    byte[] txId = ConwayTx.txId(body);
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(0).writeArrayHeader(signers.length);
    for (Key signer : signers) {
      w.writeArrayHeader(2)
          .writeBytes(signer.vkey())
          .writeBytes(Ed25519.sign(signer.secret(), txId));
    }
    return new Tx(body, w.toByteArray());
  }

  /**
   * An era-tagged Praos-family block {@code [arm, [header, bodies, witnessSets, {}, []]]} carrying
   * {@code txs}, all valid. The header commits to the body: {@code Blake2b256} over the hashes of
   * the four segments (cardano-ledger {@code hashTxSeq}).
   *
   * @param arm 6 (Babbage) or 7 (Conway)
   */
  public static byte[] block(int arm, long blockNo, long slot, byte[] prevHash, Tx... txs) {
    return block(arm, blockNo, slot, prevHash, List.of(), txs);
  }

  /**
   * As {@link #block}, with the indices of the transactions whose scripts failed ({@code
   * invalid_transactions}): the ledger takes their collateral and none of their inputs.
   */
  public static byte[] block(
      int arm, long blockNo, long slot, byte[] prevHash, List<Integer> invalidTxs, Tx... txs) {
    CborWriter bodies = new CborWriter().writeArrayHeader(txs.length);
    CborWriter witnessSets = new CborWriter().writeArrayHeader(txs.length);
    for (Tx tx : txs) {
      bodies.writeEncoded(tx.body());
      witnessSets.writeEncoded(tx.witnessSet());
    }
    byte[] bodiesBytes = bodies.toByteArray();
    byte[] witnessBytes = witnessSets.toByteArray();
    byte[] aux = {(byte) 0xa0};
    CborWriter invalidList = new CborWriter().writeArrayHeader(invalidTxs.size());
    for (int index : invalidTxs) {
      invalidList.writeUInt(index);
    }
    byte[] invalid = invalidList.toByteArray();
    byte[] concat = new byte[4 * 32];
    byte[][] segments = {bodiesBytes, witnessBytes, aux, invalid};
    for (int i = 0; i < segments.length; i++) {
      System.arraycopy(Blake2b.hash256(segments[i]), 0, concat, i * 32, 32);
    }
    byte[] header =
        SyntheticConwayChain.header(
            blockNo, slot, prevHash, 0x30 + (int) blockNo, ISSUER, 3, Blake2b.hash256(concat));
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(arm)
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeEncoded(bodiesBytes)
        .writeEncoded(witnessBytes)
        .writeEncoded(aux)
        .writeEncoded(invalid)
        .toByteArray();
  }

  /** The header hash a successor's previous-hash field must carry. */
  public static byte[] hashOf(byte[] block) {
    return SyntheticConwayChain.hashOf(block);
  }

  // ------------------------------------------------------------------------------------ Byron

  /**
   * A Byron transaction {@code [[[0, #6.24([txId, index])]], [[address, coin]], {}]} spending one
   * output into one output. {@code addressCbor} is the encoded Byron address.
   */
  public static byte[] byronTx(byte[] spentTxId, long index, byte[] addressCbor, long coin) {
    byte[] outRef =
        new CborWriter().writeArrayHeader(2).writeBytes(spentTxId).writeUInt(index).toByteArray();
    return new CborWriter()
        .writeArrayHeader(3)
        .writeArrayHeader(1) // inputs
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeCborInCbor(outRef)
        .writeArrayHeader(1) // outputs
        .writeArrayHeader(2)
        .writeEncoded(addressCbor)
        .writeUInt(coin)
        .writeMapHeader(0) // attributes
        .toByteArray();
  }

  /** The id of a Byron transaction: {@code Blake2b256} of its bytes. */
  public static byte[] byronTxId(byte[] byronTx) {
    return Blake2b.hash256(byronTx);
  }

  /**
   * A Byron main block as {@link SyntheticByronChain#main} builds it, carrying {@code byronTxs},
   * each with an empty witness list (the import fold does not read Byron witnesses).
   */
  public static byte[] byronMain(
      long epoch, long slotInEpoch, byte[] prevHash, byte[]... byronTxs) {
    // The body first: its proof is what the header commits to (AD75). Each transaction pairs with
    // an empty witness list, 0x80.
    CborWriter body = new CborWriter().writeArrayHeader(4).writeArrayHeader(byronTxs.length);
    java.util.List<java.lang.foreign.MemorySegment> txItems = new java.util.ArrayList<>();
    java.io.ByteArrayOutputStream witnesses = new java.io.ByteArrayOutputStream();
    witnesses.write(0x9f);
    for (byte[] tx : byronTxs) {
      body.writeArrayHeader(2).writeEncoded(tx).writeArrayHeader(0);
      txItems.add(java.lang.foreign.MemorySegment.ofArray(tx));
      witnesses.write(0x80);
    }
    witnesses.write(0xff);
    byte[] zero = new CborWriter().writeUInt(0).toByteArray();
    body.writeUInt(0).writeUInt(0).writeUInt(0);
    byte[] proof =
        new CborWriter()
            .writeArrayHeader(4)
            .writeArrayHeader(3)
            .writeUInt(byronTxs.length)
            .writeBytes(ByronBodyProof.merkleRoot(txItems))
            .writeBytes(Blake2b.hash256(witnesses.toByteArray()))
            .writeBytes(SyntheticConwayChain.filled(32, 0x0B)) // ssc proof: never compared
            .writeBytes(Blake2b.hash256(zero))
            .writeBytes(Blake2b.hash256(zero))
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(3)
        .writeArrayHeader(5) // header
        .writeUInt(SyntheticByronChain.MAGIC)
        .writeBytes(prevHash)
        .writeEncoded(proof) // body proof
        .writeArrayHeader(4) // consensus data
        .writeArrayHeader(2)
        .writeUInt(epoch)
        .writeUInt(slotInEpoch)
        .writeBytes(SyntheticConwayChain.filled(64, 0x0C)) // issuer public key
        .writeArrayHeader(1)
        .writeUInt(1) // difficulty
        .writeBytes(SyntheticConwayChain.filled(64, 0x0D)) // signature
        .writeEncoded(SyntheticByronChain.mainExtraData()) // extra header data (ZD121)
        .writeEncoded(body.toByteArray())
        .writeArrayHeader(1)
        .writeMapHeader(0) // extra
        .toByteArray();
  }
}
