"""Lexical recall and reciprocal rank fusion for local knowledge passages."""

from collections import Counter, defaultdict
import math
import re
import unicodedata


def terms(text):
    normalized = unicodedata.normalize("NFKC", text).casefold()
    for term in re.findall(r"[\u3400-\u9fff]+|[^\W_\u3400-\u9fff]+", normalized):
        yield from _term_parts(term)


def _term_parts(part):
    if "\u3400" <= part[0] <= "\u9fff" and len(part) > 1:
        for index in range(len(part) - 1):
            yield part[index:index + 2]
    else:
        yield part


class KeywordIndex:
    def __init__(self, documents):
        self.lengths = {}
        self.postings = defaultdict(list)
        for identity, text in documents:
            counts = Counter(terms(text))
            self.lengths[identity] = counts.total()
            for term, frequency in counts.items():
                self.postings[term].append((identity, frequency))
        self.average = sum(self.lengths.values()) / (len(self.lengths) or 1) or 1

    def search(self, query, limit):
        scores = defaultdict(float)
        for term in sorted(set(terms(query))):
            postings = self.postings.get(term, ())
            idf = math.log1p((len(self.lengths) - len(postings) + 0.5) / (len(postings) + 0.5))
            for identity, frequency in postings:
                norm = 1.2 * (0.25 + 0.75 * self.lengths[identity] / self.average)
                scores[identity] += idf * frequency * 2.2 / (frequency + norm)
        return sorted(scores, key=lambda identity: (-scores[identity], identity))[:limit]


def reciprocal_rank_fusion(*rankings):
    scores = defaultdict(float)
    for ranking in rankings:
        for rank, identity in enumerate(dict.fromkeys(ranking), start=1):
            scores[identity] += 1 / (60 + rank)
    return sorted(scores, key=lambda identity: (-scores[identity], identity))
