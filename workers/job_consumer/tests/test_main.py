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


def test_redis_socket_timeout_outlasts_the_blocking_read(monkeypatch):
    # redis-py 8 times out after 5 s by default, the same as XREADGROUP's block: an idle consumer then
    # logged "Redis unavailable" every few seconds (#224).
    monkeypatch.setenv("WORKER_BLOCK_MS", "5000")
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

    kwargs = runs[0].connection_pool.connection_kwargs
    assert kwargs["socket_timeout"] >= 5 + main_module.SOCKET_TIMEOUT_MARGIN_S
    assert kwargs["socket_timeout"] > 5


def test_config_refuses_to_block_forever(monkeypatch):
    monkeypatch.setenv("WORKER_BLOCK_MS", "0")

    with pytest.raises(ValueError, match="WORKER_BLOCK_MS"):
        main_module.Config.from_env()
