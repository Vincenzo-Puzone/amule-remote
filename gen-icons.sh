#!/usr/bin/env bash
# Generates launcher icons from art/EMule_logo.svg (needs rsvg-convert + ImageMagick).
set -euo pipefail
cd "$(dirname "$0")"
SVG=art/EMule_logo.svg
BG="#FFF3DC"
TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
rsvg-convert -w 1024 -a "$SVG" -o "$TMP/full.png"
magick "$TMP/full.png" -trim +repage "$TMP/logo.png"
declare -A D=([mdpi]=1 [hdpi]=1.5 [xhdpi]=2 [xxhdpi]=3 [xxxhdpi]=4)
for k in "${!D[@]}"; do
  f=${D[$k]}; out=res/mipmap-$k; mkdir -p "$out"
  fg=$(awk "BEGIN{printf \"%d\", 108*$f+0.5}")        # adaptive layer: 108dp
  inner=$(awk "BEGIN{printf \"%d\", 108*$f*0.52+0.5}") # logo inside the 66dp safe zone
  magick -background none "$TMP/logo.png" -resize ${inner}x${inner} -gravity center -extent ${fg}x${fg} "$out/ic_launcher_foreground.png"
  lg=$(awk "BEGIN{printf \"%d\", 48*$f+0.5}")          # legacy icon: 48dp, round
  li=$(awk "BEGIN{printf \"%d\", 48*$f*0.72+0.5}")
  magick -size ${lg}x${lg} xc:none -fill "$BG" -draw "circle $((lg/2)),$((lg/2)) $((lg/2)),1" \
    \( "$TMP/logo.png" -resize ${li}x${li} \) -gravity center -composite "$out/ic_launcher.png"
done
mkdir -p res/mipmap-anydpi-v26 res/values
cat > res/mipmap-anydpi-v26/ic_launcher.xml <<XML
<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@color/ic_launcher_background" />
    <foreground android:drawable="@mipmap/ic_launcher_foreground" />
    <monochrome android:drawable="@mipmap/ic_launcher_foreground" />
</adaptive-icon>
XML
cat > res/values/colors.xml <<XML
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <color name="ic_launcher_background">$BG</color>
</resources>
XML
echo "icone generate"
