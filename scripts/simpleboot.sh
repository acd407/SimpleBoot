#!/system/bin/sh
#
# simpleboot.sh - standalone USB mass-storage gadget tool for Android
#
# Mounts a disk image as a USB mass-storage device, independent of any app.
# It creates its own configfs gadget, takes over the UDC from whatever gadget
# Android currently uses, and restores that gadget on unmount.
#
# Usage:
#   simpleboot.sh mount <image> [hdd|cdrom] [ro|rw]
#   simpleboot.sh unmount
#   simpleboot.sh status
#
# Must run as root (e.g. `su -c 'sh simpleboot.sh mount /path/img.iso'`).
#
# Notes:
#   - CD-ROM images are limited by f_mass_storage to 256*60*75 * 2048-byte
#     sectors (~2.2 GiB).
#   - port_type is set to "sink" on mount (best effort) so a phone used as a
#     stick does not fight the host for the source role.
#   - This is a one-shot tool: it does not keep a daemon alive, so Android
#     may reclaim the UDC after VBUS events. Run it again or use the app's
#     guard service for long-running mounts.

set -u

GADGET_NAME="sbcli"
CFG_ROOT="/config/usb_gadget"
STATE_DIR="/data/local/tmp/simpleboot-cli"
STATE_FILE="$STATE_DIR/state"
TYPEC_PORT="/sys/class/typec/port0/port_type"

log() { echo "simpleboot: $*" >&2; }
die() { log "$*"; exit 1; }

[ "$(id -u)" = "0" ] || die "must run as root"

write() {
    # write <path> <value>
    printf '%s\n' "$2" > "$1" 2>/dev/null
}

state_get() {
    [ -f "$STATE_FILE" ] || return 1
    sed -n "s/^$1=//p" "$STATE_FILE" | head -n 1
}

state_put() {
    mkdir -p "$STATE_DIR"
    : > "$STATE_FILE"
    while [ $# -gt 1 ]; do
        printf '%s=%s\n' "$1" "$2" >> "$STATE_FILE"
        shift 2
    done
}

find_victim() {
    # Print "<gadget-dir> <udc>" for the gadget currently bound to a UDC.
    for g in "$CFG_ROOT"/*; do
        [ -d "$g" ] || continue
        [ -f "$g/UDC" ] || continue
        u=$(cat "$g/UDC" 2>/dev/null)
        if [ -n "$u" ]; then
            echo "$g $u"
            return 0
        fi
    done
    return 1
}

gadget_dir() { echo "$CFG_ROOT/$GADGET_NAME"; }

mount_image() {
    image=$1
    mode=${2:-hdd}
    access=${3:-ro}

    case "$mode" in hdd|cdrom) ;; *) die "mode must be hdd or cdrom" ;; esac
    case "$access" in ro|rw) ;; *) die "access must be ro or rw" ;; esac
    [ -f "$image" ] || die "image not found: $image"
    [ -d "$CFG_ROOT" ] || die "configfs is not mounted at $CFG_ROOT"
    [ -d "$(gadget_dir)" ] && die "gadget $GADGET_NAME already exists; run unmount first"

    udc=$(ls /sys/class/udc 2>/dev/null | head -n 1)
    [ -n "$udc" ] || die "no UDC found under /sys/class/udc"

    victim_gadget=""
    victim_udc=""
    if v=$(find_victim); then
        victim_gadget=${v%% *}
        victim_udc=${v#* }
        log "taking UDC $victim_udc from $victim_gadget"
    fi

    G=$(gadget_dir)
    F="$G/functions/mass_storage.$GADGET_NAME"

    mkdir -p "$G/strings/0x409" "$G/configs/b.1" "$F/lun.0" || die "cannot create gadget"

    write "$G/idVendor" 0x18d1
    write "$G/idProduct" 0x4e21
    write "$G/configs/b.1/MaxPower" 500
    write "$G/configs/b.1/bmAttributes" 0x80
    write "$G/strings/0x409/manufacturer" "SimpleBoot CLI"
    write "$G/strings/0x409/product" "SimpleBoot USB"
    write "$G/strings/0x409/serialnumber" "$(date +%s)"
    write "$G/configs/b.1/configuration" "SimpleBoot mass storage"

    if [ "$mode" = "cdrom" ]; then
        sectors=$(( $(stat -c %s "$image") / 2048 ))
        if [ "$sectors" -gt $((256 * 60 * 75)) ]; then
            cleanup_gadget
            die "CD-ROM image exceeds the 2.2 GiB f_mass_storage limit"
        fi
        write "$F/lun.0/cdrom" 1
        write "$F/lun.0/ro" 1
    else
        write "$F/lun.0/cdrom" 0
        if [ "$access" = "ro" ]; then
            write "$F/lun.0/ro" 1
        else
            write "$F/lun.0/ro" 0
        fi
    fi
    write "$F/lun.0/removable" 1
    write "$F/lun.0/file" "$image"

    ln -sfn "$F" "$G/configs/b.1/$GADGET_NAME" || die "cannot link function"

    state_put \
        gadget "$G" \
        udc "$udc" \
        image "$image" \
        mode "$mode" \
        victim_gadget "$victim_gadget" \
        victim_udc "$victim_udc"

    if [ -n "$victim_gadget" ]; then
        write "$victim_gadget/UDC" ""
    fi

    write "$G/UDC" "$udc" || die "failed to bind $udc"
    [ -w "$TYPEC_PORT" ] && write "$TYPEC_PORT" sink

    log "mounted $image as $mode ($access) on $udc"
}

cleanup_gadget() {
    G=$(gadget_dir)
    [ -d "$G" ] || return 0
    write "$G/UDC" ""
    F="$G/functions/mass_storage.$GADGET_NAME"
    [ -f "$F/lun.0/file" ] && write "$F/lun.0/file" ""
    rm -f "$G/configs/b.1/$GADGET_NAME"
    rmdir "$F/lun.0" "$F" "$G/configs/b.1" "$G/strings/0x409" "$G" 2>/dev/null
}

unmount_image() {
    G=$(gadget_dir)
    victim_gadget=$(state_get victim_gadget)
    victim_udc=$(state_get victim_udc)

    if [ -d "$G" ]; then
        write "$G/UDC" ""
        F="$G/functions/mass_storage.$GADGET_NAME"
        [ -f "$F/lun.0/file" ] && write "$F/lun.0/file" ""
        rm -f "$G/configs/b.1/$GADGET_NAME"
        rmdir "$F/lun.0" "$F" "$G/configs/b.1" "$G/strings/0x409" "$G" 2>/dev/null
        log "gadget removed"
    else
        log "gadget $GADGET_NAME is not present"
    fi

    if [ -n "${victim_gadget:-}" ] && [ -n "${victim_udc:-}" ] && [ -d "$victim_gadget" ]; then
        write "$victim_gadget/UDC" "$victim_udc"
        log "restored $victim_gadget on $victim_udc"
    fi

    [ -w "$TYPEC_PORT" ] && write "$TYPEC_PORT" dual
    rm -f "$STATE_FILE"
}

show_status() {
    G=$(gadget_dir)
    echo "gadget:  $G"
    if [ -d "$G" ]; then
        echo "udc:     $(cat "$G/UDC" 2>/dev/null)"
        F="$G/functions/mass_storage.$GADGET_NAME"
        echo "image:   $(cat "$F/lun.0/file" 2>/dev/null)"
        echo "cdrom:   $(cat "$F/lun.0/cdrom" 2>/dev/null)"
        echo "ro:      $(cat "$F/lun.0/ro" 2>/dev/null)"
    else
        echo "udc:     (not mounted)"
    fi
    if [ -f "$STATE_FILE" ]; then
        echo "victim:  $(state_get victim_gadget) on $(state_get victim_udc)"
    fi
    for u in /sys/class/udc/*; do
        [ -e "$u" ] || continue
        echo "state:   $(basename "$u") = $(cat "$u/state" 2>/dev/null)"
    done
    [ -r "$TYPEC_PORT" ] && echo "port:    $(cat "$TYPEC_PORT")"
}

case "${1:-}" in
    mount)
        [ $# -ge 2 ] || die "usage: $0 mount <image> [hdd|cdrom] [ro|rw]"
        shift
        mount_image "$@"
        ;;
    unmount|umount)
        unmount_image
        ;;
    status)
        show_status
        ;;
    *)
        echo "usage: $0 {mount <image> [hdd|cdrom] [ro|rw] | unmount | status}" >&2
        exit 2
        ;;
esac
