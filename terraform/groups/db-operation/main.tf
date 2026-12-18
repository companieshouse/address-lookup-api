terraform {
  backend "s3" {
  }

  required_version = ">= 1.3, < 2.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "6.75.0"
    }

    vault = {
      source  = "hashicorp/vault"
      version = "5.14.0"
    }
  }
}

provider "aws" {
  region = var.aws_region
}

# Plain resources, not terraform-modules aws/lambda: that module grants logs and
# ssm:GetParameters on Resource "*" and attaches AWSLambdaVPCAccessExecutionRole.
# The names and tags are the ones the module used, so the moved blocks below
# keep the function, role, security group and log group.

#trivy:ignore:AVD-AWS-0017
resource "aws_cloudwatch_log_group" "db_operation" {
  name              = "/aws/lambda/${local.lambda_name}"
  retention_in_days = var.lambda_logs_retention_days

  tags = local.lambda_tags
}

resource "aws_iam_role" "db_operation" {
  name               = "${local.lambda_name}-lambda-role"
  assume_role_policy = data.aws_iam_policy_document.lambda_assume_role.json

  tags = local.lambda_tags
}

resource "aws_iam_role_policy" "db_operation" {
  name   = "${local.lambda_name}-policy"
  role   = aws_iam_role.db_operation.id
  policy = data.aws_iam_policy_document.db_operation.json
}

resource "aws_iam_role_policy" "db_operation_vpc_access" {
  name   = "${local.lambda_name}-vpc-access"
  role   = aws_iam_role.db_operation.id
  policy = data.aws_iam_policy_document.vpc_access.json
}

# No CIDR egress at all, so no route to the internet: Terraform removes the
# default allow-all egress rule. The only egress rules are added in network.tf:
# Aurora, the S3 gateway endpoint, the SSM endpoint and DNS to the VPC resolvers.
resource "aws_security_group" "db_operation" {
  name        = "${local.lambda_name}-lambda-function"
  description = "Security group for Lambda function access to VPC resources"
  vpc_id      = data.aws_vpc.vpc.id

  tags = {
    Name        = "${local.lambda_name}-lambda-function"
    Environment = var.environment
    Service     = local.function_name
  }
}

# Tracing stays off (X-Ray needs Resource "*").
#trivy:ignore:AVD-AWS-0066
resource "aws_lambda_function" "db_operation" {
  function_name = local.lambda_name
  role          = aws_iam_role.db_operation.arn
  runtime       = var.lambda_runtime
  handler       = var.lambda_handler_name

  s3_bucket = var.release_bucket_name
  s3_key    = var.release_artifact_key

  memory_size = var.lambda_memory_size
  timeout     = var.lambda_timeout_seconds

  # One migration at a time and never an automatic retry: Concourse invokes the
  # function synchronously and decides what happens next. There are no event
  # rules, schedules or queues.
  reserved_concurrent_executions = 1

  environment {
    variables = {
      SNAPSHOT_BUCKET          = var.snapshot_bucket_name
      DB_CREDENTIALS_PARAMETER = local.credentials_parameter_name
      LOCK_TIMEOUT             = var.lock_timeout
      # Break-glass only: set to true by hand for a <env>-db-schema-repair run, then back.
      ALLOW_REPAIR = "false"
      # The FULL load commands (full-import, full-build-indexes) refuse to run unless this is true.
      # full-status is always allowed.
      ALLOW_FULL_LOAD = tostring(var.allow_full_load)
      LANDING_BUCKET  = local.landing_bucket_name
      # The SSM endpoint (terraform/groups/aurora) has private DNS off, so the
      # AWS SDK is pointed at it explicitly.
      AWS_ENDPOINT_URL_SSM = local.ssm_endpoint_url
    }
  }

  vpc_config {
    subnet_ids         = data.aws_subnets.data.ids
    security_group_ids = [aws_security_group.db_operation.id]
  }

  logging_config {
    log_format = "Text"
    log_group  = aws_cloudwatch_log_group.db_operation.name
  }

  tags = local.lambda_tags

  depends_on = [aws_iam_role_policy.db_operation, aws_iam_role_policy.db_operation_vpc_access]
}

resource "aws_lambda_function_event_invoke_config" "db_operation" {
  function_name          = aws_lambda_function.db_operation.function_name
  maximum_retry_attempts = 0
}

# Moved off terraform-modules aws/lambda without recreating anything. The module's managed
# policies and their attachments are destroyed; the inline policies above replace them.
moved {
  from = module.lambda.aws_lambda_function.lambda
  to   = aws_lambda_function.db_operation
}

moved {
  from = module.lambda.aws_lambda_function_event_invoke_config.lambda[0]
  to   = aws_lambda_function_event_invoke_config.db_operation
}

moved {
  from = module.lambda.aws_iam_role.lambda_execution
  to   = aws_iam_role.db_operation
}

moved {
  from = module.lambda.aws_security_group.lambda_sg
  to   = aws_security_group.db_operation
}

moved {
  from = module.lambda.aws_cloudwatch_log_group.lambda
  to   = aws_cloudwatch_log_group.db_operation
}

resource "aws_cloudwatch_metric_alarm" "errors" {
  alarm_name        = "${aws_lambda_function.db_operation.function_name}-errors"
  alarm_description = "A ${aws_lambda_function.db_operation.function_name} invocation failed. Check the Concourse ${var.environment}-db-operation-migrate job, or the Supply Pipeline FULL load job when a full-* command failed, and the function's logs."

  namespace   = "AWS/Lambda"
  metric_name = "Errors"
  dimensions = {
    FunctionName = aws_lambda_function.db_operation.function_name
  }

  statistic           = "Sum"
  period              = 60
  evaluation_periods  = 1
  comparison_operator = "GreaterThanThreshold"
  threshold           = 0
  treat_missing_data  = "notBreaching"

  alarm_actions = [data.aws_sns_topic.alarms.arn]
  ok_actions    = [data.aws_sns_topic.alarms.arn]

  tags = merge(module.iac_tags.tags, module.owner_tags.tags)
}

module "iac_tags" {
  source = "git@github.com:companieshouse/terraform-modules//aws/tagging/iac?ref=1.0.442"

  group           = "db-operation"
  source_code_url = "https://github.com/companieshouse/address-lookup-api.git"
}

module "owner_tags" {
  source = "git@github.com:companieshouse/terraform-modules//aws/tagging/owner?ref=1.0.442"

  platform_owner = "development"
}
