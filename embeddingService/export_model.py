"""Stage the publisher's pinned ONNX export and tokenizer; no runtime network needed."""
import os
import shutil
from pathlib import Path

from huggingface_hub import hf_hub_download

MODEL_NAME = os.getenv("MODEL_NAME", "all-MiniLM-L6-v2")
MODEL_REVISION = os.getenv("MODEL_REVISION") or (
    "1110a243fdf4706b3f48f1d95db1a4f5529b4d41" if MODEL_NAME == "all-MiniLM-L6-v2" else "main"
)
OUT_DIR = Path(os.getenv("ONNX_CACHE_DIR", "/export/onnx_models")) / MODEL_NAME

if __name__ == "__main__":
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    for filename in ("config.json", "sentence_bert_config.json", "tokenizer.json", "tokenizer_config.json",
                     "special_tokens_map.json", "vocab.txt", "onnx/model.onnx"):
        cached = hf_hub_download(f"sentence-transformers/{MODEL_NAME}", filename, revision=MODEL_REVISION)
        shutil.copyfile(cached, OUT_DIR / Path(filename).name)
