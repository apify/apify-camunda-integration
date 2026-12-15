# Security Policy

## Reporting a vulnerability

If you discover a security vulnerability in the Apify Camunda Connector, please **do not open a public GitHub issue**. Report it privately so we can investigate and ship a fix before details are made public.

- **Email:** [security@apify.com](mailto:security@apify.com). This is the canonical Apify security contact published in [Apify's security.txt](https://apify.com/.well-known/security.txt) and used across all Apify products.
- Alternatively, use [GitHub's private vulnerability reporting](https://github.com/apify/apify-camunda-integration/security/advisories/new) on this repository.

When reporting, please include:

- A description of the issue and the impact you believe it has.
- Steps to reproduce, or a proof-of-concept if available.
- The connector version (or commit SHA) affected.
- The Camunda 8 version and deployment mode (SaaS / Self-Managed).
- Any suggested mitigations you are aware of.

We will acknowledge your report and keep you informed as we triage and remediate.

## Response targets

This connector is listed on the Camunda Marketplace and follows the [Camunda Marketplace Security](https://camunda.com/trust-center/marketplace-security/) requirements for vulnerability handling. Targets are CVSS v3 score-based:

| Severity (CVSS v3) | Acknowledge | Mitigate | Fix |
|---|---|---|---|
| Critical (9.0–10.0) | 24 hours | 48 hours | 4 weeks |
| High (7.0–8.9) | 48 hours | 72 hours | 6 weeks |
| Medium (4.0–6.9) | 5 days | 10 days | 8 weeks |
| Low (0.1–3.9) | accepted | n/a | n/a |

Per the [Camunda Marketplace Security Guidelines](https://camunda.com/trust-center/marketplace-security/), "failure to meet this timeframe will result in temporary or permanent removal of the Connector from the Marketplace."

## Scope

In scope:

- The connector source code in this repository.
- The element template JSON files distributed via GitHub Releases.
- Vulnerabilities arising from how the connector handles Apify API tokens, webhook payloads, or process variables.

Out of scope:

- Issues in Camunda 8 itself; please report those to Camunda directly.
- Issues in the Apify platform; please report those via the [Apify security policy](https://apify.com/.well-known/security.txt) (or Apify's standard channels).
- Vulnerabilities in third-party dependencies that have already been disclosed and are tracked in our dependency-update process. We still appreciate the heads-up but treat them as standard updates rather than embargoed disclosures.

## Security operating principles

The connector is built and maintained against the following baseline obligations from the Camunda Marketplace Security program:

- All outbound traffic to the Apify API uses **TLS 1.2 or higher**.
- The connector does **not** collect or store end-user credentials. It handles the Apify API token, which is supplied by the process designer (typically via Camunda Secrets), and the inbound webhook secret it generates itself (see below).
- All third-party runtime dependencies are open-source. See [pom.xml](pom.xml) for the full list.
- No source code obfuscation is used; the published JAR is built from the public source tree in this repository.

## Inbound webhook source authentication

Apify's webhook delivery does not include an HMAC signature, so the inbound connector authenticates deliveries with a shared secret:

- On activation, the connector generates a 32-byte secret with `SecureRandom` and registers it in the webhook's `headersTemplate` as `Authorization: Bearer <secret>`. Apify sends that header with every delivery.
- Each incoming request is checked before its body is read. A missing or wrong header is answered with `401`, and the request is not correlated, so it cannot start or advance a process instance.
- The comparison is constant-time (`MessageDigest.isEqual`), and the `Authorization` header is removed from the request data passed to the process, so the secret does not end up in process variables.
- When the webhook already exists (a runtime restart or another runtime replica reuses it through the idempotency key), the connector adopts the secret already registered in Apify. A webhook created by a connector version without this check gets a secret added on its next activation.

**Remaining limitations:**

- The secret is stored in the webhook definition in Apify. Anyone who can read the webhook in Apify Console, or call the Apify API with the token, can read it. Protect the Apify token as before.
- After upgrading from a connector version without this check, deliveries dispatched before the next activation carry no secret and are rejected.
- If several runtime replicas activate the same pre-existing webhook without a secret at the same moment, they can each add a different secret, and the replicas whose secret was overwritten reject deliveries until their next activation.
- Correlation is routing, not authentication. Keep validating process variables derived from `connectorData` where they drive sensitive steps, for example by checking that `defaultDatasetId` belongs to your account before reading from it.

## Public disclosure

Once a fix has been released, we will publish a GitHub Security Advisory on this repository describing the vulnerability, affected versions, the fix, and any required user action. We are happy to credit reporters who would like attribution.
