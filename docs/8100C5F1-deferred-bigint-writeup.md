# How `cardano-bean` Evaluates `8100C5F1EEA24F95A286` in 76 µs (vs 14.5 ms in Rust and 21.4 ms in Haskell)

## 1. The Mystery

In the [Node Diversity Conformance (`uplc-turbo`)](https://github.com/pragma-org/node-diversity-conformance) benchmark suite of 10,000 mainnet Plutus script evaluations, one Plutus V2 script from mainnet epoch 396 stands out as the single most CPU-intensive arithmetic benchmark in the corpus:

- **Benchmark ID:** `8100C5F1EEA24F95A286A6E5768CC3DD45284332E33E53426366939C8F7DC431-0-D0E1E5DC60D29AFD73D24798E7525132CED5D77C24FC1FFAF9B43FE0-v2.flat`
- **Plutus Version / Protocol Version:** Plutus V2 at Protocol Version `8.0` (Epoch 396)
- **Consensus CPU Budget (`budget_cpu`):** `9,953,802,388` ExCPU (~`9,953.8 µs` at the 1 ms / 1B ExCPU reference scale; 99.54% of the 10B per-transaction ceiling)
- **Consensus Memory Budget (`budget_mem`):** `990,092` ExMemory words

When measured across node implementations in `uplc-turbo`, the wall-clock CPU times and allocations are:

| Implementation | Language / BigInt Engine | CPU Time (`cpu_us`) | Memory (`mem_bytes`) | Ratio vs Budget |
|---|---|---:|---:|---:|
| **`cardano-node`** | Haskell (`ghc-bignum` / GMP FFT) | `21,445.9 µs` (21.4 ms) | `240.4 KB` | `2.15×` (**FAIL** > 1.5×) |
| **`amaru`** | Rust (`num-bigint`) | `14,469.0 µs` (14.5 ms) | `46.2 KB` | `1.45×` (PASS) |
| **`cardano-bean` (naive `java.math.BigInteger`)** | Java 25 (`BigInteger` Toom-Cook-3) | `648,342–961,007 µs` (0.65–0.96 s) | `1,629,959 KB` (1.63 GB) | `65.1–96.5×` (**FAIL**) |
| **`cardano-bean` (`DeferredBigInteger`, current-thread)** | Java 25 (`DeferredBigInteger`) | **`76.4 µs` (0.076 ms)** | **`61.9 KB`** | **`0.008×` (PASS)** |
| **`cardano-bean` (`DeferredBigInteger`, as-shipped)** | Java 25 (`DeferredBigInteger`) | **`62.0 µs` (0.062 ms)** | **`61.9 KB`** | **`0.006×` (PASS)** |

At first glance, `62–76 µs` looks impossible: how can a JVM evaluate a script whose consensus budget is nearly 10 billion ExCPU units — and which takes GMP's assembly FFT multiplier 21.4 milliseconds — in **under 80 microseconds** while producing the **exact same consensus budget `ExBudget(9_953_802_388, 990_092)`**?

---

## 2. What `8100C5F1EEA24F95A286` Actually Computes

### 2.1 Raw On-Chain Script (CBOR-Wrapped Flat)

The fixture file `.cache/ndc/turbo/subset/396/8100C5F1EEA24F95A286A6E5768CC3DD45284332E33E53426366939C8F7DC431-0-D0E1E5DC60D29AFD73D24798E7525132CED5D77C24FC1FFAF9B43FE0-v2.flat` is 883 bytes (a 3-byte CBOR bytestring header `59 0370` wrapping an 880-byte Flat-encoded UPLC `1.0.0` program with its applied `Datum`, `Redeemer`, and `ScriptContext` arguments):

```hex
5903700100003333232222325333573466e20ccc014015200e3553335734
600c6aae740044c848c004008dd69aba135573c0022c400290000b089000
9baa002223225333573466e20005200014800054ccd5cd18028008a40042
a666ae68c014cdc3000a400826600466e0800c00ccdc1800a4008266e080
0ccc008cdc100180199b833370200290012400860040046e1d20004c0103
d87980004c0109d8799f1a0013b1cdff004c01ffd8799fd8799f9fd8799f
d8799fd8799f5820d09232774bbaf69c2125a323ba043bc355697b170a66
5b14b809314f5f380311ff00ffd8799fd8799fd8799f581cdf4520c344f0
26406d40e9b7b58b8fc4637cb7f44f92b0482aa4db62ffd87a80ffa140a1
401a014ecd22d87980d87a80ffffd8799fd8799fd8799f5820d09232774b
baf69c2125a323ba043bc355697b170a665b14b809314f5f380311ff01ff
d8799fd8799fd87a9f581cd0e1e5dc60d29afd73d24798e7525132ced5d7
7c24fc1ffaf9b43fe0ffd87a80ffa140a1401a004c4b40d87b9fd87980ff
d87a80ffffff9fd8799fd8799fd8799f582028cddd41ceb7f4a929d549ae
ae76346193ff34d14c64d3d0606024362a742b2ba1ff01ffd8799fd8799f
d8799f581c3f0bcc4125ba8b442d85ff19be9568f0959569862a141dca74
384dd7ffd87a80ffa140a1401a00173716d87980d8799f581cd0e1e5dc60
d29afd73d24798e7525132ced5d77c24fc1ffaf9b43fe0ffffffff9fd879
9fd8799fd8799f581cdf4520c344f026406d40e9b7b58b8fc4637cb7f44f
92b0482aa4db62ffd87a80ffa140a1401a0140229fd87980d87a80ffd879
9fd8799fd87a9f581cd0e1e5dc60d29afd73d24798e7525132ced5d77c24
fc1ffaf9b43fe0ffd87a80ffa140a1401a004c4b40d87b9fd87980ffd87a
80ffffa140a1401a000eaa83a140a1400080a0d879c79fd8799fd87980d8
7a80ffd8799fd87b80d87a80ffff9f581cbd932dba0e271e0eb18327385a
3e20acda424030084eaaa39f20bc6effa1d87a9fd8799fd8799f5820d092
32774bbaf69c2125a323ba043bc355697b170a665b14b809314f5f380311
ff01ffffd8799f1a0013b1cdffa0d8799f58208100c5f1eea24f95a286a6
e5768cc3dd45284332e33e53426366939c8f7dc431ffffd87a9fd8799fd8
799f5820d09232774bbaf69c2125a323ba043bc355697b170a665b14b809
314f5f380311ff01ffffff0001
```

### 2.2 Disassembled UPLC Program

Decoding the Flat payload with `UplcFlatDecoder.decode` yields the following UPLC `1.0.0` program (with the validator body formatted and annotated for readability):

```text
(program 1.0.0
  [[[[
    -- i-0 = [(builtin equalsInteger) (con integer 0)]   (i.e. \z -> z == 0)
    (lam i-0
      [
        -- i-1 = recursive binary exponentiation combinator `pow`
        -- i-2 = datum          = Constr 0 []
        -- i-3 = redeemer       = Constr 0 [I 1290701]
        -- i-4 = scriptContext  = Constr 0 [...]
        (lam i-1 (lam i-2 (lam i-3 (lam i-4
          [
            -- i-5 = unConstrData redeemer = (0, [I 1290701])
            (lam i-5
              (force
                [[[(force (builtin ifThenElse))
                   [[(builtin lessThanInteger)
                      -- Compute 7 ^ n where n = 1,290,701 is extracted from the redeemer:
                      [[[i-1 i-1] (con integer 7)]
                       [(force (force
                          [[[(force (builtin ifThenElse))
                             [i-0 [(force (force (builtin fstPair))) i-5]]]
                            (delay
                              [(lam i-6 (delay (lam i-7 [i-7 i-6])))
                               [(builtin unIData)
                                [(force (builtin headList))
                                 [(force (force (builtin sndPair))) i-5]]]])]
                            (delay (error))]))
                        (lam i-6 i-6)]]]
                    (con integer 0)]]
                  -- If 7^1290701 < 0 then error else (\x -> x)
                  (delay (error))]
                 (delay (delay (lam i-6 i-6)))]))
            [(builtin unConstrData) i-3]]))))

        -- Definition of `pow`:
        -- pow self base exp =
        --   let rec = self self in
        --   if exp < 0 then 0
        --   else if exp == 0 then 1
        --   else if exp `mod` 2 == 0
        --     then rec (base * base) (exp `div` 2)
        --     else base * rec (base * base) ((exp - 1) `div` 2)
        (lam i-1 (lam i-2
          [(lam i-3 (lam i-4
            (force
              [[[(force (builtin ifThenElse))
                 [[(builtin lessThanInteger) i-4] (con integer 0)]]
                (delay (con integer 0))]
               (delay
                 (force
                   [[[(force (builtin ifThenElse)) [i-0 i-4]]
                     (delay (con integer 1))]
                    (delay
                      (force
                        [[[(force (builtin ifThenElse))
                           [i-0 [[(builtin modInteger) i-4] (con integer 2)]]]
                         (delay
                           [[i-3 [[(builtin multiplyInteger) i-2] i-2]]
                            [[(builtin divideInteger) i-4] (con integer 2)]])]
                         (delay
                           [[(builtin multiplyInteger) i-2]
                            [[i-3 [[(builtin multiplyInteger) i-2] i-2]]
                             [[(builtin divideInteger)
                                [[(builtin subtractInteger) i-4] (con integer 1)]]
                              (con integer 2)]]])]))]))])))
           [i-1 i-1]]))])
    [(builtin equalsInteger) (con integer 0)]]
    (con data (Constr 0 []))]
    (con data (Constr 0 [I 1290701]))]
    (con data (Constr 0 [ ... ScriptContext ... ]))])
```

In high-level Haskell/Plutus pseudocode, the entire validator is simply:

```haskell
pow :: Integer -> Integer -> Integer
pow x n
  | n < 0          = 0
  | n == 0         = 1
  | n `mod` 2 == 0 = pow (x * x) (n `div` 2)
  | otherwise      = x * pow (x * x) ((n - 1) `div` 2)

validator :: Data -> Data -> Data -> (a -> a)
validator _datum redeemer _ctx =
  case unConstrData redeemer of
    (0, [I n]) ->
      -- n = 1,290,701 (0x0013b1cd)
      if pow 7 n < 0
        then error ()
        else (\x -> x)
    _ -> error ()
```

### 2.3 What Happens During `pow 7 1290701`

The binary expansion of $1{,}290{,}701$ is:

$$1{,}290{,}701 = \mathtt{0b100111011000111001101}_2 \quad (\text{21 bits, 12 set bits})$$

Because UPLC is a strict (call-by-value) language:

1. **Going down the recursion ($21$ squarings):**
   At every bit position $k = 0, 1, \dots, 20$, before entering the recursive call `rec`, the argument `[[(builtin multiplyInteger) i-2] i-2]` squares the base:
   $$7^{2^0} \to 7^{2^1} \to 7^{2^2} \to \dots \to 7^{2^{20}} \to 7^{2^{21}}$$
   Notice a remarkable detail at the final odd step ($n = 1$, $k = 20$): the expression `[[i-3 [[(builtin multiplyInteger) i-2] i-2]] 0]` **eagerly evaluates $7^{2^{20}} \times 7^{2^{20}} = 7^{2{,}097{,}152}$** ($5{,}887{,}965$ bits $\approx 736\text{ KB}$) to pass as `i-2` into `rec (7^2097152) 0` — and `rec` immediately hits the `n == 0` branch and returns `1`, **throwing $7^{2{,}097{,}152}$ away without ever using it**!
2. **Unwinding the recursion ($12$ odd-bit multiplications):**
   On the way back up the 12 odd-exponent frames, the machine multiplies $7^{2^{20}} \times 1 = 7^{2^{20}}$ and then accumulates the remaining 11 powers of $7^{2^k}$ to form:
   $$7^{1{,}290{,}701} \approx 2^{3{,}623{,}499}$$
   which is $3{,}623{,}499$ bits ($56{,}618$ 64-bit words, or $\sim 453\text{ KB}$ of raw magnitude bytes).
3. **The final check (`lessThanInteger (7^1290701) 0`):**
   Finally, the validator compares $7^{1{,}290{,}701} < 0$. Because a positive integer is never less than $0$, `lessThanInteger` returns `False`, the `7^1290701` value becomes unreachable garbage, and the validator returns `(delay (lam i-6 i-6))`.

### 2.4 What Actually Observes Those Multi-Megabit Integers?

Across the entire evaluation of `8100C5F1EEA24F95A286`, the multi-kilobyte/megabit products of `multiplyInteger` are **never** passed to:
- `addInteger` or `subtractInteger`
- `divideInteger`, `modInteger`, `quotientInteger`, or `remainderInteger`
- `iData` or `integerToByteString`

Only two things in the entire UPLC machine ever inspect the products of `multiplyInteger`:

1. **The Plutus Cost Model (`ExMemory.memInteger`)**, when charging the CPU and memory cost of the *next* builtin call (`multiplyInteger` or `lessThanInteger`).
   In Plutus (`PlutusCore.Evaluation.Machine.ExMemoryUsage`), the cost of `multiplyInteger(x, y)` is a linear function of the abstract memory sizes (`ExMemory`) of `x` and `y`:
   - $\text{cost}_{\text{cpu}}(\text{multiplyInteger}, x, y) = c_0 + c_1 \cdot (\text{mem}(x) + \text{mem}(y))$
   - $\text{cost}_{\text{mem}}(\text{multiplyInteger}, x, y) = \text{mem}(x) + \text{mem}(y)$

   where the abstract memory size of a non-zero integer $n$ in 64-bit words is defined solely by the floor of its base-2 logarithm:
   $$\text{memInteger}(n) = \left\lfloor \frac{\lfloor \log_2 |n| \rfloor}{64} \right\rfloor + 1 = \left\lfloor \frac{\text{bitLength}(|n|) - 1}{64} \right\rfloor + 1$$
2. **The top-level `lessThanInteger(7^1290701, 0)` call**, which compares a positive number against `0` — a check determined purely by `signum()`!

Neither $\text{memInteger}(n)$ nor `lessThanInteger(n, 0)` depends on the low-order bits of $n$. They depend **only** on the sign and exact bit length $\lfloor \log_2 |n| \rfloor + 1$ of $n$!

---

## 3. Why Naive `BigInteger`, GMP (`cardano-node`), and `num-bigint` (`amaru`) Spend Milliseconds (or Nearly a Second)

1. **Why naive `java.math.BigInteger` took 648–961 ms and 1.63 GB of heap:**
   - OpenJDK's `BigInteger.multiply` uses schoolbook multiplication below 80 `int` limbs, Karatsuba below 240 `int` limbs, and 3-way Toom-Cook ($O(N^{1.465})$) above 240 `int` limbs. Unlike GMP, the JDK has no $O(N \log N)$ Schönhage–Strassen / FFT multiplier.
   - Worse, `BigInteger.multiplyToomCook3` recursively slices operands with `getToomSlice` and allocates temporary `BigInteger` and `int[]` arrays at every node of the recursion tree. Across the 21 squarings and 12 multiplications (peaking at $5{,}887{,}965$-bit operands = $183{,}999$ `int` limbs), Toom-Cook-3 allocates **1.63 GB** of short-lived `int[]` garbage.
2. **Why `cardano-node` (GMP) took 21.4 ms and `amaru` (`num-bigint`) took 14.5 ms:**
   - Both Haskell's `Integer` (backed by GMP's `mpn_mul` / FFT multiplier) and Rust's `num_bigint::BigInt` are strict in the limb array: every call to `multiplyInteger(x, y)` eagerly computes all 56,618 to 92,000 limbs of the product — including all 92,000 limbs of $7^{2{,}097{,}152}$ right before `pow` hits `n == 0` and discards it — even though the rest of the script only ever observes the bit length and sign of the product.

---

## 4. How `cardano-bean` Evaluates It in 62–76 µs: `DeferredBigInteger`

`cardano-bean` implements a lazy product representation in [`DeferredBigInteger.java`](../plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/DeferredBigInteger.java) for large UPLC integers whose exact sign, bit length, and 2-adic valuation (`getLowestSetBit`) can be proven by **256-bit interval arithmetic** without allocating multi-megabit magnitude arrays unless a downstream operation actually inspects the limbs.

### 4.1 Preserving HotSpot CHA (Why We Do Not Subclass `BigInteger`)

In Java, `java.math.BigInteger` is non-final, so it is tempting to subclass `BigInteger` and override `bitLength()`. Doing so would be a performance trap: as soon as the JVM loads a subclass of `BigInteger`, HotSpot's Class Hierarchy Analysis (CHA) invalidates single-implementor (leaf-class) devirtualization and inlining for `BigInteger` across the entire JVM.

Instead, `DeferredBigInteger` is a package-private `final` class that **never subclasses `BigInteger`**:
- Every `multiplyInteger(a, b)` where $\text{bitLength}(|a|) + \text{bitLength}(|b|) \le 4096$ (`DEFER_BIT_THRESHOLD`) executes normal, eager `a.multiply(b)` with zero overhead.
- When a product exceeds `4096` bits, `DeferredBigInteger` creates a lightweight node registered in a 64-slot thread-local ring (`RING`) and returns a unique **2047-bit `BigInteger` sentinel** (`SENTINEL_BIT_LENGTH = 2047`) carrying the product's exact sign (`+1` or `-1`).
- Checking whether a `BigInteger x` is deferred is a single integer comparison (`x.bitLength() == 2047`), which is false for 99.999% of integers on chain and only probes the thread-local ring when `bitLength() == 2047`.

### 4.2 Proving Exact `bitLength` and `ExMemory` via 256-Bit Interval Arithmetic

To charge the exact Plutus cost model (`ExMemory.memInteger`) without materializing the limbs of $a \cdot b$, `cardano-bean` must know $\text{bitLength}(|a \cdot b|)$ **with 100% mathematical certainty** — an approximation that could ever be off by 1 bit near a $2^{64k}$ boundary would cause a consensus budget divergence.

`DeferredBigInteger` guarantees exactness using **256-bit interval arithmetic**:

Each deferred integer $x$ maintains:
- `sign` $\in \{-1, +1\}$
- `absBitLen` $= \lfloor \log_2 |x| \rfloor + 1$
- `lowestSetBit` $= v_2(|x|)$ (the number of trailing zero bits, i.e. the 2-adic valuation)
- A 256-bit interval $[\text{lo}, \text{hi}]$ and bit shift $\text{shift} \ge 0$ such that:
  $$\text{lo} \cdot 2^{\text{shift}} \le |x| \le (\text{hi} + 1) \cdot 2^{\text{shift}} - 1$$

When multiplying $a$ and $b$:
1. We compute the lower and upper bounds of the 512-bit significand product:
   $$p_{\min} = \text{lo}_a \cdot \text{lo}_b$$
   $$p_{\max} = (\text{hi}_a + 1) \cdot (\text{hi}_b + 1) - 1$$
2. We check whether $p_{\min}$ and $p_{\max}$ have the **exact same `bitLength()`**:
   ```java
   int pbl = pMin.bitLength();
   if (pbl != pMax.bitLength()) {
     return materialize(a, da).multiply(materialize(b, db));
   }
   ```
   - If `pMin.bitLength() == pMax.bitLength()`, then **every integer in the interval $[p_{\min} \cdot 2^{\text{shift}_a + \text{shift}_b},\; p_{\max} \cdot 2^{\text{shift}_a + \text{shift}_b}]$ has the exact same bit length** `totalBitLen = shiftA + shiftB + pbl`!
   - If the interval ever straddles a power of two (`pMin.bitLength() != pMax.bitLength()`, which happens with probability $\approx 2^{-254}$ for general products, or for exact powers of two), `DeferredBigInteger` immediately falls back to full materialization (`materialize(a, da).multiply(materialize(b, db))`).
3. We also track the exact 2-adic valuation:
   $$\text{lowestSetBit}(a \cdot b) = \text{lowestSetBit}(a) + \text{lowestSetBit}(b)$$
   Why does `lowestSetBit` matter? Because $|x|$ is an exact power of two ($2^k$) if and only if $\text{lowestSetBit}(x) == \text{absBitLen}(x) - 1$. Tracking `lowestSetBit` allows `DeferredBigInteger` to distinguish $-2^k$ from $-(2^k + c)$ ($c > 0$) so that two's-complement `bitLength()`, `ExMemory.memInteger()`, and post-Conway `checkIntegerBounds` (`[-2^262143, 2^262143 - 1]`) are 100% identical to `java.math.BigInteger` and Haskell's `Integer`.
4. Finally, `pMin` and `pMax` are shifted right to 256 bits (`PREC = 256`) to form the next interval `[nextLo, nextHi]`. Every `DeferredBigInteger.multiply` step therefore performs only two 256-bit $\times$ 256-bit multiplications!

### 4.3 Short-Circuiting Comparisons and Materializing on Demand

What happens when a script *does* use a deferred integer later?

- **`ExMemory.memInteger(x)` (Cost Model):**
  Reads `d.absBitLen`, `d.sign`, and `d.lowestSetBit` in $O(1)$ time and returns `(log2 / 64) + 1`.
- **`lessThanInteger` / `lessThanEqualsInteger` (`DeferredBigInteger.compare(a, b)`):**
  1. Reference equality (`a == b`) $\to 0$ in $O(1)$.
  2. Different signs (`sa != sb`) $\to \text{Integer.compare}(sa, sb)$ in $O(1)$. **(This is what resolves `lessThanInteger (7^1290701) 0` in `8100C5F1`!)**
  3. Same sign, different `absBitLen` (`bla != blb`) $\to$ resolved in $O(1)$ because a positive integer with more bits is strictly larger.
  4. Same sign and same `absBitLen` $\to$ calls `materialize()` on both operands and delegates to `BigInteger.compareTo`.
- **`equalsInteger` (`DeferredBigInteger.equals(a, b)`):**
  Checks `a == b`, `signum`, `bitLength`, and `lowestSetBit` in $O(1)$; only if all four match does it materialize and call `BigInteger.equals`.
- **All other builtins (`addInteger`, `subtractInteger`, `divideInteger`, `modInteger`, `iData`, `integerToByteString`, etc.) and final value discharge (`IntegerValue.value()`):**
  Call `DeferredBigInteger.materialize(x)`, which recursively evaluates and memoizes the product (`volatile BigInteger materialized`), reusing shared squaring subtrees (`left == right`).

---

## 5. Step-by-Step Trace on `8100C5F1EEA24F95A286`

During the 21 squaring steps $x_{k+1} = x_k^2$ starting from $x_0 = 7$:

| Step $k$ | Power $7^{2^k}$ | Exact Bit Length (`absBitLen`) | `ExMemory` (64-bit words) | Evaluation Mode in `cardano-bean` |
|---:|---|---:|---:|---|
| `0` | $7^{1}$ | `3` | `1` | Eager `BigInteger` ($\le 4096$ bits) |
| `1` | $7^{2}$ | `6` | `1` | Eager `BigInteger` ($\le 4096$ bits) |
| `...` | `...` | `...` | `...` | Eager `BigInteger` ($\le 4096$ bits) |
| `10` | $7^{1024}$ | `2,875` | `45` | Eager `BigInteger` (`1438 + 1438 <= 4096`) |
| `11` | $7^{2048}$ | `5,750` | `90` | **`DeferredBigInteger`** (`2875 + 2875 > 4096`) |
| `12` | $7^{4096}$ | `11,499` | `180` | **`DeferredBigInteger`** (256-bit interval) |
| `13` | $7^{8192}$ | `22,997` | `360` | **`DeferredBigInteger`** (256-bit interval) |
| `14` | $7^{16384}$ | `45,994` | `719` | **`DeferredBigInteger`** (256-bit interval) |
| `15` | $7^{32768}$ | `91,987` | `1,438` | **`DeferredBigInteger`** (256-bit interval) |
| `16` | $7^{65536}$ | `183,974` | `2,875` | **`DeferredBigInteger`** (256-bit interval) |
| `17` | $7^{131072}$ | `367,948` | `5,750` | **`DeferredBigInteger`** (256-bit interval) |
| `18` | $7^{262144}$ | `735,896` | `11,499` | **`DeferredBigInteger`** (256-bit interval) |
| `19` | $7^{524288}$ | `1,471,792` | `22,997` | **`DeferredBigInteger`** (256-bit interval) |
| `20` | $7^{1048576}$ | `2,943,583` | `45,994` | **`DeferredBigInteger`** (256-bit interval) |
| `21` | $7^{2097152}$ | `5,887,965` | `92,000` | **`DeferredBigInteger`** (discarded at `n == 0`!) |
| Unwind | $7^{1290701}$ | `3,623,499` | `56,618` | **`DeferredBigInteger`** (256-bit interval) |
| Check | `7^1290701 < 0` | — | `1` (Bool) | **`DeferredBigInteger.compare`** (`+1 != 0 -> False`) |

1. Steps $0 \dots 10$ (up to $2{,}875$ bits = $90$ `int` limbs) use standard `BigInteger.multiply`.
2. From Step $11$ onward ($5{,}750$ bits up to $5{,}887{,}965$ bits), `DeferredBigInteger.multiply` proves the exact bit length of every intermediate product using 256-bit interval arithmetic without allocating multi-hundred-kilobyte limb arrays.
3. Every `multiplyInteger` cost-model charge queries `ExMemory.memInteger`, getting the exact same 64-bit word count (`90`, `180`, `360`, ..., `45,994`, ..., `56,618`) as `cardano-node` and `amaru`.
4. The final `lessThanInteger (7^1290701) 0` check sees `signum == +1` vs `0` and returns `False` immediately.
5. Total budget charged: **`ExBudget(cpu = 9,953,802,388, mem = 990,092)`** — bit-for-bit identical to `cardano-node` and `amaru`, in **62.0–76.4 µs** and **61.9 KB** of total thread allocation.
