# Instaclustr Apache Kafka + MCP Gateway (Terraform)

Provisions a complete Apache Kafka cluster and an Instaclustr MCP Gateway wired together in a single `terraform apply`, exposing Kafka publish and consume operations as MCP tools for AI agents.

> **Cost warning:** This configuration creates billed Instaclustr clusters (3 developer-class Kafka nodes and 1 developer-class MCP Gateway node). Run `terraform destroy` when you finish testing.

---

## Why this was necessary

Setting up an Instaclustr MCP Gateway backed by Apache Kafka by hand in the console requires many manual steps across two separate clusters:

1. Provision a Kafka cluster, create a SASL user, create topics, and configure topic/group ACLs.
2. Provision an MCP Gateway cluster, configure network peering or firewall rules, and allowlist your client IP.
3. Create a virtual server, attach the Kafka backend, and define publish and consume MCP tools with message schemas.

Doing this manually is slow, hard to reproduce, and breaks down completely when you need tools for more than a handful of topics. Because the Instaclustr MCP Gateway currently pins each tool to a fixed topic (rather than accepting a topic name as a runtime parameter), scaling to dozens or hundreds of topics means creating two tools per topic plus matching ACLs.

This Terraform configuration solves that by:
- **Automating the full stack** from scratch in one `terraform apply` (and tearing it down cleanly with `terraform destroy`).
- **Scaling to many topics via `for_each`** (`extra_topic_count`), creating topics, ACLs, and publish/consume tool pairs automatically.
- **Encoding two important operational lessons** discovered during testing:
  - **Client-to-broker encryption:** The Kafka cluster is created with `client_to_cluster_encryption = false` (matching the console default), because the MCP Gateway Kafka backend currently fails to connect when client-to-broker encryption is enabled.
  - **64-entry rate-limit policy cap:** Each tool with its own `rate_limit` block adds an entry to the virtual server's conditional policy list, which has a hard cap of 64 entries. Exceeding 64 causes the gateway to silently reject config reloads while the console still shows the new tools. To avoid this, the optional extra tools omit per-tool `rate_limit` blocks and share a single backend-wide rate limit.

---

## What it creates

- **Apache Kafka 4.3.2 cluster** (`instaclustr_kafka_cluster_v3`): 3 developer nodes (`KFK-DEV-t4g.small-5`) in AWS (`US_EAST_1` by default).
- **Kafka user, topic(s), and ACLs**:
  - `kafka_mcp` user (`SCRAM-SHA-256`).
  - Primary `temp` topic (3 partitions, RF 3) plus optional `temp-001`..`temp-NNN` topics when `extra_topic_count > 0`.
  - `READ`, `WRITE`, and `DESCRIBE` topic ACLs and `READ` group ACL.
- **MCP Gateway cluster** (`instaclustr_mcp_gateway_cluster_v1`): 1 developer node (`MCP-DEV-t4g.small-30`).
- **Firewall rules**: Allows `allowed_cidrs` to reach the MCP Gateway (and, if `use_private_network = false`, allows the gateway's public IP to reach Kafka).
- **Virtual server & Kafka backend**: Exposes `/iot` over a peered private network by default, with a shared backend rate limit.
- **MCP tools**:
  - `publish_temp` — publishes a JSON IoT temperature reading (schema embedded in `message_description`) to `temp`.
  - `get_temp` — reads readings from the last 120 seconds from `temp`.
  - Optional `publish_temp_NNN` / `get_temp_NNN` pairs when `extra_topic_count > 0`.

---

## Prerequisites & how to get the required info

1. **Terraform** (>= 1.5 recommended):
   ```bash
   brew install terraform   # macOS
   terraform -version
   ```
2. **Instaclustr Provisioning API key and username**:
   - Sign in to the [Instaclustr Console](https://console2.instaclustr.com/).
   - Go to **Account Settings** (top-right menu) → **API Keys**.
   - Find or generate a **Provisioning API** key.
   - Note both your **Instaclustr username** and the **API key**. They are combined as:
     `Instaclustr-Terraform <USERNAME>:<PROVISIONING_API_KEY>`
3. **Your public IP address** (for `allowed_cidrs` so your laptop/agent can reach the gateway):
   ```bash
   curl -s https://checkip.amazonaws.com
   ```
   Append `/32` to the result (for example, `203.0.113.10/32`).
4. **A strong Kafka password** for the `kafka_mcp` user (must meet Instaclustr's password complexity rules: mix of upper/lowercase, digits, and symbols).

---

## Configuration & environment variables

Keep all secrets out of `.tf` and `.tfvars` files. Pass them as environment variables:

```bash
export TF_VAR_terraform_key="Instaclustr-Terraform <USERNAME>:<PROVISIONING_API_KEY>"
export TF_VAR_kafka_password="<STRONG_KAFKA_PASSWORD>"
```

Then create your local `terraform.tfvars` from the example file (it is git-ignored):

```bash
cp terraform.tfvars.example terraform.tfvars
```

Edit `terraform.tfvars` and set `allowed_cidrs` to your public IP:

```hcl
allowed_cidrs = ["<YOUR_PUBLIC_IP>/32"]
```

Optional: to test scaling to many topics/tools (for example, 100 extra topics = 200 extra tools), add:

```hcl
extra_topic_count = 100
```

> **Security note:** By default `oidc = null` (no authentication on the virtual server) for quick testing. For anything beyond a short-lived test, configure the `oidc` variable and restrict `allowed_cidrs`.

---

## How to run it

```bash
terraform init
terraform plan
terraform apply
```

Provisioning both clusters typically takes 5–10 minutes. When `terraform apply` finishes, it prints:

- `kafka_cluster_id`
- `gateway_cluster_id`
- `virtual_server_id`
- `gateway_domain`
- `endpoint_path`

Your MCP endpoint URL is:

```text
https://<gateway_domain><endpoint_path>
```

(Confirm the exact URL in the Instaclustr Console under your MCP Gateway cluster's Virtual Servers tab.)

---

## Testing the tools in Cursor

Once `terraform apply` finishes, you can connect Cursor to your MCP Gateway and call `publish_temp` and `get_temp` directly from chat.

1. **Add the server to Cursor's MCP config** — create or edit `.cursor/mcp.json` in your workspace (or `~/.cursor/mcp.json` globally), replacing `<gateway_domain>` and `<endpoint_path>` with the values from `terraform output`:

   ```json
   {
     "mcpServers": {
       "instaclustr-iot-kafka": {
         "url": "https://<gateway_domain><endpoint_path>"
       }
     }
   }
   ```

   *(If you configured OIDC authentication on the virtual server, add an `"headers": { "Authorization": "Bearer <TOKEN>" }` block or use Cursor's OAuth flow as appropriate.)*

2. **Verify the tools load** — open **Cursor Settings → Tools & MCP** (or reload the window) and confirm `instaclustr-iot-kafka` shows green with `publish_temp` and `get_temp` listed (plus any `publish_temp_NNN` / `get_temp_NNN` tools if `extra_topic_count > 0`).

3. **Test in Cursor chat** with prompts like:
   - *"Use `publish_temp` to publish a temperature reading of 22.5 C from sensor `sensor-001` with battery 95%."*
   - *"Use `get_temp` to read the recent temperature readings from Kafka."* (Note: `get_temp` reads messages published in the last 120 seconds.)

> **Tip:** If you set `extra_topic_count > 0` and only see the original 2 tools in Cursor even though the Instaclustr Console shows more, check the gateway logs for a `conditional policies may have at most 64 entries` reload error (see **Why this was necessary** above).

### Known issues: many tools and context usage

Every MCP client loads each tool's name, description, and input schema into the model's context, usually on every request. This has three practical consequences:

- **Context cost grows with the tool count.** In testing, 62 tools were about 70 KB of `tools/list` output (roughly 1.1 KB per tool). Estimated token cost, at about 4 characters per token (the real count depends on the model's tokeniser):
  - 2 tools (default): a few hundred tokens.
  - 100 tools: about 28,000 tokens.
  - 202 tools (`extra_topic_count = 100`): about 56,000 tokens.
  - 1,000 tools: about 280,000 tokens.
- **Client limits vary, and some are undocumented.** Third-party guides report caps such as 100 or 128 tools per request in some clients. We haven't verified these against each vendor's documentation, so check your client's current docs. Some clients defer or search tool definitions rather than loading them all.
- **Model selection gets worse.** With many near-identical tools (`publish_temp_001`, `publish_temp_002`, ...), the model has to pick between tools that differ only by a number. Descriptions can help, but they still add context.

The gateway returns all tools in one response with no pagination, so a client that caps tool counts may silently drop some. If tools seem to be missing, reduce `extra_topic_count` and check again.

For many topics, a better design is one parameterised tool (for example `get_temperature(topic)`, limited to an allowlist of topics). The gateway doesn't support this yet.

---

### Clean up

To delete all resources and stop billing:

```bash
terraform destroy
```

---

## Safe for public GitHub

This directory is safe to commit and push to a public repository:
- No API keys, passwords, cluster IDs, or personal IP addresses are stored in `main.tf` or `terraform.tfvars.example`.
- `.gitignore` excludes `*.tfstate`, `*.tfstate.*`, `*.tfvars` (except `terraform.tfvars.example`), `tfplan`, `plan.txt`, `.terraform/`, and `.env` files, which can contain sensitive values in plain text.
