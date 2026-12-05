<!-- Everything written here is public: no internal hostnames, ticket IDs, credentials, tokens or private logs. -->

## Summary

<!-- What changes, and why it belongs in Homer. -->

Closes #

## Checklist

- [ ] The linked issue is labelled `accepted`. The `PR policy` check requires one, and labelling the issue does not re-run it — re-run the check afterwards ([ADR-0090](docs/adr/0090-accepted-issue-pull-request-gate.md)).
- [ ] `node tools/verify.mjs` (see [`CONTRIBUTING.md`](CONTRIBUTING.md) § Before submitting) ran and is green for every area this touches.
- [ ] Tests cover the change: a new test for new code, an updated one for changed behaviour.
- [ ] `CHANGELOG.md` has an `[Unreleased]` entry, or the change needs none.
- [ ] A structural decision is recorded as an ADR under [`docs/adr/`](docs/adr/), or none is needed.
