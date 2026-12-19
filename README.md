# Foldcade Thor

A root device-controls plugin for [Foldcade](https://github.com/predmore/foldcade)
on the AYN Thor. It exposes fan, stick lights, per-screen brightness, panel power
and per-game fan settings through Foldcade device protocol 1. It also links emulator saves
for sync and lets Foldcade install verified APKs, manage app access and restart emulators. Foldcade does not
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
random sentinel and times out commands after ten seconds (three minutes for installation). A failed session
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
  For GBA DS, RetroDS and PokeDaisy it also returns `files`, whether All files access is granted.
- `app.stopIdle` checks that PokeDaisy has no activity, active emulator or link
  thread, or open battery file. It asks Android to kill only the background
  process and checks for exit for up to a second.
- `app.stop` takes the same argument, force-stops the app and returns
  `running=false`. If a matching process remains, the call returns `failed`.
  The current Home app and `com.topjohnwu.magisk` are protected from stop.

The plugin checks each name against PackageManager for its Android user.
It requests package visibility so it can validate apps without launcher icons.
Third-party targets exclude system apps, updated system apps and this plugin.
Status and stop also exclude the authenticated caller. Invalid targets return
`bad_request`. The debug app check stops StickCal and grants file access to
signed debug Foldcade. Open StickCal first.

## Verified APK installation

From 0.6.0, root adds the `install` capability. Call `app.install` off the UI
thread with a null argument and three extras. Foldcade must first check the
source, release age and signing key. The plugin trusts that decision on first
install and checks that it received the exact bytes Foldcade verified.

| Extra | Type | Value |
| --- | --- | --- |
| `package` | String | Expected Android package name |
| `sha256` | String | 64 lowercase hex digits for the whole APK |
| `apk` | ParcelFileDescriptor | Read-only regular file positioned at byte zero |

Close the caller's descriptor after the call. No paths or URIs are accepted.
The plugin requires space for two copies plus 64 MiB and caps input at 4 GiB.
It hashes a private cache copy, checks the package and current signer set,
then pipes that copy to Android for the plugin's user. The caller, this plugin,
Magisk, system apps, updated system apps, split APKs and bundles are excluded.
Updates require the same signing keys and an equal or higher version code.
These checks include packages removed for this user or installed for another user.
The temporary copy is removed on success or failure.

Copying, hashing and scanning the APK run on the calling Binder thread.
The shared device executor handles the root probe, installation and read-back.
Other device and save calls can wait up to three minutes for `pm install` to finish.

Success returns `ok=true` and `versionCode` (long) after checking the installed
version, signers and installer of record (the authenticated Foldcade package).
Failures return `ok=false`, `error` and `message`. Install errors include
`bad_request`, `digest_mismatch`, `no_space`, `downgrade`, `signer_changed`,
`no_root` and `failed`. After a timeout or failed read-back, check installed
state before retrying. Android may have completed the install.

The debug status button uses private `files/qa.apk` and `files/qa.sha256` and
only targets `app.foldcade.thor.qa.dummy` with signed debug Foldcade present.

## Graphics drivers

From 0.13.0, the `hokkaido.gpuDriver` setting fix (below) comes with one
create-once driver write. Call `driver.install` off the UI thread with the
driver ID as `arg` and exactly two extras:

| Extra | Type | Value |
| --- | --- | --- |
| `sha256` | String | The pinned driver's SHA-256, 64 lowercase hex digits |
| `driver` | ParcelFileDescriptor | Read-only regular file of exactly the pinned size |

The only driver is `hokkaido.turnip`: Banners-Turnip v27.0.0-20261212
(Mesa `8314cf0`), 2,597,027 bytes, SHA-256
`675cf8e3ebac0110cd891f43a9c3fa888409ea94fba4c15bf027d74db32b30e0`, from
<https://github.com/The412Banner/Banners-Turnip/releases/download/v27.0.0-20261212/Turnip-v27.0.0-20261212.zip>.
The plugin checks size and hash on a private cache copy, never opens the zip,
and never loads it. The root worker writes it only to
`Android/data/dev.lichii.android/files/gpu_drivers/foldcade-turnip-v27.0.0-20261212.zip`.
No caller path or file name is accepted. It refuses while any Hokkaido process
runs, needs the folder Hokkaido creates on its first start (`missing`), and
never replaces a file. If the file is already there with the pinned bytes, the
call succeeds, even when the player's own drivers sit beside it: placing isn't
selecting, and `hokkaido.gpuDriver` decides that. A different file under that
name returns `busy` (`driver file differs`). The new file takes the folder's owner and group, mode 0660 as
Android's FUSE files do, SELinux label and project ID, and appears with
`link(2)` after a second hash check. Success returns `ok=true`.
Failures are `bad_request`, `no_space`, `unsupported`, `missing`, `busy`,
`no_root` and `failed`.

## Hokkaido keys and firmware

From 0.15.0, `firmware.hokkaido` is available with root and Hokkaido installed.
The authenticated host calls `firmware.status` with `KEYS` or `FIRMWARE` as
the argument. Only `ok=true` and `needed=true` invite a download. Until Hokkaido
creates its files directory on first start, status returns `needed=false`.
A refused format returns `bad_request`. The host can retry `busy` or `unavailable`.
`firmware.install` takes the same argument and a single read-only regular
file descriptor in `file`. The host checks the installer, signer, RomM
file size and available checksum. The plugin checks the staged copy.

- `KEYS` accepts up to 1 MiB of `name = hex` lines and links the file at
  `keys/prod.keys` only if absent. Other key files are left alone.
- `FIRMWARE` accepts a flat ZIP of 1–1,024 unique, nonempty `.nca` files,
  up to 1 GiB compressed and expanded. The worker checks sizes and CRCs
  while unpacking into a sibling folder. A single rename publishes it at
  `nand/system/Contents/registered` only when missing or empty.

Both locations are under `Android/data/dev.lichii.android/files`. The worker
checks the package UID, refuses running Hokkaido processes, and uses the save
bridge’s ownership, mode, SELinux and project ID rules. Banana Native uses
neither location.

## Banana Native shaders

From 0.23.0, `shaders` is available with root and Hokkaido installed and
enabled, with Banana Native’s launcher (`dev.nxnative.android.MainActivity`)
in it. Banana Native builds a missing shader the first time a game asks for it,
and the scene can stay black until it is ready. Its launcher can build the
whole set ahead of time (game page › Storage › Prepare again › Build shaders).
These two calls only help Foldcade send the player there.

- `shaders.status` takes a title ID as `arg` (16 uppercase hex digits) and no
  extras. It reads the default pack folder,
  `Android/data/dev.lichii.android/files/packs/<title>`, and returns `ok=true`
  with `state`:
  - `none`: no folder or no `pack.tsv`. The game was never prepared, or another
    engine plays it.
  - `partial`: a pack without the full library. The shaders built during play
    (`shaders/layer/`) don’t count.
  - `full`: a nonempty regular `shaders/v-<version>/dmsh_vk.lib`. Banana Native
    reads only the library of its own shader version. Its newest play-time folder,
    `shaders/layer/lib/v-<version>`, names the version it last played with, so after
    an update changes the version, an older full library reads as `partial`. A pack
    with no play-time folder counts any full library.
- `shaders.open` takes no `arg` and exactly one int extra, `display`: a display
  that exists now. It opens Banana Native’s launcher there with `am start` and
  returns `ok=true` once Android confirms the start.

Banana Native drops every launcher extra another app sends unless the player
turns on its ADB control, so the plugin passes none, and it never writes to the
pack. A pack moved with Banana Native’s Pick another pack folder reads as
`none`. Failures are `bad_request`, `unsupported`, `no_root` and `failed`.

## GameNative library

With root and `app.gamenative` enabled for Android user 0, the device provider
advertises `library.gamenative` (0.14.0). The authenticated call takes no arguments.
The device executor reuses its last successful reply while the app UID, database
and WAL sizes and modification times match. On a cache miss it copies `pluvia.db` and any WAL and SHM sidecars to private cache, opens only
the copy read-only and deletes the snapshot after the call. An unreadable query gets one fresh copy in case a checkpoint intervened. Room versions 30
and 31 are supported. Missing columns, missing tables, unsupported versions
and unreadable snapshots return `ok=false` with `error=unknown`.

Success returns `ok=true` and three parallel arrays of up to 1,000 installed games.
`sources` (String[]) contains STEAM, GOG or EPIC. `ids` (int[]) contains positive
launch IDs, including Epic’s local ID. `titles` (String[]) contains up to 160 UTF-16
units per title. Empty arrays mean no installed games. No accounts, paths or
save files are returned.

## RetroAchievements sign-in

From 0.16.0, root on Android user 0 adds the `cheevos` capability and
`cheevosPackages` (String[]), the installed emulators below at or above their
minimum versionCode. This is the plugin's only credential write. Every other
surface still filters credentials out.

| Package | Minimum versionCode | File and keys written | Hardcore default |
| --- | --- | --- | --- |
| `com.retroarch.aarch64`, `com.retroarch`, `com.retroarch.ra32` | 1763607214 | `files/retroarch.cfg`: `cheevos_username`, `cheevos_token`, `cheevos_enable` | On |
| `org.ppsspp.ppsspp` | 120040000 | `PSP/SYSTEM/ppsspp.ini` `[Achievements]`: `AchievementsUserName`, `AchievementsEnable`; the token alone in `ppsspp_retroachievements.dat` beside it, as PPSSPP's `NativeSaveSecret` writes it | On |
| `org.dolphinemu.dolphinemu` | 43134 | `files/Config/RetroAchievements.ini` `[Achievements]`: `Username`, `ApiToken`, `Enabled` | On |
| `com.flycast.emulator` | 3302 | `files/emu.cfg` `[achievements]`: `UserName`, `Token`, `Enabled` | Off |
| `com.armsx2`, `com.armsx2.nightly` | 1891 | `achievements.ini` `[Achievements]`: `Username`, `Token`, in the data folder (`systemDir` in `ARMSX2.xml`, else `files`) | Off |

Hardcore and every other setting are never touched. DuckStation encrypts its
token with a key derived from the username, so it isn't supported.

Both calls take the package as `arg`. `cheevos.status` takes no extras.
`cheevos.apply` takes exactly two string extras, `user` (2–20 ASCII letters and
digits, as RetroAchievements allows) and `token` (16–31 letters and digits).

- `cheevos.status` reads the emulator's account.
- `cheevos.apply` writes only when the emulator has no username, or the same
  one in any case. It fills in what's missing and turns achievements on. A token
  is written only where there is none, or where the journal proves the plugin
  wrote the one there, as when Foldcade's token changed. An emulator holding a
  token the player got any other way is theirs and isn't changed at all, not
  even the switch. A missing section or key is appended. Nothing else in the
  file moves.

There's no sign-out call. Signing out of Foldcade leaves each emulator signed
in, with the player's own account, and each emulator has its own sign-out.

A reply has these fields:
- `ok`.
- `state`:
  - `signedIn`: a username and a token.
  - `signedOut`: no token. PPSSPP keeps the username when it signs out.
  - `missing`: before the emulator writes its settings.
  - `unknown`: a token with no username that the journal can't prove is the
    plugin's, or a layout the plugin doesn't edit.
- `user`: the username the emulator holds, whenever it has one. It's never a token.
- `changed`: whether this call wrote anything.
- `version`. Writes refuse with `busy` while any installed variant of the
emulator runs. Layouts the plugin doesn't edit return `unknown` and are never
written:
- duplicate or differently cased sections and keys
- RetroArch `#include`
- a custom Flycast home
- PPSSPP Gold, or a Memory Stick other than the stock one
- an ARMSX2 `systemDir` outside shared storage

The token reaches only the root worker's private pipe. Exceptions, replies and
logs never carry it. The journal keeps only a SHA-256 of each token the plugin
wrote, per package and install, in private no-backup storage, so a refresh can
recognise its own token. A reinstall resets it, and a journal the plugin can't
read proves nothing. The worker re-reads every file, checks it against what was
read before, and refuses while an emulator runs. Replacements keep the owner,
group, mode, SELinux label and project ID. A created file takes these from a
sibling the emulator wrote (`ppsspp.ini`, `PCSX2-Android.ini`) and appears with
`link(2)`, so it never replaces a file.
Debug builds add status and apply buttons that act as signed debug Foldcade
with the fake account `FoldcadeQA`.

## Emulator settings

From 0.5.0, the device authority advertises `settings` with root on Android user
0 when a supported emulator is installed and enabled. `settingFixes` (String[])
lists each fix with at least one eligible version. Older hosts can ignore both.

| Fix ID | Packages | Minimum versionCode | Only change |
| --- | --- | --- | --- |
| `ex.launchNoState` | `com.explusalpha.` + GbaEmu, GbcEmu, NesEmu, Snes9xPlus, MdEmu | 16010585 | Private `files/config`, EX v2 record 98 → 1 (Main Slot (No State)) |
| `melonds.saveNotBesideRom` | `me.magnum.melonds` and .nightly | 40 | Preferences `use_rom_dir=false` |
| `duckstation.cardPerGame` | `com.github.stenzek.duckstation` | 12650 | Memory card 1 → PerGameTitle. Keep PerGameFileTitle |
| `dolphin.slotAFolder` | `org.dolphinemu.dolphinemu` | 43134 | GameCube Slot A → GCI folder (8) |
| `retroarch.saveSorting` | `com.retroarch`, .aarch64 and .ra32 | 1763607214 | Sort saves by core only, outside content folders |
| `armsx2.perGameCardOff` | `com.armsx2` and .nightly | 1891 | `ARMSX2.xml` preference `memcard.perGame=false`. Leave the generated INI alone |
| `fractal.gamepadScreen` | `dev.dfd.fractal` | 10 | Show the GamePad on the second screen in `appSettings.json` |
| `flycast.vmuPerGame` | `com.flycast.emulator` | 3302 | In `emu.cfg` enable Per Game VMU and turn off physical VMU storage and Auto Load State |
| `dolphin.analyticsAsked` | `org.dolphinemu.dolphinemu` | 43134 | In Dolphin.ini, set unanswered Analytics PermissionAsked to True and Enabled to False |
| `eden-duo.updateChecksOff` | `dev.igawa6.edenduo` | 34419784 | Set `duo_update_checks` to false in `shared_prefs/eden_duo_dual_screen.xml` |
| `eden.updateChecksOff` | `dev.eden.eden_emulator` | 32873047 | In config/config.ini, set Android enable_update_checks and its `\default` marker to false |
| `hokkaido.updateChecksOff` | `dev.lichii.android` | 34480510 | Same two Android flags in config/config.ini |
| `ppsspp.updateCheckOff` | `org.ppsspp.ppsspp` | 120040000 | In PSP/SYSTEM/ppsspp.ini, set General CheckForNewVersion to False |
| `hokkaido.gpuDriver` | `dev.lichii.android` | 34480510 | In config/config.ini, set `[GpuDriver] driver_path` from the untouched default (empty, `\default=true`) to the plugin's own driver file |

From 0.12.0, launch settings require a stopped emulator even with `closeIdle`.
Foldcade requests updater changes only for builds it installs and updates.
Opening Eden Duo’s documents provider starts its process. Foldcade requests
the change before opening that provider and again after closing Duo for setup.
If Duo is running, the plugin leaves its preferences alone. Restoring an
implicit default removes only the added key and keeps the last check time.
The Qt pair must agree. PPSSPP must select the stock primary PSP tree through
its private `files/memstick_dir.txt`. Other Memory Sticks return `unknown`, as
does any PSP fix while PPSSPP Gold (`org.ppsspp.ppssppgold`) is installed, since
it can share that `ppsspp.ini`. With PPSSPP Duo installed, the update fix also
requires a readable Memory Stick setting that points elsewhere. Foldcade checks
again immediately before replacing the file. Dolphin usage statistics the player turned on
without answering the prompt also return `unknown` and are never changed.
No path from an emulator file is followed.

From 0.13.0, `hokkaido.gpuDriver` reads `driver_path` as either empty or the
exact path of the plugin's own driver. Any other path is the player's choice
and returns `shadowed`. While it is still the default, any other entry in
Hokkaido's `gpu_drivers` folder also returns `shadowed`, since Hokkaido writes
the same default when a player picks System. Once `shadowed` is seen, the
plugin remembers it for that install (package and first install time) and
reports `shadowed` from then on instead of `wrong`, so it never applies, even
after the player removes their driver. Clear storage doesn't reset this; a
reinstall does. A missing `gpu_drivers` folder returns `unknown`. Apply also
needs the pinned driver in place, with the exact bytes, and no other driver
beside it (`busy`, `driver missing` or `driver shadowed`). When `driver_path`
still names the plugin's file but that file is gone, status and apply return
`removed`, with `canRestore` if the plugin applied it. Foldcade then calls
`settings.restore`, which empties the path again only if it still holds the
plugin's exact value, and only while Hokkaido is stopped. Restore leaves the
driver file in Hokkaido's list. Per-game `config/custom/<title>.ini` choices
are never read or changed.

From 0.10.0, Fractal setup preserves unrelated JSON and rejects duplicate keys.
Flycast uses its built-in home only. A custom home or VMU folder returns
`unknown`. A game override of any of the three flags returns `shadowed`.

All three calls take the fix ID as `arg` and the exact package as string extra
`package`. No caller-supplied paths, keys or values are accepted.

- `settings.status` reads without changing the emulator.
- `settings.apply` sets the option once at launch, or records that it was
  already right. A later change is the player's choice. Only an explicit
  setup request should pass `again=true`.
- `settings.restore` puts back the value replaced by the latest setup,
  removing the record if it was absent. If the player already changed it,
  restore leaves it alone.

A successful reply has `ok=true`, `state` (right, wrong, missing, shadowed or unknown; `hokkaido.gpuDriver` can also return removed),
`running`, `phase` (none, kept, applied, restored or failed), `canRestore`,
`stranded` (always false for EX) and `version` (long versionCode). Missing
files are never created. Unknown versions below the minimum, malformed records,
duplicate launch modes and unknown enum values are never edited.

Only the save fixes for melonDS, DuckStation, Dolphin Slot A, RetroArch, ARMSX2 and Flycast can switch save containers. A relevant
per-game override returns `shadowed` on status or apply. It blocks setup.
Restore can still undo the global change and leaves the override alone.
If a scan exceeds 10,000 files and directories, 1 MiB per file or 4 MiB total,
the reply has `state=unknown` and `detail` explains which limit was reached.
The plugin never moves saves. It reports `stranded=true` for a nonempty default DuckStation shared
card, Dolphin Slot A raw card or Flycast shared `data/vmu_save_A1.bin` and
waits for an explicit `again=true` tap.

For automatic apply, Foldcade must also check for melonDS saves beside ROMs,
DuckStation cards in the resolved folder, RetroArch saves in the old layout
and ARMSX2 serial cards. For these four fixes, pass `hostChecked=true` only
after ruling out stranded progress. Otherwise apply returns the current state
without editing. If progress may be hidden, ask before passing `again=true`.

Writes require every process to be gone. Apply and restore may pass
`closeIdle=true` to stop a cached process only after confirming there is no
activity, including a paused game. Otherwise a running emulator blocks writes
with `busy`. All flags default to false. The save worker rechecks processes,
content and identity before atomic rename. It preserves owner, group, mode,
SELinux label and project ID. Settings files are limited to 1 MiB. A pending
preferences `.xml.bak` blocks preference edits.

The plugin keeps a journal per fix, package and first install time, the full
original and up to three recent pre-reapply copies in private no-backup
storage. Foldcade never receives their contents. Updates keep the journal.
A reinstall or a missing config (for example after Clear storage) resets
the journal and backups. The next launch with a config can run setup again.
Uninstalling the plugin removes backups and the option to restore.

## Emulator saves

With root granted, protocol 1 advertises `saves` when at least one enabled
emulator has its base directory on disk or Hokkaido is installed and enabled.
`savePackages` lists enabled packages once across all available trees. The legacy Hokkaido
root and its single-root link depend only on installation and enabled state.
`saveRoots` lists the available trees from `hokkaido`, `android-data` and `appdata`. Android owns the package
and `files` folders. The bridge never creates them.

Start `app.foldcade.thor.LinkSavesActivity` for result with a string array
`roots`. Persist the read/write prefix grants on the returned trees. The first
URI is in data and all are in ClipData. The old single `root=hokkaido` request
still returns just data. Unknown roots cancel the whole request. Android
identifies the result recipient. Both the activity and documents provider
check the pinned Foldcade caller. A URI permission alone is insufficient.
The system picker sees no roots.

- `content://app.foldcade.thor.saves/tree/primary%3AAndroid%2Fdata` uses
  IDs like `primary:Android/data/aenu.aps3e/files/aps3e/config`. Only listed
  packages and allowed paths appear. Debug uses `app.foldcade.thor.debug.saves`.
- `content://app.foldcade.thor.saves/tree/hokkaido` keeps IDs like
  `hokkaido:config/config.ini`. Hokkaido never appears in either other tree.
- From 0.8.0, `content://app.foldcade.thor.saves/tree/appdata%3A` exposes
  save settings for Android user 0. IDs start with `appdata:<package>/`.
  Settings stay read-only. From 0.11.0, only the M64Plus saves below are writable.

### Private save locations

PokeDaisy exposes only `files/saves/*.sav` and `*.srm` for writing. Its read-only
`shared_prefs/pokedaisy.xml` exposes only save folder choices and the Sync saves switch. Internal storage
fallback and pending preferences recovery block sync.

GBA DS and RetroDS expose only `files/data-folder.cfg` in `appdata`, read-only. Foldcade
checks the current and requested data folders before syncing shared saves.

In `appdata`, Azahar and melonDS use `shared_prefs/<package>_preferences.xml`,
ARMSX2 uses `shared_prefs/ARMSX2.xml`, PPSSPP, Gold and Duo each use their own `files/memstick_dir.txt`
and the five .emu apps below use binary `files/config`. Preferences omit
credential entries and reject DTDs. The path and binary files pass through
unchanged. RetroArch exposes only `files/retroarch.cfg` in `android-data`,
with credential lines, streaming keys and achievement settings removed.
These reads are limited to 1 MiB.

For M64Plus FZ (including Pro and Amazon) and AE, read the default preferences
before syncing. The filtered XML exposes only `gameDataStorageType`,
`gameDataStoragePath` and `useFlatGameDataPath` (absent means false).

- For `internal`, sync private `files/GameData`. FZ defaults to internal when
  the mode is absent.
- For `external`, sync `GameData` under the shared folder named by
  `gameDataStoragePath` (absolute path, file URI or content tree URI).
  Current AE defaults to external and initializes the folder to
  `/sdcard/M64Plus`. Never sync or restore the private tree in external mode.
  The emulator deletes private saves after a successful export at shutdown
  and skips existing private files on import at launch. A private restore
  could overwrite newer progress on the next export.
- If the settings cannot be read or the external folder cannot be resolved,
  skip sync.

Only `.eep`, `.sra`, `.fla` and `.mpk` files can be read or written in the
private tree, directly in GameData (flat mode) or in `<game>/SramData`.
Game folders use the ROM header, country symbol and MD5, or just the MD5.
Foldcade can create these folders. The game activity, core process or an
open save blocks writes.

### Android/data rules

Paths start in each package's `files` folder. A writable folder includes
its contents. Only explicit parent folders can be created on the way to it.
`SaveRules.java` lists every package variant and exact match.

| Emulator | Writable saves | Other access |
| --- | --- | --- |
| aPS3e | `aps3e/config/dev_hdd0/home/<8 digits>/savedata/<folder>` | Config, VFS and default YAML, local username, logs folder and firmware marker presence. Create `aps3e/firmware/PS3UPDAT.PUP` once |
| Xendroid+ | `compose/content/<16 hex>/<8 hex>/00000001/<entry>` | Config, headers, profile |
| Fractal | `mlc01/usr/save/<8 hex>/<8 hex>/user/<folder>` | Settings and title metadata |
| Dolphin GC | `GC/{USA,EUR,JAP}/Card A/*.gci` | Config and GameSettings INIs |
| ARMSX2 | `memcards/*.ps2` files and folders | Settings, create BIOS files once |
| DuckStation | `memcards/*.mcd` | Settings, create BIOS files once |
| Eden Duo (0.19.0) | Switch titles as below | Same reads as Eden |
| Eden | Switch titles as below | Same reads as Hokkaido |
| Swap2-Native (0.17.0) | `saves/<Switch 2 title ID>` | None |
| Flycast (0.9.0) | `data/<product number>_vmu_save_A1.bin` | Filtered `emu.cfg` |
| PPSSPP, Gold and Duo | `PSP/SAVEDATA/<folder>` | PPSSPP INI |
| melonDS | `saves/*.sav` | None |
| GBA, GBC, NES, Snes9x and MD .emu | `EmuEx/*/saves/<entry>` | None |

Swap2-Native (`com.swap2native`) uses one committed directory per title.
Pass its document ID to `saves.status`. The bridge checks the game activity,
`:game` process, title lock and recovery markers. It refuses custom save
locations and separate device saves with `error=unsupported`. Unreadable or
invalid settings still return `busy`. It reads preference names internally
to check the location. Preferences, backups, locks and working copies stay
outside the tree.

Flycast needs Per Game VMU A1 enabled, physical VMU storage off, Auto Load
State off (a loaded state rewrites the card from memory) and the default VMU
folder (with a custom one, Flycast ignores the copy in `data/`). Use Flycast’s sanitized Dreamcast product number (up to
10 bytes). Shared cards stay hidden. Unload the game to close the card before
restoring. New cards in a 2750 folder use 0640.

Outside save units, drivers, caches, libraries, cheats, patches, mods, shaders, textures,
resources, databases, private preferences and log contents stay hidden.
Inside a unit, these names can be game data and are preserved.
Settings exposed as documents are read-only. The marked INI settings omit credential lines and
achievement sections. Filtered settings have a 1 MiB limit. JSON and YAML
with potential credentials are refused as a whole. Create-only targets publish on first close and
cannot be overwritten, renamed or deleted.

Call `saves.status` on the saves authority with an advertised package and
optional `document` inside one of its save units. Switch titles also accept
`title` (16 hex). Package calls add `game` (emulation activity or held game
lock), `open` (that UID has a descriptor under the unit, or any unit without
a document) and `activity` (including menus). The worker independently blocks
mutations on game, open, title lock or journal. A menu alone is safe.
Status and writes fail closed if FUSE-BPF is unavailable (`fuse`). The debug
status page checks each available package read-only.

### Hokkaido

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
files. Listings stop at 10,000 entries. Android/data reads and commits are capped at
64 MiB per file, or 1 GiB for PS3, Xbox 360 and Wii U. Hokkaido has no transfer cap.
Close stages a copy in
`.foldcade-staging` under the base. Hokkaido still stages beside the title
because Banana Native clones the entire title folder. Interrupted copies
are hidden and cleared on the next write.

Replacements keep the existing owner, group, mode and SELinux label.
New private files use 0600 and directories use 0700, with the parent's UID,
GID and full SELinux label including categories. New Android/data entries
inherit the parent's owner, group, label and group permissions
(0660 files and 2770 directories on a typical Thor). The worker checks
these attributes and the parent's project ID (via Toybox `lsattr -p` on
pinned descriptors) before publish. A failed recheck after publish is logged
and the committed write still succeeds. The worker verifies size and SHA-256,
syncs the copy and checks busy state again before atomic rename.
The worker stops publishing 20 s
into a request, before the session's 30 s timeout, so a write never lands after
the caller was told it failed. A delete checks the whole tree, moves it into
staging in one rename, then removes it, so an interrupted delete never leaves a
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
am start --user <id> --display <runtime-id> -n dev.lichii.android/dev.nxnative.android.MainActivity
su -t 0 -c '<fixed read-only test of packs/<title>/pack.tsv and shaders/v-*/dmsh_vk.lib>'
/system/bin/cat <private-cache-apk> | /system/bin/pm install -r -i <caller> --user <id> -S <bytes>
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
`versionName` is set in `app/build.gradle.kts`.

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
