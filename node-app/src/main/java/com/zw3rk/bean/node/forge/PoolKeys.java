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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A stake pool's signing material, loaded from cardano-node "TextEnvelope" files (the cardano-cli
 * {@code kes.skey} / {@code vrf.skey} / {@code vrf.vkey} / {@code opcert.cert} / {@code cold.vkey}
 * format), so cardano-bean can forge as a pool the ledger already knows. The byte-exact interop of
 * each format is what makes this work — see {@code Sum6Kes.deserialize} (the 608-byte SumKES key)
 * and the draft-03 VRF secret key (64 bytes, used as-is by {@code SodiumVrf}).
 *
 * <p>A TextEnvelope is JSON {@code {"type":…,"description":…,"cborHex":HEX}}; the {@code cborHex}
 * is a CBOR item — a byte string for the keys, and for {@code opcert.cert} the array {@code
 * [[hot_kes_vkey, counter, kes_period, cold_signature], cold_vkey]}. (We extract {@code cborHex}
 * with a regex rather than pull in a JSON dependency — rule 10 keeps runtime deps to crypto only.)
 */
public record PoolKeys(
    Sum6Kes.SignKey kes,
    byte[] vrfSecretKey,
    byte[] vrfVerificationKey,
    OperationalCert opcert,
    byte[] coldVerificationKey) {

  private static final Pattern CBOR_HEX = Pattern.compile("\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\"");

  /** Load the keys from a directory of cardano-cli pool key files. */
  public static PoolKeys loadFrom(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.deserialize(byteString(dir.resolve("kes.skey")));
    byte[] vrfSecretKey = byteString(dir.resolve("vrf.skey"));
    byte[] vrfVerificationKey = byteString(dir.resolve("vrf.vkey"));
    byte[] coldVerificationKey = byteString(dir.resolve("cold.vkey"));

    // opcert.cert = [[hot_kes_vkey, counter, kes_period, cold_signature], cold_vkey]
    CborReader r = new CborReader(MemorySegment.ofArray(cbor(dir.resolve("opcert.cert"))));
    r.readArrayHeader();
    r.readArrayHeader();
    byte[] hotKesVkey = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    long counter = r.readUInt();
    long kesPeriod = r.readUInt();
    byte[] coldSignature = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    OperationalCert opcert = new OperationalCert(hotKesVkey, counter, kesPeriod, coldSignature);

    return new PoolKeys(kes, vrfSecretKey, vrfVerificationKey, opcert, coldVerificationKey);
  }

  /** The CBOR bytes of a TextEnvelope's {@code cborHex}. */
  private static byte[] cbor(Path file) throws IOException {
    Matcher m = CBOR_HEX.matcher(Files.readString(file));
    if (!m.find()) {
      throw new IOException("no cborHex in TextEnvelope " + file);
    }
    return HexFormat.of().parseHex(m.group(1));
  }

  /** The contents of an envelope whose {@code cborHex} is a single CBOR byte string. */
  private static byte[] byteString(Path file) throws IOException {
    return new CborReader(MemorySegment.ofArray(cbor(file)))
        .readByteString()
        .toArray(ValueLayout.JAVA_BYTE);
  }
}
