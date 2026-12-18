data "aws_caller_identity" "current" {}

data "vault_generic_secret" "stack_secrets" {
  path = local.stack_secrets_path
}

data "vault_generic_secret" "database_secrets" {
  path = local.database_secrets_path
}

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

# The Aurora cluster's data subnets: private, one per availability zone.
data "aws_subnets" "data" {
  filter {
    name   = "vpc-id"
    values = [data.aws_vpc.vpc.id]
  }

  filter {
    name   = "tag:Name"
    values = [local.data_subnet_pattern]
  }
}

data "aws_rds_cluster" "aurora" {
  cluster_identifier = "${var.environment}-${local.database_service_name}"
}

data "aws_security_group" "aurora" {
  vpc_id = data.aws_vpc.vpc.id

  filter {
    name   = "group-name"
    values = ["${var.environment}-${local.database_service_name}-rds-sg"]
  }
}

# Owned by the VPC, not by this group. Fails the plan if the VPC has none.
data "aws_vpc_endpoint" "s3" {
  vpc_id       = data.aws_vpc.vpc.id
  service_name = "com.amazonaws.${var.aws_region}.s3"
  state        = "available"

  filter {
    name   = "vpc-endpoint-type"
    values = ["Gateway"]
  }
}

data "aws_kms_key" "parameters" {
  key_id = local.parameters_kms_alias
}

data "aws_sns_topic" "alarms" {
  name = local.alarm_topic_name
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

data "aws_iam_policy_document" "db_operation" {
  statement {
    sid       = "WriteOwnLogs"
    effect    = "Allow"
    actions   = ["logs:CreateLogStream", "logs:PutLogEvents"]
    resources = ["${aws_cloudwatch_log_group.db_operation.arn}:*"]
  }

  statement {
    sid       = "ReadSnapshots"
    effect    = "Allow"
    actions   = ["s3:GetObject", "s3:GetObjectVersion"]
    resources = ["arn:aws:s3:::${var.snapshot_bucket_name}/${var.snapshot_prefix}/*"]
  }

  statement {
    sid       = "ReadFullLoadLanding"
    effect    = "Allow"
    actions   = ["s3:GetObject", "s3:GetObjectTagging"]
    resources = ["arn:aws:s3:::${local.landing_bucket_name}/${local.landing_full_load_prefix}*"]
  }

  statement {
    sid       = "ListFullLoadLanding"
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = ["arn:aws:s3:::${local.landing_bucket_name}"]

    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["${local.landing_full_load_prefix}*"]
    }
  }

  statement {
    sid       = "ReadSchemaOwnerCredentials"
    effect    = "Allow"
    actions   = ["ssm:GetParameter"]
    resources = [local.credentials_parameter_arn]
  }

  statement {
    sid       = "DecryptSchemaOwnerCredentials"
    effect    = "Allow"
    actions   = ["kms:Decrypt"]
    resources = [data.aws_kms_key.parameters.arn]
  }
}

# Created by terraform/groups/aurora, which must be applied first: the plan
# fails here until it has been.
data "aws_vpc_endpoint" "ssm" {
  vpc_id       = data.aws_vpc.vpc.id
  service_name = "com.amazonaws.${var.aws_region}.ssm"
  state        = "available"

  tags = {
    Name = local.ssm_endpoint_name
  }
}

data "aws_security_group" "ssm_endpoint" {
  vpc_id = data.aws_vpc.vpc.id

  tags = {
    Name = "${local.ssm_endpoint_name}-endpoint"
  }
}
