# Release signers

Sentinel releases are signed with BIP47 payment codes. Each signer signs with the **mainnet notification address** of their own payment code (child 0 of the code's key, a P2PKH address starting with `1`). A testnet derivation of a listed code never counts.

Threshold: **2 of 3**. A release, and each update notice, needs valid signatures from 2 different payment codes on this list. A code counts once, however many files it appears in.

| Name | Id | Payment code | Mainnet notification address |
|---|---|---|---|
| Max Tannahill | maxtannahill | PM8TJfHaHuh5xgKoEbrkWaBtytb8qrRNYdmHzxiFcvacD6HpyyxvSV3VLKYsr6UvMxB4jvJP4xxNvCp2pRY3cJPNmLB2L8nYEttaFVszXSBjXNMy8cD9 | 1HmVAPcz3hyETMnu4UzgJTw1mmrNcJKVB |
| Tetragrammalol | tetragrammalol | PM8TJRpdSJGjTNo3BqjLFk6CtXE2fB2D4YQdM3AokZ6dUgTqBSP8mANHZcb77K4wUwo5EKaEQKye7RT6W4m2FUh1ZUwRPtxkNPjtF27JUotwRnJjCHhm | 1K7pxnHg7VFvzGwSA9phYGYuLVLGB59xty |
| Wandering King | wanderingking | PM8TJef8p1cVFT7E7AksqERV4zXTnkZJCbnKjZxP7bgSUrDqNjDGdTvEwRPbibJKha4y8sZ5apm3g6TyFvwMiZMDGWtE9cT1qKeoRcTbouJFa3SGkitd | 1NzvtHvdaTz6ErAuni6EPZeWZ4bRzXUMQm |

The id is used in signature file names, for example `RELEASE-BIP47-SIGNATURE.wanderingking.txt` and `UPDATE-NOTICE-BIP47-SIGNATURE.wanderingking.txt`.

## What gets signed

Each signer signs two texts per release, byte for byte as published:

- `MESSAGE.txt`, the release attestation. It names the tag, the commit, `SHA256(SHA256SUMS)`, the APK hash and the APK signing certificate. Its signatures never expire.
- `UPDATE-NOTICE.txt`, the signed update notice intended for a future in-app updater. Sentinel 6.1 does not include an in-app updater, but the offline checker verifies this file. It binds `MESSAGE.txt` by hash and adds the issue and expiry dates. It is re-signed about every 150 days when no release has shipped.

Sign each file's exact contents in Ashigaru (PayNym → Sign message) and save the whole signed-message block as the signature file. Ashigaru Mobile and Ashigaru Desktop both append a blank line and `BIP47: <payment code>`; Ashigaru Desktop also adds a first line, `Ashigaru BIP47 signed message:`. Both layouts are accepted.

## Release tags

Release tags use a lowercase `v`: `v<major>.<minor>.<patch>`, so 6.1.0 is tagged `v6.1.0` (settled in #823). The `Tag` line in `MESSAGE.txt` and `UPDATE-NOTICE.txt` is the tag exactly as created, for example `Tag: v6.1.0`. Release candidates keep the `-dojobay.N` suffix, for example `v6.1.0-dojobay.1`; they're published as pre-releases and never appear in the stable notice.

A future in-app updater will build each download URL from the onion address compiled into the app plus the notice's tag, under `/releases/<tag>/`. It will check that the tag matches `v<major>.<minor>.<patch>` and that the file name matches a fixed pattern, so a mirror can't point the app at another host or path. `V6.0.0` keeps its capital `V` as published; a `Tag` with a capital `V` is only accepted when verifying older files, never written for a new release.

The APK is published as `Sentinel_<tag>_production.apk`, for example `Sentinel_v6.1.0_production.apk`; `V6.0.0` was published as `Sentinel_V6.0.0_production.apk`.

## How to verify

- Ashigaru Desktop (Tools → Verifier) or Ashigaru Mobile (the PayNym message verifier), checking that the address is the one listed above.
- `tools/sentinel-release` in this repository, which applies the rules defined for a future in-app updater.

## Changing this list

Adding or removing a signer, or changing the threshold, takes effect only when two current signers have signed the new list in the same signed-message format, and the change goes through a pull request approved by another maintainer. The new list is also confirmed outside the repository (on the site, and on each signer's own PayNym and profiles). The release that pins a new list is signed by 2 signers from the previous list, and its notice says `Signer list: changed`.

## Machine-readable copy

The release tool reads the block below. It must match the table above and [the schema](../tools/sentinel-release/schema/release-signers.schema.json); `tools/sentinel-release` tests fail if it doesn't, or if an address isn't what its payment code derives to.

<!-- signer-list:begin -->
```json
{
  "format": 1,
  "network": "mainnet",
  "threshold": 2,
  "signers": [
    {
      "id": "maxtannahill",
      "name": "Max Tannahill",
      "paymentCode": "PM8TJfHaHuh5xgKoEbrkWaBtytb8qrRNYdmHzxiFcvacD6HpyyxvSV3VLKYsr6UvMxB4jvJP4xxNvCp2pRY3cJPNmLB2L8nYEttaFVszXSBjXNMy8cD9",
      "notificationAddress": "1HmVAPcz3hyETMnu4UzgJTw1mmrNcJKVB"
    },
    {
      "id": "tetragrammalol",
      "name": "Tetragrammalol",
      "paymentCode": "PM8TJRpdSJGjTNo3BqjLFk6CtXE2fB2D4YQdM3AokZ6dUgTqBSP8mANHZcb77K4wUwo5EKaEQKye7RT6W4m2FUh1ZUwRPtxkNPjtF27JUotwRnJjCHhm",
      "notificationAddress": "1K7pxnHg7VFvzGwSA9phYGYuLVLGB59xty"
    },
    {
      "id": "wanderingking",
      "name": "Wandering King",
      "paymentCode": "PM8TJef8p1cVFT7E7AksqERV4zXTnkZJCbnKjZxP7bgSUrDqNjDGdTvEwRPbibJKha4y8sZ5apm3g6TyFvwMiZMDGWtE9cT1qKeoRcTbouJFa3SGkitd",
      "notificationAddress": "1NzvtHvdaTz6ErAuni6EPZeWZ4bRzXUMQm"
    }
  ]
}
```
<!-- signer-list:end -->
