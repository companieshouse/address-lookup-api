locals {
  stack_name            = "common-services"
  database_service_name = "address-rds"
  database_port         = data.aws_rds_cluster.aurora.port
  account_id            = data.aws_caller_identity.current.account_id

  tags = merge(module.iac_tags.tags, module.owner_tags.tags)

  stack_secrets_path       = "applications/${var.aws_profile}/${var.environment}/${local.stack_name}-stack"
  database_secrets_path    = "${local.stack_secrets_path}/${local.database_service_name}"
  acquisition_secrets_path = "${local.stack_secrets_path}/address-lookup-acquisition"
  stack_secrets            = data.vault_generic_secret.stack_secrets.data
  database_secrets         = data.vault_generic_secret.database_secrets.data

  vpc_name            = local.stack_secrets["vpc_name"]
  data_subnet_pattern = local.database_secrets["data_subnet_pattern"]

  alarm_topic_name = coalesce(var.alarm_topic_name, "${local.stack_name}-${var.environment}-cloudwatch-alarms-notify-topic")

  # ---------------- Bucket layout (terraform/groups/s3) ----------------
  bucket_name    = "address-lookup-${var.environment}-acquisition"
  bucket_arn     = data.aws_s3_bucket.acquisition.arn
  kms_key_id     = coalesce(var.bucket_kms_key_id, "alias/${var.aws_profile}/environment-services-kms")
  control_prefix = "control/"
  landing_prefix = "landing/"

  # ---------------- Feeds ----------------
  # Download and Extraction each run as two functions, one per feed, from one
  # artefact (ALS-140). The feed is the first key segment under landing/.
  feeds = {
    cou = {
      feed       = "COU"
      prefix     = "daily_cou"
      package_id = var.os_package_ids.cou
    }
    monthly = {
      feed       = "MONTHLY"
      prefix     = "monthly_full"
      package_id = var.os_package_ids.monthly
    }
  }

  # ---------------- Functions ----------------
  # Keys are the function_name without the address-lookup- prefix. Deployed
  # names are address-lookup-<key>-<environment>, as terraform-modules
  # aws/lambda forces for Upload. A function is created only when its release
  # artefact key is set.
  download_enabled = var.download_artifact_key != null
  upload_enabled   = var.upload_artifact_key != null

  functions = merge(
    local.download_enabled ? {
      for name, feed in local.feeds : "download-${name}" => {
        kind         = "download"
        feed         = name
        artifact_key = var.download_artifact_key
      }
    } : {},
    {
      for name, feed in local.feeds : "extraction-${name}" => {
        kind         = "extraction"
        feed         = name
        artifact_key = var.extraction_artifact_key
      }
    },
    local.upload_enabled ? {
      upload = {
        kind         = "upload"
        feed         = "cou"
        artifact_key = var.upload_artifact_key
      }
    } : {},
  )
  lambda_names         = { for key, function in local.functions : key => "address-lookup-${key}-${var.environment}" }
  upload_function_name = "address-lookup-upload"

  # Each package has two cursors (KeyLayout): <package>.json, the last version
  # Download fully downloaded, and <package>.extraction.json, the version
  # Extraction is unpacking. Download writes both (HANDOVER, ALS-153);
  # Extraction reads and writes only its own (ALS-154); Upload has none (ALS-155).
  cursor_prefix = "${local.control_prefix}cursors/"
  cursor_keys = {
    for key, function in local.functions : key => (
      function.kind == "download" ? [
        "${local.cursor_prefix}${local.feeds[function.feed].package_id}.json",
        "${local.cursor_prefix}${local.feeds[function.feed].package_id}.extraction.json",
      ] :
      function.kind == "extraction" ? [
        "${local.cursor_prefix}${local.feeds[function.feed].package_id}.extraction.json",
      ] : []
    )
  }

  # Each function's own package under its feed: landing/<feed>/<package>/.
  feed_prefixes = {
    for key, function in local.functions :
    key => "${local.landing_prefix}${local.feeds[function.feed].prefix}/${local.feeds[function.feed].package_id}/"
  }


  env_vars = {
    for key, function in local.functions : key => merge(
      {
        CONTROL_BUCKET = local.bucket_name
        LANDING_BUCKET = local.bucket_name
        CONTROL_PREFIX = local.control_prefix
        LANDING_PREFIX = local.landing_prefix
        CURSOR_PREFIX  = local.cursor_prefix
        FEED           = local.feeds[function.feed].feed
        OS_PACKAGE_ID  = local.feeds[function.feed].package_id
        # What the code on main reads today, until it reads FEED and OS_PACKAGE_ID.
        OS_PACKAGES = "${local.feeds[function.feed].package_id}=${local.feeds[function.feed].prefix}"
      },
      function.kind == "download" ? {
        # The parameter's name, not the key. The code reads the SecureString.
        OS_API_KEY = local.os_api_key_parameter_name
      } : {},
      function.kind == "extraction" && function.feed == "monthly" ? {
        # The FULL extraction code on main reads these.
        FULL_PACKAGE_ID     = local.feeds.monthly.package_id
        FULL_CONTROL_PREFIX = local.control_prefix
        FULL_LANDING_PREFIX = local.landing_prefix
      } : {},
    )
  }

  # Download and Extraction: outside the VPC (lambdas.tf).
  download_extraction = {
    for key, function in local.functions : key => merge(function, {
      handler           = function.kind == "download" ? var.download_handler : var.extraction_handler
      memory_size       = function.kind == "download" ? var.download_memory_size : var.extraction_memory_size
      timeout           = function.kind == "download" ? var.download_timeout_seconds : var.extraction_timeout_seconds
      ephemeral_storage = function.kind == "download" ? 512 : var.extraction_ephemeral_storage_size
    }) if function.kind != "upload"
  }

  # ---------------- Parameters ----------------
  # aws/parameter-store names each parameter /<name_prefix>/<key>.
  parameter_arn_prefix = "arn:aws:ssm:${var.aws_region}:${local.account_id}:parameter"

  # Written by terraform/groups/aurora from Vault, as {"username","password","jdbcUrl"}.
  upload_credentials_parameter_name = "/address-lookup/${var.environment}/db/upload"
  upload_credentials_parameter_arn  = "${local.parameter_arn_prefix}${local.upload_credentials_parameter_name}"

  acquisition_parameter_prefix = "address-lookup/${var.environment}/acquisition"
  os_api_key_parameter_name    = "/${local.acquisition_parameter_prefix}/os-api-key"
  os_api_key_parameter_arn     = "${local.parameter_arn_prefix}${local.os_api_key_parameter_name}"

  # terraform/groups/aurora names the endpoint address-lookup-<env>-ssm and its
  # security group address-lookup-<env>-ssm-endpoint. Private DNS is off.
  ssm_endpoint_name = "address-lookup-${var.environment}-ssm"
  ssm_endpoint_url  = "https://${data.aws_vpc_endpoint.ssm.dns_entry[0].dns_name}"

  dns_servers = [for server in data.aws_vpc_dhcp_options.vpc.domain_name_servers : server if server != "AmazonProvidedDNS"]
  dns_egress = {
    for pair in setproduct(local.dns_servers, ["udp", "tcp"]) :
    "${pair[1]}-${pair[0]}" => { cidr_ipv4 = "${pair[0]}/32", ip_protocol = pair[1] }
  }
}
