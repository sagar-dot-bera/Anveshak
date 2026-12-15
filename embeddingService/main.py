import json
import os
import re
from contextlib import asynccontextmanager
from pathlib import Path
from threading import Lock

import numpy as np
import onnxruntime as ort
from fastapi import FastAPI, HTTPException, Request
from pydantic import BaseModel, Field
from transformers import AutoTokenizer

MODEL_NAME = os.getenv("MODEL_NAME", "all-MiniLM-L6-v2")
MODEL_DIR = Path(os.getenv("ONNX_CACHE_DIR", "/root/.cache/onnx_models")) / MODEL_NAME
DIMENSION = 384
MAX_PAGE_CHARS = 250_000


class Encoder:
    def __init__(self, directory):
        self.tokenizer_lock = Lock()
        self.tokenizer = AutoTokenizer.from_pretrained(directory, local_files_only=True, use_fast=True)
        sentence_config = json.loads((directory / "sentence_bert_config.json").read_text())
        model_config = json.loads((directory / "config.json").read_text())
        self.limit = min(sentence_config["max_seq_length"], model_config["max_position_embeddings"],
                         self.tokenizer.model_max_length)
        self.payload_tokens = self.limit - self.tokenizer.num_special_tokens_to_add(pair=False)
        self.chunk_size = min(int(os.getenv("RAG_CHUNK_TOKENS", "200")), self.payload_tokens)
        self.overlap = int(os.getenv("RAG_CHUNK_OVERLAP", "40"))
        if not 0 <= self.overlap < self.chunk_size:
            raise ValueError("Chunk overlap must be smaller than the effective chunk size")
        self.session = ort.InferenceSession(str(directory / "model.onnx"), providers=["CPUExecutionProvider"])
        self.input_names = {item.name for item in self.session.get_inputs()}

    def offsets(self, text):
        # The fast tokenizer wrapper changes padding state between single and batched calls.
        with self.tokenizer_lock:
            return self.tokenizer(text, add_special_tokens=False, return_offsets_mapping=True,
                                  verbose=False)["offset_mapping"]

    def fit(self, text):
        offsets = self.offsets(text)
        if len(offsets) <= self.payload_tokens:
            return text
        end = offsets[self.payload_tokens - 1][1]
        while len(self.offsets(text[:end])) > self.payload_tokens:
            end -= 1
        return text[:end].rstrip()

    def chunks(self, text):
        offsets = self.offsets(text)
        if not offsets:
            return [text.strip()] if text.strip() else []
        result = []
        start = 0
        while start < len(offsets):
            end = min(start + self.chunk_size, len(offsets))
            if end < len(offsets):
                minimum = max(start + self.overlap + 1, start + 3 * self.chunk_size // 4)
                candidates = range(end, minimum - 1, -1)
                paragraph = next((i for i in candidates
                                  if re.search(r"\n\s*\n", text[offsets[i-1][1]:offsets[i][0]])), None)
                sentence = next((i for i in candidates
                                 if text[offsets[i-1][0]:offsets[i-1][1]] in {".", "!", "?"}
                                 and offsets[i-1][1] < offsets[i][0]), None)
                end = paragraph or sentence or end
            left = offsets[start][0] if start else 0
            while True:
                right = offsets[end][0] if end < len(offsets) else len(text)
                passage = text[left:right].strip()
                if passage and len(self.offsets(passage)) <= self.chunk_size:
                    break
                if end <= start + 1:
                    raise HTTPException(422, "No valid token boundary found")
                end -= 1
            result.append(passage)
            if end == len(offsets):
                break
            start = max(start + 1, end - self.overlap)
        return result

    def embed(self, texts):
        for text in texts:
            if not text.strip() or len(text) > MAX_PAGE_CHARS or len(self.offsets(text)) > self.payload_tokens:
                raise HTTPException(422, "Embedding input is empty or exceeds the model input limit")
        with self.tokenizer_lock:
            inputs = self.tokenizer(texts, padding=True, truncation=False, return_tensors="np")
        hidden = self.session.run(None, {k: v for k, v in inputs.items() if k in self.input_names})[0]
        mask = inputs["attention_mask"][:, :, None].astype(np.float32)
        pooled = (hidden * mask).sum(axis=1) / mask.sum(axis=1)
        norms = np.linalg.norm(pooled, axis=1, keepdims=True)
        if (pooled.shape != (len(texts), DIMENSION) or not np.isfinite(pooled).all()
                or not np.isfinite(norms).all() or (norms <= 0).any()):
            raise HTTPException(502, "Invalid encoder output")
        return (pooled / norms).tolist()


@asynccontextmanager
async def lifespan(app):
    app.state.encoder = Encoder(MODEL_DIR)
    yield


app = FastAPI(title="Anveshak Embedding Service", lifespan=lifespan)


class EmbedRequest(BaseModel):
    text: str = Field(min_length=1, max_length=16_000)


class BatchRequest(BaseModel):
    texts: list[str] = Field(min_length=1, max_length=16)


class PageRequest(BaseModel):
    text: str = Field(max_length=MAX_PAGE_CHARS)


class DocumentRequest(BaseModel):
    title: str = Field(min_length=1, max_length=800)
    abstract: str = Field(default="", max_length=MAX_PAGE_CHARS)


def vector(embedding):
    return {"embedding": embedding, "dimension": DIMENSION}


# Synchronous handlers run tokenizer and ONNX work on FastAPI worker threads.
@app.post("/embed")
def embed(body: EmbedRequest, request: Request):
    return vector(request.app.state.encoder.embed([body.text])[0])


@app.post("/embed/batch")
def embed_batch(body: BatchRequest, request: Request):
    embeddings = request.app.state.encoder.embed(body.texts)
    return {"items": [{"index": index, **vector(embedding)}
                      for index, embedding in enumerate(embeddings)]}


@app.post("/embed/document")
def embed_document(body: DocumentRequest, request: Request):
    encoder = request.app.state.encoder
    # Explicitly fit title + abstract prefix to the model window. With no abstract, use title alone.
    representation = "\n".join(part for part in [body.title.strip(), body.abstract.strip()] if part)
    return vector(encoder.embed([encoder.fit(representation)])[0])


@app.post("/chunk")
def chunk_page(body: PageRequest, request: Request):
    return {"chunks": request.app.state.encoder.chunks(body.text)}


@app.get("/health")
async def health(request: Request):
    return {"status": "ok", "model": MODEL_NAME, "backend": "onnxruntime",
            "max_tokens": request.app.state.encoder.limit}


if __name__ == "__main__":
    import uvicorn
    uvicorn.run(app, host="0.0.0.0", port=8001)
