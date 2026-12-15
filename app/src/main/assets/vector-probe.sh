#!/system/bin/sh
# 管理アプリと導入スクリプトで共用する。標準出力には判定を一行だけ返す。
export LC_ALL=C
unknown() {
    echo "UNKNOWN $1"
    exit 1
}

number() {
    case "$1" in ''|*[!0-9]*) return 1 ;; esac
}

generation() {
    boot=$(cat /proc/sys/kernel/random/boot_id) || return 1
    case "$boot" in ''|*[!0-9a-f-]*) return 1 ;; esac
    [ "${#boot}" = 36 ] || return 1
    pid=$(pidof vectord) || return 1
    number "$pid" || return 1
    # comm の閉じ括弧以降の第20フィールドがプロセス開始時刻。
    line=$(cat "/proc/$pid/stat") || return 1
    set -- ${line##*) }
    start=${20}
    count=$(getprop sys.system_server.start_count) || return 1
    elapsed=$(getprop sys.system_server.start_elapsed) || return 1
    number "$start" && number "$count" && number "$elapsed" || return 1
    [ "$start" -gt 0 ] && [ "$elapsed" -gt 0 ] || return 1
    echo "$boot $pid $start $count $elapsed"
}

metadata() {
    stat -L -c '%d:%i:%s' "$1" || return 1
}

digest() {
    result=$(sha256sum "$1") || return 1
    hash=${result%% *}
    case "$hash" in *[!0-9a-f]*) return 1 ;; esac
    [ "${#hash}" = 64 ] || return 1
    echo "$hash"
}

# 関係のない記述子もリンク先が不明なら正常とみなさない。
descriptors() {
    for path in /proc/"$pid"/fd/[0-9]*; do
        target=$(readlink "$path") || return 1
        case "$target" in
            */dex2oat64|*/'dex2oat64 (deleted)') ;;
            *) continue ;;
        esac
        fd=${path##*/}
        mount=
        while read -r key value; do
            if [ "$key" = mnt_id: ]; then mount=$value; break; fi
        done < "/proc/$pid/fdinfo/$fd"
        number "$mount" || return 1
        info=$(metadata "$path") || return 1
        echo "$fd $mount $info $target"
    done
}

[ "$(id -u)" = 0 ] || unknown root
before=$(generation) || unknown generation
set -- $before
pid=$2
# 同じカーネルの間はデーモン再生成後も汚染を保持する。旧版の記録も確認する。
marker="/data/adb/arrowscapture-guard/$1"
latched() {
    for entry in "$marker" "$marker"-*; do
        [ ! -f "$entry" ] || return 0
    done
    return 1
}
wrapper=/data/adb/modules/zygisk_vector/bin/dex2oat64
[ -d /data/adb ] && [ -x /data/adb ] || unknown marker
if latched; then
    [ "$(generation)" = "$before" ] || unknown changed
    echo "CONTAMINATED $before latched"
    exit 2
fi
snapshot=$(descriptors) || unknown descriptors
[ -n "$snapshot" ] || unknown missing_fd
wrap=$(metadata "$wrapper") || unknown wrapper
wrapHash=$(digest "$wrapper") || unknown wrapper_hash
# 通常の APEX パスはバインド済みなので、比較元には必ずバージョン付きパスを使う。
state=HEALTHY
details=
while read -r fd mount info target; do
    path=/proc/$pid/fd/$fd
    hash=$(digest "$path") || unknown fd_hash
    [ "$(metadata "$path")" = "$info" ] || unknown changed
    if [ "${info%:*}" = "${wrap%:*}" ] || [ "$hash" = "$wrapHash" ]; then
        state=CONTAMINATED
        details="$fd $mount $info $hash"
        break
    fi
    match=no
    for art in /apex/com.android.art@*/bin/dex2oat64; do
        [ -f "$art" ] || continue
        if [ "$(metadata "$art")" = "$info" ] && [ "$(digest "$art")" = "$hash" ] &&
            [ "$(metadata "$art")" = "$info" ]; then
            match=yes
            break
        fi
    done
    if [ "$match" != yes ]; then state=UNKNOWN; fi
    details="$fd $mount $info $hash"
done <<ROWS
$snapshot
ROWS
[ "$(metadata "$wrapper")" = "$wrap" ] || unknown changed
after=$(descriptors) || unknown changed
[ "$snapshot" = "$after" ] && [ "$(generation)" = "$before" ] || unknown changed
case "$state" in
    CONTAMINATED)
        umask 077
        mkdir -p /data/adb/arrowscapture-guard && touch "$marker" ||
            echo '汚染の記録を保存できませんでした' >&2
        echo "$state $before $details"
        exit 2 ;;
    HEALTHY)
        [ -n "$details" ] && ! latched || unknown changed
        echo "$state $before $details" ;;
    *) unknown art_mismatch ;;
esac
