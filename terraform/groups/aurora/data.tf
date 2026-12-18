data "aws_caller_identity" "current" {}

data "aws_vpc" "vpc" {
  filter {
    name   = "tag:Name"
    values = [local.vpc_name]
  }
}

# The VPC's DHCP options. The VPC uses its own DNS resolvers rather than AmazonProvidedDNS (which
# security groups never filter), so a Lambda with no CIDR egress needs explicit DNS egress to them.
data "aws_vpc_dhcp_options" "vpc" {
  dhcp_options_id = data.aws_vpc.vpc.dhcp_options_id
}

data "aws_subnets" "data" {
  filter {
    name   = "tag:Name"
    values = [local.data_subnet_pattern]
  }
}

data "aws_prefix_list" "s3" {
  name = "com.amazonaws.${var.aws_region}.s3"
}

data "vault_generic_secret" "aurora" {
  path = "applications/${var.aws_profile}/${var.environment}/${local.stack_name}-stack/${local.service_name}"
}

data "vault_generic_secret" "stack_secrets" {
  path = "applications/${var.aws_profile}/${var.environment}/${local.stack_name}-stack"
}

data "aws_kms_key" "parameters" {
  key_id = local.parameters_kms_alias
}

data "aws_iam_policy_document" "lambda_assume_role" {
  statement {
    sid     = "LambdaCanAssumeThisRole"
    effect  = "Allow"
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["lambda.amazonaws.com"]
    }

    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [data.aws_caller_identity.current.account_id]
    }
  }
}

# The bootstrap Lambda writes its own logs and reads both credentials parameters; nothing else.
data "aws_iam_policy_document" "db_bootstrap" {
  statement {
    sid       = "WriteOwnLogs"
    effect    = "Allow"
    actions   = ["logs:CreateLogStream", "logs:PutLogEvents"]
    resources = ["${aws_cloudwatch_log_group.db_bootstrap.arn}:*"]
  }

  statement {
    sid       = "ReadDatabaseCredentials"
    effect    = "Allow"
    actions   = ["ssm:GetParameter"]
    resources = [local.master_parameter_arn, local.schema_owner_parameter_arn]
  }

  statement {
    sid       = "DecryptDatabaseCredentials"
    effect    = "Allow"
    actions   = ["kms:Decrypt"]
    resources = [data.aws_kms_key.parameters.arn]
  }
}

# What may pass through the SSM endpoint: the bootstrap Lambda may read both parameters, the
# db-operation Lambda (terraform/groups/db-operation) only the schema owner's.
data "aws_iam_policy_document" "ssm_endpoint" {
  statement {
    sid       = "BootstrapReadsDatabaseCredentials"
    effect    = "Allow"
    actions   = ["ssm:GetParameter"]
    resources = [local.master_parameter_arn, local.schema_owner_parameter_arn]

    principals {
      type        = "AWS"
      identifiers = ["*"]
    }

    condition {
      test     = "ArnEquals"
      variable = "aws:PrincipalArn"
      values   = [aws_iam_role.db_bootstrap.arn]
    }
  }

  statement {
    sid       = "DbOperationReadsSchemaOwnerCredentials"
    effect    = "Allow"
    actions   = ["ssm:GetParameter"]
    resources = [local.schema_owner_parameter_arn]

    principals {
      type        = "AWS"
      identifiers = ["*"]
    }

    condition {
      test     = "ArnEquals"
      variable = "aws:PrincipalArn"
      values   = [local.db_operation_role_arn]
    }
  }
}
