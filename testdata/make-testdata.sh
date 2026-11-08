#!/usr/bin/env bash
# Creates sample photos/videos covering every Exifix status, in testdata/out/ExifixTest.
# Needs ffmpeg and exiftool (brew install ffmpeg exiftool).
# Push to a device/emulator with:
#   adb push testdata/out/ExifixTest /sdcard/Pictures/
set -euo pipefail
cd "$(dirname "$0")"
OUT=out/ExifixTest
rm -rf out && mkdir -p "$OUT/sub" out/tmp
T=out/tmp

ffmpeg -loglevel error -f lavfi -i testsrc=size=640x480 -frames:v 1 "$T/base.jpg"
ffmpeg -loglevel error -f lavfi -i testsrc=duration=2:size=320x240:rate=15 -c:v mpeg4 "$T/clip.mp4"

jpg() { cp "$T/base.jpg" "$OUT/$1"; }
ex() { exiftool -q -overwrite_original "$@"; }

# --- photos -------------------------------------------------------------
jpg "IMG_20230415_183245.jpg"                     # MATCH
ex -DateTimeOriginal="2023:04:15 18:32:45" -CreateDate="2023:04:15 18:32:45" -ModifyDate="2023:04:15 18:32:45" "$OUT/IMG_20230415_183245.jpg"

jpg "IMG_20230416_101010.jpg"                     # MISMATCH (2020), with GPS + camera tags that must survive
ex -DateTimeOriginal="2020:01:01 08:00:00" -Make="TestCam" -Model="T1" \
   -GPSLatitude=48.137 -GPSLatitudeRef=N -GPSLongitude=11.575 -GPSLongitudeRef=E "$OUT/IMG_20230416_101010.jpg"

jpg "IMG-20230417-WA0001.jpg"                     # DATE MISSING, WhatsApp date-only (risky)
jpg "WhatsApp Image 2023-04-18 at 09.15.00.jpeg"  # DATE MISSING, clear-cut
ex -Make="TestCam" -Artist="keep me" "$OUT/WhatsApp Image 2023-04-18 at 09.15.00.jpeg"
jpg "03-04-2023.jpg"                              # DATE MISSING, ambiguous day/month
jpg "230415_1832.jpg"                             # DATE MISSING, two-digit year
jpg "holiday.jpg"                                 # NO DATE IN NAME
ex -DateTimeOriginal="2022:08:01 10:00:00" "$OUT/holiday.jpg"

# Motion Photo: JPEG + XMP marker + appended MP4 (skipped by default)
cp "$T/base.jpg" "$T/motion.jpg"
ex -XMP-GCamera:MotionPhoto=1 -XMP-GCamera:MotionPhotoVersion=1 \
   -XMP-GCamera:MotionPhotoPresentationTimestampUs=0 "$T/motion.jpg"
cat "$T/motion.jpg" "$T/clip.mp4" > "$OUT/PXL_20230420_080000000.MP.jpg"

# --- videos and odd files (subfolder) ------------------------------------
ffmpeg -loglevel error -i "$T/clip.mp4" -c copy -metadata creation_time=2019-06-01T10:00:00Z "$OUT/sub/VID_20230421_140000.mp4"  # MISMATCH
ffmpeg -loglevel error -i "$T/clip.mp4" -c copy "$OUT/sub/VID_20230422_150000.mov"                                                # DATE MISSING (0)
ffmpeg -loglevel error -i "$T/clip.mp4" -c copy -metadata creation_time=2023-04-23T14:00:00Z "$OUT/sub/clip_2023-04-23 16.00.00.mp4"  # MATCH (day)
ffmpeg -loglevel error -i "$T/clip.mp4" -c copy "$OUT/sub/VID_20230425_180000.mkv"                                                # UNSUPPORTED
cp "$T/base.jpg" "$OUT/sub/IMG_20230424_170000.heic"                                                                               # UNSUPPORTED
head -c 20000 /dev/urandom > "$OUT/sub/IMG_20230426_190000.jpg"                                                                     # corrupt JPEG
jpg "sub/05.06.2023 12.30.jpg"                                                                                                      # DATE MISSING, day-first

rm -rf "$T"
echo "Created $(find "$OUT" -type f | wc -l | tr -d ' ') files in $(pwd)/$OUT"
