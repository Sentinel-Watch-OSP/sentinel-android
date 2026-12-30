# Release notes

Optional notes for a tagged build. Pushing the tag is enough; `versionName`
and `versionCode` in Gradle are not edited by hand.

When a `v*` tag is published, the GitHub Release body starts with
`release-notes/<tag>.md` from that commit when the file exists. The name
includes the leading `v`, for example `release-notes/v5.1.3-dojobay.5.md`.
GitHub's generated notes (pull requests and issues since the previous tag)
follow that file.

A tag with a pre-release suffix (a hyphen after the version numbers,
including `-dojobay.`) is published as a pre-release. A tag with no suffix
is a full release.

From 6.1, a stable release carries the signed production APK, the source
zip, `SHA256SUMS`, `MESSAGE.txt`, `UPDATE-NOTICE.txt` and the BIP47
signature files. Pre-releases on the community fork attach the signed
staging APK and `SHA256SUMS.txt`. See [`README.md`](../README.md#verify-the-apk)
for details.

## In-app What's new

When the release has changes a person would notice, add them to
`app/src/main/assets/whats_new.json` in the same commit as
`release-notes/<tag>.md`.

- `version` is the tag without the leading `v`. It has to match
  `versionName` exactly, or the popup does not appear.
- `entries` is a few short lines, in plain language, usually three to
  five. v6.1.0 has six entries.
- No amounts, balances, account ids, or keys. The popup can be on
  screen while Street mode is on.
- A release that is only bug fixes gets no entry. The popup stays hidden.
- Skipping versions shows the notes for the installed version only.
  The address in the popup points at that version's GitHub release
  for anything in between. The app does not open or fetch that page.

```json
{
  "versions": [
    {
      "version": "5.1.3-dojobay.17",
      "entries": [
        "One short line a person can act on.",
        "Another short line.",
        "A third short line."
      ]
    }
  ]
}
```
