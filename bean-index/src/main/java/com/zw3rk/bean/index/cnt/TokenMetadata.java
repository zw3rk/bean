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

import java.math.BigInteger;
import java.util.Set;

/** Merged token metadata plus enough per-field provenance for public projection rows. */
public record TokenMetadata(
    String name,
    String nameSource,
    String description,
    String descriptionSource,
    String ticker,
    String tickerSource,
    BigInteger decimals,
    String decimalsSource,
    String url,
    String urlSource,
    String logo,
    String logoSource,
    String image,
    String imageSource,
    String mediaType,
    String mediaTypeSource,
    String source,
    Set<String> propertiesSource,
    Long slotNo,
    Long blockNo,
    String txId,
    String referenceTxId,
    Long referenceIndex) {

  public TokenMetadata {
    nameSource = emptyIfNull(nameSource);
    descriptionSource = emptyIfNull(descriptionSource);
    tickerSource = emptyIfNull(tickerSource);
    decimalsSource = emptyIfNull(decimalsSource);
    urlSource = emptyIfNull(urlSource);
    logoSource = emptyIfNull(logoSource);
    imageSource = emptyIfNull(imageSource);
    mediaTypeSource = emptyIfNull(mediaTypeSource);
    source = emptyIfNull(source);
    propertiesSource = propertiesSource == null ? Set.of() : Set.copyOf(propertiesSource);
    txId = emptyIfNull(txId);
    referenceTxId = emptyIfNull(referenceTxId);
  }

  private static String emptyIfNull(String value) {
    return value == null ? "" : value;
  }
}
