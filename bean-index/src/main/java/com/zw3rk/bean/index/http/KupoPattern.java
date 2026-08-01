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
package com.zw3rk.bean.index.http;

import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.index.Pattern;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.kalxas.model.Credential;
import java.util.HexFormat;

/**
 * Parse Kupo's textual pattern grammar into a typed {@link Pattern} (ADR-0011, Kupo-compatible
 * surface): {@code *} (any), {@code output_index@transaction_id}, {@code
 * policy_id[.asset_name|.*]}, a credential pair {@code payment/delegation} (each hex or {@code *}),
 * and bech32 addresses ({@code addr1…}/{@code addr_test1…}/{@code stake1…}). Whole-address patterns
 * match on the raw address; a credential pair resolves to its payment credential (or stake, if
 * payment is wildcarded).
 */
public final class KupoPattern {

  private static final HexFormat HEX = HexFormat.of();

  private KupoPattern() {}

  public static Pattern parse(String pattern) {
    String p = pattern.strip();
    if (p.equals("*")) {
      return Pattern.any();
    }
    if (p.indexOf('@') >= 0) {
      String[] parts = p.split("@", 2);
      long index = Long.parseLong(parts[0]);
      return new Pattern.OutputReference(new OutputRef(HEX.parseHex(parts[1]), index));
    }
    if (p.indexOf('/') >= 0) {
      String[] parts = p.split("/", 2);
      if (!parts[0].equals("*")) {
        return new Pattern.Payment(keyHash(parts[0]));
      }
      if (parts.length > 1 && !parts[1].equals("*")) {
        return new Pattern.Stake(keyHash(parts[1]));
      }
      return Pattern.any();
    }
    if (p.indexOf('.') >= 0) {
      String[] parts = p.split("\\.", 2);
      byte[] policy = HEX.parseHex(parts[0]);
      byte[] assetName = parts[1].equals("*") ? null : HEX.parseHex(parts[1]);
      return new Pattern.Asset(policy, assetName);
    }
    if (p.startsWith("stake")) {
      return new Pattern.Stake(rewardAddressCredential(Bech32.decode(p).data()));
    }
    if (p.startsWith("addr")) {
      return new Pattern.Address(Bech32.decode(p).data());
    }
    throw new IllegalArgumentException("unrecognized Kupo pattern: " + pattern);
  }

  private static Credential keyHash(String hex) {
    return Credential.keyHash(HEX.parseHex(hex));
  }

  /** The stake credential packed in a reward/stake address (header ‖ 28-byte hash). */
  private static Credential rewardAddressCredential(byte[] rewardAddress) {
    if (rewardAddress.length < 29) {
      throw new IllegalArgumentException("stake address too short");
    }
    boolean isScript = (rewardAddress[0] & 0x10) != 0; // header type 14 = key, 15 = script
    byte[] hash = new byte[28];
    System.arraycopy(rewardAddress, 1, hash, 0, 28);
    return new Credential(isScript, hash);
  }
}
