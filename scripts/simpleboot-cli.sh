#!/system/bin/sh
#
# simpleboot-cli - command line front-end for the SimpleBoot app.
#
# The app exposes a headless CliActivity that reuses its mount/unmount logic,
# so CLI and UI share the same state and gadget bookkeeping.
#
# Usage (run as root, or as the shell uid):
#   simpleboot-cli.sh mount <image> [hdd|cdrom] [ro|rw]
#   simpleboot-cli.sh unmount
#   simpleboot-cli.sh status
#
# Results are printed as JSON.

PKG=skidworks.app.simpleboot
RESULT=/data/local/tmp/simpleboot-cli/result.json

usage() {
    echo "usage: $0 {mount <image> [hdd|cdrom] [ro|rw] | unmount | status}" >&2
    exit 2
}

run() {
    rm -f "$RESULT"
    am start -n "$PKG/.CliActivity" "$@" >/dev/null 2>&1
    i=0
    while [ $i -lt 100 ]; do
        [ -f "$RESULT" ] && break
        sleep 0.1
        i=$((i + 1))
    done
    if [ ! -f "$RESULT" ]; then
        echo "simpleboot-cli: timed out waiting for SimpleBoot" >&2
        exit 1
    fi
    cat "$RESULT"
}

case "${1:-}" in
    mount)
        shift
        [ $# -ge 1 ] || usage
        image=$1
        shift
        mode=${1:-hdd}
        [ $# -gt 0 ] && shift
        access=${1:-ro}
        case "$access" in ro|rw) ;; *) usage ;; esac
        ro=true
        [ "$access" = "rw" ] && ro=false
        run --es action mount --es image "$image" --es mode "$mode" --ez ro "$ro"
        ;;
    unmount|umount)
        run --es action unmount
        ;;
    status)
        run --es action status
        ;;
    *)
        usage
        ;;
esac
