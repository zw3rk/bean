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
package com.zw3rk.bean.index.cnt;

import java.util.Arrays;
import java.util.Objects;
import java.util.OptionalInt;

/**
 * CIP-67 asset-name label format (ADR-0011, Tier&nbsp;1.5 CNT). A labelled asset name begins with a
 * 4-byte prefix {@code [ 0000 | label(16) | crc8(label)(8) | 0000 ]}: four zero bits, the 16-bit
 * label number, an 8-bit CRC-8 (polynomial {@code 0x07}, init 0) over the two label bytes, then four
 * zero bits. The labels carry CIP-68 roles ({@link #LABEL_REFERENCE_NFT 100} reference NFT, {@link
 * #LABEL_NFT 222} NFT, {@link #LABEL_FUNGIBLE 333} fungible, {@link #LABEL_RFT 444} rich-FT). The
 * prefix hexes are <b>computed</b> from the CRC, never hard-coded (a tabled value could rot).
 *
 * @see <a href="https://cips.cardano.org/cip/CIP-67">CIP-67</a>
 */
public final class Cip67 {

  /** CIP-68 reference-NFT label (metadata lives at this token's UTxO datum). */
  public static final int LABEL_REFERENCE_NFT = 100;
  /** CIP-68 non-fungible user-token label. */
  public static final int LABEL_NFT = 222;
  /** CIP-68 fungible user-token label. */
  public static final int LABEL_FUNGIBLE = 333;
  /** CIP-68 rich-fungible user-token label. */
  public static final int LABEL_RFT = 444;

  private static final int PREFIX_LEN = 4;
  private static final int MAX_LABEL = 0xFFFF;
  private static final int CRC8_POLY = 0x07;

  private Cip67() {}

  /** CRC-8 (poly {@code 0x07}, init 0, no reflect/xorout) — the CIP-67 label checksum. */
  public static int crc8(byte[] data) {
    int crc = 0;
    for (byte b : data) {
      crc ^= (b & 0xFF);
      for (int i = 0; i < 8; i++) {
        crc = ((crc & 0x80) != 0) ? ((crc << 1) ^ CRC8_POLY) & 0xFF : (crc << 1) & 0xFF;
      }
    }
    return crc & 0xFF;
  }

  /** The 4-byte CIP-67 prefix for {@code label} (0–65535). */
  public static byte[] prefix(int label) {
    if (label < 0 || label > MAX_LABEL) {
      throw new IllegalArgumentException("CIP-67 label must be 0..65535, got " + label);
    }
    byte[] labelBytes = {(byte) (label >>> 8), (byte) label};
    int checksum = crc8(labelBytes);
    int packed = (label << 12) | (checksum << 4); // [0000 | label(16) | crc(8) | 0000]
    return new byte[] {
      (byte) (packed >>> 24), (byte) (packed >>> 16), (byte) (packed >>> 8), (byte) packed
    };
  }

  /** Prepend the CIP-67 prefix for {@code label} to {@code name} (the shared inner asset name). */
  public static byte[] withLabel(int label, byte[] name) {
    Objects.requireNonNull(name, "name");
    byte[] prefix = prefix(label);
    byte[] out = new byte[PREFIX_LEN + name.length];
    System.arraycopy(prefix, 0, out, 0, PREFIX_LEN);
    System.arraycopy(name, 0, out, PREFIX_LEN, name.length);
    return out;
  }

  /**
   * The CIP-67 label of {@code assetName} if it carries a well-formed prefix (padding nibbles zero
   * and the CRC-8 checks out), else empty — an unlabelled (plain) asset name.
   */
  public static OptionalInt labelOf(byte[] assetName) {
    Objects.requireNonNull(assetName, "assetName");
    if (assetName.length < PREFIX_LEN) {
      return OptionalInt.empty();
    }
    int packed =
        ((assetName[0] & 0xFF) << 24)
            | ((assetName[1] & 0xFF) << 16)
            | ((assetName[2] & 0xFF) << 8)
            | (assetName[3] & 0xFF);
    if ((packed & 0xF000_0000) != 0 || (packed & 0x0000_000F) != 0) {
      return OptionalInt.empty(); // padding nibbles must be zero
    }
    int label = (packed >>> 12) & 0xFFFF;
    int checksum = (packed >>> 4) & 0xFF;
    int expected = crc8(new byte[] {(byte) (label >>> 8), (byte) label});
    return checksum == expected ? OptionalInt.of(label) : OptionalInt.empty();
  }

  /** True iff the asset name is a CIP-67-labelled name. */
  public static boolean isLabelled(byte[] assetName) {
    return labelOf(assetName).isPresent();
  }

  /** The inner asset name with the 4-byte label prefix stripped; requires a labelled name. */
  public static byte[] nameWithoutLabel(byte[] assetName) {
    if (labelOf(assetName).isEmpty()) {
      throw new IllegalArgumentException("asset name is not CIP-67 labelled");
    }
    return Arrays.copyOfRange(assetName, PREFIX_LEN, assetName.length);
  }
}
