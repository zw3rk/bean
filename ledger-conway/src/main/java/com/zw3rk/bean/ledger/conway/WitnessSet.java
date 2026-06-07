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

import java.util.List;

/**
 * A Conway transaction witness set: the vkey witnesses (key 0) and the native
 * scripts (key 1), each paired with its script hash. Bootstrap and Plutus
 * witnesses (phase-2) are not yet modelled.
 */
public record WitnessSet(List<VkeyWitness> vkeyWitnesses, List<NativeScriptWitness> nativeScripts) {

  /** Convenience: a witness set with only vkey witnesses. */
  public WitnessSet(List<VkeyWitness> vkeyWitnesses) {
    this(vkeyWitnesses, List.of());
  }

  /** A vkey witness: an Ed25519 public key (32B) and signature (64B). */
  public record VkeyWitness(byte[] vkey, byte[] signature) {}

  /** A native script paired with its (consensus) script hash, for credential matching. */
  public record NativeScriptWitness(byte[] scriptHash, NativeScript script) {}
}
