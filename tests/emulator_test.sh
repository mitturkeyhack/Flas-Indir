#!/usr/bin/env bash
set -x
PKG=com.mitturkeyhack.flasindir
APK=$1
DIR=/sdcard/Android/data/$PKG/files
EXPECTED=$(stat -c %s test.bin)
mkdir -p shots out

adb install -r "$APK" || exit 1
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS || true

adb shell am start -n $PKG/.MainActivity
sleep 6
adb exec-out screencap -p > shots/01_home.png

adb shell am force-stop $PKG
adb shell am start -n $PKG/.MainActivity --es test_url http://10.0.2.2:8000/test.bin --es test_dir $DIR
sleep 4
adb exec-out screencap -p > shots/02_progress.png

OK=0
for i in $(seq 1 90); do
  SIZE=$(adb shell "stat -c %s $DIR/test.bin 2>/dev/null" | tr -d '\r')
  echo "t=$i size=$SIZE expected=$EXPECTED"
  if [ "$SIZE" = "$EXPECTED" ]; then OK=1; break; fi
  sleep 2
done
sleep 3
adb exec-out screencap -p > shots/03_done.png
adb shell uiautomator dump /sdcard/ui.xml
adb pull /sdcard/ui.xml out/ui.xml

if [ "$OK" != "1" ]; then echo "FAIL: dosya tamamlanmadi"; exit 1; fi

adb pull $DIR/test.bin out/test.bin
GOT=$(sha256sum out/test.bin | cut -d' ' -f1)
WANT=$(cat test.sha)
if [ "$GOT" != "$WANT" ]; then echo "FAIL: sha farkli $GOT $WANT"; exit 1; fi
echo "SHA eslesti"

if ! grep -q "CUT after" server.log; then echo "FAIL: baglanti hic kesilmedi"; exit 1; fi
if ! grep -qE "range_start=[1-9]" server.log; then echo "FAIL: kaldigi yerden devam istegi yok"; exit 1; fi
echo "Kesilip devam etti"

if ! grep -q "tamamland" out/ui.xml; then echo "FAIL: ekranda tamamlandi yok"; exit 1; fi
echo "TEST GECTI"
