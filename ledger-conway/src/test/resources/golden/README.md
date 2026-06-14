# Plutus translation goldens (offline ScriptContext oracle)

`translations-conway.cbor` — vendored from `IntersectMBO/cardano-ledger`
`eras/conway/impl/golden/translations.cbor` (fetched from `master`, 2026-06-14;
Apache-2.0). 100 `TranslationInstance` records, each a 6-field array:

```
[ [protMajor, protMinor], language(0/1/2 = PlutusV1/V2/V3),
  resolvedUTxO (TxIn -> TxOut, ledger CBOR), tx (Tx, ledger CBOR),
  scriptPurpose (as-index [tag, idx]), resultTxInfo ]
```

`resultTxInfo` is the **node-produced `TxInfo`** in a **cborg-Generic structural**
encoding (`[ctorIdx, fields...]` per constructor; newtypes wrapped as `[0, inner]`;
Haskell `Maybe` = `Nothing`->`[0]`/`Just`->`[1,x]`), **NOT** the Plutus `Data`/
`toBuiltinData` byte form bean emits — so diff at the **value level**
(`TranslationGoldenTest`), not raw bytes. bean's `Data` byte-encoding is already
conformance-exact, so value-equality implies byte-equality.

Regenerate upstream with `cabal run cardano-ledger-conway:gen-golden` (deterministic).
