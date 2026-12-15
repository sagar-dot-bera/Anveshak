# Fetch the published MiniLM ONNX export at build time, not at startup.
FROM python:3.11-slim AS model
WORKDIR /export
ARG MODEL_NAME=all-MiniLM-L6-v2
ENV MODEL_NAME=${MODEL_NAME}
RUN --mount=type=cache,target=/root/.cache/pip pip install "huggingface-hub>=0.34,<2"
COPY export_model.py .
RUN --mount=type=cache,target=/root/.cache/huggingface python export_model.py

FROM python:3.11-slim
WORKDIR /app
ARG MODEL_NAME=all-MiniLM-L6-v2
ENV MODEL_NAME=${MODEL_NAME}
COPY requirements.txt .
RUN --mount=type=cache,target=/root/.cache/pip pip install -r requirements.txt
COPY --from=model /export/onnx_models /root/.cache/onnx_models
COPY main.py .

EXPOSE 8001
CMD ["python", "main.py"]
