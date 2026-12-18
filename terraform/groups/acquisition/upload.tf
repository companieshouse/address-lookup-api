# Upload runs in the VPC and connects straight to Aurora PostgreSQL (no RDS
# Proxy). Like Download and Extraction it uses plain resources, not
# terraform-modules aws/lambda, because that module grants logs and
# ssm:GetParameters on Resource "*". Placeholder: created only once
# upload_artifact_key is set.

#trivy:ignore:AVD-AWS-0017
resource "aws_cloudwatch_log_group" "upload" {
  count = local.upload_enabled ? 1 : 0

  name              = "/aws/lambda/${local.lambda_names.upload}"
  retention_in_days = var.lambda_logs_retention_days

  tags = local.tags
}

resource "aws_iam_role" "upload" {
  count = local.upload_enabled ? 1 : 0

  name               = "${local.lambda_names.upload}-lambda-role"
  assume_role_policy = data.aws_iam_policy_document.lambda_assume_role.json

  tags = local.tags
}

resource "aws_iam_role_policy" "upload" {
  count = local.upload_enabled ? 1 : 0

  name   = "${local.lambda_names.upload}-policy"
  role   = aws_iam_role.upload[0].id
  policy = data.aws_iam_policy_document.acquisition["upload"].json
}

resource "aws_iam_role_policy" "upload_vpc_access" {
  count = local.upload_enabled ? 1 : 0

  name   = "${local.lambda_names.upload}-vpc-access"
  role   = aws_iam_role.upload[0].id
  policy = data.aws_iam_policy_document.vpc_access[0].json
}

# Terraform removes the default allow-all egress rule; network.tf adds the only
# egress (Aurora, the S3 gateway endpoint, the SSM endpoint and DNS).
resource "aws_security_group" "upload" {
  count = local.upload_enabled ? 1 : 0

  name        = "${local.lambda_names.upload}-lambda-function"
  description = "Security group for the ${local.lambda_names.upload} Lambda function"
  vpc_id      = data.aws_vpc.vpc.id

  tags = merge(local.tags, {
    Name = "${local.lambda_names.upload}-lambda-function"
  })
}

# Tracing stays off, as for the unattached functions (xray needs Resource "*").
#trivy:ignore:AVD-AWS-0066
resource "aws_lambda_function" "upload" {
  count = local.upload_enabled ? 1 : 0

  function_name = local.lambda_names.upload
  role          = aws_iam_role.upload[0].arn
  runtime       = var.lambda_runtime
  handler       = var.upload_handler

  s3_bucket = var.release_bucket_name
  s3_key    = var.upload_artifact_key

  memory_size = var.upload_memory_size
  timeout     = var.upload_timeout_seconds

  # Limited: each run holds one database connection.
  reserved_concurrent_executions = var.upload_reserved_concurrency

  environment {
    variables = merge(local.env_vars.upload, {
      DB_CREDENTIALS_PARAMETER = local.upload_credentials_parameter_name
      # The SSM endpoint (terraform/groups/aurora) has private DNS off, so the
      # AWS SDK is pointed at it explicitly.
      AWS_ENDPOINT_URL_SSM = local.ssm_endpoint_url
    })
  }

  vpc_config {
    subnet_ids         = data.aws_subnets.data.ids
    security_group_ids = [aws_security_group.upload[0].id]
  }

  logging_config {
    log_format = "Text"
    log_group  = aws_cloudwatch_log_group.upload[0].name
  }

  tags = local.tags

  depends_on = [aws_iam_role_policy.upload, aws_iam_role_policy.upload_vpc_access]
}

resource "aws_lambda_function_event_invoke_config" "upload" {
  count = local.upload_enabled ? 1 : 0

  function_name          = aws_lambda_function.upload[0].function_name
  maximum_retry_attempts = 0
}
