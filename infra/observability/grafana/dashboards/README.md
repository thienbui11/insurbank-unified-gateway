# Grafana dashboards (Tuần 11)

Dashboard dự kiến:

- **Payment health:** tỉ lệ SUCCEEDED/FAILED/UNKNOWN, độ trễ gọi ngân hàng p95/p99, số payment UNKNOWN chờ đối soát.
- **Outbox lag:** tuổi bản ghi `NEW` cũ nhất mỗi service (cảnh báo khi > 60 s).
- **Kafka consumer lag** theo consumer group.
- **AI service:** độ trễ LLM, token tiêu thụ, tỉ lệ parse JSON lỗi, tỉ lệ fallback Gemini → Ollama.
