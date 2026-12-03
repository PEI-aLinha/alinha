"""Entry point: read the environment, wire the consumer and start the loop."""
from __future__ import annotations

import logging
import os
import signal
import sys

from redis import Redis

from .consumer import Config, Consumer

# The socket must wait longer than XREADGROUP blocks, or every idle read ends in a timeout (#224).
SOCKET_TIMEOUT_MARGIN_S = 5


def main() -> None:
    logging.basicConfig(
        level=os.environ.get("LOG_LEVEL", "INFO"),
        format="%(asctime)s %(levelname)s %(name)s %(message)s",
    )
    # As PID 1 in a container, Python ignores SIGTERM without a handler. An unacked entry is reclaimed later.
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
    config = Config.from_env()
    redis = Redis.from_url(
        config.redis_url,
        decode_responses=True,
        socket_timeout=config.block_ms / 1000 + SOCKET_TIMEOUT_MARGIN_S,
    )
    Consumer(redis, config).run()


if __name__ == "__main__":
    main()
