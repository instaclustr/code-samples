# Instaclustr Apache Kafka + MCP Gateway (from scratch)
#
# Creates a complete, self-contained test environment in one `terraform apply`:
#   Kafka cluster -> Kafka user -> topic(s) -> ACLs
#   MCP gateway cluster -> firewall rules
#   virtual server -> Kafka backend -> publish and consume MCP tools
#
# WARNING: This creates billed Instaclustr clusters (3 Kafka dev nodes and 1
# MCP gateway node). Run `terraform destroy` when you finish testing.
#
# See README.md for prerequisites, environment variables, and usage.
# Do not put API keys or passwords in this file.

terraform {
  required_providers {
    instaclustr = {
      source  = "instaclustr/instaclustr"
      version = ">= 2.0.0, < 3.0.0"
    }
  }
}

provider "instaclustr" {
  terraform_key = var.terraform_key
}

# ---------------------------------------------------------------------------
# Variables
# ---------------------------------------------------------------------------

variable "terraform_key" {
  description = "Instaclustr Provisioning API key, format: Instaclustr-Terraform <USERNAME>:<PROVISIONING_API_KEY>"
  type        = string
  sensitive   = true
}

variable "kafka_password" {
  description = "Password for the Kafka user the gateway connects with. Pass via TF_VAR_kafka_password."
  type        = string
  sensitive   = true
}

variable "kafka_username" {
  description = "Kafka user the MCP backend connects as."
  type        = string
  default     = "kafka_mcp"
}

variable "name_prefix" {
  description = "Prefix for cluster names."
  type        = string
  default     = "iot"
}

variable "region" {
  description = "AWS region for both clusters."
  type        = string
  default     = "US_EAST_1"
}

variable "kafka_network" {
  description = "CIDR block for the Kafka cluster. Must not overlap gateway_network."
  type        = string
  default     = "10.1.0.0/16"
}

variable "gateway_network" {
  description = "CIDR block for the MCP gateway cluster. Must not overlap kafka_network."
  type        = string
  default     = "10.2.0.0/16"
}

variable "mcp_gateway_version" {
  description = "MCP gateway version. Check the Instaclustr console for newer versions."
  type        = string
  default     = "1.3.1"
}

variable "topic_name" {
  description = "Primary Kafka topic the tools publish to and read from."
  type        = string
  default     = "temp"
}

variable "client_to_cluster_encryption" {
  description = "Client-to-broker encryption on the Kafka cluster. Must be false for the current MCP gateway backend. Immutable: changing it replaces the cluster."
  type        = bool
  default     = false
}

variable "extra_topic_count" {
  description = "Number of extra topics (temp-001..temp-NNN), each with its own publish and get tool. 0 disables them."
  type        = number
  default     = 0
}

variable "virtual_server_name" {
  description = "Name of the MCP virtual server. Letters, digits, underscores, and hyphens only."
  type        = string
  default     = "iot_virtual_mcp"
}

variable "endpoint_url" {
  description = "URL path for the virtual server endpoint."
  type        = string
  default     = "/iot"
}

variable "allowed_cidrs" {
  description = "Client CIDRs allowed to reach the gateway, e.g. [\"203.0.113.10/32\"]. Empty means nobody can connect."
  type        = list(string)
  default     = []
}

variable "use_private_network" {
  description = "Connect the gateway to Kafka over a peered private network. If false, the gateway's public IP is added to the Kafka firewall instead."
  type        = bool
  default     = true
}

variable "oidc" {
  description = "Optional OIDC settings to require authentication on the virtual server. Null means no authentication (not recommended outside tests)."
  type = object({
    issuer    = string
    audiences = list(string)
    jwks_url  = string
  })
  default = null
}

variable "publish_rate_limit" {
  description = "Rate limit for the primary publish_temp tool."
  type = object({
    token_bucket_capacity      = number
    fill_interval_milliseconds = number
    tokens_per_fill            = number
  })
  default = {
    token_bucket_capacity      = 10
    fill_interval_milliseconds = 1000
    tokens_per_fill            = 1
  }
}

# ---------------------------------------------------------------------------
# Message schema for the IoT temperature topic
#
# The Kafka MCP tools do not accept a record key, so sensor_id is carried
# inside the JSON message body.
# ---------------------------------------------------------------------------

locals {
  iot_temp_schema = {
    "$schema"            = "https://json-schema.org/draft/2020-12/schema"
    title                = "IoT temperature reading"
    type                 = "object"
    additionalProperties = false
    required             = ["sensor_id", "timestamp", "temperature", "unit"]
    properties = {
      sensor_id = {
        type        = "string"
        pattern     = "^[A-Za-z0-9-]{3,64}$"
        description = "Sensor identifier. Carried in the message body."
      }
      timestamp = {
        type        = "string"
        format      = "date-time"
        description = "UTC time of the reading."
      }
      temperature = {
        type    = "number"
        minimum = -90
        maximum = 150
      }
      unit = {
        type = "string"
        enum = ["C", "F", "K"]
      }
      location = {
        type = "string"
      }
      battery_pct = {
        type    = "number"
        minimum = 0
        maximum = 100
      }
    }
  }

  iot_message_description = "One temperature reading as a single JSON object. Schema: ${jsonencode(local.iot_temp_schema)}"

  # Extra topics temp-001 .. temp-NNN, one publish and one get tool each.
  extra_topics = [for i in range(1, var.extra_topic_count + 1) : format("temp-%03d", i)]

  # Read, write, and describe ACLs for every extra topic on a single ACL resource.
  extra_acls = flatten([
    for t in local.extra_topics : [
      for op in ["READ", "WRITE", "DESCRIBE"] : {
        topic     = t
        operation = op
      }
    ]
  ])
}

# ---------------------------------------------------------------------------
# 1. Kafka cluster (3 developer-class nodes, KRaft by default on Kafka 4.x)
#
# Uses Kafka 4.3.2 with client-to-broker encryption off and topic auto-create
# on, matching the console defaults that work with the MCP gateway backend.
# ---------------------------------------------------------------------------

resource "instaclustr_kafka_cluster_v3" "kafka" {
  name                         = "${var.name_prefix}-kafka"
  kafka_version                = "4.3.2"
  sla_tier                     = "NON_PRODUCTION"
  private_network_cluster      = false
  client_to_cluster_encryption = var.client_to_cluster_encryption
  pci_compliance_mode          = false
  auto_create_topics           = true
  allow_delete_topics          = true
  default_replication_factor   = 3
  default_number_of_partitions = 3

  data_centre {
    name            = "AWS_VPC_${var.region}"
    cloud_provider  = "AWS_VPC"
    region          = var.region
    network         = var.kafka_network
    node_size       = "KFK-DEV-t4g.small-5"
    number_of_nodes = 3
  }
}

# ---------------------------------------------------------------------------
# 2. Kafka user, topic(s), and ACLs
# ---------------------------------------------------------------------------

resource "instaclustr_kafka_user_v5" "mcp" {
  cluster_id           = instaclustr_kafka_cluster_v3.kafka.id
  username             = var.kafka_username
  password             = var.kafka_password
  auth_mechanism       = "SASL"
  sasl_scram_mechanism = "SCRAM-SHA-256"
}

resource "instaclustr_kafka_topic_v3" "temp" {
  cluster_id         = instaclustr_kafka_cluster_v3.kafka.id
  topic              = var.topic_name
  partitions         = 3
  replication_factor = 3
}

resource "instaclustr_kafka_topic_v3" "extra" {
  for_each = toset(local.extra_topics)

  cluster_id         = instaclustr_kafka_cluster_v3.kafka.id
  topic              = each.value
  partitions         = 1
  replication_factor = 3
}

resource "instaclustr_kafka_acl_v3" "mcp" {
  cluster_id = instaclustr_kafka_cluster_v3.kafka.id
  user_query = var.kafka_username

  acl {
    principal       = "User:${var.kafka_username}"
    host            = "*"
    permission_type = "ALLOW"
    pattern_type    = "LITERAL"
    resource_type   = "TOPIC"
    resource_name   = var.topic_name
    operation       = "WRITE"
  }

  acl {
    principal       = "User:${var.kafka_username}"
    host            = "*"
    permission_type = "ALLOW"
    pattern_type    = "LITERAL"
    resource_type   = "TOPIC"
    resource_name   = var.topic_name
    operation       = "READ"
  }

  acl {
    principal       = "User:${var.kafka_username}"
    host            = "*"
    permission_type = "ALLOW"
    pattern_type    = "LITERAL"
    resource_type   = "TOPIC"
    resource_name   = var.topic_name
    operation       = "DESCRIBE"
  }

  acl {
    principal       = "User:${var.kafka_username}"
    host            = "*"
    permission_type = "ALLOW"
    pattern_type    = "LITERAL"
    resource_type   = "GROUP"
    resource_name   = "*"
    operation       = "READ"
  }

  dynamic "acl" {
    for_each = local.extra_acls
    content {
      principal       = "User:${var.kafka_username}"
      host            = "*"
      permission_type = "ALLOW"
      pattern_type    = "LITERAL"
      resource_type   = "TOPIC"
      resource_name   = acl.value.topic
      operation       = acl.value.operation
    }
  }

  depends_on = [
    instaclustr_kafka_user_v5.mcp,
    instaclustr_kafka_topic_v3.temp,
    instaclustr_kafka_topic_v3.extra,
  ]
}

# ---------------------------------------------------------------------------
# 3. MCP gateway cluster and firewall rules
# ---------------------------------------------------------------------------

resource "instaclustr_mcp_gateway_cluster_v1" "gateway" {
  name                    = "${var.name_prefix}-mcp-gateway"
  mcp_gateway_version     = var.mcp_gateway_version
  private_network_cluster = false
  sla_tier                = "NON_PRODUCTION"

  data_centre {
    name            = "AWS_VPC_${var.region}"
    cloud_provider  = "AWS_VPC"
    region          = var.region
    network         = var.gateway_network
    node_size       = "MCP-DEV-t4g.small-30"
    number_of_nodes = 1
  }
}

# Lets your laptop or agent host reach the gateway endpoint.
resource "instaclustr_cluster_network_firewall_rules_v2" "gateway_clients" {
  count      = length(var.allowed_cidrs) > 0 ? 1 : 0
  cluster_id = instaclustr_mcp_gateway_cluster_v1.gateway.id

  dynamic "firewall_rule" {
    for_each = toset(var.allowed_cidrs)
    content {
      network = firewall_rule.value
      type    = "MCP_GATEWAY"
    }
  }
}

# Only used when use_private_network is false: lets the gateway reach Kafka
# over the public network.
resource "instaclustr_cluster_network_firewall_rules_v2" "kafka_from_gateway" {
  count      = var.use_private_network ? 0 : 1
  cluster_id = instaclustr_kafka_cluster_v3.kafka.id

  firewall_rule {
    network = "${instaclustr_mcp_gateway_cluster_v1.gateway.data_centre[0].nodes[0].public_address}/32"
    type    = "KAFKA"
  }
}

# ---------------------------------------------------------------------------
# 4. Virtual server (the MCP endpoint that clients connect to)
# ---------------------------------------------------------------------------

resource "instaclustr_mcp_gateway_mcp_virtual_server_v1" "iot" {
  name         = var.virtual_server_name
  endpoint_url = var.endpoint_url
  cluster_id   = instaclustr_mcp_gateway_cluster_v1.gateway.id

  dynamic "authentication" {
    for_each = var.oidc == null ? [] : [var.oidc]
    content {
      issuer    = authentication.value.issuer
      audiences = authentication.value.audiences
      jwks_url  = authentication.value.jwks_url
    }
  }
}

# ---------------------------------------------------------------------------
# 5. Kafka backend
# ---------------------------------------------------------------------------

resource "instaclustr_mcp_gateway_mcp_backend_kafka_v1" "iot" {
  name                = "${var.name_prefix}-kafka"
  virtual_server_id   = instaclustr_mcp_gateway_mcp_virtual_server_v1.iot.id
  kafka_cluster_id    = instaclustr_kafka_cluster_v3.kafka.id
  use_private_network = var.use_private_network
  peer_networks       = var.use_private_network

  authentication_sasl_plain {
    username = var.kafka_username
    password = var.kafka_password
  }

  # Backend-wide rate limit. Extra tools without their own rate_limit block
  # share this bucket, avoiding the 64-entry per-virtual-server policy cap.
  rate_limit {
    token_bucket_capacity      = 100
    fill_interval_milliseconds = 1000
    tokens_per_fill            = 10
  }

  depends_on = [
    instaclustr_kafka_user_v5.mcp,
    instaclustr_kafka_acl_v3.mcp,
    instaclustr_cluster_network_firewall_rules_v2.kafka_from_gateway,
  ]
}

# ---------------------------------------------------------------------------
# 6. MCP tools (publish and consume)
# ---------------------------------------------------------------------------

resource "instaclustr_mcp_gateway_mcp_tool_kafka_publish_message_v1" "publish_temp" {
  backend_id          = instaclustr_mcp_gateway_mcp_backend_kafka_v1.iot.id
  name                = "publish_temp"
  topic               = instaclustr_kafka_topic_v3.temp.topic
  description         = "Publish one IoT temperature reading to the ${var.topic_name} topic. Send a single JSON object."
  message_description = local.iot_message_description

  rate_limit {
    token_bucket_capacity      = var.publish_rate_limit.token_bucket_capacity
    fill_interval_milliseconds = var.publish_rate_limit.fill_interval_milliseconds
    tokens_per_fill            = var.publish_rate_limit.tokens_per_fill
  }
}

resource "instaclustr_mcp_gateway_mcp_tool_kafka_consume_recent_v1" "get_temp" {
  backend_id          = instaclustr_mcp_gateway_mcp_backend_kafka_v1.iot.id
  name                = "get_temp"
  topics              = [instaclustr_kafka_topic_v3.temp.topic]
  consume_period      = 120
  description         = "Read IoT temperature readings published to the ${var.topic_name} topic in the last 120 seconds. Takes no arguments."
  message_description = local.iot_message_description

  rate_limit {
    token_bucket_capacity      = 10
    fill_interval_milliseconds = 1000
    tokens_per_fill            = 1
  }
}

# Optional extra publish/consume tool pairs (one pair per topic in local.extra_topics).
# Per-tool rate_limit blocks are intentionally omitted so all extra tools share
# the backend-wide bucket and stay under the 64-entry policy cap.
resource "instaclustr_mcp_gateway_mcp_tool_kafka_publish_message_v1" "publish_extra" {
  for_each = toset(local.extra_topics)

  backend_id          = instaclustr_mcp_gateway_mcp_backend_kafka_v1.iot.id
  name                = "publish_${replace(each.value, "-", "_")}"
  topic               = instaclustr_kafka_topic_v3.extra[each.value].topic
  description         = "Publish one IoT temperature reading to the ${each.value} topic. Send a single JSON object."
  message_description = local.iot_message_description
}

resource "instaclustr_mcp_gateway_mcp_tool_kafka_consume_recent_v1" "get_extra" {
  for_each = toset(local.extra_topics)

  backend_id          = instaclustr_mcp_gateway_mcp_backend_kafka_v1.iot.id
  name                = "get_${replace(each.value, "-", "_")}"
  topics              = [instaclustr_kafka_topic_v3.extra[each.value].topic]
  consume_period      = 120
  description         = "Read IoT temperature readings published to the ${each.value} topic in the last 120 seconds. Takes no arguments."
  message_description = local.iot_message_description
}

# ---------------------------------------------------------------------------
# Outputs
# ---------------------------------------------------------------------------

output "kafka_cluster_id" {
  value = instaclustr_kafka_cluster_v3.kafka.id
}

output "gateway_cluster_id" {
  value = instaclustr_mcp_gateway_cluster_v1.gateway.id
}

output "virtual_server_id" {
  value = instaclustr_mcp_gateway_mcp_virtual_server_v1.iot.id
}

output "gateway_domain" {
  description = "Host name of the gateway. The MCP URL is https://<this><endpoint_path>; confirm in the console."
  value       = instaclustr_mcp_gateway_cluster_v1.gateway.data_centre[0].data_centre_domain
}

output "endpoint_path" {
  value = var.endpoint_url
}
