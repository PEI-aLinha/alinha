import signal

import pytest

from alinha_job_consumer import main as main_module


def test_main_wires_the_consumer_and_exits_cleanly_on_sigterm(monkeypatch):
    monkeypatch.setenv("REDIS_URL", "redis://example:6379/1")
    runs = []

    class FakeConsumer:
        def __init__(self, redis, config):
            runs.append((redis, config))

        def run(self):
            signal.raise_signal(signal.SIGTERM)

    monkeypatch.setattr(main_module, "Consumer", FakeConsumer)
    previous = signal.getsignal(signal.SIGTERM)
    try:
        with pytest.raises(SystemExit) as exit_info:
            main_module.main()
    finally:
        signal.signal(signal.SIGTERM, previous)

    assert exit_info.value.code == 0
    redis, config = runs[0]
    assert config.redis_url == "redis://example:6379/1"
    assert redis.connection_pool.connection_kwargs["host"] == "example"


@pytest.mark.parametrize(("block_ms", "block_s"), [("5000", 5.0), ("15000", 15.0)])
def test_redis_socket_timeout_outlasts_the_blocking_read(monkeypatch, block_ms, block_s):
    # redis-py 8 times out after 5 s by default, the same as XREADGROUP's block: an idle consumer then
    # logged "Redis unavailable" every few seconds (#224).
    monkeypatch.setenv("WORKER_BLOCK_MS", block_ms)
    runs = []

    class FakeConsumer:
        def __init__(self, redis, config):
            runs.append(redis)

        def run(self):
            signal.raise_signal(signal.SIGTERM)

    monkeypatch.setattr(main_module, "Consumer", FakeConsumer)
    previous = signal.getsignal(signal.SIGTERM)
    try:
        with pytest.raises(SystemExit):
            main_module.main()
    finally:
        signal.signal(signal.SIGTERM, previous)

    timeout = runs[0].connection_pool.connection_kwargs["socket_timeout"]
    assert timeout == block_s + main_module.SOCKET_TIMEOUT_MARGIN_S


def test_config_refuses_to_block_forever(monkeypatch):
    monkeypatch.setenv("WORKER_BLOCK_MS", "0")

    with pytest.raises(ValueError, match="WORKER_BLOCK_MS"):
        main_module.Config.from_env()
