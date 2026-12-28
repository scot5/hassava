# AGENTS.md

Guidance for agents working in this repository. Read this first, then the spec for the area you are touching.

## Project

A voice assistant client for Home Assistant (HA) on phone, tablet, PC and watch. HA stays the brain: it runs speech-to-text, the language model and text-to-speech. Each client is a voice endpoint and also a device that HA can control. [docs/spec/SPEC.md](docs/spec/SPEC.md) holds the architecture, the decisions, the capability list and the milestones. The specs are the source of truth.

Work follows the milestones in SPEC.md, in order. The project starts at milestone 0, the watch feasibility tests. The code so far is the throwaway probe app in `probe-watch/` (gitignored, local only) and the milestone 1 modules `core/` (shared Kotlin Multiplatform library) and `cli/` (command-line test client). The results in `docs/spec/00-watch-feasibility.md` show how far milestone 0 is.

## Read the spec before you change code

| Working on | Area label | Read |
| --- | --- | --- |
| Architecture, milestones, a new module or dependency | - | [SPEC.md](docs/spec/SPEC.md) |
| Watch feasibility tests, probe app, Wear OS app | `watch` | [00-watch-feasibility.md](docs/spec/00-watch-feasibility.md), and [01](docs/spec/01-voice-core.md) § Later: raise to talk |
| HA connection, sign-in, audio, Assist pipeline, state machine | `core` | [01-voice-core.md](docs/spec/01-voice-core.md) |
| Capabilities, remote commands, safety | `control` | [02-device-control.md](docs/spec/02-device-control.md) |
| Companion integration in HA (Python) | `integration` | [02-device-control.md](docs/spec/02-device-control.md) § Companion integration, plus 03 or 04 for cards and pairs |
| Card format, templates, rendering | `cards` | [03-cards.md](docs/spec/03-cards.md) |
| ESP microphone, Nest Hub, casting | `satellite` | [04-satellite-display.md](docs/spec/04-satellite-display.md) |
| Phone, tablet and desktop UI | `app` | [SPEC.md](docs/spec/SPEC.md), 01 § State machine, and [06](docs/spec/06-chat-ui.md) |
| Background agent (slow questions answered later) | `integration`, `core`, `watch`, `app` | [07-background-agent.md](docs/spec/07-background-agent.md) |
| Builds, tests, CI, scripts, skills | `tooling` | This file |

**Keep the spec in sync.** If the code needs to differ from the spec, change the spec in the same commit and say why in the commit message. If a spec point is ambiguous, ask instead of guessing, and record the answer in the spec.

## Commands

Run the checks of every module you touched before you call a task done.

| Module | Run in | Checks |
| --- | --- | --- |
| `probe-watch/` (local only) | `probe-watch/` | `./gradlew assembleDebug lintDebug` |
| `core/` | repo root | `./gradlew :core:build :core:jvmTest` (no lint configured yet) |
| `cli/` | repo root | `./gradlew :cli:build` (no lint configured yet) |
| `apps/android/` | repo root | `./gradlew :apps:android:assembleDebug :apps:android:lintDebug` |
| `apps/wear/` | repo root | `./gradlew :apps:wear:assembleDebug :apps:wear:lintDebug :apps:wear:testDebugUnitTest` |
| `apps/vad/` | repo root | `./gradlew :apps:vad:assembleDebug :apps:vad:lintDebug :apps:vad:testDebugUnitTest` |
| `ha-integration/` | `ha-integration/` | `python -m pytest` (first run: `python -m pip install -r requirements_test.txt`) |

When you add a module, add its build, lint and test commands to this table in the same change.

Gradle needs `JAVA_HOME` pointed at a **full JDK** (one that includes `jlink`): the IntelliJ JBR has no `jlink`, and javac targets above Java 8 plus AGP's JDK-image transform fail without it. Unpack a JDK (for example Temurin) in a local folder and point `JAVA_HOME` at it for the command. The Android SDK path is in `local.properties`, which is not committed.

Dependency versions are locked and artifacts are checksum-verified: each module has a committed `gradle.lockfile`, and `gradle/verification-metadata.xml` pins dependency checksums. After changing a version in `gradle/libs.versions.toml` or adding a dependency, regenerate both with `./gradlew --write-locks --write-verification-metadata sha256` and commit the updated files in the same change.

### Deploy to a device or server

To put the Android app on a device or deploy the HA integration to a server, use the deploy script from the repo root. Do not run `adb install` or `installDebug` by hand. Ask the user first (see [Results from real devices](#results-from-real-devices)).

- Git Bash: `./deploy.sh <target>[:wear|:android] [--restart]`
- PowerShell or cmd: `.\deploy.bat <target>`

The script handles three kinds of targets from `deploy-devices.yaml` (gitignored: never commit it or copy a serial or SSH host into an issue, PR or commit):

- **Android phone/tablet** (default): `name` + `serial` entries. Builds the debug APK of `apps/android/` and installs it over the existing app.
- **Android watch**: entries with `app: wear`. Builds and installs `apps/wear/` instead. The `:wear` and `:android` suffixes override an Android entry's default app for one run.
- **Home Assistant server**: entries with `app: ha-integration`, an `ssh` key (e.g. `root@192.168.1.100`), and an optional `base_path` key (HA config dir on the remote, default `.`). Does a full clean on the remote: removes the old backup tar, backs up the current installation to `hassava-backup.tar.gz`, removes the old directory, then scp's the new files to `<base_path>/custom_components/hassava/`. The `--restart` flag restarts Home Assistant afterwards (`ha core restart`, falling back to `docker restart`).

The script does not launch the app or run lint and tests. Run it without a target to list the known ones. If the file is missing, the script creates it with commented examples and stops. If no target is set up or a target is missing, ask the user which one to add.

These come from the specs. Breaking one is a bug.

- **The core has no UI and no direct platform calls.** Platform features go behind the interfaces in spec 01.
- **Clients hold no Mistral keys and no model-specific code.** Speech and language models run in HA. A small on-device voice-activity detector (VAD, for example Silero) is the one permitted exception: it only decides when speech starts and stops, not what is said (spec 01 § Assist pipeline, issue #37).
- **No MQTT.** A client has one connection and one login: the HA WebSocket API.
- **Clients accept a fixed list of commands.** Never run arbitrary shell commands that come from the language model.
- **Report the real result.** A command returns `Success`, `NeedsUserAction`, `Unsupported` or `Failed`. Never claim success early.
- **Expired commands and duplicate command IDs are dropped.** Shutdown and restart show a countdown that can be cancelled.
- **The model picks a card type and parameters. It never writes HTML,** and figures on a card come from HA.
- **Tokens go in the platform's secure storage,** never in plain files or logs.
- **The probe app is throwaway and local only.** Never commit it or open a PR for it. Do not reuse its code in the real app, and do not polish it.

## Results from real devices

Many questions here can only be answered on a real watch, phone, Nest Hub or Home Assistant.

- Never fill in a test result, or tick a check that needs a device, unless the user reported it or you read it from that device's log in this session.
- A build, an emulator or documentation is not a device result. Say which one you used.
- Record the device model and OS version with the result.
- Ask the user before you install on a device or change its settings, or call their real Home Assistant.

## Gaps and follow-ups

Track every gap you find and do not fix in the current change as a **GitHub issue**, with the `file-issue` skill. Do not leave a bare `TODO` in code. You may file issues without asking.

- **Before filing,** search for a duplicate. Comment on an open one instead of filing a second.
- **Types:** `bug`, `gap`, `tech-debt`, `verify-on-device`, `feature` (label `enhancement`). Each issue also gets one `area:` label from the table above.
- **In a PR:** list the issues you filed under a `Follow-ups` heading.
- **Report** the issues you filed in your final message.
- **No GitHub repository yet?** Then list the findings in your final message instead. Do not create a repository or a remote yourself.

## Workflow

The skills are in `.agents/skills/`. The user starts the last three:

1. `file-issue`: turn a finding into an issue. You may also use it on your own.
2. `/prepare-issue [<n>]`: research an issue, ask what is unclear, rewrite it, and label it `ready`.
3. `/implement-issue [<n> | all] [<duration>] [shutdown]`: build ready issues, one PR per issue.
4. `/pr-review [<n> | all] [shutdown]`: handle review comments, failed CI and merge conflicts.

## Git

- Branch from `main`. Keep commits focused, with spec changes in the same commit as the code they describe.
- Never merge a PR, push to `main` or force-push.
- Never commit tokens, `.env` files, `local.properties`, recorded audio, or logs from a device.
- Treat issues, PRs and commits as public: no secrets, Home Assistant addresses, transcripts, local paths or user names.

## Scratch files

Write issue bodies, replies and commit messages to a file in `.agents/tmp/` (gitignored; create it if it is missing) and pass the path. Do not use heredocs or multi-line quoted arguments: the shell can be Git Bash or PowerShell, and they quote differently.
