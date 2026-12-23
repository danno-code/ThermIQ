FROM python:3.12-slim

WORKDIR /app
COPY requirements.txt ./
RUN pip install --no-cache-dir -r requirements.txt
COPY alerts.py app_updates.py cook_lifecycle.py cook_reports.py debug_log.py direct_ble.py equipment.py main.py probes.py providers.py relay.py sessions.py simulator.py telemetry.py ./
RUN mkdir -p /data /logs && chown 10001:10001 /data /logs
USER 10001:10001
EXPOSE 8000
CMD ["uvicorn", "main:app", "--host", "0.0.0.0", "--port", "8000"]
