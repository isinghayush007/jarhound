FROM python:3.14-slim

COPY runner.py /app/runner.py

USER 65534:65534
WORKDIR /app

CMD ["python3", "-B", "/app/runner.py"]
