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
package com.zw3rk.bean.wallet.core;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;

/**
 * Parses UTxO query results from the LocalStateQuery protocol. Extracts the txOut address alongside
 * coin value, so callers can map each UTxO back to its derivation path.
 */
public final class UtxoParser {

  private UtxoParser() {}

  private static final ValueLayout.OfByte BYTE = ValueLayout.JAVA_BYTE;

  /**
   * Parse a UTxO query result into a list of {@link CoinSelector.Utxo} entries.
   *
   * <p>The envelope is {@code [result]} where {@code result} is a map {@code { [txId, ix] => txOut
   * }}. Each txOut may be in post-Alonzo map-form ({@code {0: address, 1: amount, ...}}) or older
   * Shelley array-form ({@code [address, amount, datum?]}).
   */
  public static List<CoinSelector.Utxo> parseUtxos(byte[] result) {
    List<CoinSelector.Utxo> utxos = new ArrayList<>();
    if (result.length == 0) {
      return utxos;
    }
    CborReader r = new CborReader(MemorySegment.ofArray(result));
    r.readArrayHeader(); // QueryIfCurrent envelope [result]
    long n = r.readMapHeader();
    boolean indef = n < 0;
    for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
      r.readArrayHeader(); // [txId, ix]
      byte[] txId = r.readByteString().toArray(BYTE);
      int index = (int) r.readUInt();
      ParsedTxOut txOut = parseTxOut(r);
      utxos.add(new CoinSelector.Utxo(txId, index, txOut.lovelace(), 60, txOut.address()));
    }
    return utxos;
  }

  /**
   * Extract lovelace and address bytes from a txOut value. Handles the post-Alonzo map form ({@code
   * {0: address, 1: value, ...}}) and the legacy array form ({@code [address, value, ?
   * datum_hash]}) — reading exactly the elements present, so a 2-element legacy output (no datum)
   * is not over-read. In both forms {@code value} is a bare coin or {@code [coin, multiasset]}.
   */
  private static ParsedTxOut parseTxOut(CborReader r) {
    if (r.peekMajorType() == 5) {
      // Post-Alonzo map form: {0: address, 1: value, ...}
      long m = r.readMapHeader();
      boolean mindef = m < 0;
      long lovelace = 0;
      byte[] address = null;
      for (long j = 0; mindef ? !r.tryReadBreak() : j < m; j++) {
        long key = r.readUInt();
        if (key == 0) {
          address = r.readByteString().toArray(BYTE);
        } else if (key == 1) {
          lovelace = readCoin(r);
        } else {
          r.skipValue();
        }
      }
      return new ParsedTxOut(lovelace, address);
    }
    // Legacy array form: [address, value, ? datum_hash]. Use the array length so we skip the
    // optional datum_hash only when it is actually present.
    long n = r.readArrayHeader();
    byte[] address = r.readByteString().toArray(BYTE);
    long lovelace = readCoin(r);
    for (long k = 2; k < n; k++) {
      r.skipValue(); // optional datum_hash (and any trailing fields)
    }
    return new ParsedTxOut(lovelace, address);
  }

  /** A txOut value: either a bare coin (uint) or {@code [coin, multiasset]} — return the coin. */
  private static long readCoin(CborReader r) {
    if (r.peekMajorType() == 4) {
      r.readArrayHeader(); // [coin, multiasset]
      long coin = r.readUInt();
      r.skipValue(); // the multiasset map
      return coin;
    }
    return r.readUInt();
  }

  private record ParsedTxOut(long lovelace, byte[] address) {}
}
