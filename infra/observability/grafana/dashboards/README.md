# Grafana dashboards (week 11)

Planned dashboards:

- **Payment health:** SUCCEEDED/FAILED/UNKNOWN ratio, p95/p99 bank call latency, age of the oldest payment awaiting reconciliation (`payment.awaiting.reconciliation.oldest.age`).
- **Outbox lag:** age of the oldest `NEW` record per service (alert above 60 s).
- **Kafka consumer lag** per consumer group.
- **AI service:** LLM latency, token usage, JSON parse failure rate, Gemini → Ollama fallback rate.
