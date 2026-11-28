# Run by su -c. The app supplies only its two known package names and their installed UIDs.
toybox=/system/bin/toybox
[ "$("$toybox" id -u)" = 0 ] || exit 1
echo root

# Some managers launch the root shell in their daemon. Discard a grant arriving after timeout.
read -r uptime rest < /proc/uptime || exit 1
[ "${uptime%%.*}" -lt "$deadline" ] || exit 124

restart_app() {
    local pkg=$1 uid=$2 pattern=$3 old status pid alive attempt
    # Android toybox -V prints the signalled PIDs. Match the full app name or a private
    # :process, never another package on a shared UID or the same package in another user.
    old=$("$toybox" pkill -V -fx -u "$uid" -9 "$pattern(:[^[:space:]]+)?")
    status=$?
    if [ -z "$old" ]; then
        if [ "$status" = 1 ]; then
            echo "$pkg idle"
        else
            echo "$pkg failed"
        fi
        return
    fi

    attempt=0
    while [ "$attempt" -lt 40 ]; do
        alive=false
        for pid in $old; do
            if [ -d "/proc/$pid" ]; then
                alive=true
                break
            fi
        done
        if [ "$alive" = false ]; then
            if [ "$pkg" != com.android.systemui ]; then
                echo "$pkg on_demand"
                return
            fi
            if "$toybox" pgrep -fx -u "$uid" "$pattern" > /dev/null; then
                echo "$pkg restarted"
                return
            fi
        fi
        "$toybox" sleep 0.25
        attempt=$((attempt + 1))
    done
    if [ "$alive" = true ]; then
        echo "$pkg failed"
    else
        echo "$pkg not_back"
    fi
}
