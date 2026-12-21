FROM python:3.12-slim
WORKDIR /app
ENV PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1 DATABASE_PATH=/data/tomato.db
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt && mkdir /data
COPY tomato tomato
EXPOSE 8000
CMD ["sh","-c","exec uvicorn tomato.api:app --host 0.0.0.0 --port ${PORT:-8000}"]
