#!/system/bin/sh
MODDIR=${0%/*}
# 扫描有微信的空间, 写给 WebUI 读取 (绕开 WebUI exec 的挂载命名空间差异)
scan() {
  users=""
  for d in /data/user/*/com.tencent.mm; do
    [ -d "$d" ] || continue
    id=$(echo "$d" | cut -d/ -f4)
    users="$users $id"
  done
  echo "$users" > "$MODDIR/webroot/spaces.txt"
}
scan
while [ "$(getprop sys.boot_completed)" != "1" ]; do sleep 2; done
scan
