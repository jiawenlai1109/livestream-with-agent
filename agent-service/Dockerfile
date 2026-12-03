FROM python:3.12-slim
WORKDIR /app
COPY requirements.lock.txt ./
RUN pip install --no-cache-dir -r requirements.lock.txt
COPY agent_runtime ./agent_runtime
COPY agent_domains ./agent_domains
ENV PYTHONUNBUFFERED=1
CMD ["uvicorn", "agent_runtime.api:app_factory", "--factory", "--host", "0.0.0.0", "--port", "8080"]
