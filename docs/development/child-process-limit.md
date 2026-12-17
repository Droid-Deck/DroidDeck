# Child-process checks on OEM Android ROMs

Issues [#713](https://github.com/Droid-Deck/DroidDeck/issues/713) and
[#1083](https://github.com/Droid-Deck/DroidDeck/issues/1083) report ROMs that reject
the global monitor-setting write or omit its Developer options switch. Increasing
`activity_manager/max_phantom_processes` over ADB can still work on these ROMs.

## Detection and verification

- Android 12 (SDK 31) requires a verified process-count setting. Its original
  AOSP implementation does not use the monitor flag to guard count trimming.
- Android 12L and later accept either a disabled monitor flag or a verified
  `max_phantom_processes` value of `2147483647`.
- A readable global monitor setting takes precedence over its system-property
  override. A failed global read does not establish that an override is effective.
- Missing values, permission errors, and failed commands do not establish that
  restrictions have been removed. Overflow and malformed count values are rejected.
- Raising the count limit does not disable every Android process restriction,
  including the separate excessive-background-CPU check.

Some Android versions and OEM ROMs restrict the Activity Manager DeviceConfig
namespace. `READ_DEVICE_CONFIG` is a signature/preinstalled permission, not a
permission a user can grant to a sideloaded APK with `pm grant`. A direct read is
attempted; permission failure remains unknown rather than being treated as
success. The Android 16 Google APIs emulator used for validation allowed this
read, so its max-only cold-start result does not exercise the permission-denied
fallback.

Wireless ADB tries the two setting writes independently, then reads the global
flag, its property override, and the process-count setting. Success depends on
the readback, not on a command merely exiting successfully. Restoring restrictions
also requires verification of both applicable controls. Ordinary repairs do not
change DeviceConfig's global synchronization policy.

A verified shell snapshot bridges only the otherwise unreadable DeviceConfig
count. Global flags and their property override always use current app reads.
The snapshot is held only in the current app process for at most 60 seconds.
Its SDK, build fingerprint, and app-visible settings must still match.
A new verification or child-process limit change clears the previous snapshot;
failed verification cannot reuse an earlier success. Unrelated cached-app cleanup
and background-app limit shell commands preserve the snapshot, subject to the same
expiry and current-setting checks. The old persistent Android 12 acknowledgement
is no longer trusted.

When a saved pairing exists and a local check blocks Steam, the launcher retries
a read-only shell check off the UI thread, at most once every 30 seconds and only
while Wireless debugging is on. Automatic checks use one-second connect and read
timeouts per attempt, including the TLS handshake. Kadb can try five times per
port. After a stale port, the check tries the system property and up to two seconds
of mDNS discovery. Only an explicit repair can fall back to scanning loopback
ports during this verification flow. On ROMs
that hide DeviceConfig, a computer-only ADB change still needs Wireless debugging
verification in DroidDeck. The gate exposes that action even on Android versions
that normally have a Developer options switch. A background verification can
update the setting status, but a queued Steam launch waits until the launcher
resumes. Its blocking conditions are checked again immediately before dispatch.

The current GuestWorkers launch path remains independent of these settings checks.
When it handles the session's process count, the launcher reports `UNCOUNTED` and
allows launch; an explicitly verified disabled limit still reports `DISABLED`.

## Restoring an older Android 12 repair

Older releases wrote `set_sync_disabled_for_tests persistent` and stored the
`android12-off` acknowledgement. This marker never bypasses the launch check.
It only identifies users who may need to undo that older device-wide change,
including after an Android upgrade. Startup and read-only verification do not
change the synchronization policy.

Restoration with this marker requires an explicit in-app confirmation explaining
that Android system configuration updates may be re-enabled. The old release did
not save the previous mode, so the marker cannot prove exclusive ownership or
rule out a later change by another tool. Without confirmation, restoration makes
no system writes. With confirmation, it verifies child-process restrictions first,
then queries the synchronization mode:

- `persistent`: set `none`, then require a successful readback of `none`.
- `none` or `until_reboot`: preserve the current policy.
- An explicitly unsupported mode query: use the older boolean query. A disabled
  result is ambiguous, so resetting it also depends on the explicit confirmation.
  A successful write must read back `false`.
- Missing values, permission errors, failed commands, or unknown modes: report
  incomplete restoration and retain the marker for retry.

When child-process restrictions are already restored, Setup still offers
"Restore older settings" while the marker remains, so a failed synchronization
recovery can be retried without first removing restrictions again.

If the saved pairing no longer works, guided re-pairing requests confirmation
before starting either the pairing service or its guide. The confirmed recovery
intent travels with that pairing session. Cancellation starts neither. If another
pairing is active, the app leaves it running and asks the user to retry after it
finishes. The new guide stays closed so the earlier result cannot acknowledge
the recovery. An ordinary pairing can reopen its own guide while waiting for
a code. This does not restart the service or join a recovery session.

Cancellation stops admission of new commands immediately. The service waits
for any command already admitted to return before reporting idle, without
blocking the UI thread. Cancellation cannot roll back a command sent to Android.
A partial recovery failure refreshes the process status while preserving its
specific diagnostic and the recovery marker. A typed partial-recovery error is
not retried as a stale connection; port rediscovery still handles connection
failures. A canceled pairing cannot commit a stale verification or clear the
recovery marker after its final query returns. Cancellation and result publication
share an operation lock, so an already-started result commit finishes before
cancellation returns.

Clear the marker only after the full operation succeeds. These commands have no
ownership or compare-and-set facility, and a device restart may be needed before
configuration updates resume. No-marker or interrupted older operations cannot
be inferred from a disabled synchronization mode alone.

## Sources

- [Android 12 count trimming](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-12.0.0_r1/services/core/java/com/android/server/am/PhantomProcessList.java#L421)
- [Android 12L monitor guard](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-12.1.0_r1/services/core/java/com/android/server/am/PhantomProcessList.java#L423)
- [Global flag and property precedence](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-13.0.0_r1/core/java/android/util/FeatureFlagUtils.java#L139)
- [DeviceConfig read permission](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-13.0.0_r1/core/java/android/provider/DeviceConfig.java#L1198)
- [Permission protection level](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-13.0.0_r1/core/res/AndroidManifest.xml#L3490)
- [Synchronization mode and legacy query compatibility](https://android.googlesource.com/platform/frameworks/libs/net/+/a9f72028e7e51f3808108e08611dc785beafccb3/common/testutils/host/com/android/testutils/DisableConfigSyncTargetPreparer.kt#45)
- [DeviceConfig synchronization and restart](https://source.android.com/docs/core/connect/time#configure-a-device-using-the-device_config-service)
- [Separate background CPU check](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-13.0.0_r1/services/core/java/com/android/server/am/ActivityManagerService.java#L15196)

## Validation

Run `PhantomProcessLimitTest`, `WirelessAdbFixTest`, and
`PhantomProcessGatePageTest`, `LegacyDeviceConfigSyncTest`, and
`LegacySyncRecoveryDialogTest` with Gradle's `testReleaseUnitTest` task. These cover
reported readback values, independent write failures, strict restoration,
short-lived verification, access to Wireless debugging on newer ROMs, and
confirmed legacy synchronization restoration, cancellation, and failure retry.

These tests do not establish physical-device compatibility. HyperOS/MIUI and
Realme UI still need device testing for write permissions, pairing, repeated
launches, Developer options changes, and a device reboot.
