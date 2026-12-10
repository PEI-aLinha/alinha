import pytest
from fakes import TEST_LEGISLATION, HashingEmbedder

from ai_service import config, prompts
from ai_service import main as main_module
from ai_service.knowledge.index import KnowledgeBase

# Hosts used by the tests' fake endpoints; never real providers.
TEST_HOSTS = {"llm.example.eu", "llm.example"}


@pytest.fixture(autouse=True)
def _test_config(monkeypatch):
    # LLM_PROVIDER has no default (a forgotten value must stop production), so tests set it.
    monkeypatch.setenv("LLM_PROVIDER", "fake")
    monkeypatch.setenv("ALLOW_FAKE_LLM", "true")  # fake needs the explicit dev/test opt-in
    # Required for every provider; tests that inject service_token never contact OpenBao.
    monkeypatch.setenv("BAO_TOKEN", "test-bao-token")
    monkeypatch.setattr(config, "EU_LLM_HOSTS", config.EU_LLM_HOSTS | TEST_HOSTS)
    config.get_settings.cache_clear()
    yield
    config.get_settings.cache_clear()


@pytest.fixture(scope="session")
def test_index_dir(tmp_path_factory):
    directory = tmp_path_factory.mktemp("knowledge-index")
    KnowledgeBase.build(TEST_LEGISLATION, HashingEmbedder()).save(directory, sources_sha256="test")
    return directory


@pytest.fixture(autouse=True)
def _test_knowledge(monkeypatch, test_index_dir):
    # Apps built without `knowledge=` load this small index with the fake embedder: never the real model.
    monkeypatch.setenv("KNOWLEDGE_DIR", str(test_index_dir))
    # The hashing embedder and the tiny test index (every word is rare in it) score lower than the real index, for which the default is tuned (README).
    monkeypatch.setenv("KNOWLEDGE_MIN_SCORE", "0.25")
    monkeypatch.setattr(main_module, "SentenceTransformerEmbedder", HashingEmbedder)


@pytest.fixture
def text_roadmap(monkeypatch):
    """Serves task "roadmap" with the free-text prompt roadmap.v2, for tests of the text path and of what every draft
    shares (auth, limits, errors, search, sources). The current roadmap prompt answers with items, tested in
    test_structured.py."""
    monkeypatch.setitem(prompts.TEMPLATES, "roadmap", prompts.ROADMAP_V2)
