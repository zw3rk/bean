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
package com.zw3rk.bean.plutus.uplc.regression;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatDecoder;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import org.junit.jupiter.api.Test;

/**
 * DEF-05 (CB-1) / Regression: flat decoding of BLS12-381 G1, G2, and MlResult constants must be
 * rejected.
 *
 * <p>Upstream Plutus (PlutusCore.Flat / PlutusCore/Crypto/BLS12_381/G1.hs:75-79) refuses to
 * flat-decode BLS constants at all ({@code decode = fail "decoding BLS constants is not
 * supported"}). On-chain, BLS group elements and pairing results can only arise via builtins (such
 * as {@code bls12_381_G*_uncompress}), never as flat-encoded literals.
 */
class Regression_def05_reject_flat_bls_constants {

  @Test
  void flatDecoderRejectsG1Constant() {
    UplcAst.Program p =
        new UplcAst.Program(
            new UplcAst.Version(1, 1, 0),
            new UplcAst.Term.Constant(new UplcAst.Const.Bls12_381_G1_Element(new byte[48])));
    byte[] flat = UplcFlatEncoder.encode(p);
    IllegalArgumentException ex =
        assertThrows(IllegalArgumentException.class, () -> UplcFlatDecoder.decode(flat));
    assertTrue(ex.getMessage().contains("BLS12-381 G1"), ex.getMessage());
  }

  @Test
  void flatDecoderRejectsG2Constant() {
    UplcAst.Program p =
        new UplcAst.Program(
            new UplcAst.Version(1, 1, 0),
            new UplcAst.Term.Constant(new UplcAst.Const.Bls12_381_G2_Element(new byte[96])));
    byte[] flat = UplcFlatEncoder.encode(p);
    IllegalArgumentException ex =
        assertThrows(IllegalArgumentException.class, () -> UplcFlatDecoder.decode(flat));
    assertTrue(ex.getMessage().contains("BLS12-381 G2"), ex.getMessage());
  }

  @Test
  void flatDecoderRejectsMlResultConstant() {
    UplcAst.Program p =
        new UplcAst.Program(
            new UplcAst.Version(1, 1, 0),
            new UplcAst.Term.Constant(new UplcAst.Const.Bls12_381_MlResult(new byte[384])));
    byte[] flat = UplcFlatEncoder.encode(p);
    IllegalArgumentException ex =
        assertThrows(IllegalArgumentException.class, () -> UplcFlatDecoder.decode(flat));
    assertTrue(ex.getMessage().contains("BLS12-381 MlResult"), ex.getMessage());
  }
}
