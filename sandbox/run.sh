#!/bin/sh
set -eu

# Usage: sandbox/run.sh [container-name]
# Starts the sandbox image built by: docker build -t jarhound-sandbox sandbox
# Without a name, the container gets a unique default so several can run at once.
#
# Limits, one per line:
#   --rm -i                       remove the container on exit; keep stdin open for the protocol
#   --network none                no network, DNS or access to the host machine
#   --read-only                   the root filesystem cannot be written
#   --user 65534:65534            run as nobody, not root
#   --cap-drop ALL                no Linux capabilities
#   --security-opt no-new-privileges  setuid binaries cannot raise rights
#   --memory 256m --memory-swap 256m  at most 256 MB of memory, the same value means no swap
#   --cpus 1                      at most one CPU
#   --pids-limit 64               at most 64 processes and threads
#   --tmpfs /tmp:...size=16m      small /tmp, cannot execute or setuid from it
#   --tmpfs /dev/shm:ro --tmpfs /dev/mqueue:ro  no other writable mounts
#   no mounts and no -e           nothing of the host's files or environment is visible
# Time is the host's job: it stops the container when the program runs too long.
name=${1:-jarhound-sandbox-$$}

exec docker run \
  --rm -i \
  --name "$name" \
  --network none \
  --read-only \
  --user 65534:65534 \
  --cap-drop ALL \
  --security-opt no-new-privileges \
  --memory 256m \
  --memory-swap 256m \
  --cpus 1 \
  --pids-limit 64 \
  --tmpfs /tmp:rw,nosuid,nodev,noexec,size=16m \
  --tmpfs /dev/shm:ro \
  --tmpfs /dev/mqueue:ro \
  jarhound-sandbox
