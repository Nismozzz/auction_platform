#!/bin/sh
set -eu

nameserver=rocketmq-namesrv:9876
for attempt in $(seq 1 30); do
    if sh mqadmin clusterList -n "$nameserver" | grep -q 'auction-broker' &&
       sh mqadmin updateTopic -n "$nameserver" -c DefaultCluster \
           -t auction-expiry -a +message.type=DELAY &&
       sh mqadmin updateSubGroup -n "$nameserver" -c DefaultCluster \
           -g auction-expiry-workers; then
        exit 0
    fi
    sleep 2
done

echo "Failed to initialize the auction expiry topic and consumer group" >&2
exit 1
