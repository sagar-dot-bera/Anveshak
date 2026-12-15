"""Real ONNX checks: stage the model with export_model.py before running."""
import math
import unittest
from concurrent.futures import ThreadPoolExecutor
from types import SimpleNamespace
from unittest.mock import patch

import numpy as np
from fastapi import HTTPException

from main import (BatchRequest, DocumentRequest, EmbedRequest, Encoder, MODEL_DIR,
                  embed, embed_batch, embed_document)


class EncoderTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.encoder = Encoder(MODEL_DIR)
        cls.request = SimpleNamespace(app=SimpleNamespace(state=SimpleNamespace(encoder=cls.encoder)))

    def test_uses_sentence_transformer_limit(self):
        self.assertEqual(256, self.encoder.limit)
        self.assertEqual(254, self.encoder.payload_tokens)

    def test_batch_order_pooling_dimensions_and_l2_normalization(self):
        texts = ["Radar detection.", "A longer sentence about coral bleaching and marine habitat."]
        batch = embed_batch(BatchRequest(texts=texts), self.request)["items"]
        self.assertEqual([0, 1], [item["index"] for item in batch])
        for i, text in enumerate(texts):
            single = embed(EmbedRequest(text=text), self.request)["embedding"]
            self.assertEqual(384, len(single))
            self.assertTrue(all(math.isfinite(value) for value in single))
            self.assertAlmostEqual(1, np.linalg.norm(single), places=6)
            # The short member is heavily padded in the batch but gets the same vector.
            np.testing.assert_allclose(single, batch[i]["embedding"], atol=2e-6)
        self.assertLess(np.dot(batch[0]["embedding"], batch[1]["embedding"]), 0.8)

    def test_concurrent_single_and_batch_requests_share_one_encoder(self):
        texts = ["Window fans.", "Air quality readings declined over eight weeks."]
        expected = self.encoder.embed(texts)

        def infer(index):
            if index % 2 == 0:
                return self.encoder.embed([texts[0]])[0]
            return self.encoder.embed(texts)[0]

        with ThreadPoolExecutor(max_workers=4) as workers:
            for result in workers.map(infer, range(12)):
                np.testing.assert_allclose(expected[0], result, atol=2e-6)

    def test_rejects_overlength_and_blank_without_truncating(self):
        for text in ["   ", "apple " * 255]:
            with self.subTest(text_length=len(text)), self.assertRaises(HTTPException) as error:
                self.encoder.embed([text])
            self.assertEqual(422, error.exception.status_code)

    def test_only_document_embedding_explicitly_fits_title_and_abstract(self):
        result = embed_document(DocumentRequest(title="Radar", abstract="apple " * 1000), self.request)
        title_only = embed_document(DocumentRequest(title="Radar"), self.request)
        self.assertEqual(embed(EmbedRequest(text="Radar"), self.request), title_only)
        self.assertEqual(384, result["dimension"])

    def test_token_windows_overlap_and_cover_all_words(self):
        words = ("red blue green black white gray orange purple yellow "
                 "dog cat bird fish horse rock moon star sky sun tree").split() * 29
        self.assertEqual(len(words), len(self.encoder.offsets(" ".join(words))))
        page = " ".join(words)
        chunks = self.encoder.chunks(page)
        self.assertEqual(chunks, self.encoder.chunks(page))
        self.assertGreater(len(chunks), 2)
        self.assertTrue(all(0 < len(self.encoder.offsets(c)) <= self.encoder.chunk_size for c in chunks))
        covered = chunks[0].split()
        for chunk in chunks[1:]:
            incoming = chunk.split()
            overlap = self.encoder.overlap
            self.assertEqual(covered[-overlap:], incoming[:overlap])
            covered.extend(incoming[overlap:])
        self.assertEqual(words, covered)
        self.assertEqual([], self.encoder.chunks("  \n"))

    def test_prefers_paragraph_boundaries(self):
        with patch.object(self.encoder, "chunk_size", 20), patch.object(self.encoder, "overlap", 4):
            page = "red " * 16 + "\n\n" + "blue " * 19
            self.assertEqual(["red"] * 16, self.encoder.chunks(page)[0].split())


if __name__ == "__main__":
    unittest.main()
