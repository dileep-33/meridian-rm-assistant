FROM python:3.11-slim
WORKDIR /app
ENV FASTEMBED_CACHE_PATH=/app/models
COPY orchestrator-service/requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
RUN python -c "from fastembed import TextEmbedding; TextEmbedding('BAAI/bge-small-en-v1.5')"
COPY orchestrator-service/app ./app
COPY orchestrator-service/tests ./tests
COPY dataset ./dataset
EXPOSE 8090
CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8090"]
