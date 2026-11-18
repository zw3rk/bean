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
package com.zw3rk.bean.testkit;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.List;

/**
 * issue#1 review N4: transactions that decode as Conway transactions but are <b>not</b>
 * transactions of the older era they are labelled with. Upstream's source-era decoder refuses each
 * under its label (a codec failure), so none may be relabelled and admitted as Conway.
 *
 * <p>Each one only differs from an ordinary tx of its era in the one construct named by {@code
 * label}; {@code why} cites the source-era decoder that refuses it (cardano-ledger {@code
 * a8202cd7f3} unless noted).
 */
public final class MislabelledEraTxs {

  private MislabelledEraTxs() {}

  /** A mislabelled tx: its arm, the standalone bytes, and why the arm's decoder refuses it. */
  public record Case(String label, int era, byte[] tx, String why) {}

  private static final byte[] TXIN_HASH = filled(32, 0x11);
  private static final byte[] POLICY = filled(28, 0x22);
  private static final byte[] KEY_HASH = filled(28, 0x33);

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static CborWriter inputs(CborWriter w) {
    return w.writeArrayHeader(1).writeArrayHeader(2).writeBytes(TXIN_HASH).writeUInt(0);
  }

  private static CborWriter plainOutputs(CborWriter w) {
    return w.writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(TestAddresses.enterprise(0))
        .writeUInt(1_000_000);
  }

  /** {@code [body, wits, aux]} (Shelley/Allegra/Mary) or {@code [body, wits, true, aux]}. */
  private static byte[] tx(byte[] body, byte[] wits, byte[] aux, boolean withFlag) {
    CborWriter w = new CborWriter().writeArrayHeader(withFlag ? 4 : 3).writeEncoded(body);
    w.writeEncoded(wits);
    if (withFlag) {
      w.writeBool(true);
    }
    return (aux == null ? w.writeNull() : w.writeEncoded(aux)).toByteArray();
  }

  private static final byte[] NO_WITS = new CborWriter().writeMapHeader(0).toByteArray();

  /** A Shelley body {0: in, 1: out, 2: fee, 3: ttl}, outputs from {@code outs}. */
  private static byte[] shelleyBody(byte[] outs) {
    CborWriter w = new CborWriter().writeMapHeader(4).writeUInt(0);
    inputs(w).writeUInt(1).writeEncoded(outs).writeUInt(2).writeUInt(170_000);
    return w.writeUInt(3).writeUInt(1_000).toByteArray();
  }

  private static byte[] plainOutputsBytes() {
    return plainOutputs(new CborWriter()).toByteArray();
  }

  /** Every case. */
  public static List<Case> all() {
    // Shelley with a multi-asset value [coin, {policy: {name: qty}}].
    byte[] multiAssetOuts =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(TestAddresses.enterprise(0))
            .writeArrayHeader(2)
            .writeUInt(1_000_000)
            .writeMapHeader(1)
            .writeBytes(POLICY)
            .writeMapHeader(1)
            .writeBytes(new byte[] {0x61})
            .writeUInt(1)
            .toByteArray();
    // Alonzo with a map-form (Babbage) output {0: addr, 1: coin}.
    byte[] mapOuts =
        new CborWriter()
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(TestAddresses.enterprise(0))
            .writeUInt(1)
            .writeUInt(1_000_000)
            .toByteArray();
    CborWriter alonzo = new CborWriter().writeMapHeader(3).writeUInt(0);
    inputs(alonzo).writeUInt(1).writeEncoded(mapOuts).writeUInt(2).writeUInt(170_000);
    // Babbage with a Conway certificate: reg_cert [7, credential, deposit].
    CborWriter cert = new CborWriter().writeMapHeader(4).writeUInt(0);
    inputs(cert).writeUInt(1).writeEncoded(plainOutputsBytes()).writeUInt(2).writeUInt(170_000);
    cert.writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(7)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(KEY_HASH)
        .writeUInt(2_000_000);
    // Babbage body with a Conway map-form redeemer container {[tag, index]: [data, ex_units]}.
    CborWriter plain = new CborWriter().writeMapHeader(3).writeUInt(0);
    inputs(plain).writeUInt(1).writeEncoded(plainOutputsBytes()).writeUInt(2).writeUInt(170_000);
    byte[] plainBody = plain.toByteArray();
    byte[] mapRedeemers =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(5)
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeUInt(1)
            .toByteArray();
    // Babbage with a tag-258 input set (the set tag exists from decoder version 9).
    CborWriter tagged = new CborWriter().writeMapHeader(3).writeUInt(0).writeTag(258);
    inputs(tagged).writeUInt(1).writeEncoded(plainOutputsBytes()).writeUInt(2).writeUInt(170_000);
    // Shelley with Alonzo-form auxiliary data #6.259({}).
    byte[] alonzoAux = new CborWriter().writeTag(259).writeMapHeader(0).toByteArray();
    // Shelley with an Allegra timelock native script [4, slot] (invalid_before).
    byte[] timelockWits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(4)
            .writeUInt(100)
            .toByteArray();
    return List.of(
        new Case(
            "shelley-multiasset",
            1,
            tx(shelleyBody(multiAssetOuts), NO_WITS, null, false),
            "Shelley's TxOut value is a Coin (Shelley/TxOut.hs:158)"),
        new Case(
            "alonzo-map-output",
            4,
            tx(alonzo.toByteArray(), NO_WITS, null, true),
            "Alonzo's TxOut is an array (Alonzo/TxOut.hs:390)"),
        new Case(
            "babbage-conway-cert",
            5,
            tx(cert.toByteArray(), NO_WITS, null, true),
            "the ShelleyTxCert decoder reads tags 0..6 (Shelley/TxCert.hs:478-487)"),
        new Case(
            "babbage-map-redeemers",
            5,
            tx(plainBody, mapRedeemers, null, true),
            "below version 9 redeemers are a list (Alonzo/TxWits.hs:552-567)"),
        new Case(
            "babbage-set-tag",
            5,
            tx(tagged.toByteArray(), NO_WITS, null, true),
            "decodeSet allows the 258 tag from version 9 (Binary/Decoding/Decoder.hs:942-951)"),
        new Case(
            "shelley-alonzo-aux",
            1,
            tx(shelleyBody(plainOutputsBytes()), NO_WITS, alonzoAux, false),
            "Shelley's auxiliary data is the metadata map (Shelley/TxAuxData.hs:67-86)"),
        new Case(
            "shelley-timelock",
            1,
            tx(shelleyBody(plainOutputsBytes()), timelockWits, null, false),
            "Shelley's native script is MultiSig, tags 0..3 (Shelley/Scripts.hs:267-278)"));
  }

  /** The case with {@code label}. */
  public static Case of(String label) {
    return all().stream().filter(c -> c.label().equals(label)).findFirst().orElseThrow();
  }
}
