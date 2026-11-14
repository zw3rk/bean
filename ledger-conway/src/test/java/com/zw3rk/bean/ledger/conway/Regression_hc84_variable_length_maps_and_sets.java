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

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * HC84: upstream's generic {@code Map} and {@code Set} encoders write a definite header up to 23
 * entries and an indefinite one above ({@code encodeMap} / {@code encodeSet} → {@code
 * variableMapLenEncoding} / {@code variableListLenEncoding}, cardano-ledger {@code a8202cd7f3}
 * {@code Binary/Encoding/Encoder.hs:397-490}; {@code EncCBOR (Map k v)}, {@code EncCBOR (Set a)},
 * {@code Encoding/EncCBOR.hs:316-320}). The reject-reason maps of {@link HardForkApplyTxErrCodec}
 * and the {@code pool_owners} set of {@link PoolRegistrationCert} were always definite.
 *
 * <p>Each upstream type is a {@code Map} or a {@code Set} through a newtype: {@code Withdrawals}
 * ({@code Address.hs:980-982}), {@code NonEmptyMap} ({@code Data/Map/NonEmpty.hs:23-25}), {@code
 * UTxO} ({@code State/UTxO.hs:92, :112}), {@code MultiAsset} ({@code Mary/Value.hs:159-160}, by
 * {@code GeneralizedNewtypeDeriving}); {@code sppOwners :: Set} ({@code State/StakePool.hs:686}).
 */
final class Regression_hc84_variable_length_maps_and_sets {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] account(int i) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    a[28] = (byte) i;
    return a;
  }

  private static String hex(byte[] b) {
    return HEX.formatHex(b);
  }

  private static List<ConwayApplyTxErr.WithdrawalsMissingAccounts.Entry> missing(int n) {
    List<ConwayApplyTxErr.WithdrawalsMissingAccounts.Entry> out = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      out.add(new ConwayApplyTxErr.WithdrawalsMissingAccounts.Entry(account(i), 1));
    }
    return out;
  }

  private static List<ConwayApplyTxErr.IncompleteWithdrawals.Mismatch> mismatches(int n) {
    List<ConwayApplyTxErr.IncompleteWithdrawals.Mismatch> out = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      out.add(new ConwayApplyTxErr.IncompleteWithdrawals.Mismatch(account(i), 1, 2));
    }
    return out;
  }

  private static List<ConwayApplyTxErr.CollateralEntry> utxo(int n) {
    List<ConwayApplyTxErr.CollateralEntry> out = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      byte[] txId = new byte[32];
      txId[31] = (byte) i;
      out.add(
          new ConwayApplyTxErr.CollateralEntry(
              new Transaction.Input(txId, 0),
              new ConwayApplyTxErr.OutputTooBig.Output(new byte[] {0x61}, 1, MultiAsset.EMPTY)));
    }
    return out;
  }

  /** The failures whose one map is {@code n} entries long, with the header bytes before it. */
  private static Map<String, ConwayApplyTxErr> failures(int n) {
    return Map.of(
        "8208", new ConwayApplyTxErr.WithdrawalsMissingAccounts(missing(n)),
        "8209", new ConwayApplyTxErr.IncompleteWithdrawals(mismatches(n)),
        "82028203", new ConwayApplyTxErr.ExceededBalancesInWithdrawals(mismatches(n)),
        "820d", new ConwayApplyTxErr.ScriptsNotPaidUtxo(utxo(n)));
  }

  private static Map<String, ConwayApplyTxErr> dijkstraFailures(int n) {
    return Map.of(
        "82028202", new ConwayApplyTxErr.WithdrawalsMissingAccounts(missing(n)),
        "82028204", new ConwayApplyTxErr.IncompleteWithdrawals(mismatches(n)),
        "82028205", new ConwayApplyTxErr.ExceededBalancesInWithdrawals(mismatches(n)),
        "820c", new ConwayApplyTxErr.ScriptsNotPaidUtxo(utxo(n)));
  }

  /** (−) 24 entries: every reject-reason map is indefinite ({@code bf … ff}). */
  @Test
  void aTwentyFourEntryFailureMapIsIndefinite() {
    failures(24)
        .forEach(
            (prefix, f) -> {
              String enc = hex(HardForkApplyTxErrCodec.encode(f));
              assertTrue(enc.contains(prefix + "bf"), prefix + " in " + enc);
            });
    dijkstraFailures(24)
        .forEach(
            (prefix, f) -> {
              String enc = hex(HardForkApplyTxErrCodec.encodeDijkstra(f));
              assertTrue(enc.contains(prefix + "bf"), "dijkstra " + prefix + " in " + enc);
            });
  }

  /** (+) 23 entries: the definite header {@code b7}, as before. */
  @Test
  void aTwentyThreeEntryFailureMapIsDefinite() {
    failures(23)
        .forEach(
            (prefix, f) -> {
              String enc = hex(HardForkApplyTxErrCodec.encode(f));
              assertTrue(enc.contains(prefix + "b7"), prefix + " in " + enc);
            });
    dijkstraFailures(23)
        .forEach(
            (prefix, f) -> {
              String enc = hex(HardForkApplyTxErrCodec.encodeDijkstra(f));
              assertTrue(enc.contains(prefix + "b7"), "dijkstra " + prefix + " in " + enc);
            });
  }

  /** {@code ScriptsNotPaidUTxO} with one output whose value holds {@code policies} policies. */
  private static ConwayApplyTxErr multiAssetUtxo(int policies) {
    Map<AssetId, BigInteger> q = new HashMap<>();
    for (int i = 0; i < policies; i++) {
      byte[] policy = new byte[28];
      policy[27] = (byte) i;
      q.put(new AssetId(policy, new byte[0]), BigInteger.ONE);
    }
    return new ConwayApplyTxErr.ScriptsNotPaidUtxo(
        List.of(
            new ConwayApplyTxErr.CollateralEntry(
                new Transaction.Input(new byte[32], 0),
                new ConwayApplyTxErr.OutputTooBig.Output(
                    new byte[] {0x61}, 7, new MultiAsset(q)))));
  }

  /** (−) A failure's output value with 24 policies writes {@code [coin, bf … ff]}; (+) 23: b7. */
  @Test
  void aFailureOutputValueFollowsTheMultiAssetMapRule() {
    assertTrue(hex(HardForkApplyTxErrCodec.encode(multiAssetUtxo(24))).contains("8207bf"));
    assertTrue(hex(HardForkApplyTxErrCodec.encode(multiAssetUtxo(23))).contains("8207b7"));
  }

  private static PoolRegistrationCert pool(int owners) {
    List<Credential> list = new ArrayList<>();
    for (int i = 0; i < owners; i++) {
      byte[] h = new byte[28];
      h[27] = (byte) i;
      list.add(Credential.keyHash(h));
    }
    return new PoolRegistrationCert(
        new byte[28],
        new byte[32],
        0,
        340,
        Ratio.of(1, 50),
        Credential.keyHash(new byte[28]),
        0,
        list,
        HEX.parseHex("80"),
        Optional.empty());
  }

  /** (−) 24 owners: {@code 258(9f … ff)}; (+) 23 owners: {@code 258(97 …)}. */
  @Test
  void aTwentyFourOwnerPoolIsIndefinite() {
    assertTrue(hex(pool(24).encode()).contains("d901029f"));
    assertTrue(hex(pool(24).encode()).endsWith("ff80f6"));
    assertTrue(hex(pool(23).encode()).contains("d9010297"));
  }
}
