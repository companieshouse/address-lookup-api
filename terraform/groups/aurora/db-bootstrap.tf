# Prepares the database before the first Flyway run (ALS-90), as the master user:
#   * CREATE EXTENSION IF NOT EXISTS postgis, so the V2026.001 baseline's own CREATE EXTENSION is a no-op
#   * creates (or updates) the schema-owner role: LOGIN, password from Vault, CONNECT and CREATE on the
#     database and CREATE on schema public (flyway_schema_history). Not a superuser, not rds_superuser.
#   * verifies: postgis installed, owner is not the master, the database has no application objects
#     unless flyway_schema_history exists, a client without TLS is refused, ssl_min_protocol_version=TLSv1.3, and a
#     TLS 1.2 handshake is refused while TLS 1.3 succeeds.
# Any failure fails the invocation and so this apply. Only Terraform invokes it: there are no event
# sources and no invoke permissions. Code: lambdas/db-bootstrap in this repository.
# Plain resources, not terraform-modules aws/lambda: that module grants logs and
# ssm:GetParameters on Resource "*" and attaches AWSLambdaVPCAccessExecutionRole.
# The names and tags are the ones the module used, so the moved blocks below
# keep the function, role, security group and log group.

#trivy:ignore:AVD-AWS-0017
resource "aws_cloudwatch_log_group" "db_bootstrap" {
  name              = "/aws/lambda/${local.db_bootstrap_lambda_name}"
  retention_in_days = 90

  tags = local.db_bootstrap_tags
}

resource "aws_iam_role" "db_bootstrap" {
  name               = "${local.db_bootstrap_lambda_name}-lambda-role"
  assume_role_policy = data.aws_iam_policy_document.lambda_assume_role.json

  tags = local.db_bootstrap_tags
}

resource "aws_iam_role_policy" "db_bootstrap" {
  name   = "${local.db_bootstrap_lambda_name}-policy"
  role   = aws_iam_role.db_bootstrap.id
  policy = data.aws_iam_policy_document.db_bootstrap.json
}

resource "aws_iam_role_policy" "db_bootstrap_vpc_access" {
  name   = "${local.db_bootstrap_lambda_name}-vpc-access"
  role   = aws_iam_role.db_bootstrap.id
  policy = data.aws_iam_policy_document.db_bootstrap_vpc_access.json
}

# No CIDR egress, so no route to the internet: Terraform removes the default allow-all egress rule.
# The egress rules (Aurora, SSM endpoint, VPC DNS resolvers) are in network.tf.
resource "aws_security_group" "db_bootstrap" {
  name        = "${local.db_bootstrap_lambda_name}-lambda-function"
  description = "Security group for Lambda function access to VPC resources"
  vpc_id      = data.aws_vpc.vpc.id

  tags = {
    Name        = "${local.db_bootstrap_lambda_name}-lambda-function"
    Environment = var.environment
    Service     = local.db_bootstrap_function_name
  }
}

# Tracing stays off (X-Ray needs Resource "*").
#trivy:ignore:AVD-AWS-0066
resource "aws_lambda_function" "db_bootstrap" {
  function_name = local.db_bootstrap_lambda_name
  role          = aws_iam_role.db_bootstrap.arn
  runtime       = "java25"
  handler       = "uk.gov.companieshouse.addresslookup.dbbootstrap.Handler::handleRequest"

  s3_bucket = var.release_bucket_name
  s3_key    = var.db_bootstrap_release_artifact_key

  memory_size = var.db_bootstrap_memory_size
  timeout     = var.db_bootstrap_timeout_seconds

  reserved_concurrent_executions = 1

  environment {
    variables = {
      MASTER_CREDENTIALS_PARAMETER       = local.master_parameter_name
      SCHEMA_OWNER_CREDENTIALS_PARAMETER = local.schema_owner_parameter_name
      AWS_ENDPOINT_URL_SSM               = local.ssm_endpoint_url
    }
  }

  vpc_config {
    subnet_ids         = data.aws_subnets.data.ids
    security_group_ids = [aws_security_group.db_bootstrap.id]
  }

  logging_config {
    log_format = "Text"
    log_group  = aws_cloudwatch_log_group.db_bootstrap.name
  }

  tags = local.db_bootstrap_tags

  depends_on = [aws_iam_role_policy.db_bootstrap, aws_iam_role_policy.db_bootstrap_vpc_access]
}

resource "aws_lambda_function_event_invoke_config" "db_bootstrap" {
  function_name          = aws_lambda_function.db_bootstrap.function_name
  maximum_retry_attempts = 0
}

# Moved off terraform-modules aws/lambda without recreating anything. The module's managed
# policies and their attachments are destroyed; the inline policies above replace them.
moved {
  from = module.db_bootstrap.aws_lambda_function.lambda
  to   = aws_lambda_function.db_bootstrap
}

moved {
  from = module.db_bootstrap.aws_lambda_function_event_invoke_config.lambda[0]
  to   = aws_lambda_function_event_invoke_config.db_bootstrap
}

moved {
  from = module.db_bootstrap.aws_iam_role.lambda_execution
  to   = aws_iam_role.db_bootstrap
}

moved {
  from = module.db_bootstrap.aws_security_group.lambda_sg
  to   = aws_security_group.db_bootstrap
}

moved {
  from = module.db_bootstrap.aws_cloudwatch_log_group.lambda
  to   = aws_cloudwatch_log_group.db_bootstrap
}

# Runs the bootstrap on the first apply and again whenever a trigger changes: a new Lambda release,
# a new cluster, a schema-owner rotation in Vault or a change to the TLS settings. The result (no
# credentials) is kept in state and in the db_bootstrap_result output.
resource "aws_lambda_invocation" "db_bootstrap" {
  function_name = aws_lambda_function.db_bootstrap.function_name
  input         = jsonencode({ command = "bootstrap" })

  triggers = {
    release_artifact      = var.db_bootstrap_release_artifact_key
    cluster_id            = module.aurora_postgres.cluster_id
    schema_owner_username = local.schema_owner_username
    schema_owner_password = sha256(local.schema_owner_password)
    tls_settings          = jsonencode(local.cluster_parameter_group_settings)
  }

  depends_on = [
    module.aurora_postgres,
    module.credentials,
    aws_vpc_endpoint.ssm,
    aws_vpc_security_group_ingress_rule.ssm_endpoint_from_db_bootstrap,
    aws_vpc_security_group_egress_rule.db_bootstrap_to_ssm_endpoint,
    aws_vpc_security_group_egress_rule.db_bootstrap_dns,
    aws_vpc_security_group_egress_rule.db_bootstrap_to_aurora,
    aws_vpc_security_group_ingress_rule.aurora_from_db_bootstrap,
  ]
}
