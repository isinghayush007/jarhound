#!/bin/sh
set -eu

root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
client="$root/raw-client/target/raw-client.jar"
server="$root/workspace-server/target/workspace-server.jar"

for jar in "$client" "$server"; do
    if [ ! -f "$jar" ]; then
        echo "Missing $jar. Run 'mvn --batch-mode --no-transfer-progress verify' first." >&2
        exit 1
    fi
done

run_client() {
    java -jar "$client" "$@" -- java -jar "$server" "$root/samples" 2>&1
}

output=$(run_client --call list_services) || {
    status=$?
    echo "$output"
    echo "Smoke test failed: list_services exited with code $status." >&2
    exit 1
}
for service in inventory-service orders-service payments-service; do
    if ! printf '%s\n' "$output" | grep -q "$service"; then
        echo "$output"
        echo "Smoke test failed: list_services output is missing $service." >&2
        exit 1
    fi
done

status=0
output=$(run_client --call unknown_tool) || status=$?
if [ "$status" -eq 0 ]; then
    echo "$output"
    echo "Smoke test failed: calling an unknown tool exited with code 0." >&2
    exit 1
fi

echo "Smoke test passed."
