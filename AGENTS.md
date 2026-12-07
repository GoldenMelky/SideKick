# Agent instructions

Before starting any task or milestone, read in this order:

1. `docs/SPEC.md`: rules, architecture, milestones. These rules always apply.
2. `docs/PROGRESS.md`: current state, what is verified, open issues.

Non-negotiable, in short:

- One commit per change, on `feat/real-core`.
- Never invent APIs: read the source or docs first.
- Label work VERIFIED / COMPILES-ONLY / STUB; never claim what you did not run.
- Never log or commit credentials, tokens, keys or pairing records.
- No automatic retries against Apple endpoints.
- Do not change `SideloadCore` signatures. Do not start the next milestone without the user's confirmation.
- Reports to the user in Italian.
