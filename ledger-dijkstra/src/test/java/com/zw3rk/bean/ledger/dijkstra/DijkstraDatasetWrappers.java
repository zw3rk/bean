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
package com.zw3rk.bean.ledger.dijkstra;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.TxEnvelope;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;

/**
 * The hand-built CBOR the Dijkstra dataset mappings embed a sample in (CBD rule 7): the smallest
 * transaction that reaches the production decoder of a rule. Every byte here is written out by this
 * class; none is taken from the dataset.
 *
 * <p>The minimal body is {@code {0: [], 1: [], 2: 0}} (no inputs, no outputs, fee 0), the minimal
 * witness set is {@code {}} and the minimal auxiliary slot is {@code nil}. A sample takes the place
 * of exactly one value of that skeleton, and the whole is a {@code [body, witness_set,
 * auxiliary_data / nil]} transaction, so it enters production through the same envelope gate a wire
 * transaction does ({@code TxEnvelope.read}, decoder version 12).
 */
final class DijkstraDatasetWrappers {

  private DijkstraDatasetWrappers() {}

  static final byte[] NIL = {(byte) 0xf6};
  static final byte[] EMPTY_MAP = {(byte) 0xa0};
  static final byte[] EMPTY_ARRAY = {(byte) 0x80};

  /** A 28-byte hash (key hash / script hash / pool id), written here, not taken from a sample. */
  static final byte[] H28 = fill(28, 0x2c);

  /** A 32-byte hash (transaction id / VRF key hash / data hash). */
  static final byte[] H32 = fill(32, 0x32);

  /** A 29-byte reward account or Shelley enterprise address: header byte then a 28-byte hash. */
  static final byte[] H29 = concat(new byte[] {(byte) 0xe0}, H28);

  /**
   * An output address the output decoder reads (enterprise, key payment credential, header 0x60):
   * {@link #H29} is a reward account (header 0xe0), which upstream's address decoder refuses in an
   * output.
   */
  static final byte[] ADDR29 = concat(new byte[] {0x60}, H28);

  static byte[] fill(int length, int value) {
    byte[] b = new byte[length];
    Arrays.fill(b, (byte) value);
    return b;
  }

  static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.writeBytes(p);
    }
    return out.toByteArray();
  }

  /** A CBOR head: major type {@code major}, argument {@code n} in its shortest form. */
  static byte[] head(int major, long n) {
    int m = major << 5;
    if (n < 24) {
      return new byte[] {(byte) (m | n)};
    }
    if (n < 0x100) {
      return new byte[] {(byte) (m | 24), (byte) n};
    }
    if (n < 0x10000) {
      return new byte[] {(byte) (m | 25), (byte) (n >> 8), (byte) n};
    }
    return new byte[] {
      (byte) (m | 26), (byte) (n >> 24), (byte) (n >> 16), (byte) (n >> 8), (byte) n
    };
  }

  static byte[] uint(long n) {
    return head(0, n);
  }

  static byte[] bstr(byte[] bytes) {
    return concat(head(2, bytes.length), bytes);
  }

  static byte[] text(String s) {
    byte[] utf8 = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    return concat(head(3, utf8.length), utf8);
  }

  /** A definite array of the given encoded items. */
  static byte[] arr(byte[]... items) {
    return concat(head(4, items.length), concat(items));
  }

  /** A definite map of the given encoded key, value, key, value, ... items. */
  static byte[] map(byte[]... keyValues) {
    return concat(head(5, keyValues.length / 2), concat(keyValues));
  }

  /** {@code #6.24(bytes .cbor item)}, the wrapper of an inline datum and of a script reference. */
  static byte[] cborInCbor(byte[] item) {
    return concat(new byte[] {(byte) 0xd8, 0x18}, bstr(item));
  }

  /** {@code credential = [0, addr_keyhash]}. */
  static byte[] keyHashCredential() {
    return arr(uint(0), bstr(H28));
  }

  /** {@code anchor = [url, hash32]}. */
  static byte[] anchor() {
    return arr(text("a"), bstr(H32));
  }

  /** {@code {0: [], 1: [], 2: 0}}, the skeleton every wrapper starts from. */
  static byte[] body() {
    return map(uint(0), EMPTY_ARRAY, uint(1), EMPTY_ARRAY, uint(2), uint(0));
  }

  /** The skeleton with one more entry, {@code key: value}. */
  static byte[] bodyWith(long key, byte[] value) {
    return concat(
        head(5, 4), uint(0), EMPTY_ARRAY, uint(1), EMPTY_ARRAY, uint(2), uint(0), uint(key), value);
  }

  /** The skeleton with {@code inputs} (key 0) replaced by {@code [input]}. */
  static byte[] bodyWithInput(byte[] input) {
    return map(uint(0), arr(input), uint(1), EMPTY_ARRAY, uint(2), uint(0));
  }

  /** The skeleton with {@code outputs} (key 1) replaced by {@code [output]}. */
  static byte[] bodyWithOutput(byte[] output) {
    return map(uint(0), EMPTY_ARRAY, uint(1), arr(output), uint(2), uint(0));
  }

  /**
   * {@code [body, witness_set, auxiliary_data / nil]}, through production's own envelope writer.
   */
  static byte[] tx(byte[] body, byte[] witnessSet, byte[] auxiliaryData) {
    return TxEnvelope.dijkstra(body, witnessSet, auxiliaryData);
  }

  static byte[] txWithBody(byte[] body) {
    return tx(body, EMPTY_MAP, null);
  }

  static byte[] txWithWitnessSet(byte[] witnessSet) {
    return tx(body(), witnessSet, null);
  }

  static byte[] txWithAuxiliaryData(byte[] auxiliaryData) {
    return tx(body(), EMPTY_MAP, auxiliaryData);
  }

  /** A babbage-form output {@code {0: address, 1: coin 0, extraKey: extra}}. */
  static byte[] outputWith(long extraKey, byte[] extra) {
    return map(uint(0), bstr(ADDR29), uint(1), uint(0), uint(extraKey), extra);
  }

  /** A pool registration certificate whose {@code relays} is {@code [relay]}. */
  static byte[] poolRegistrationWithRelay(byte[] relay) {
    return poolRegistrationWithField(8, arr(relay));
  }

  /** A 10-field pool registration certificate (tag 3) with field {@code index} replaced. */
  static byte[] poolRegistrationWithField(int index, byte[] value) {
    byte[][] fields = {
      uint(3),
      bstr(H28), // operator
      bstr(H32), // vrf_keyhash
      uint(0), // pledge
      uint(0), // cost
      new byte[] {(byte) 0xd8, 0x1e, (byte) 0x82, 0x00, 0x01}, // margin #6.30([0, 1])
      bstr(H29), // reward_account
      EMPTY_ARRAY, // pool_owners
      EMPTY_ARRAY, // relays
      NIL // pool_metadata
    };
    fields[index] = value;
    return arr(fields);
  }

  /** A 12-field Dijkstra header with {@code header_body} field {@code index} replaced. */
  static byte[] headerWithBodyField(int index, byte[] value) {
    byte[][] fields = {
      uint(1), // block_number
      uint(2), // slot
      NIL, // prev_hash
      bstr(H32), // issuer_vkey
      bstr(H32), // vrf_vkey
      arr(bstr(fill(64, 0x43)), bstr(fill(80, 0x44))), // vrf_cert
      uint(1), // block_body_size
      bstr(H32), // block_body_hash
      arr(bstr(H32), uint(0), uint(0), bstr(fill(64, 0x47))), // operational_cert
      arr(uint(12), uint(0)), // protocol_version
      new byte[] {(byte) 0xf4}, // block_body_contains_leios_cert = false
      NIL // eb_announcement
    };
    fields[index] = value;
    return arr(arr(fields), bstr(fill(448, 0x4b)));
  }

  /** A 12-field Dijkstra header with {@code operational_cert} field {@code index} replaced. */
  static byte[] headerWithOcertField(int index, byte[] value) {
    byte[][] ocert = {bstr(H32), uint(0), uint(0), bstr(fill(64, 0x47))};
    ocert[index] = value;
    return headerWithBodyField(8, arr(ocert));
  }

  /** A parameter-change {@code gov_action} carrying {@code update}. */
  static byte[] parameterChange(byte[] update) {
    return arr(uint(0), NIL, update, NIL);
  }

  /** A {@code proposal_procedure} carrying {@code govAction}. */
  static byte[] proposalProcedure(byte[] govAction) {
    return arr(uint(0), bstr(H29), govAction, anchor());
  }

  /**
   * The wrapper, not bean, refused the sample: it is not exactly one CBOR item. Deliberately NOT a
   * declared rejection type, so a sample the wrapper decides is reported as CRASH and investigated
   * instead of counting as an agreement with the Haskell decoder while the production decoder
   * (which may accept the same bytes, for example {@code ConwayOutputCodec.decodeReferenceScript}
   * contains any {@code RuntimeException}) never saw it.
   */
  static final class WrapperRefusal extends RuntimeException {
    private static final long serialVersionUID = 1L;

    WrapperRefusal(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * Check that {@code sample} is exactly one CBOR item: a sample is one complete item, and a
   * wrapper that embeds it cannot see bytes after it. A failure is a {@link WrapperRefusal}, never
   * a declared rejection type.
   */
  static byte[] oneItem(byte[] sample) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(sample));
      r.skipValue();
      if (r.hasRemaining()) {
        throw new WrapperRefusal("bytes after the sample item", null);
      }
      return sample;
    } catch (WrapperRefusal e) {
      throw e;
    } catch (Exception e) {
      throw new WrapperRefusal("the sample is not one well-formed item", e);
    }
  }
}
