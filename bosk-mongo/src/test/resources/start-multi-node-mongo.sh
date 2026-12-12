#!/bin/bash
set -euo pipefail

# Three mongod processes in one container, each listening on its own port.
#
# MEMBER_PORTS lists the ports, comma separated. The test chooses them so that
# they are free on the host, and publishes each container port on the identical
# host port. Every member advertises 127.0.0.1:<port>: inside the container that
# address reaches the process itself, and outside it reaches the same port
# because of that publishing. So the members and the test JVM resolve every
# advertised address, and the driver's replica-set discovery works from both
# sides without any DNS trickery.
#
# The replica set is initiated from the test, not from this script, because the
# test needs to observe the election.

IFS=',' read -r -a ports <<< "${MEMBER_PORTS:?MEMBER_PORTS must list the member ports, comma separated}"

for port in "${ports[@]}"; do
	mkdir -p "/data/db-$port"
	mongod \
		--replSet rs0 \
		--port "$port" \
		--dbpath "/data/db-$port" \
		--bind_ip_all \
		--logpath "/data/log-$port" \
		--oplogSize 128 \
		--wiredTigerCacheSizeGB 0.25 \
		--fork
done

# Keep PID 1 alive; the forked mongods are reparented to init and keep running.
exec tail -f /dev/null
