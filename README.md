# Exifix

A small Android app (Kotlin, no Compose, ~1 MB) that reads the date from photo and video
**filenames** and writes it into the file's metadata:

- **Photos (JPEG):** EXIF `DateTimeOriginal`, `DateTimeDigitized`, `DateTime`, plus the matching
  `OffsetTime*` tags (the phone's time-zone offset for that date; can be switched off)
- **Videos (MP4 / MOV / 3GP / M4V):** `creation_time` / `modification_time` in the `mvhd`, `tkhd`
  and `mdhd` boxes, patched in place (no re-encoding, file size unchanged)

It can also **audit a whole folder** and list every file whose filename date doesn't match the
embedded date.

> ⚠️ Exifix changes your original files. Try it on a copy of a few files first.
> Every write is logged so the last batch can be undone, but the app cannot protect against
> everything (e.g. other apps changing files in between).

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
   the screen off; progress and **Cancel** are in the notification). For each file: undo record →
   write → **read back and verify**.
6. **Undo last batch** restores the previous values, but only for files that still contain exactly
   what Exifix wrote. The last 5 batches are kept.
7. **Export CSV** shares a report of the whole scan.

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
- **ExifInterface side effects:** Android's EXIF library may add a few default tags when it rewrites
  a photo (e.g. `LightSource`), copy a JPEG comment into `UserComment`, and store IFD0 entries out of
  order (harmless, exiftool reports a minor warning). Pixels, GPS, camera and XMP data are kept.
- **Formats:** only JPEG photos are written. HEIC/PNG/WebP and MKV/AVI/WebM are listed as
  unsupported. Apple-specific QuickTime metadata (`com.apple.quicktime.creationdate`) isn't
  touched.
- **Motion Photos** (JPEG plus embedded video) are skipped by default. If you include them, Exifix
  rewrites a private copy first and only replaces the original if the bytes after the EXIF header
  (including the video) are identical.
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

Release builds are minified and signed with the local debug key, which is fine for sideloading
only. Create your own keystore and change the package ID (`com.example.exifix`) before publishing
anywhere.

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
  MediaAccess.kt   SAF listing, EXIF read/write, video I/O, MediaStore rescan
  JobRunner.kt     scan / apply / undo
  JobService.kt    foreground service + notifications
  Session.kt       shared state, statuses, write rules
  MainActivity.kt, Adapters.kt, Prefs.kt, CsvExporter.kt
testdata/make-testdata.sh   creates sample photos/videos for manual testing (needs ffmpeg + exiftool)
```
