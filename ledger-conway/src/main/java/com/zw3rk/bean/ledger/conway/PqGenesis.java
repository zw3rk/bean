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

import com.zw3rk.bean.crypto.pq.LavVrf;
import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.crypto.pq.PqProfile;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Shelley genesis post-quantum gate: the optional top-level {@code "pqCrypto"}
 * object of the Shelley genesis, read into a {@link PqConfig} plus the Leios vote
 * scheme. Field names and values mirror dingo {@code config/cardano/pq.go}
 * byte-for-byte ({@code enabled}, {@code vrfParamsSeed}, {@code leiosVotes}, {@code
 * kes}, {@code opcertReuse}); because the genesis hash covers the object, every node
 * of a network agrees on the gate and on the LaV public-setup seed.
 *
 * <p>Absent or {@code "enabled": false} reads as {@link PqConfig#disabled()} with no
 * Leios vote scheme — classical mainnet/preview/preprod/Musashi behaviour, unchanged.
 * Only an enabled object requires a valid 32-byte hex {@code vrfParamsSeed} and
 * supported {@code kes} / {@code leiosVotes} values; anything else is refused at
 * parse time, exactly as the reference refuses it.
 */
public record PqGenesis(PqConfig config, PqAlgId leiosVoteAlg) {

  /** The genesis {@code "pqCrypto.kes"} value selecting plain Sum6KES-FN-DSA-512. */
  public static final String KES_SUM6_FN_DSA_512 = "sum6-fn-dsa-512";

  /** The genesis {@code "pqCrypto.kes"} value selecting hashed-compact Sum6KES-FN-DSA-512. */
  public static final String KES_HASHED_COMPACT_SUM6_FN_DSA_512 =
      "hashed-compact-sum6-fn-dsa-512";

  /** The genesis {@code "pqCrypto.leiosVotes"} value selecting FN-DSA-512 Leios votes. */
  public static final String LEIOS_VOTES_FN_DSA_512 = "fn-dsa-512";

  private static final Pattern PQ_CRYPTO_KEY = Pattern.compile("\"pqCrypto\"\\s*:\\s*\\{");
  private static final Pattern ENABLED = Pattern.compile("\"enabled\"\\s*:\\s*(true|false)");
  private static final Pattern VRF_SEED =
      Pattern.compile("\"vrfParamsSeed\"\\s*:\\s*\"([0-9a-fA-F]*)\"");
  private static final Pattern LEIOS_VOTES = Pattern.compile("\"leiosVotes\"\\s*:\\s*\"([^\"]*)\"");
  private static final Pattern KES = Pattern.compile("\"kes\"\\s*:\\s*\"([^\"]*)\"");
  private static final Pattern OPCERT_REUSE =
      Pattern.compile("\"opcertReuse\"\\s*:\\s*(true|false)");
  private static final Pattern PROFILE = Pattern.compile("\"profile\"\\s*:\\s*\"([^\"]*)\"");
  private static final Pattern VRF_PADDING =
      Pattern.compile("\"vrfPaddingBytes\"\\s*:\\s*(-?[0-9]+)");

  public PqGenesis {
    if (config == null) {
      config = PqConfig.disabled();
    }
  }

  /** The disabled reading: classical cryptography, as before. */
  public static PqGenesis disabled() {
    return new PqGenesis(PqConfig.disabled(), null);
  }

  /** Only the {@link PqConfig} half of {@link #parse(String)}. */
  public static PqConfig parseConfig(String shelleyGenesisJson) {
    return parse(shelleyGenesisJson).config();
  }

  /**
   * Read the post-quantum setting from Shelley genesis JSON text. Returns {@link
   * #disabled()} when the genesis carries no enabled {@code "pqCrypto"} object.
   *
   * @throws IllegalArgumentException when an enabled object carries an invalid seed
   *     or an unsupported {@code kes} / {@code leiosVotes} value
   */
  public static PqGenesis parse(String shelleyGenesisJson) {
    if (shelleyGenesisJson == null) {
      return disabled();
    }
    String body = pqCryptoObject(shelleyGenesisJson);
    if (body == null || !Boolean.parseBoolean(match(ENABLED, body, "false"))) {
      return disabled();
    }
    String seedHex = match(VRF_SEED, body, null);
    byte[] seed;
    try {
      seed = seedHex == null ? new byte[0] : HexFormat.of().parseHex(seedHex);
    } catch (IllegalArgumentException notHex) {
      throw new IllegalArgumentException(
          "pqCrypto vrfParamsSeed must be " + LavVrf.SEED_SIZE + " hex-encoded bytes");
    }
    if (seed.length != LavVrf.SEED_SIZE) {
      throw new IllegalArgumentException(
          "pqCrypto vrfParamsSeed must be " + LavVrf.SEED_SIZE + " hex-encoded bytes");
    }
    // Optional IOG-profile selection inside the pqCrypto object ("profile": "iog",
    // "vrfPaddingBytes": N). Absent fields read as the Dingo profile with no padding — the
    // exact pre-profile reading of every existing pqCrypto genesis.
    PqProfile profile = PqProfile.DINGO;
    String profileName = match(PROFILE, body, null);
    if (profileName != null) {
      try {
        profile = PqProfile.parse(profileName);
      } catch (IllegalArgumentException badProfile) {
        throw new IllegalArgumentException(
            "pqCrypto profile \"" + profileName + "\" is not supported, want \"iog\" or \"dingo\"");
      }
    }
    int vrfPaddingBytes = 0;
    String paddingText = match(VRF_PADDING, body, null);
    if (paddingText != null) {
      try {
        vrfPaddingBytes = Integer.parseInt(paddingText);
      } catch (NumberFormatException badPadding) {
        throw new IllegalArgumentException(
            "pqCrypto vrfPaddingBytes must be a non-negative integer, got " + paddingText);
      }
      if (vrfPaddingBytes < 0) {
        throw new IllegalArgumentException(
            "pqCrypto vrfPaddingBytes must be a non-negative integer, got " + paddingText);
      }
    }
    PqAlgId leiosVoteAlg = parseLeiosVotes(match(LEIOS_VOTES, body, ""));
    if (profile == PqProfile.IOG) {
      // The IOG profile's KES/VRF are compile-time selections in the reference (no genesis
      // "kes" name): HashedCompactSum6KES(ML-DSA-44) + PaddedVRF over classical Praos.
      return new PqGenesis(PqConfig.iogEnabled(seed, vrfPaddingBytes), leiosVoteAlg);
    }
    PqAlgId kesAlg = parseKes(match(KES, body, ""));
    boolean opCertReuse = Boolean.parseBoolean(match(OPCERT_REUSE, body, "false"));
    return new PqGenesis(
        new PqConfig(true, seed, kesAlg, opCertReuse, profile, vrfPaddingBytes), leiosVoteAlg);
  }

  private static PqAlgId parseKes(String name) {
    switch (name) {
      case "":
      case KES_SUM6_FN_DSA_512:
        return PqAlgId.SUM6_KES_FN_DSA_512;
      case KES_HASHED_COMPACT_SUM6_FN_DSA_512:
        return PqAlgId.HASHED_COMPACT_SUM6_KES_FN_DSA_512;
      default:
        throw new IllegalArgumentException(
            "pqCrypto kes \""
                + name
                + "\" is not supported, want \""
                + KES_SUM6_FN_DSA_512
                + "\" or \""
                + KES_HASHED_COMPACT_SUM6_FN_DSA_512
                + "\"");
    }
  }

  private static PqAlgId parseLeiosVotes(String name) {
    switch (name) {
      case "":
        return null;
      case LEIOS_VOTES_FN_DSA_512:
        return PqAlgId.FN_DSA_512;
      default:
        throw new IllegalArgumentException(
            "pqCrypto leiosVotes \"" + name + "\" is not supported, want \"fn-dsa-512\"");
    }
  }

  private static String match(Pattern pattern, String body, String fallback) {
    Matcher m = pattern.matcher(body);
    return m.find() ? m.group(1) : fallback;
  }

  /**
   * The balanced {@code {...}} text of the top-level {@code "pqCrypto"} value, or
   * {@code null} when the genesis has none. String-aware so braces inside string
   * literals do not unbalance the scan.
   */
  private static String pqCryptoObject(String json) {
    Matcher m = PQ_CRYPTO_KEY.matcher(json);
    if (!m.find()) {
      return null;
    }
    int start = m.end() - 1; // the '{'
    int depth = 0;
    boolean inString = false;
    boolean escaped = false;
    for (int i = start; i < json.length(); i++) {
      char c = json.charAt(i);
      if (inString) {
        if (escaped) {
          escaped = false;
        } else if (c == '\\') {
          escaped = true;
        } else if (c == '"') {
          inString = false;
        }
        continue;
      }
      if (c == '"') {
        inString = true;
      } else if (c == '{') {
        depth++;
      } else if (c == '}' && --depth == 0) {
        return json.substring(start, i + 1);
      }
    }
    return json.substring(start);
  }
}
