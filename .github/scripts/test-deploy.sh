#!/usr/bin/env bash
set -euo pipefail

script="$(dirname "$(realpath "$0")")/deploy.sh"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"

# Only the copies in this temporary directory can be restarted or queried.
cat > sudo <<'SH'
#!/usr/bin/env bash
[[ "$*" == "-n /usr/bin/systemctl restart smart-home-orchestrator.service" ]] || exit 1
cat app.jar >> restarts
[[ $scenario != restart || $(cat app.jar) == old ]]
SH
cat > curl <<'SH'
#!/usr/bin/env bash
if [[ $scenario == down && $(cat app.jar) == new ]]; then
    echo '{"status":"DOWN"}'
else
    echo '{"status":"UP"}'
fi
SH
printf '#!/usr/bin/env bash\nexit 0\n' > sleep
chmod +x sudo curl sleep
export PATH="$work:$PATH"

digest=$(printf new | sha256sum | cut -d' ' -f1)
for scenario in success corrupt restart down; do
    echo "Testing $scenario"
    printf old > app.jar
    printf new > app.jar.new
    : > restarts
    if [[ $scenario == corrupt ]]; then
        printf broken > app.jar.new
    fi
    status=0
    scenario=$scenario bash -s -- app.jar "$digest" < "$script" || status=$?
    case $scenario in
        success) [[ $status == 0 && $(cat app.jar) == new && $(cat app.jar.previous) == old && $(cat restarts) == new ]] ;;
        corrupt) [[ $status != 0 && $(cat app.jar) == old && ! -s restarts ]] ;;
        restart|down) [[ $status != 0 && $(cat app.jar) == old && $(cat restarts) == newold ]] ;;
    esac
done
