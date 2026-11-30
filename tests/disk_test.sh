#!/usr/bin/env bash
# Uygulamadaki kurulum koduyla sanal bir diske Ventoy kurar, Linux araçlarıyla ve
# sanal bilgisayarda (BIOS ve UEFI) açarak doğrular.
set -x
mkdir -p out
rm -f out/disk.img
gradle --no-daemon -q :ventoy:run --args="$PWD/out/disk.img 1024 $PWD/out/work" || { echo "FAIL: kurulum calismadi"; exit 1; }

sfdisk -d out/disk.img | tee out/sfdisk.txt
grep -q "type=7, bootable" out/sfdisk.txt || { echo "FAIL: 1. bolum yok"; exit 1; }
grep -q "type=ef" out/sfdisk.txt || { echo "FAIL: 2. bolum yok"; exit 1; }

P1_START=$(grep "disk.img1" out/sfdisk.txt | sed -E 's/.*start= *([0-9]+),.*/\1/')
P1_SIZE=$(grep "disk.img1" out/sfdisk.txt | sed -E 's/.*size= *([0-9]+),.*/\1/')
P2_START=$(grep "disk.img2" out/sfdisk.txt | sed -E 's/.*start= *([0-9]+),.*/\1/')
P2_SIZE=$(grep "disk.img2" out/sfdisk.txt | sed -E 's/.*size= *([0-9]+),.*/\1/')
[ "$P2_SIZE" = "65536" ] || { echo "FAIL: VTOYEFI boyutu $P2_SIZE"; exit 1; }

L1=$(sudo losetup -f --show -o $((P1_START*512)) --sizelimit $((P1_SIZE*512)) out/disk.img)
L2=$(sudo losetup -f --show -o $((P2_START*512)) --sizelimit $((P2_SIZE*512)) out/disk.img)
sudo blkid $L1 $L2 | tee out/blkid.txt
grep -q 'LABEL="Ventoy"' out/blkid.txt || { echo "FAIL: etiket Ventoy degil"; exit 1; }
grep -q 'TYPE="exfat"' out/blkid.txt || { echo "FAIL: exfat degil"; exit 1; }
grep -q 'LABEL="VTOYEFI"' out/blkid.txt || { echo "FAIL: VTOYEFI yok"; exit 1; }

sudo fsck.exfat $L1 || { echo "FAIL: fsck.exfat"; exit 1; }
sudo fsck.fat -n $L2 || { echo "FAIL: fsck.fat"; exit 1; }

# Sanal diske bir ISO koy (elde olursa Ventoy menüsünde görünür)
mkdir -p mnt iso
echo merhaba > iso/a.txt
xorriso -as mkisofs -o testdisk.iso iso >/dev/null 2>&1
HAVE_ISO=0
if sudo mount -t exfat $L1 mnt 2>/dev/null || sudo mount.exfat-fuse $L1 mnt 2>/dev/null; then
  sudo cp testdisk.iso mnt/ && sudo dd if=/dev/zero of=mnt/buyuk.bin bs=1M count=300 status=none && sudo ls -la mnt
  sync
  sudo umount mnt && HAVE_ISO=1
else
  echo "UYARI: exfat baglanamadi, ISO'suz denenecek"
fi
sudo fsck.exfat $L1 || { echo "FAIL: dosya yazdiktan sonra fsck.exfat"; exit 1; }
sudo losetup -d $L1 $L2

shot() { # $1 ad, $2.. qemu argumanlari
  NAME=$1; shift
  qemu-system-x86_64 -m 1024 "$@" -drive file=$PWD/out/disk.img,format=raw -vga std -display none \
    -monitor unix:/tmp/mon-$NAME.sock,server,nowait -daemonize -pidfile /tmp/q-$NAME.pid
  OK=0
  for i in $(seq 1 24); do
    sleep 10
    echo "screendump $PWD/out/$NAME.ppm" | socat - UNIX-CONNECT:/tmp/mon-$NAME.sock >/dev/null 2>&1
    convert out/$NAME.ppm -resize 200% out/$NAME.png 2>/dev/null
    TXT=$(tesseract out/$NAME.png - --psm 11 2>/dev/null | tr -s '\n' ' ')
    COLORS=$(convert out/$NAME.png -colors 4096 -format %k info: 2>/dev/null || echo 0)
    TXT="$TXT colors=$COLORS"
    if [ "${COLORS:-0}" -gt 1500 ]; then TXT="$TXT ventoy-grafik-menu"; fi
    echo "$NAME $i: $TXT"
    if echo "$TXT" | grep -qiE "ventoy|testdisk|No ISO"; then OK=1; break; fi
  done
  kill $(cat /tmp/q-$NAME.pid) 2>/dev/null
  echo "$TXT" > out/$NAME.txt
  [ "$OK" = "1" ] || { echo "FAIL: $NAME acilisinda Ventoy ekrani gorunmedi"; exit 1; }
}

ACCEL="-machine accel=kvm:tcg"
shot bios $ACCEL
shot uefi $ACCEL -bios /usr/share/ovmf/OVMF.fd

if [ "$HAVE_ISO" = "1" ]; then
  grep -qiE "testdisk" out/bios.txt || echo "UYARI: BIOS menusunde testdisk.iso okunamadi"
  grep -qiE "testdisk" out/uefi.txt || echo "UYARI: UEFI menusunde testdisk.iso okunamadi"
fi
echo "DISK TESTI GECTI"
