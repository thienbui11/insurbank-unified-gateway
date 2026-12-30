# Monitoring

`make infra-up-obs` adds Prometheus, Grafana and kafka-exporter. Twelve alerts watch the promises this system makes about money: an event stuck in the outbox, a message that blocks its Kafka partition, a payment whose result the bank never confirmed, a payment that needs a person, a claim payout that failed and that nobody has retried. One of them covers claims the system gave up on, for example because every AI model was down; an unreadable photo does not raise it. Each alert has unit tests that run in CI and one entry in the [runbook](../../docs/runbook-alerts.md). `ServiceDown` also fires for a service you have not started. With Docker on Linux, start the AI Service with `--host 0.0.0.0`, otherwise Prometheus cannot reach it.

![Money flow dashboard while faults were injected](../../docs/images/dashboard-money-flow.png)

*Money flow* on 24 December 2026, while faults were caused on purpose: a second payment event for an installment that was already paid was flagged for a person after 19 seconds, and the balance did not change. The red *charged twice: 1* is that planted event. In another run, with Kafka stopped, `OutboxStuck` fired after 2 min 25 s, no event was lost, and each installment was collected exactly once ([report, in Vietnamese](../../docs/evals/2026-12-observability-week11.md)).

![Claims and AI dashboard](../../docs/images/dashboard-claims-ai.png)

*Claims & AI* shows which model answered, how long it took, how each call ended, and why the system switched to the local model.

What each panel answers: [grafana/dashboards](grafana/dashboards/README.md).

## Two decisions worth a question

Both are recorded in [ADR-0018](../../docs/adr/0018-tested-alert-rules-and-committed-lag.md):

- **Lag is measured from offsets committed at the broker.** The Kafka client reports lag 0 while a message is being retried forever, because it counts what it has read, not what it has finished.
- **A renamed metric fails the build.** An alert or panel that points to a metric that no longer exists is silent, not broken, so each service whose metrics are used has a test that compares the rules and dashboards with its real metrics endpoint.
