#!/usr/bin/env bash
# 端末を明示し、導入のたびに同じ端末で管理アプリと共通の検査をやり直す。
set -eu
if [[ $# != 3 || $1 != -s || -z $2 || ! -f $3 ]]; then
    echo "使い方: $0 -s <serial> <apk>" >&2
    exit 64
fi
serial=$2
apk=$3
probe="$(cd "$(dirname "$0")/.." && pwd)/app/src/main/assets/vector-probe.sh"
status=0
result=$(adb -s "$serial" shell -T "su -c 'sh -s'" < "$probe") || status=$?
healthy='^HEALTHY [0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12} [1-9][0-9]* [1-9][0-9]* [0-9]+ [1-9][0-9]* [0-9]+ [1-9][0-9]* [0-9]+:[1-9][0-9]*:[1-9][0-9]* [0-9a-f]{64}$'
if [[ $status != 0 || ! $result =~ $healthy ]]; then
    case "$result" in
        CONTAMINATED\ *) echo 'CONTAMINATED: Vector dex2oat が汚染状態です。APK更新・コンパイル・再読込を行わず、端末を完全再起動してください' >&2 ;;
        'UNKNOWN changed') echo 'UNKNOWN: 検査中にデーモン、システム、または FD が変わりました。' >&2 ;;
        'UNKNOWN generation') echo 'UNKNOWN: vectord またはシステムの起動情報を特定できません。' >&2 ;;
        'UNKNOWN missing_fd'|'UNKNOWN descriptors') echo 'UNKNOWN: dex2oat64 の保持 FD を確認できません。' >&2 ;;
        'UNKNOWN art_mismatch') echo 'UNKNOWN: 保持 FD がバージョン付き ART APEX と一致しません。' >&2 ;;
        'UNKNOWN wrapper'|'UNKNOWN wrapper_hash'|'UNKNOWN fd_hash') echo 'UNKNOWN: ラッパーまたは保持 FD を読み取れません。' >&2 ;;
        *) echo 'UNKNOWN: 端末または root の応答を確認できないため導入を中止します。' >&2 ;;
    esac
    exit 1
fi
echo "$result"
exec adb -s "$serial" install -r "$apk"
