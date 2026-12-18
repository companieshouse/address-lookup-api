data "aws_caller_identity" "current" {}

data "vault_generic_secret" "stack_secrets" {
  path = local.stack_secrets_path
}

data "vault_generic_secret" "database_secrets" {
  count = local.upload_enabled ? 1 : 0

  path = local.database_secrets_path
}

# The OS Data Hub API key (key os_api_key), copied to Parameter Store in main.tf.
data "vault_generic_secret" "acquisition_secrets" {
  count = local.download_enabled ? 1 : 0

  path = local.acquisition_secrets_path
}

# Created by terraform/groups/s3 (ALS-139), which must be applied first: the
# plan fails here until it has been.
data "aws_s3_bucket" "acquisition" {
  bucket = local.bucket_name
}

# The bucket's SSE-KMS key. Parameter Store uses the same key for the
# SecureStrings this group reads.
data "aws_kms_key" "environment" {
  key_id = local.kms_key_id
}

data "aws_sns_topic" "alarms" {
  name = local.alarm_topic_name
}

# ---------------- Upload only ----------------
# Read only when Upload is enabled, so Download and Extraction can be deployed
# before terraform/groups/aurora has been applied.
data "aws_vpc" "vpc" {
  count = local.upload_enabled ? 1 : 0

  filter {
    name   = "tag:Name"
    values = [local.vpc_name]
  }
}

# The VPC uses its own DNS resolvers rather than AmazonProvidedDNS, so a
# function with no CIDR egress needs explicit DNS egress to them.
data "aws_vpc_dhcp_options" "vpc" {
  count = local.upload_enabled ? 1 : 0

  dhcp_options_id = data.aws_vpc.vpc[0].dhcp_options_id
}

# The Aurora cluster's data subnets, as db-operation uses: they reach Aurora and
# the S3 gateway endpoint.
data "aws_subnets" "data" {
  count = local.upload_enabled ? 1 : 0

  filter {
    name   = "vpc-id"
    values = [data.aws_vpc.vpc[0].id]
  }

  filter {
    name   = "tag:Name"
    values = [local.data_subnet_pattern]
  }
}

data "aws_rds_cluster" "aurora" {
  count = local.upload_enabled ? 1 : 0

  cluster_identifier = "${var.environment}-${local.database_service_name}"
}

data "aws_security_group" "aurora" {
  count = local.upload_enabled ? 1 : 0

  vpc_id = data.aws_vpc.vpc[0].id

  filter {
    name   = "group-name"
    values = ["${var.environment}-${local.database_service_name}-rds-sg"]
  }
}

# Owned by the VPC, not by this group.
data "aws_vpc_endpoint" "s3" {
  count = local.upload_enabled ? 1 : 0

  vpc_id       = data.aws_vpc.vpc[0].id
  service_name = "com.amazonaws.${var.aws_region}.s3"
  state        = "available"

  filter {
    name   = "vpc-endpoint-type"
    values = ["Gateway"]
  }
}

# Created by terraform/groups/aurora, which must be applied first.
data "aws_vpc_endpoint" "ssm" {
  count = local.upload_enabled ? 1 : 0

  vpc_id       = data.aws_vpc.vpc[0].id
  service_name = "com.amazonaws.${var.aws_region}.ssm"
  state        = "available"

  tags = {
    Name = local.ssm_endpoint_name
  }
}

data "aws_security_group" "ssm_endpoint" {
  count = local.upload_enabled ? 1 : 0

  vpc_id = data.aws_vpc.vpc[0].id

  tags = {
    Name = "${local.ssm_endpoint_name}-endpoint"
  }
}
