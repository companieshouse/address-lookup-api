# All the acquisition Lambdas. Each has its own role, inline policy and log group.
# The policy documents are in iam.tf. No role has Resource "*" except Upload's
# VPC network interface actions.

#######
# Download and Extraction
#######

# Download and Extraction run outside the VPC: Download needs egress to
# api.os.uk, and neither touches the database. They are plain resources, as in
# companieshouse/s3-av-scanner, because terraform-modules aws/lambda always
# attaches a VPC and grants logs and ssm:GetParameters on "*".

# The logs hold no secrets or address data. A CMK would need the shared
# environment-services-kms key policy to admit CloudWatch Logs, which this
# group does not own. Upload's log group has none either.
#trivy:ignore:AVD-AWS-0017
resource "aws_cloudwatch_log_group" "download_extraction" {
  for_each = local.download_extraction

  name              = "/aws/lambda/${local.lambda_names[each.key]}"
  retention_in_days = var.lambda_logs_retention_days

  tags = local.tags
}

resource "aws_iam_role" "download_extraction" {
  for_each = local.download_extraction

  name               = "${local.lambda_names[each.key]}-lambda-role"
  assume_role_policy = data.aws_iam_policy_document.lambda_assume_role.json

  tags = local.tags
}

resource "aws_iam_role_policy" "download_extraction" {
  for_each = local.download_extraction

  name   = "${local.lambda_names[each.key]}-policy"
  role   = aws_iam_role.download_extraction[each.key].id
  policy = data.aws_iam_policy_document.acquisition[each.key].json
}

# X-Ray Active tracing needs xray:PutTraceSegments on Resource "*", which the
# ticket rules out. The aws/lambda module also leaves tracing off by default.
#trivy:ignore:AVD-AWS-0066
resource "aws_lambda_function" "download_extraction" {
  for_each = local.download_extraction

  function_name = local.lambda_names[each.key]
  role          = aws_iam_role.download_extraction[each.key].arn
  runtime       = var.lambda_runtime
  handler       = each.value.handler

  s3_bucket = var.release_bucket_name
  s3_key    = each.value.artifact_key

  memory_size = each.value.memory_size
  timeout     = each.value.timeout

  ephemeral_storage {
    size = each.value.ephemeral_storage
  }

  # One run per function at a time: the cursor in Control is not locked.
  reserved_concurrent_executions = 1

  environment {
    variables = local.env_vars[each.key]
  }

  logging_config {
    log_format = "Text"
    log_group  = aws_cloudwatch_log_group.download_extraction[each.key].name
  }

  tags = local.tags

  depends_on = [aws_iam_role_policy.download_extraction]
}

# No automatic retry: the next run resumes from the cursor.
resource "aws_lambda_function_event_invoke_config" "download_extraction" {
  for_each = local.download_extraction

  function_name          = aws_lambda_function.download_extraction[each.key].function_name
  maximum_retry_attempts = 0
}


#######
# Upload
#######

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

module "upload_vpc_access" {
  source = "../module-lambda-vpc-access"
  count  = local.upload_enabled ? 1 : 0

  policy_name  = "${local.lambda_names.upload}-vpc-access"
  role_name    = aws_iam_role.upload[0].name
  function_arn = "arn:aws:lambda:${var.aws_region}:${local.account_id}:function:${local.lambda_names.upload}"
}

# Terraform removes the default allow-all egress rule; network.tf adds the only
# egress (Aurora, the S3 gateway endpoint, the SSM endpoint and DNS).
resource "aws_security_group" "upload" {
  count = local.upload_enabled ? 1 : 0

  name        = "${local.lambda_names.upload}-lambda-function"
  description = "Security group for the ${local.lambda_names.upload} Lambda function"
  vpc_id      = data.aws_vpc.vpc[0].id

  tags = merge(local.tags, {
    Name = "${local.lambda_names.upload}-lambda-function"
  })
}

# Tracing stays off, as for Download and Extraction (X-Ray needs Resource "*").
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
    subnet_ids         = data.aws_subnets.data[0].ids
    security_group_ids = [aws_security_group.upload[0].id]
  }

  logging_config {
    log_format = "Text"
    log_group  = aws_cloudwatch_log_group.upload[0].name
  }

  tags = local.tags

  depends_on = [aws_iam_role_policy.upload, module.upload_vpc_access]
}

resource "aws_lambda_function_event_invoke_config" "upload" {
  count = local.upload_enabled ? 1 : 0

  function_name          = aws_lambda_function.upload[0].function_name
  maximum_retry_attempts = 0
}
