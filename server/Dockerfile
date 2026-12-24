# baktraq receiver. Build:  docker build -t baktraq-server .
# Run:    docker run -d --name baktraq -p 8750:8750 -v /path/to/your/folder:/data baktraq-server
# Put your config.toml in that folder; recordings and transcripts land in its data/ folder.
FROM python:3.12-slim
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY baktraq_server.py .
RUN useradd --create-home --uid 10001 baktraq && mkdir /data && chown baktraq /data
USER baktraq
ENV BAKTRAQ_CONFIG=/data/config.toml
EXPOSE 8750
VOLUME /data
CMD ["python", "baktraq_server.py", "run"]
