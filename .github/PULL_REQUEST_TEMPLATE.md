## Summary

<!-- Describe what this PR changes and why. Link related issues: Closes #123 -->

## Change Type

- [ ] Bug fix (`fix`)
- [ ] New feature (`feat`)
- [ ] Documentation / In-app help / Tutorial (`docs`)
- [ ] Refactor / Internal cleanup (`refactor`)
- [ ] Plugin / SDK / Build / CI (`chore` / `ci`)

## Verification

<!-- List the commands run and manual checks performed. -->

- [ ] Unit / contract tests passed (`./gradlew unitTest` or targeted `:test --tests`)
- [ ] Editing changes verified: undo/redo replay, save & reopen `.psd2live`, export readback (if applicable)
- [ ] Plugin build tests passed (`./gradlew pluginBuildTest`, if applicable)

## Compliance Checklist

- [ ] **Module & license boundaries**: MIT modules do not depend on GPL modules; `application` does not depend on `ui`/Compose (`LayerDependencyTest`)
- [ ] **Replayable & deterministic**: New edits serialize into `RigEditOverlay` / `authoringJournal`; no random UUIDs in model/export IDs
- [ ] **4-language parity**: Updated `zh`, `en`, `ja`, `ko` for any new UI strings (`Messages*.properties`), in-app manual (`manual/`), or formal docs (`docs/`)
- [ ] **No proprietary or local files**: No third-party proprietary binaries or private local files committed
