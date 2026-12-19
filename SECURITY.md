# Security

Report vulnerabilities privately through [GitHub security advisories](https://github.com/avatcado/avatcado-scala/security/advisories/new). Include affected versions, impact and a minimal reproduction with synthetic data. Avoid public issues for vulnerabilities.

Keep API keys and webhook signing secrets server side. Never include request headers, exact URLs, body text, customer identifiers, raw exception details or delivery evidence in logs. Rotate any credentials that may have been exposed. Custom HTTP adapters must be trusted, disable redirects and preserve cancellation.

A webhook timestamp window limits a replay but cannot deduplicate a recent event. Verify exact request bytes, check duplicate headers and atomically persist signed job keys with your business action. Keep customer data in accordance with your retention policy.

Security fixes target the latest supported release line. Until the first verified release, report issues against the candidate revision.
