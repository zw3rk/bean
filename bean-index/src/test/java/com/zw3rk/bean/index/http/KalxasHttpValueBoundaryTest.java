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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Keeps the Kalxas HTTP and UtxoRPC surfaces closed over the Kalxas-owned value model. */
final class KalxasHttpValueBoundaryTest {

  private static final List<String> VALUE_SURFACES =
      List.of(
          "com.zw3rk.bean.index.http.CardanoscanHttpServer",
          "com.zw3rk.bean.index.http.DexApi",
          "com.zw3rk.bean.index.http.EntityApi",
          "com.zw3rk.bean.index.http.KupoJson",
          "com.zw3rk.bean.index.http.MinswapV2PoolPairApi",
          "com.zw3rk.bean.index.http.OgmiosRpc",
          "com.zw3rk.bean.index.http.RichHttpServer",
          "com.zw3rk.bean.index.http.scan.ScanAddressApi",
          "com.zw3rk.bean.index.http.scan.ScanAssetApi",
          "com.zw3rk.bean.index.http.scan.ScanBlockApi",
          "com.zw3rk.bean.index.http.scan.ScanJson",
          "com.zw3rk.bean.index.http.scan.ScanTxApi",
          "com.zw3rk.bean.index.utxorpc.UtxoRpcServer");

  private static final List<String> REJECTION_SUBMISSION_SURFACES =
      List.of(
          "com.zw3rk.bean.index.http.OgmiosRpc",
          "com.zw3rk.bean.index.node.ConwayGenTx");

  @Test
  void bytecodeNeverObservesThePrivateLedgerValueModel() throws IOException {
    for (String className : VALUE_SURFACES) {
      String constantPool = constantPool(className);
      assertFalse(
          constantPool.contains("com/zw3rk/bean/ledger/conway/AssetId"),
          () -> className + " observes the private ledger AssetId");
      assertFalse(
          constantPool.contains("com/zw3rk/bean/ledger/conway/MultiAsset"),
          () -> className + " observes the private ledger MultiAsset");
    }
  }

  @Test
  void rejectionSubmissionUsesOnlyProviderOwnedApiTypes() throws IOException {
    for (String className : REJECTION_SUBMISSION_SURFACES) {
      String constantPool = constantPool(className);
      assertFalse(
          constantPool.contains("com/zw3rk/bean/ledger/conway/ConwayApplyTxErr"),
          () -> className + " observes the private ledger rejection hierarchy");
      assertFalse(
          constantPool.contains("com/zw3rk/bean/ledger/conway/HardForkApplyTxErrCodec"),
          () -> className + " observes the private ledger rejection codec");
      assertFalse(
          constantPool.contains("com/zw3rk/bean/ledger/conway/Transaction$Input"),
          () -> className + " observes the private ledger transaction input");
      assertFalse(
          constantPool.contains("com/zw3rk/bean/ledger/conway/ConwayTx"),
          () -> className + " observes the private Conway transaction implementation");
    }
  }

  private static String constantPool(String className) throws IOException {
    String resource = "/" + className.replace('.', '/') + ".class";
    try (InputStream in = KalxasHttpValueBoundaryTest.class.getResourceAsStream(resource)) {
      assertNotNull(in, () -> "missing compiled boundary surface " + className);
      return new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
    }
  }
}
