# Grafana dashboards

Provisioned from this folder on every start (`make infra-up-obs`, then <http://localhost:3000>). They cannot be edited in the Grafana UI: change the JSON file.

| Dashboard | File | Answers |
| --- | --- | --- |
| **Money flow** | `money-flow.json` | Is every premium collected once and every event delivered? Firing alerts, service state, oldest unsent event, oldest money movement awaiting reconciliation, bank results and response time, payments that need a person, consumer lag from committed offsets, dead-letter messages |
| **Claims** | `claims.json` | How long do claims wait, and are AI and Payment answering? Oldest open claim, processing results, circuit breaker state, rejected calls |
| **AI** | planned (week 11, next PR) | LLM latency, fallbacks and tokens |

`make observability-test` checks that every panel uses the provisioned data source. `MonitoringContractIT` in Payment and Policy fails the build when a panel or an alert uses a service metric that no longer exists.
