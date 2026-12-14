# Exifix

A small Android app (Kotlin, no Compose, ~1 MB) that reads the date from photo and video
**filenames** and writes it into the file's metadata:

- **Photos (JPEG):** EXIF `DateTimeOriginal`, `DateTimeDigitized`, `DateTime`, plus the matching
  `OffsetTime*` tags (the phone's time-zone offset for that date; can be switched off)
- **Videos (MP4 / MOV / 3GP / M4V):** `creation_time` / `modification_time` in the `mvhd`, `tkhd`
  and `mdhd` boxes, patched in place (no re-encoding, file size unchanged)

It can also **audit a whole folder** and list every file whose filename date doesn't match the
embedded date.

> ⚠️ Exifix changes your original files in place. It is built so that a failed or interrupted
> write can always be put back (see [Write safety](#write-safety)), but no app can protect
> against failing storage hardware. Keep a backup of photos you can't replace.

## How it works

1. **Pick** a folder (including subfolders, optional) or individual files.
2. **Scan** (read-only). Each file gets a status:
   *Match* · *Mismatch* · *Date missing* · *No date in name* · *Motion Photo (skipped)* ·
   *Unsupported* · *Error*.
3. **Confirm formats.** Files are grouped by the filename pattern that matched. Each group shows
   three samples with the date written out in full (e.g. `03-04-2023.jpg → Mon 3 April 2023`).
   - **Correct** / **Swap day/month** (ambiguous groups only) / **Not a date**
   - Risky formats (ambiguous day/month, two-digit years, Unix timestamps, date-only names) must
     be confirmed one by one. Clear-cut formats like `IMG_20230415_183245` can be confirmed in one
     tap and remembered for later scans.
   - Nothing from an unconfirmed group can be written.
4. **Results.** A summary table at the top shows the count per status and the outcome of the last
   write or undo; tap a cell to filter the list to those files. Filter and sort the list. *Date missing* rows from confirmed groups are
   pre-selected; *Mismatch* rows are only written if you select them. Tap a row to set a date by
   hand or to exclude it.
5. **Write.** After a confirmation dialog, the job runs in a foreground service (it keeps going with
   the screen off; progress and **Cancel** are in the notification). Each photo goes through the
   checks in [Write safety](#write-safety); videos get an undo record, an in-place patch and a
   read-back check.
6. **Undo last batch** restores the previous values, but only for files that still contain exactly
   what Exifix wrote. The last 5 batches are kept.
7. **Export CSV** shares a report of the whole scan.

## Write safety

Photos are rewritten in place (so gallery favourites, albums and cloud links stay attached).
For every photo, Exifix:

1. **Backs up** the whole file into its private storage (length checked against the file size,
   SHA-256 hashed, synced to disk). Not enough free space → the file is skipped.
2. **Edits a second private copy** with Android's ExifInterface, then undoes two of its quirks
   (it re-labels "undefined" values such as `ExifVersion` as text, and writes directory entries
   out of order) and stops it from inventing tags the photo doesn't have (`Orientation 0`,
   `LightSource`, pixel size, the JPEG comment copied into `UserComment`).
3. **Proves the copy differs only in the date tags**, with its own EXIF parser (independent of
   ExifInterface):
   - image data and anything appended (Motion Photo video) byte-identical
   - every other JPEG segment (JFIF, XMP, ICC profile, tables, …) byte-identical
   - every EXIF tag other than the date/offset tags unchanged, nothing added or removed, the
     thumbnail byte-identical; the photo still decodes to the same size

   If anything else would change, the photo is **refused and left untouched**, with the reason
   in the list (e.g. `XPTitle would be removed`: ExifInterface drops tags it doesn't know).
4. Checks that the file **hasn't changed** since step 1, writes the undo record, then a
   **journal** entry (both synced).
5. **Overwrites** the file, reads it back and compares the **SHA-256**. On any error or mismatch
   the backup is written back and verified. The journal and backup are removed only after the
   file was verified to hold either the new or the original content.

If the app is killed or the phone loses power during step 5, the next start finds the journal:
a half-written file is restored from the backup automatically. If the file was changed by
something else in the meantime, Exifix doesn't overwrite that change; it asks whether to
**restore** the original or **save it as a copy**, and writes nothing else until then.

Videos are patched in place (at most a few dozen timestamp bytes, file size unchanged), so they
stay playable even if a write is interrupted; undo also handles a half-written patch.

Tested on an Android 16 emulator with fault injection (debug builds only: I/O error and app
kill half-way through the overwrite, corrupted write, failing restore, file changed by another
app after a crash); every case ended with the original byte-identical.

## Supported filename formats

| Pattern | Examples |
|---|---|
| `yyyyMMdd_HHmmss[SSS]` | `IMG_20230415_183245.jpg`, `PXL_20230415_183245123.jpg`, `VID_…`, `Screenshot_20230415-183245.png`, `20230415183245.jpg` |
| `yyyy-MM-dd HH.mm.ss` | `2023-04-15 18.32.45.jpg`, `Screenshot 2023-04-15 at 18.32.45.png`, `signal-2023-04-15-18-32-45-123.jpg` |
| WhatsApp | `WhatsApp Image 2023-04-15 at 18.32.45.jpeg`, `IMG-20230415-WA0012.jpg` (date only) |
| Date only | `20230415.jpg`, `2023-04-15.jpg`, `2023_04_15.jpg` |
| Unix timestamp | `1681583565000.jpg`, `FB_IMG_1681583565000.jpg`, `1681583565.jpg` |
| Day first | `15.04.2023.jpg`, `15-04-2023 18.32.jpg` (a `.` separator is always read day-first) |
| Month first | `04-15-2023.jpg` |
| Two-digit year | `230415_1832.jpg` |

Dates must be between 1990 and next year and be real calendar dates. When both day-first and
month-first readings are possible, the **Options** setting decides and the confirmation step lets
you swap.

## Options

- Compare at **day** precision (default) or **time ±1 min**
- Reading of ambiguous dates: **day first** (default) / month first
- Time used for date-only names (default 12:00)
- Include subfolders (default on)
- Write time-zone offset for photos (default on — see below)
- Include Motion Photos (default off — see limitations)

**Why the offset matters:** Android's MediaStore (which most gallery apps use) leaves `datetaken`
empty for photos whose EXIF date has no `OffsetTimeOriginal` and is far from the file's modified
time. Galleries then fall back to the modified time, which is "now" right after writing. Verified on
an Android 16 emulator: the same photo got `datetaken=NULL` without the offset and the correct
value with it. The offset is the phone's current time zone rules applied to the photo's date, which
is wrong for photos taken while travelling in another time zone.

## Limitations

- **Gallery refresh:** after writing, Exifix asks Android's MediaStore to rescan the files on
  internal/SD storage. Some gallery apps still cache old dates for a while.
- **Cloud copies** (e.g. Google Photos backup) are not changed. Items that were already uploaded
  keep their old date online.
- **File modified time** becomes "now" after a write (the Storage Access Framework can't restore
  it), so galleries that sort by modified time may move the files.
- **Time zone:** video timestamps are UTC, and photo offsets are taken from the phone's time zone
  (see above). Both assume the photo was taken in the phone's current time zone.
- **Refused photos:** photos with EXIF data that ExifInterface can't rewrite faithfully (unknown
  tags such as Windows `XP*` tags or `Padding`, unusual layouts, several EXIF blocks) are left
  untouched and reported.
- **Other EXIF side effects:** the EXIF block is laid out again, so values move to new positions.
  Camera **MakerNotes** are kept byte-for-byte but moved, and some makers' notes use absolute
  offsets, which tools then read with an offset warning. A stale `ImageWidth`/`ImageLength` in
  IFD0 is corrected to the real pixel size. Photos with an EXIF thumbnail also get the date on the
  thumbnail's directory (`IFD1 ModifyDate`).
- **Undo** restores the date tags exactly, but not every byte: the EXIF block keeps its new layout,
  and `IFD1 ModifyDate` (see above) keeps the old date instead of being removed.
- **Formats:** only JPEG photos are written. HEIC/PNG/WebP and MKV/AVI/WebM are listed as
  unsupported. Apple-specific QuickTime metadata (`com.apple.quicktime.creationdate`) isn't
  touched.
- **Motion Photos** (JPEG plus embedded video) are skipped by default. If you include them, the
  checks above guarantee the embedded video stays byte-identical.
- **Android 11+** won't let apps pick some folders (storage root, `Download`) with the folder
  picker. Use **Files** (multi-select) there instead.

## Build & install

Needs the Android SDK (platform 36) and JDK 17+, e.g. the one bundled with Android Studio.

```bash
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
./gradlew :app:testDebugUnitTest      # unit tests
./gradlew :app:assembleRelease        # app/build/outputs/apk/release/exifix-release.apk
adb install -r app/build/outputs/apk/release/exifix-release.apk
```

Release builds are minified. Without a release key (see below) they are signed with the local
debug key, which is fine for sideloading only. Change the package ID (`com.example.exifix`) before
publishing to a store.

### Building on GitHub

`.github/workflows/build-apk.yml` runs the unit tests and builds the release APK on every push to
`main`, every pull request, and on demand (Actions → Build APK → Run workflow). The APK is attached
to the run as an artifact. Pushing a tag `v<versionName>` (e.g. `v0.1.0`) also creates a public
GitHub release with the APK, which is the easiest way to download it on the phone.

Android only installs an update if it is signed with the same key as the installed app, so the
workflow signs with a release key kept in repository secrets. Without the secrets, CI builds use a
throwaway key (file name ends in `-throwaway-key`) and tagged releases fail.

One-time setup (keep the keystore and password safe, e.g. in your password manager: a lost key
means you can't update the app anymore without reinstalling):

```bash
# prompts for a password; keep the file outside the repo
keytool -genkeypair -keystore ~/exifix-release.jks -storetype PKCS12 -alias exifix \
  -keyalg RSA -keysize 3072 -validity 10000 -dname "CN=Exifix"
base64 -i ~/exifix-release.jks | gh secret set EXIFIX_KEYSTORE_BASE64
gh secret set EXIFIX_KEYSTORE_PASSWORD   # prompts, so the password stays out of shell history
```

To build locally with the same key, export `EXIFIX_KEYSTORE=~/exifix-release.jks` and
`EXIFIX_KEYSTORE_PASSWORD` (e.g. `read -rs EXIFIX_KEYSTORE_PASSWORD && export EXIFIX_KEYSTORE_PASSWORD`)
before `./gradlew :app:assembleRelease`.

Switching an installed debug-key build to the release key needs one uninstall, which deletes
Exifix's app data: the undo record of the last batch and any original still kept for crash
recovery. Open Exifix first and settle any recovery dialog before uninstalling. Your photos and
videos are not affected.

Each run's summary shows the APK's signing certificate (SHA-256) so you can check which key it uses.

## Project layout

```
app/src/main/java/com/example/exifix/
  core/            pure Kotlin, unit-tested
    FilenameDateParser.kt   filename → date (all patterns above)
    PatternGrouper.kt       groups + samples for the confirmation step
    Auditor.kt              match / mismatch / missing
    Mp4Metadata.kt          read + in-place patch of MP4/MOV timestamps
    MotionPhotoDetector.kt  Google / Samsung Motion Photo detection
    UndoLog.kt              JSON-lines undo log
    ExifStructure.kt        independent EXIF parser, before/after diff, ExifInterface repairs
    JpegSegments.kt         JPEG segment layout, byte comparisons, interrupted-write detection
    WriteJournal.kt         write-ahead journal for crash recovery
  SafeWriter.kt    backup → edit → verify → overwrite → read back, crash recovery
  MediaAccess.kt   SAF listing, EXIF read, video I/O, MediaStore rescan
  JobRunner.kt     scan / apply / undo
  JobService.kt    foreground service + notifications
  Session.kt       shared state, statuses, write rules
  MainActivity.kt, Adapters.kt, Prefs.kt, CsvExporter.kt
testdata/make-testdata.sh   creates sample photos/videos for manual testing (needs ffmpeg + exiftool):
                            ExifixTest (every status) and ExifixSafety (write-safety cases)
```
