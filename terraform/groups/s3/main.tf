terraform {
  backend "s3" {
  }

  required_version = ">= 1.3, < 2.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = ">= 6.0, < 7.0"
    }

    vault = {
      source  = "hashicorp/vault"
      version = ">= 5.0, < 6.0"
    }
  }
}

provider "aws" {
  region = var.aws_region
}

resource "aws_s3_bucket" "acquisition" {
  bucket = "${local.bucket_prefix}-acquisition"
  tags   = merge(module.iac_tags.tags, module.owner_tags.tags, { Purpose = "landing" })

  lifecycle {
    prevent_destroy = true
  }
}

module "s3_access_logging" {
  source = "git@github.com:companieshouse/terraform-modules//aws/s3_access_logging?ref=1.0.453"

  aws_account           = trimsuffix(var.aws_profile, "-${var.aws_region}")
  aws_region            = var.aws_region
  source_s3_bucket_name = aws_s3_bucket.acquisition.id
}

moved {
  from = aws_s3_bucket_logging.acquisition
  to   = module.s3_access_logging.aws_s3_bucket_logging.access_logging
}

resource "aws_s3_bucket_versioning" "acquisition" {
  bucket = aws_s3_bucket.acquisition.id

  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_bucket_public_access_block" "acquisition" {
  bucket = aws_s3_bucket.acquisition.id

  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "acquisition" {
  bucket = aws_s3_bucket.acquisition.id

  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "acquisition" {
  bucket = aws_s3_bucket.acquisition.id

  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm     = "aws:kms"
      kms_master_key_id = data.aws_kms_key.acquisition.arn
    }
  }
}

resource "aws_s3_bucket_policy" "acquisition" {
  bucket = aws_s3_bucket.acquisition.id
  policy = data.aws_iam_policy_document.bucket.json

  depends_on = [aws_s3_bucket_public_access_block.acquisition]
}

resource "aws_s3_bucket_lifecycle_configuration" "acquisition" {
  bucket = aws_s3_bucket.acquisition.id

  rule {
    id     = "expire-landing-objects"
    status = "Enabled"

    filter {
      prefix = local.landing_prefix
    }

    expiration {
      days = var.landing_retention_days
    }

    noncurrent_version_expiration {
      noncurrent_days = var.noncurrent_retention_days
    }
  }

  rule {
    id     = "remove-landing-delete-markers"
    status = "Enabled"

    filter {
      prefix = local.landing_prefix
    }

    expiration {
      expired_object_delete_marker = true
    }
  }

  rule {
    id     = "abort-landing-uploads"
    status = "Enabled"

    filter {
      prefix = local.landing_prefix
    }

    abort_incomplete_multipart_upload {
      days_after_initiation = 1
    }
  }

  rule {
    id     = "expire-control-history"
    status = "Enabled"

    filter {
      prefix = local.control_prefix
    }

    noncurrent_version_expiration {
      noncurrent_days = var.audit_retention_days
    }

    abort_incomplete_multipart_upload {
      days_after_initiation = 7
    }
  }

  depends_on = [aws_s3_bucket_versioning.acquisition]
}

module "iac_tags" {
  source = "git@github.com:companieshouse/terraform-modules//aws/tagging/iac?ref=1.0.453"

  group           = "s3"
  source_code_url = "https://github.com/companieshouse/address-lookup-api.git"
}

module "owner_tags" {
  source = "git@github.com:companieshouse/terraform-modules//aws/tagging/owner?ref=1.0.453"

  platform_owner = "development"
}
