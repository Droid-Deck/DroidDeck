# Component sources

Open **Components**, select a component, and use **Sources** immediately to the
left of Refresh. Add a GitHub `owner/repository` or repository URL, change row
visibility, then press **Save**. Closing the menu discards unsaved edits.

Each component has its own list. Built-in repositories can be hidden; added
repositories can also be removed. Hidden sources are not checked and their
available downloads disappear. Downloaded components remain available offline,
including after their source is removed. Adding a repository does not install a
package or change the active component. Added GPU repositories supply manual
driver choices. Adreno Auto selects DD-Turnip from the built-in Drivers-CI source.

**Updates** uses the same editor. **Update from** explicitly selects the repository
whose catalog is followed. Hiding that selected repository stops its checks;
DroidDeck does not switch to another fork. The selected channel stays associated
with the selected repository.

With **Catalog branch** blank, the built-in DroidDeck-CI source reads the branch
configured in the APK (`DROIDDECK_UPDATE_CATALOG_BRANCH`, normally `main`).
Added repositories follow their default branch. Published install links require
the built-in source on the APK’s configured branch because build identifiers
can overlap across forks.
Set a branch such as `dev` or `wallentx/powervr` to use that branch's catalog instead.
Branch names are case-sensitive. Branch edits take effect only after **Save**.
Each branch selection has its own cached catalog, and changing branches preserves
the selected repository and update channel. A missing explicit branch does not
fall back to another branch.

GitHub rate limits produce a message asking you to try again later.
Cached releases stay available, and refresh requests wait for GitHub's retry or
reset time before trying that host again. An Updates source must publish
`catalog.json` on its default branch, or on the branch explicitly selected in
Sources. A missing repository or catalog gets a separate error.

## Release identification

Existing component release conventions remain supported. New producers should
attach a schema-1 sidecar to the same GitHub release as the archive. The sidecar
identifies the component and the exact asset; release tags remain producer-owned.
GitHub must report SHA-256 digests for both the sidecar and archive. The declared
archive name, size, and SHA-256 must match that release's asset metadata.

| Component | Preferred sidecar | Existing convention |
| --- | --- | --- |
| FEX, DXVK, VKD3D | `droiddeck-component-<component>.json` | WCP files under the release tags below |
| Proton | `droiddeck-component-proton.json` | Existing ARM64 GE, CachyOS, and DroidDeck Proton archive names |
| Turnip | Existing driver archive names | Banners-Turnip, WinNative, and `DD-Turnip-vX.Y.Z.zip` formats |
| App updates | `catalog.json` on the repository's default or selected branch | Existing schema-1 update catalog |

WCP tag mappings:

| Release tag | Component |
| --- | --- |
| `FexCore-Linux` | `fex` |
| `Dxvk-Linux` | `dxvk` |
| `Dxvk-arm64ec-Linux` | `dxvk` |
| `Dxvk-gplasync-Linux` | `dxvk` |
| `Vkd3d-proton-Linux` | `vkd3d` |

A WCP sidecar can describe one archive with `artifact`, or several with
`artifacts`. The downloaded WCP's `profile.json` must declare the matching
component type. For example:

```json
{
  "schema": 1,
  "component": "dxvk",
  "artifact": {
    "name": "dxvk-custom.wcp",
    "size": 123456,
    "sha256": "<64 lowercase hexadecimal characters>"
  }
}
```

Publish the Proton sidecar and its archive together on a GitHub release with
**Set as a pre-release** cleared. Proton discovery skips sidecars on prereleases.
The sidecar declares a stable variant, a display name, and a case-sensitive
`prefix` for the extracted Proton directory. In the example below, package
the tool under `My-Proton-1.0/` inside `my-proton-aarch64.tar.xz`. The archive
filename must match `artifact.name` exactly. The directory name must start
with `My-Proton`, including capitalization.

```json
{
  "schema": 1,
  "component": "proton",
  "variant": "my-proton-arm64",
  "name": "My Proton",
  "prefix": "My-Proton",
  "artifact": {
    "name": "my-proton-aarch64.tar.xz",
    "size": 123456,
    "sha256": "<64 lowercase hexadecimal characters>"
  }
}
```

DroidDeck keeps unfinished Proton installs under
`compatibilitytools.d/.droiddeck-pending/` until Android approves the complete
tool. Older guests that scan the top level cannot pick up those installs.
If you used an earlier experimental build, select the **ARM64 Steam client**
and start **Steam mode** with the current build before downgrading. Desktop
mode and x86-64 Steam skip the migration.

1. Stop Steam and wait for Proton installs and updates to finish.
2. In Android Settings, open DroidDeck’s app info and choose **Force stop**.
   Keep the app stopped through the downgrade. Reopening it can start a
   background install and invalidate the check.
3. From an independent shell with access to the stopped app’s private data,
   set `APP_FILES` to that installation’s Android `files` directory. Check the
   ARM64 Steam tree without starting the app or its guest.

```sh
cd "${APP_FILES:?Set APP_FILES to the stopped app files directory}/linuxfs/root/.local/share/Steam/compatibilitytools.d" &&
  find . -mindepth 2 -maxdepth 2 \( -name .droiddeck-registration-pending \
    -o -name .droiddeck-publication-pending \) -print
```

Proceed only if the command succeeds and prints no paths. If a marker
remains, reopen the current build and go to **Components → Proton**. If you
removed the tool’s source, open **Sources**, add the same GitHub
`owner/repository` again, and press **Save**. A hidden source can stay hidden.
Choose **Retry** for the interrupted install, wait for it to finish, and
repeat all three steps.

### Cancel an unfinished install on the device

You can abandon an unfinished install without a shell or a Steam backup.
With Steam stopped, open **Components → Proton** on the current build.
Choose **Cancel install** beside **Retry** and confirm. This removes only
the unfinished placement. It keeps the previous installed build, any repair
backup, and your Steam settings. You can still start the install manually.
If you cancel a repair, the old copy was already unable to run. It stays
in the repair backup so a later reinstall can recover its user settings.
If the source was removed, add it back first so DroidDeck can match its receipt.
If you have a saved session, resume it and exit normally before cancelling.

Cancellation does not fix a damaged Steam configuration. If you plan to
downgrade, check for other unfinished installs as described above.

### Recover a Steam configuration

If the log says `steam-compatibility: cannot confirm the Steam catalog`,
check `$APP_FILES/linuxfs/root/.local/share/Steam/config/config.vdf`.
With Steam stopped, **Retry** can create a missing file but cannot repair an
existing file that is unreadable or lacks the `InstallConfigStore → Software → Valve → Steam`
section. Follow steps 1 and 2 again. From the independent shell, back up the
current file separately, then restore a known-good copy from this installation
with its original ownership and permissions.

Without a trusted backup, you can start with a fresh Steam configuration.
This resets settings and per-game compatibility mappings stored in that file
and may require signing in again. If you need to keep them active, stay on
the current build until you can recover the configuration.

To start fresh, first confirm the file is malformed and that Steam and
DroidDeck are stopped. Fix storage or permission errors before proceeding.
From the independent shell, move the file into a new private backup directory
on the same filesystem. Leave all Proton directories and pending markers intact.

```sh
cd "${APP_FILES:?Set APP_FILES to the stopped app files directory}/linuxfs/root/.local/share/Steam/config" &&
  test -f config.vdf && test ! -L config.vdf &&
  backup=$(mktemp -d ./config-backup.XXXXXXXX) &&
  mv config.vdf "$backup/config.vdf" &&
  printf 'Saved original in %s\n' "$backup"
```

If the move fails, stop and check the file and directory permissions.
After restoring a good copy or moving the malformed file aside, reopen the
current build and choose **Retry** before starting Steam. With no file, the
guest creates a minimal configuration. Keep the backup for later recovery.
Verify the install completes and repeat all three checks before downgrading.

If the app restarts during the check or before the downgrade, repeat the
steps. If **Retry** is unavailable or you cannot verify the stopped tree,
restore your pre-upgrade Steam tree before running an older guest or stay
on the current build.

## Publishing an update catalog

An update catalog must identify its configured repository in `ciRepo`. Its
`sourceRepo` identifies the application source repository. APK release URLs must
belong to one of those repositories. Actual APK signatures, signer lineage,
package identity, version, size, and digest are verified before installation;
catalog signer text alone is not proof. Another signing key cannot silently
replace an installed application.

The publisher uses `main` for Droid-Deck/DroidDeck-CI and the destination
repository’s default branch for forks. Before publishing, set `CI_GITHUB_TOKEN`
to a token with **Contents: write** access to the destination repository.
Use `--dry-run` to print the generated catalog without publishing it.

```sh
python3 tools/release/update_catalog.py \
  --source-repo owner/repository --ci-repo owner/repository
```

Pass `--branch dev` to publish to a particular branch, and select that same
branch in the app’s Sources editor. Preview tags use `main-<commit>` regardless
of the branch containing `catalog.json`.

## Retiring shared test builds

Each push can add APKs and PR-specific add-on packs to the same test
release. Publishing a new commit keeps the earlier builds until the release
itself expires. A branch can start serving an earlier catalog at any time,
including while another branch is publishing. This uses more release
storage for long-lived PRs. A new catalog lists the APKs for its chosen commit.

Test releases and tags are shared across all catalog branches. Cleanup keeps
them while the PR is open and for three full days after a merge. After that,
the next cleanup can delete them even if no replacement Preview exists.
A PR closed without merging is eligible for immediate cleanup.

The bundled workflows serialize publication and cleanup in the source
repository using the `droiddeck-test-release-writes` job group. Cleanup
rechecks the PR, release and tag before deletion. If you run cleanup manually,
avoid overlapping it with publication or another cleanup of the same CI
repository. Separate repositories do not share Actions concurrency groups.

If cleanup deletes the release but leaves its tag, copy the exact
`pr-N@SHA` value logged before deletion. In **Actions → PR Release Sweep →
Run workflow**, paste it in `resume_tag` in the same source repository.
For a manual run, pass `--resume-tag pr-N@SHA` with the original repository
arguments. Recovery removes only that tag when its target is unchanged,
the release is absent, and the PR is still eligible. A blank workflow
input runs the normal sweep.

GitHub cannot make a PR reopen and a separate repository’s release deletion
atomic. Reopening an eligible PR triggers **Build APK**. If automatic
publishing does not restore the APKs and packs, run **PR Release Publish**
for the reopened PR. Retrying tag cleanup cannot restore assets.

A catalog can stop listing a merged test build earlier, once its Preview
contains the merge. This does not delete the GitHub release or tag. A
catalog entry alone cannot prove that the Preview APK can update every
installed test build, especially when signing keys differ.

For a fork, pass `--source-repo owner/app` for the repository containing the PRs
and `--ci-repo owner/fork` for the repository holding the catalogs and test
releases. The CI repository defaults to `Droid-Deck/DroidDeck-CI` even when
`GITHUB_REPOSITORY` names a fork. Forks adapting the bundled jobs must also
point their CI token and retirement commands at their own repositories.

Cleanup uses the same retention period for every branch. Older calls to
`tools/release/retire_test_builds.py` can still pass `--branch`, but that
option and `DROIDDECK_EXTRA_CATALOG_BRANCHES` no longer affect cleanup.
The publisher’s `--branch` option still selects where to write the catalog.
