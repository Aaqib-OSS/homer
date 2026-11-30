# Trying an LLM agent on your Claude subscription

> **This setup is for personal workflows only.** A subscription token signs
> in as you, on your plan. Anthropic's
> [usage policy](https://code.claude.com/docs/en/legal-and-compliance) reserves
> subscription sign-in for the subscriber's own use of Claude Code: it may not
> serve other people's requests. A Homer that a team shares, that runs other
> people's agents, or that anyone else can trigger must authenticate Claude
> with an API key from the Claude Console or with a cloud provider instead.

One developer wants to see Homer run a real model before setting anything up
for a team, and all they have is a Claude Pro subscription and Claude Code on
their laptop, with no API key. The quick start already runs on their machine,
and its agents need no model at all.

Claude Code can turn the subscription into a long-lived token with
`claude setup-token`. Homer runs the unmodified Claude Code CLI in every
`!<claude>` step, so the CLI reads that token from its environment like any
other credential. What is left is getting the token to one agent, and to no
other.

## The setup

The bundled [`ask_claude`](../../example/agents/ask_claude/agent.yaml) agent
answers one question with Claude and saves the answer as an artifact. It has
three steps: check that the token is set, ask Claude, and write the answer to
`answer.md`.

```yaml
name: ask_claude
inputs:
  - paramName: question
    envName: QUESTION
    type: string
    required: true
    maxLength: 500
env:
  CLAUDE_CODE_OAUTH_TOKEN: "@SYSENV:CLAUDE_CODE_OAUTH_TOKEN"
commands:
  - !<script>
    label: check-token
    content: |
      if [ -z "$CLAUDE_CODE_OAUTH_TOKEN" ]; then
        echo "CLAUDE_CODE_OAUTH_TOKEN is empty: create one with 'claude setup-token' and add it to .env" >&2
        exit 1
      fi
  - !<claude>
    label: answer
    prompt: !<prompt>
      prompt: |
        Answer this question in at most five sentences:

        {{QUESTION}}
    timeout: 300
    options:
      model: haiku
      maxTurns: 3
      tools: []
    resultEnvParam:
      - src: STD_OUT
        envName: CLAUDE_EVENTS
  - !<script>
    label: save-answer
    content: |
      printf '%s\n' "$CLAUDE_EVENTS" | jq -r 'select(.type == "result") | .result' > "$HMR_ARTIFACTS_DIR/answer.md"
      cat "$HMR_ARTIFACTS_DIR/answer.md"
```

The token travels from `.env` to the agent in three hops. The compose file
passes `CLAUDE_CODE_OAUTH_TOKEN` from `.env` to the backend container, the
example configs list it in
[`agentSysEnvAllowlist`](../../app/SERVER.md#agentsysenvallowlist), and the
agent's own `env` reads it with `@SYSENV:`. The other bundled agents never see
it.

### 1. Create the token

On the machine where you use Claude Code, run:

```bash
claude setup-token
```

It opens the same browser sign-in as `/login`. Approve access and the token
prints in the terminal; Claude Code keeps no copy of it, so copy it before you
clear the screen. The token is valid for one year and needs a Pro, Max, Ultra,
Team or Enterprise plan.

### 2. Put it in `.env`

Append it to the `.env` file of the [Quick start](../../README.md#quick-start):

```bash
echo 'CLAUDE_CODE_OAUTH_TOKEN=<your token>' >> .env
```

Git ignores `.env`, but you should still keep the token out of
`example/config`, out of the agent file and out of the shell history of a
shared machine.

### 3. Start the stack and ask

```bash
docker compose up -d
curl -X POST -H "Authorization: Bearer $TOKEN" \
  "http://localhost:8080/api/v1/agent/ask_claude?question=Why%20is%20the%20sky%20blue%3F"
# {"processId": 1}
```

`$TOKEN` is the `HOMER_ADMIN_TOKEN` from `.env`, as in the Quick start. If the
stack was already running, `docker compose up -d` recreates the backend with
the new variable.

### 4. Check the result

Open the run in the console at <http://localhost:3000/processes/1>, or ask the
API:

```bash
curl -H "Authorization: Bearer $TOKEN" "http://localhost:8080/api/v1/status/1"
# ... "status": "FINISHED"
curl -H "Authorization: Bearer $TOKEN" \
  "http://localhost:8080/api/v1/artifacts?processId=1&path=answer.md"
```

The `answer` step shows the model's usage and an estimated cost. On a
subscription that figure is what the same tokens would cost at API prices. Nothing
is billed per token, but the run still counts against the plan's usage
limits.

## Details that matter

- Setting a variable in the backend container's environment doesn't get it
  into a run. A run only sees the host variables that `globalEnv`, a runner's
  `env` or the agent's own `env` names, and on the `local` runner it also gets
  the [`parentEnvAllowlist`](../../app/SERVER.md#parentenvallowlist) keys (by
  default `PATH`, `HOME`, `LANG` and `TZ`). An agent can name a host variable
  only when the server config allows it, which is why only `ask_claude` gets
  the token. Put the token in `globalEnv` instead and every agent would get
  it.
- The example configs list `CLAUDE_CODE_OAUTH_TOKEN` in `agentSysEnvAllowlist`
  so the example works without editing a config, which is the point of a quick
  start. The cost is that on a quick-start stack, any agent whose `env` names
  the variable can read it, so in a config of your own you should list it only
  when an agent actually needs it.
- Homer redacts the token from telemetry, since an `env` value read through
  `@SYSENV:` is treated like a `secret: true` input.
- Compose passes an empty value when `.env` has none, so `ask_claude` still
  loads and the rest of the quick start is unaffected. A run with an empty
  token stops at `check-token` with the message above instead of a sign-in
  error from the CLI.
- On the default `local` runner a step runs on Homer's own host, as Homer's
  user, so the Claude step gets no tools: `tools: []` reaches the CLI as
  `--tools ""`, which removes every built-in tool, and a question that tries to
  talk the model into reading files or running commands has nothing to call.
- Leave `bare: true` out. Claude Code's bare mode does not read
  `CLAUDE_CODE_OAUTH_TOKEN`, so a bare step would run unauthenticated.

## What it does not solve

- It can't be shared. The token is the subscriber's own sign-in, so a team
  Homer, a Homer that runs agents for other people, or one that untrusted
  callers can trigger needs `ANTHROPIC_API_KEY` or a cloud provider, billed to
  the key's owner.
- The token expires after a year, at which point you generate a new one,
  replace it in `.env` and run `docker compose up -d` again.
- It only covers model requests, so Remote Control sessions and claude.ai
  connectors don't work with it, though MCP servers configured locally still
  do.
