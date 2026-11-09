#!/usr/bin/env bash
# Creates sample photos/videos covering every Exifix status, in testdata/out/ExifixTest, and
# photos for the write-safety checks in testdata/out/ExifixSafety.
# Needs ffmpeg and exiftool (brew install ffmpeg exiftool).
# Push to a device/emulator with:
#   adb push testdata/out/ExifixTest testdata/out/ExifixSafety /sdcard/Pictures/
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

# --- write-safety set ----------------------------------------------------
# All named IMG_<date>_100000.jpg, all with a wrong or missing date, so every file is writable.
S=out/ExifixSafety
mkdir -p "$S"
ffmpeg -loglevel error -f lavfi -i testsrc=size=160x120 -frames:v 1 "$T/thumb.jpg"
ffmpeg -loglevel error -f lavfi -i testsrc=size=4000x3000 -frames:v 1 -q:v 2 "$T/big.jpg"

# phone-like: camera + GPS tags, thumbnail, XMP rating, wrong date -> must be written, all else kept
cp "$T/base.jpg" "$S/IMG_20230501_100000.jpg"
ex -DateTimeOriginal="2019:01:01 08:00:00" -CreateDate="2019:01:01 08:00:00" -ModifyDate="2019:01:01 08:00:00" \
   -Make="TestCam" -Model="T1" -Orientation#=1 -ExposureTime=0.01 -FNumber=1.8 -ISO=100 \
   -GPSLatitude=48.137 -GPSLatitudeRef=N -GPSLongitude=11.575 -GPSLongitudeRef=E \
   -XMP:Rating=4 "-ThumbnailImage<=$T/thumb.jpg" "$S/IMG_20230501_100000.jpg"
# Windows-style XP tags that Android's ExifInterface doesn't know -> must be refused, file untouched
cp "$T/base.jpg" "$S/IMG_20230502_100000.jpg"
ex -DateTimeOriginal="2019:01:01 08:00:00" -XPTitle="title" -XPKeywords="a;b" "$S/IMG_20230502_100000.jpg"
# JPEG comment only (no EXIF) -> written; ExifInterface also copies the comment into UserComment
cp "$T/base.jpg" "$S/IMG_20230503_100000.jpg"
ex -Comment="a comment" "$S/IMG_20230503_100000.jpg"
# stale IFD0 pixel size -> written; ExifInterface corrects it to the real size
cp "$T/base.jpg" "$S/IMG_20230504_100000.jpg"
ex -IFD0:ImageWidth=123 -IFD0:ImageHeight=45 "$S/IMG_20230504_100000.jpg"
# plain copies for the fault-injection tests (debug build), one of them a 12 MP photo
for d in 05 06 07 08 09; do cp "$T/base.jpg" "$S/IMG_202305${d}_100000.jpg"; done
cp "$T/big.jpg" "$S/IMG_20230510_100000.jpg"

rm -rf "$T"
echo "Created $(find "$OUT" -type f | wc -l | tr -d ' ') files in $(pwd)/$OUT and $(find "$S" -type f | wc -l | tr -d ' ') in $(pwd)/$S"
