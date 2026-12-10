"""GET /v1/excerpts: the text of one knowledge-base reference, read-only, behind the service token."""

from fastapi.testclient import TestClient
from fakes import HashingEmbedder
from pydantic import SecretStr

from ai_service.excerpts import MAX_EXCERPT_CHARS
from ai_service.knowledge.chunking import Chunk
from ai_service.knowledge.index import KnowledgeBase
from ai_service.main import create_app
from ai_service.providers.fake import FakeProvider

TOKEN = "test-service-token"
HEADERS = {"Authorization": f"Bearer {TOKEN}"}
ARTICLE = "Decreto-Lei n.º 125/2025, artigo 27.º"


def client_for(chunks):
    provider = FakeProvider(text="never called")
    app = create_app(
        provider=provider, service_token=SecretStr(TOKEN), knowledge=KnowledgeBase.build(chunks, HashingEmbedder())
    )
    return TestClient(app), provider


def test_a_known_reference_returns_its_text_without_calling_the_model():
    chunks = [Chunk(id="a#0", reference=ARTICLE, text="Texto do artigo 27.")]
    client, provider = client_for(chunks)

    with client as c:
        r = c.get("/v1/excerpts", params={"reference": ARTICLE}, headers=HEADERS)

    assert r.status_code == 200
    assert r.json() == {"reference": ARTICLE, "text": "Texto do artigo 27."}
    assert provider.calls == []


def test_a_long_article_is_returned_whole_up_to_the_bound():
    heading = "## artigo 27.º"
    chunks = [Chunk(id=f"a#{n}", reference=ARTICLE, text=f"{heading}\n" + f"Parte {n}. " + "x" * 900) for n in range(8)]
    client, _ = client_for(chunks)

    with client as c:
        r = c.get("/v1/excerpts", params={"reference": ARTICLE}, headers=HEADERS)

    text = r.json()["text"]
    assert "Parte 0." in text and "Parte 1." in text
    assert len(text) <= MAX_EXCERPT_CHARS
    assert "Parte 7." not in text


def test_an_unknown_reference_is_not_found():
    client, _ = client_for([Chunk(id="a#0", reference=ARTICLE, text="Texto.")])

    with client as c:
        r = c.get("/v1/excerpts", params={"reference": "Lei 99/2099, artigo 1.º"}, headers=HEADERS)

    assert r.status_code == 404
    assert r.json()["code"] == "not_found"


def test_the_service_token_is_required():
    client, _ = client_for([Chunk(id="a#0", reference=ARTICLE, text="Texto.")])

    with client as c:
        no_token = c.get("/v1/excerpts", params={"reference": ARTICLE})
        wrong = c.get("/v1/excerpts", params={"reference": ARTICLE}, headers={"Authorization": "Bearer x"})

    assert no_token.status_code == 401 and wrong.status_code == 401


def test_a_missing_or_overlong_reference_is_an_invalid_request():
    client, _ = client_for([Chunk(id="a#0", reference=ARTICLE, text="Texto.")])

    with client as c:
        missing = c.get("/v1/excerpts", headers=HEADERS)
        long = c.get("/v1/excerpts", params={"reference": "x" * 201}, headers=HEADERS)

    assert missing.status_code == 422 and long.status_code == 422
    assert missing.json()["code"] == "invalid_request"
