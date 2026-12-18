locals {
  service_name  = "address-rds"
  database_name = "addressdb"
  stack_name    = "common-services"

  data_subnet_pattern = data.vault_generic_secret.aurora.data["data_subnet_pattern"]
  master_username     = data.vault_generic_secret.aurora.data["master_username"]
  master_password     = data.vault_generic_secret.aurora.data["master_password"]

  # The role that owns the application schemas and runs Flyway (ALS-88/ALS-90). Not the master user.
  schema_owner_username = data.vault_generic_secret.aurora.data["schema_owner_username"]
  schema_owner_password = data.vault_generic_secret.aurora.data["schema_owner_password"]

  # The role the acquisition Upload Lambda (terraform/groups/acquisition) connects as. Read only
  # when upload_enabled, so Vault needs the keys only from then on.
  upload_username = var.upload_enabled ? data.vault_generic_secret.aurora.data["upload_username"] : null
  upload_password = var.upload_enabled ? data.vault_generic_secret.aurora.data["upload_password"] : null

  vpc_name = data.vault_generic_secret.stack_secrets.data["vpc_name"]

  # TLS: every connection encrypted, TLS 1.3 only (the agreed post-quantum readiness step).
  cluster_parameter_group_settings = [
    {
      name         = "rds.force_ssl"
      value        = "1"
      apply_method = "pending-reboot"
    },
    {
      name         = "rds.allowed_extensions"
      value        = "postgis,aws_s3,aws_commons"
      apply_method = "immediate"
    },
    {
      name         = "ssl_min_protocol_version"
      value        = "TLSv1.3"
      apply_method = "immediate"
    }
  ]

  # Lambda functions are named <function_name>-<environment> and their roles
  # <function_name>-<environment>-lambda-role, as terraform-modules aws/lambda named them.
  db_bootstrap_function_name = "address-lookup-db-bootstrap"
  db_bootstrap_lambda_name   = "${local.db_bootstrap_function_name}-${var.environment}"
  db_bootstrap_lambda_arn    = "arn:aws:lambda:${var.aws_region}:${data.aws_caller_identity.current.account_id}:function:${local.db_bootstrap_lambda_name}"

  # The tags terraform-modules aws/lambda set, so moving off the module changes no tags.
  db_bootstrap_tags = merge({
    FunctionName       = local.db_bootstrap_function_name
    Environment        = var.environment
    ManagedByTerraform = "true"
  }, module.iac_tags.tags, module.owner_tags.tags)

  db_operation_role_arn      = "arn:aws:iam::${data.aws_caller_identity.current.account_id}:role/${var.db_operation_function_name}-${var.environment}-lambda-role"
  upload_role_arn            = "arn:aws:iam::${data.aws_caller_identity.current.account_id}:role/${var.upload_function_name}-${var.environment}-lambda-role"

  database_port = 5432

  # The acquisition bucket from terraform/groups/s3 (address-lookup-<env>-acquisition), read by s3Import.
  acquisition_bucket_arn     = "arn:aws:s3:::address-lookup-${var.environment}-acquisition"
  acquisition_landing_prefix = "landing/"

  # aws/parameter-store names each parameter /<name_prefix>/<key>:
  # /address-lookup/<environment>/db/master, .../db/schema-owner and .../db/upload.
  parameter_prefix            = "address-lookup/${var.environment}/db"
  master_parameter_name       = "/${local.parameter_prefix}/master"
  schema_owner_parameter_name = "/${local.parameter_prefix}/schema-owner"
  parameter_arn_prefix        = "arn:aws:ssm:${var.aws_region}:${data.aws_caller_identity.current.account_id}:parameter"
  master_parameter_arn        = "${local.parameter_arn_prefix}${local.master_parameter_name}"
  schema_owner_parameter_arn  = "${local.parameter_arn_prefix}${local.schema_owner_parameter_name}"
  upload_parameter_name       = "/${local.parameter_prefix}/upload"
  upload_parameter_arn        = "${local.parameter_arn_prefix}${local.upload_parameter_name}"
  parameters_kms_alias        = "alias/${var.aws_profile}/environment-services-kms"

  # The writer (cluster) endpoint, never the reader. sslmode=require encrypts every connection without a
  # CA file in the repo or the Lambda zips; the cluster enforces TLS (rds.force_ssl=1, TLS 1.3 minimum).
  jdbc_url = "jdbc:postgresql://${module.aurora_postgres.cluster_endpoint}:${local.database_port}/${local.database_name}?sslmode=require"

  # Same as jdbc_url: encrypted with sslmode=require and no CA file (no RDS CA bundle in the Lambda zip).
  master_jdbc_url = "jdbc:postgresql://${module.aurora_postgres.cluster_endpoint}:${local.database_port}/${local.database_name}?sslmode=require"

  credentials = merge({
    "master" = jsonencode({
      username = local.master_username
      password = local.master_password
      jdbcUrl  = local.master_jdbc_url
    })
    "schema-owner" = jsonencode({
      username = local.schema_owner_username
      password = local.schema_owner_password
      jdbcUrl  = local.jdbc_url
    })
    }, var.upload_enabled ? {
    "upload" = jsonencode({
      username = local.upload_username
      password = local.upload_password
      jdbcUrl  = local.jdbc_url
    })
  } : {})

  ssm_endpoint_name = "address-lookup-${var.environment}-ssm"
  ssm_endpoint_url  = "https://${aws_vpc_endpoint.ssm.dns_entry[0].dns_name}"

  # UDP and TCP 53 to each of the VPC's DHCP resolvers (network.tf). AmazonProvidedDNS needs no rule.
  dns_servers = [for server in data.aws_vpc_dhcp_options.vpc.domain_name_servers : server if server != "AmazonProvidedDNS"]
  dns_egress = {
    for pair in setproduct(local.dns_servers, ["udp", "tcp"]) :
    "${pair[1]}-${pair[0]}" => { cidr_ipv4 = "${pair[0]}/32", ip_protocol = pair[1] }
  }
}
