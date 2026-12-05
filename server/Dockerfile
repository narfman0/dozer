FROM python:3.13-slim
ENV PYTHONUNBUFFERED=1 PIP_NO_CACHE_DIR=1 PIP_DISABLE_PIP_VERSION_CHECK=1
WORKDIR /app
COPY pyproject.toml ./
COPY dozer_server ./dozer_server
RUN pip install .
EXPOSE 8650
# Config (with both keys) and the transcript log are mounted in; see deploy/docker-compose.yml.
CMD ["dozer-server", "--config", "/config/server.toml"]
