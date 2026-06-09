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

import com.zw3rk.bean.cbor.CborWriter;

/**
 * Builds Conway-era certificate structures for stake registration and delegation.
 *
 * <p>Certificate CDDL (simplified):
 * <pre>
 *   certificate = [ stake_registration
 *                 / stake_deregistration
 *                 / stake_delegation
 *                 / ...
 *                 ]
 *
 *   stake_registration  = [0, stake_credential]
 *   stake_deregistration = [1, stake_credential]
 *   stake_delegation    = [2, stake_credential, pool_keyhash]
 *
 *   stake_credential = [0, addr_keyhash]  ; key hash credential
 *   pool_keyhash     = bstr .size 28      ; Blake2b-224 of cold key
 * </pre>
 */
public final class CertificateBuilder {

  private CertificateBuilder() {}

  /**
   * Build a stake registration certificate: {@code [0, [0, stakeKeyHash]]}.
   *
   * @param stakeKeyHash Blake2b-224 hash of the stake verification key (28 bytes)
   * @return CBOR-encoded certificate bytes
   */
  public static byte[] buildStakeRegistration(byte[] stakeKeyHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(0) // registration tag
        .writeArrayHeader(2)
        .writeUInt(0) // addr_keyhash credential
        .writeBytes(stakeKeyHash)
        .toByteArray();
  }

  /**
   * Build a stake delegation certificate: {@code [2, [0, stakeKeyHash], poolKeyHash]}.
   *
   * @param stakeKeyHash Blake2b-224 hash of the stake verification key (28 bytes)
   * @param poolKeyHash Blake2b-224 hash of the pool's cold verification key (28 bytes)
   * @return CBOR-encoded certificate bytes
   */
  public static byte[] buildStakeDelegation(byte[] stakeKeyHash, byte[] poolKeyHash) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(2) // delegation tag
        .writeArrayHeader(2)
        .writeUInt(0) // addr_keyhash credential
        .writeBytes(stakeKeyHash)
        .writeBytes(poolKeyHash)
        .toByteArray();
  }

  /**
   * Encode a list of certificates for the transaction body.
   *
   * @param certs list of CBOR-encoded certificate bytes
   * @return CBOR-encoded array of certificates
   */
  public static byte[] encodeCertificateArray(byte[]... certs) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(certs.length);
    for (byte[] cert : certs) {
      w.writeEncoded(cert);
    }
    return w.toByteArray();
  }
}
