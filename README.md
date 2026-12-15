# Foldcade Thor

A root device-controls plugin for [Foldcade](https://github.com/predmore/foldcade)
on the AYN Thor. It exposes fan, stick lights, per-screen brightness, panel power
and per-game fan settings through Foldcade device protocol 1. It also links Hokkaido saves
for sync and lets Foldcade manage app access and restart emulators. Foldcade does not
need root. This app bundles no modules or native binaries.

## Requirements and setup

Android 13 or newer, Magisk, and the relevant
[thor-features modules](https://github.com/Wingdom/thor-features):

| Control | Module |
| --- | --- |
| Fan and per-game fan | thor-fanctl |
| Stick lights | thor-stickfx |
| Independent brightness | thor-screenbright, active after reboot |
| Panel power | thor-screenblank |
| Display ID lookup (optional) | thor-screenmove |
| Per-app profiles (optional) | thor-appwatch |

1. Install Foldcade Thor and open it to check root and module availability.
2. Magisk 31 never prompts for root. Open **Magisk › Superuser › +** and add
   **Foldcade Thor**, then tap **Check again** in this app.
3. Open **Foldcade › Settings › Plugins › Foldcade Thor** and turn on
   **Control this device**.

Missing controls stay hidden. Installing a module needs a reboot; check again
afterward. The launcher activity is a setup/status page. Use Foldcade to change
settings. Debug builds include a local device-check button that temporarily
changes controls and restores them; it has no intent or provider test endpoint.

## Authentication

The device provider accepts only `call()`, from `app.foldcade` or
`app.foldcade.debug`. Android's calling package, binder UID, package UID and exact
current SHA-256 signer set must all match. All rejected calls return
`not_allowed`, log the package and UID, and do no root work.

| Caller | Pinned certificate SHA-256 |
| --- | --- |
| app.foldcade | 36f6883086e694e0a8b245421543063e6b96450970bd4030198543a59e6581ff |
| app.foldcade.debug | b8069324c56de0db74f96afc444763e97b71dfae33440a95755b380b74f36bd2 |

The authority is `app.foldcade.thor.device` (`app.foldcade.thor.debug.device` in
debug builds). A fork must deliberately change the pins for its own launcher.
Root is first probed on an allowed `state` call or when this status page opens,
then on refresh. After a provider restart, a valid authenticated action also probes root.
App actions skip the full device state scan. One executor owns
all root work; one persistent `su` shell proves UID 0, frames replies with a
random sentinel and times out each command after ten seconds. A failed session
is retired until refresh, with UID-checked one-shot `su -c` fallback.

## App access and process checks

Version 0.3.0 adds the `apps` capability whenever root is granted. These calls
return `ok` and one boolean on success. No thor-features module is required.

- `app.grant` takes a string extra `package` and returns `granted` after checking
  Android's app-op. An existing grant skips the write. Arguments `usage` and
  `settings` grant usage access and permission to change system settings to the
  authenticated caller only. Argument `files` grants all-files access to an
  enabled third-party app that declares `MANAGE_EXTERNAL_STORAGE`, including
  Foldcade itself. Android applies this grant to the app's UID.
- `app.status` takes a package name as its argument. It returns `running` if
  any process has that exact name or starts with the name followed by `:`.
- `app.stop` takes the same argument, force-stops the app and returns
  `running=false`. If a matching process remains, the call returns `failed`.
  The current Home app and `com.topjohnwu.magisk` are protected from stop.

The plugin checks each name against PackageManager for its Android user.
It requests package visibility so it can validate apps without launcher icons.
Third-party targets exclude system apps, updated system apps and this plugin.
Status and stop also exclude the authenticated caller. Invalid targets return
`bad_request`. The debug app check stops StickCal and grants file access to
signed debug Foldcade. Open StickCal first.

## Hokkaido saves

With root granted and Hokkaido installed, device protocol 1 adds the `saves`
capability and lists `hokkaido` in `saveRoots`. The launcher starts
`app.foldcade.thor.LinkSavesActivity` for result with `root=hokkaido`. Android
identifies the result recipient and the plugin verifies its package and signing
certificates. On success, persist the returned read/write prefix grant for
`content://app.foldcade.thor.saves/tree/hokkaido` (debug authority
`app.foldcade.thor.debug.saves`). Documents use IDs like
`hokkaido:config/config.ini`. The permission alone is insufficient. The
documents provider checks the same caller identity as the device provider
and presents no roots to the system picker.

The root maps to `/data/media/0/Android/data/dev.lichii.android/files`. The
allow-list includes these paths and their ancestors for navigation.

- Read `config/config.ini`, `keys/prod.keys` and
  `nand/system/save/8000000000000010/su/avators/profiles.dat`. Foldcade reads
  `header_key` from `prod.keys` to find the title ID of an untagged NSP or XCI.
  Other files in `keys/` stay hidden.
- Read `nand/user/save/`. Write only a 16-hex title folder and its contents
  beneath a legacy storage ID and profile or an account UUID. On a fresh
  install the `nand/user`, `nand/user/save`, storage, account and profile folders
  can be created, empty.
  Lock, work, device and recovery siblings stay read-only.
- Call `saves.status` on the saves authority with argument `hokkaido` and
  optional string extra `title`. Check `ok`, `root`, `installed`, `running`,
  `runningTitle` (if known), `titleBusy` (with title), and `journal`.
  A game counts as running while Hokkaido's last-exit record names a live
  PID, Banana Native's `dev.lichii.android:game` process is alive, or Hokkaido's
  `EmulationActivity` has an activity record (its own engine writes no record).
  A running game or a held title lock in `/proc/locks` blocks writes. A journal
  blocks title reads and writes. A fresh install with no game run yet counts as
  idle.

The device executor owns a second persistent process started by Magisk
`su -t 0 -c` with the installed APK as `CLASSPATH` and
`/system/bin/app_process /system/bin app.foldcade.thor.SaveWorker`. The global
mount namespace lets it see Hokkaido's game-state file. The helper checks UID 0,
uses framed requests over private pipes and walks directories with pinned file
descriptors and no symlink following. File bytes pass through private cache
files. Close triggers a copy to a temporary file in the profile folder beside
the title, never inside it, because Banana Native clones the whole title folder
at each mount. The temporary file takes the destination's owner/group, SELinux
label and file mode 0660 (or directory mode 0770 with inherited setgid) before
any byte is written. Then come size and SHA-256 checks, fsync, a fresh busy
check and an atomic rename. Each write first clears `.foldcade-` leftovers from
an interrupted one, and listings hide them. The worker stops publishing 20 s
into a request, before the session's 30 s timeout, so a write never lands after
the caller was told it failed. A delete checks the whole tree, moves it beside
the title in one rename, then removes it, so an interrupted delete never leaves a
half-deleted save. A path that isn't on disk is reported as
`FileNotFoundException`. Android delivers close
asynchronously. Verify writes by reading back the document. The next read
or containing directory query waits for the commit and reports a late error.
The busy checks are snapshots and cannot exclude a game starting concurrently.

## Version compatibility

Device controls use these installed CLI commands. `fanctl`, `stickfx`, `screenblank`,
`screenmove` and `appwatch` are resolved at `/system/bin/`:

```text
id -u
appops get --user <id> <package> GET_USAGE_STATS|WRITE_SETTINGS|MANAGE_EXTERNAL_STORAGE
appops set --user <id> <package> GET_USAGE_STATS|WRITE_SETTINGS allow
appops set --user <id> --uid <package> MANAGE_EXTERNAL_STORAGE allow
ps -A -o UID,NAME                     # only the package's uid in this user counts
am force-stop --user <id> <package>
fanctl get
fanctl quiet|balanced|performance
fanctl default                         # restore a recorded stock baseline only
stickfx get
stickfx off|charge|breathe|usb           # charge and breathe refuse black stick colours: needs_color
screenblank status
screenblank on top|bottom
screenblank off top|bottom
screenmove status                      # display IDs only; never moves an app
appwatch status
appwatch stop
appwatch start
cmd display get-brightness --id <runtime-id>
cmd display set-brightness <0.01..1> --id <runtime-id>
```

The brightness probe also runs this fixed shell check:

```sh
test -d /data/adb/modules/thor-screenbright && test ! -e /data/adb/modules/thor-screenbright/disable && test ! -e /data/adb/modules/thor-screenbright/remove
```

Bottom display IDs come from `screenmove status`, accepting its normal idle exit
code 1, with Android's non-default display as fallback. Brightness uses a finite,
clamped float formatted with the root locale. App commands accept only validated
package names (up to 255 characters), numeric user IDs and fixed operations. Fan and panel changes are verified
by read-back. Panel plans always light the wanted panel before darkening the
other. A dozing status with both panels off is reported as `dual`: those sleep
readings do not describe an awake panel layout and both relight on wake.

## Games and appwatch

On the first `game.begin`, the plugin stops appwatch only if its daemon was
running, then reads the fan baseline after appwatch restores its own baseline.
It saves the game's tier, the first baseline, and whether appwatch was running
in private no-backup storage before applying the game tier and replying.
Repeated begins retain that first baseline. No appwatch table or enabled switch
is changed.

`game.end` restores the baseline only while the fan still matches the game tier;
a newer manual choice stays. It then restarts appwatch if it was previously
running and clears the saved override. With no saved override, end returns the
last cached state without any root call. `fan.set` ends the override without
restoring, resumes appwatch when needed, and applies the user's tier. Recovery
survives process death and reboot; Foldcade ends abandoned overrides on Home.

## Build and releases

Use JDK 21, Android SDK platform 37.2 and build tools 37.0.0. The checked-in
Gradle 9.9.3 wrapper uses AGP 9.5.3. There are no third-party runtime libraries.

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

The app targets API 35, so Foldcade can update it without a prompt on Android 17. Debug uses `app.foldcade.thor.debug`; release uses
`app.foldcade.thor`. Release builds require `RELEASE_KEYSTORE_FILE`,
`RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS` and `RELEASE_KEY_PASSWORD`.
A deliberate unsigned validation build uses `-PthorAllowUnsigned=true`.
`versionCode` is the commit count, overridable with `-PthorVersionCode=N`.
`versionName` is 0.3.0 in `app/build.gradle.kts`.

CI runs JVM tests, lint and debug assembly on PRs and main. A pushed `v*` tag
matching versionName creates the latest full GitHub release with exactly one
asset, `foldcade-thor.apk`, and `versionCode: N` in its notes. It requires the four
repository signing secrets, enforces increasing version codes, and refuses to
publish unless `apksigner` verifies this certificate:

```text
6d3570114da628a5085edf54c43186e0bc8cf6592f0bff6dec7ab7ee75c93366
```

## License

[Apache License 2.0](LICENSE). See [NOTICE](NOTICE).
`RootProtocol.java` and `RootSession.java` are derived from
[thor-features](https://github.com/Wingdom/thor-features) by Wingdom (Apache-2.0).
Screen parsing and safe panel ordering also follow its thor-screenpanel CLI
contract. No Qualcomm firmware, GPL fsck.exfat, or module binaries are included.
