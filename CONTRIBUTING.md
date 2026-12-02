# Contributing

Thanks for considering a contribution.

## Contributor License Agreement (required)

WakePanel is offered under the AGPL-3.0 and, separately, under commercial
licenses (see [COMMERCIAL.md](COMMERCIAL.md)). Offering both is only possible
if the project holds the necessary rights to every line of code. Therefore
every contributor signs the [Contributor License Agreement](CLA.md) before a
pull request can be merged. You keep the copyright to your contribution; the
CLA grants the project the right to license it under the AGPL and under other
terms, including commercial ones.

A Developer Certificate of Origin (`Signed-off-by`) alone is not enough for
this, because it does not grant the right to relicense.

## Practicalities

- Open an issue first for larger changes, so we can agree on the approach.
- Every source file starts with `SPDX-License-Identifier: AGPL-3.0-only`.
- Keep the detector (`motion/`) free of Android dependencies. A detector change
  needs a scenario in `Scenarios.kt` / `ScenarioTest.kt` that shows the
  improvement and keeps the others green.
- `./gradlew :motion:test :app:testGithubDebugUnitTest :app:lintGithubDebug` must pass.
- Only free-software dependencies (the app must stay buildable for F-Droid):
  no Google Play Services, no Firebase, no proprietary ML SDKs.
- Real-device reports are very welcome: tablet model, Android version, which
  screen-off method works, and whether the camera keeps running with the
  screen off. Use the "device report" issue template.
