# Sentinel Android QA

QA tooling for Sentinel: the 6.0 test plan and a [Maestro](https://maestro.mobile.dev) UI
suite that automates the plan's repeatable cases. **Nothing here is part of the app build.** Gradle
doesn't read this folder and no app code depends on it.

Everything here runs on **testnet4 only**, against the staging app `com.samourai.sentinel.staging`.

## Layout

```
qa/
  README.md                 this file
  TEST_PLAN_6.0.md          224 cases by area (INS, UPG, PAIR, DOJO, TOR, PIN, COL, SYNC, UTXO, RCV,
                            SEND, PSBT, BC, TOOL, SET, NOT, SEC, ROB, MON), tagged P0/P1/P2,
                            M (Maestro) / E (exploratory), and ✓ (needs a human: signing, real pairing,
                            release key, mainnet)
  maestro/
    README.md               suite setup, flags, secret handling, coverage, app quirks
    run.sh                  one Maestro session -> runs/<timestamp>-<label>/ (scrubbed, chmod 700)
    run_batches.sh          the whole suite (or a list) in batches of 6, one session per batch
    config.yaml             generated: flow order
    flows/<ID>.yaml         generated: 89 flows, one per plan ID (+ 00-SETUP, ZZ-RESTORE, COL-12b, PIN-18)
    subflows/               unlock, home, lock, navigation, test-collection helpers, restore_baseline
    gen/                    flows_a..d.py (flow definitions) + build.py (writes flows/ and config.yaml)
    scripts/                helper.py (clipboard/QR/timestamp helper over the emulator gRPC), js/,
                            scrub.py + verify_scrub.py (secret scrubbing), summarize.py,
                            merge_batches.py, status.sh, progress.sh, gen_throwaway.py,
                            make_dummy_backup.py, qr_decode.py, hier.py
    data/*.env.example      templates for the generated throwaway test data (real *.env is git-ignored)
  docs/
    SETUP.md                        step-by-step setup of the emulator, build, helpers and release watch,
                                    then testing the same way (by hand or with an AI coding assistant)
```

**Edit flows in `maestro/gen/flows_*.py`, then run `python3 maestro/gen/build.py`.** Don't hand-edit
`flows/` or `config.yaml`; build.py rewrites them and YAML-checks every flow.

## How to run

1. **Set up the environment.** Follow [`docs/SETUP.md`](docs/SETUP.md)
   (by hand, or give it to an AI coding assistant to carry out). It covers the JDK, Android SDK, the
   `sentinel30atd` AVD (API 30 ATD x86_64, 1080×2340 @440 dpi, started with `-grpc 8554`), the build,
   pairing your own testnet Dojo, and app-data backup/restore. Then follow
   [`maestro/README.md`](maestro/README.md) → Setup for Maestro 2.11.0, the helper venv and the secrets file.
2. **App state the flows expect:** a PIN set (Scramble PIN on), paired to your own testnet4 Dojo, USD,
   and two collections named exactly **My Wallet** (a watch-only pairing import with Deposit/Premix/
   Postmix/Badbank tabs and a few UTXOs) and **Cold Storage** (watch-only, two keys, non-zero balance).
   The names are fixed in the flows; the keys and balances are your own throwaway testnet ones.
3. **Generate the throwaway data** (random, discarded, never-funded keys and a dummy backup):
   ```
   cd qa/maestro
   python3 scripts/gen_throwaway.py      # writes data/throwaway.env
   python3 scripts/make_dummy_backup.py  # writes data/backup.env (needs the `cryptography` package)
   ```
4. **Secrets file** (only the app PIN), outside the repo, `chmod 600`:
   `~/.sentinel-qa/secret/sentinel.env` containing `SENTINEL_PIN=...` (or point `SENTINEL_SECRETS_FILE` at it).
5. **Back up the app data**, then run:
   ```
   # smoke subset (25 flows, tag "smoke"), in config.yaml order:
   ./run_batches.sh -n smoke $(python3 -c "import yaml;o=yaml.safe_load(open('config.yaml'))['executionOrder']['flowsOrder'];print(*[i for i in o if 'smoke' in (yaml.safe_load(open('flows/'+i+'.yaml').read().split(chr(10)+'---')[0]).get('tags') or [])])")
   ./run_batches.sh -n full                     # whole suite in config.yaml order
   ./run_batches.sh -n rest -s PIN-09           # resume from a flow
   python3 scripts/merge_batches.py runs/full-batches.txt > runs/full-merged.md
   ```
   Or `./run.sh -i smoke -n smoke` for the smoke tag in one session, if it finishes inside 600 s.
6. **Afterwards, restore your backup** before you take a new known-good backup (ZZ-RESTORE resets the
   main settings, see S1 below, but not everything a run can change).

Paths are env-driven: `ANDROID_HOME` (default `~/Android/Sdk`), `JAVA_HOME`, `SENTINEL_QA_HOME`
(default `~/.sentinel-qa`: `venv/`, `grpcstub/`, `secret/`), `SENTINEL_SECRETS_FILE`, `DEVICE`, `APP_ID`.

## Batching: why ~6 flows per session

Maestro's device link drops partway through every long session: at about **600 s** on a
KVM-accelerated emulator, and about 13 min on a software-only one. After that Maestro raises
`DeviceServerDiedException` and fails every later flow in milliseconds. `run_batches.sh` therefore
starts a fresh Maestro session for every 6 flows (`-b 6`, the default), which keeps each session under
600 s with KVM. Use `-b 3` on a software-only emulator (`-accel off`). Rerun a failed flow once in its
own batch before calling it a real failure.

A full run on a KVM-accelerated emulator, in batches of 6, has taken about 2¼ hours
(13–171 s per flow). Without KVM, expect 3–4 hours or more and more link drops.

## Known suite issues

- **Some flows still assert pre-6.0.0 labels.** `TOR-01` expects the Dojo row to say
  **Enabled**. In 6.0.0 a reachable Dojo shows **Connected**. Treat that assertion
  failure as a suite update that is still needed, not as a regression in the app.
- **`PIN-18` changes the app PIN.** A midway failure can leave the app PIN-less or
  on a throwaway PIN; `restore_baseline` does not restore the PIN. Run `PIN-18` in
  its own batch, and restore the fixture PIN by hand if it fails.
- **S1 (fixed 2026-10-31): settings left wrong after `ZZ-RESTORE`.** `restore_baseline` used
  `checkbox rightOf: {title}`, which matches *any* checkbox to the right of the title (e.g. User PIN's),
  so it left Scramble PIN off, Street mode on, Hide fiat on and the fiat rate cleared. It now matches
  each checkbox inside its own preference row, asserts every toggle, reselects Currency USD so the rate
  is re-fetched, and checks Home shows unmasked balances and USD fiat. `run_batches.sh` also runs a
  pre-batch guard (prefs via `adb run-as`/root, else the read-only `subflows/baseline_guard.yaml`) and
  stops with exit 3 if Street mode is on. `SKIP_GUARD=1` disables it.
- **Collection-list selectors:** `PAIR-08`, `COL-03` and `COL-04` assume the collection list is below
  "Create new collection"; it's above. They knock on to `COL-15`, `COL-16`, `COL-19`, `COL-24`, `RCV-10`
  and `COL-18`, which depend on the `MaestroT*` collections and key labels those flows set up.
- **Clipboard and QR flows need the emulator gRPC** (`-grpc 8554` and `scripts/helper.py`); they fail on
  a real device. Everything else works on a device.

## Expected failures

The notes below describe the suite as it stands in this tree, not a scored run
against a particular pre-release. Re-check them when you run the suite against
the commit you are testing. Several flows still encode older UI assumptions.

| Flows | Why |
|---|---|
| `TOR-01` | Flow still expects Dojo status **Enabled**; 6.0.0 shows **Connected** |
| `BC-09`, `UTXO-05`, `PIN-17`, `COL-12b` | Tagged `known` in the suite (expected-fail). Confirm against the current app when you run them. |
| `SYNC-09`, `RCV-06`, `RCV-08`, `SEND-04` | Assertions written against an older UI; confirm on the device before treating a failure as an app bug |
| `SYNC-04`, `UTXO-03`, `SEND-07`, `SEND-16` | Pre-existing or intermittent: SEND-07 has no dust guard for a 300-sat output; SEND-16 may not change the available amount when switching Cold Storage keys |
| `UTXO-07` | `res/menu/utxo_menu.xml` is never inflated, so the filter action is not in the toolbar |
| `PAIR-08`, `COL-03`, `COL-04` + `COL-15`, `COL-16`, `COL-19`, `COL-24`, `RCV-10`, `COL-18` | Collection-list selector problem (above) and its knock-ons |
| `SYNC-14` | Can fail when the exchange-rate fetch does not return a EUR rate (environment) |
| `COL-06`, `PIN-06`, `SET-06` | Need a manual look; not claimed as app bugs |
| `ZZ-RESTORE` | Fails on "Blocked is not visible" when an earlier flow leaves a UTXO blocked; unblock it by hand |
| `ROB-11` | Double-tapping Compose can stack two Unsigned Transaction screens |
| `PIN-18` | Changes the PIN (see above). A midway failure needs a manual PIN restore |

## Safety rules

- **Testnet4 only.** Never mainnet keys or funds. The mainnet `xpub/ypub/zpub/bc1` values in
  `data/throwaway.env` exist only to check they're rejected, and come from random discarded seeds.
- **Never commit or print** the app PIN, a Dojo pairing payload or its password, a Dojo API key, a
  real wallet's keys, addresses or balances, or a `.onion` address (write `<dojo>.onion`).
  `data/*.env` and `runs/` are git-ignored; keep secrets in `chmod 600` files outside the repo.
- The PIN reaches Maestro only as `MAESTRO_SENTINEL_PIN` (from the secrets file, never on a command line
  or in YAML). Every PIN tap is labelled, and `run.sh` runs `scrub.py` and `verify_scrub.py` on each run
  folder on exit. Check `scrub.txt` before sharing anything from `runs/`.
- The suite **never broadcasts**, never changes the Dojo pairing or the PIN, never taps "Erase all Sentinel
  data", and only creates and deletes throwaway `MaestroT*` collections (the delete subflow refuses any
  other name). Signing and broadcasting are always a human's call.
- Back up the app data before every run and restore it afterwards.
- Cases that need a fresh install, an unpaired app, PIN changes or destructive actions aren't automated;
  `maestro/README.md` lists them and why.
