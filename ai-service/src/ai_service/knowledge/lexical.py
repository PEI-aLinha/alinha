"""Keyword matching over the chunks, to back up the embedding search (BM25 with light Portuguese normalisation).

The embedding model finds what a text is about, but it is blind to the exact word: "registar" does not find "dever de
registo" (the 128-token window of a chunk starts with the heading, and a short question has little to go on). A keyword score
finds it, and the embedding score finds what the keywords miss (a question about "chatbot" and an article about "sistemas de IA
que interagem com pessoas"). ``KnowledgeBase`` blends the two (``index.LEXICAL_WEIGHT``).

Nothing here is stored: the index is built from ``chunks.jsonl`` when the service loads it, so changing this file does not
need ``scripts/ingest.py``. Text is compared without accents or case, without stopwords, and cut to a rough stem (``registar``,
``registo`` and ``registos`` give ``regist``), so a question typed without accents still matches. The heading of a chunk (its
first line, "art. 35.º — Dever de registo") counts HEADING_WEIGHT times: it says what the article is about, and the
chunks of a long article repeat it.

The score of a chunk is its BM25 score divided by the best score a chunk could have for that query (every query word present,
as often as it can count): a coverage in [0, 1] that does not depend on the query's length. A query holds at least
MIN_QUERY_TERMS words for that, so one-word questions ("E o prazo?") cannot reach a full score from a single keyword.
"""

from __future__ import annotations

import math
import re
import unicodedata
from collections import Counter
from collections.abc import Iterable

import numpy as np

HEADING_WEIGHT = 3
MIN_QUERY_TERMS = 2
_K1 = 1.2
_B = 0.75

_WORD = re.compile(r"\w+")
# Function words and the verbs of asking: they say nothing about the topic ("temos de ... que ...?"). No accents, lower case.
_STOPWORDS = frozenset(
    "a o as os um uma uns umas de do da dos das em no na nos nas num numa por pelo pela pelos pelas para pra com sem sob sobre "
    "entre ate ao aos e ou mas que se nao ja mais muito muitos tambem ser sao foi era sera esta estao estar tem ter temos tenho "
    "tinha ha haver fazer faz fazem isto isso aquilo este estes estas esse essa esses essas aquele aquela quando como onde qual "
    "quais quem quanto porque pode podem podemos poder deve devem devemos dever preciso precisamos precisa nosso nossa nossos "
    "nossas seu sua seus suas meu minha lhe lhes me te vos eles elas ele ela eu tu algum alguma alguns algumas qualquer todo "
    "toda todos todas outro outra outros outras mesmo mesma cada ainda sim apenas so depois antes quer querem entao disso nisso "
    "dele dela deles delas mim ti si connosco consigo".split()
)
# Longest first. A stem keeps at least MIN_STEM letters, so short words are left alone.
_SUFFIXES = tuple(
    sorted(
        "coes cao amentos imentos amento imento adores adoras ador acoes acao idades idade amente mente icas icos ica ico osas "
        "osos osa oso aveis avel ivas ivos iva ivo ando endo indo ados adas ado ada idos idas ido ida arem erem irem ar er ir "
        "am em ou ia as es os a e o s".split(),
        key=len,
        reverse=True,
    )
)
_MIN_STEM = 4


def plain(text: str) -> str:
    """``text`` in lower case and without accents."""
    return "".join(c for c in unicodedata.normalize("NFD", text.casefold()) if unicodedata.category(c) != "Mn")


def stem(word: str) -> str:
    """A rough stem of a Portuguese word without accents (not a linguistic one: only equal for the common variants)."""
    if word.isdigit() or len(word) <= 3:
        return word
    if word.endswith("ais"):
        return word[:-3] + "al"
    for suffix in _SUFFIXES:
        if word.endswith(suffix) and len(word) - len(suffix) >= _MIN_STEM:
            return word[: -len(suffix)]
    return word


def terms(text: str) -> list[str]:
    """The words of ``text`` that say something about its topic, as stems, in order (repeats kept)."""
    return [stem(w) for w in _WORD.findall(plain(text)) if w not in _STOPWORDS and len(w) > 1]


# What people say, and the words of the law for it. Added to the query (both searches) when the lay word is there, so the
# question "temos de avisar que é um chatbot?" also looks for "sistema de inteligência artificial que interage com pessoas".
# Only words with no other common meaning in the catalogues ("nuvem" is not here: a cloud control is not a transfer), and the
# places only when the query is about data ("uma empresa fora da UE tem de cumprir?" is about scope, not a transfer).
_LAY_TERMS: tuple[tuple[re.Pattern[str], str], ...] = tuple(
    (re.compile(pattern), added)
    for pattern, added in (
        (r"\bchatbots?\b|\bassistentes? virtua(?:l|is)\b", "sistema de inteligência artificial que interage com pessoas"),
        (r"\bmultad\w+|\bmultas?\b", "coimas sanções"),
        (r"(?=.*\bdados\b).*(?:\bestados unidos\b|\beua\b|\bfora d[ao] (?:ue|uniao europeia|europa)\b|\bpaises? fora\b)", "transferência de dados para países terceiros"),
        (r"\b(?:fundamentos?|bases?) legais?\b|\bem que situacoes\b", "licitude do tratamento"),
        (r"\bseguranca dos dados\b|\bmanter (?:seguros?|a seguranca)\b", "segurança do tratamento medidas técnicas e organizativas"),
    )
)


def expand_query(query: str) -> str:
    """``query`` followed by the legal wording of the everyday words it uses ("chatbot", "multa", "Estados Unidos"...)."""
    lowered = plain(query)
    added = [words for pattern, words in _LAY_TERMS if pattern.search(lowered)]
    return f"{query} {' '.join(added)}" if added else query


def has_topic(text: str) -> bool:
    """Whether ``text`` names something a search can use: two topic words, or an acronym or a number ("RGPD?", "art. 5").

    "E o prazo?" and "E o primeiro?" name nothing: searched alone they only return whatever the one keyword happens to
    touch.
    """
    if len(terms(text)) >= 2:
        return True
    return any(w.isdigit() or (len(w) >= 2 and w.isupper()) for w in _WORD.findall(text))


class LexicalIndex:
    """BM25 over a list of texts (the chunks), looked up by position."""

    def __init__(self, texts: Iterable[str]) -> None:
        documents = []
        for text in texts:
            heading, _, body = text.partition("\n")
            documents.append(terms(heading) * HEADING_WEIGHT + terms(body))
        self._size = len(documents)
        self._lengths = [len(d) for d in documents]
        self._average = (sum(self._lengths) / self._size) if self._size and any(self._lengths) else 1.0
        frequencies = Counter(w for d in documents for w in set(d))
        self._idf = {w: math.log(1 + (self._size - n + 0.5) / (n + 0.5)) for w, n in frequencies.items()}
        # A word no chunk has counts as the rarest one: a query is covered less when it asks for something absent.
        self._unknown_idf = math.log(1 + (self._size + 0.5) / 0.5)
        self._mean_idf = (sum(self._idf.values()) / len(self._idf)) if self._idf else 0.0
        self._postings: dict[str, list[tuple[int, int]]] = {}
        for position, document in enumerate(documents):
            for word, count in Counter(document).items():
                self._postings.setdefault(word, []).append((position, count))

    def coverage(self, query: str) -> np.ndarray:
        """For each text, how much of the query it covers, from 0 to 1."""
        scores = np.zeros(self._size, dtype=np.float32)
        best = 0.0
        for word in set(terms(query)):
            idf = self._idf.get(word)
            if idf is None:
                best += self._unknown_idf * (_K1 + 1)
                continue
            best += idf * (_K1 + 1)
            for position, count in self._postings[word]:
                length = self._lengths[position] / self._average
                scores[position] += idf * count * (_K1 + 1) / (count + _K1 * (1 - _B + _B * length))
        best = max(best, MIN_QUERY_TERMS * self._mean_idf * (_K1 + 1))
        return scores / best if best > 0 else scores
