# The s3Import role for aws_s3.table_import_from_s3. Lives here, not in terraform/groups/s3, so the
# s3 group has no dependency on the cluster. The bucket ARN is built from the s3 group's naming
# convention; the role grants nothing until that bucket exists.
data "aws_iam_policy_document" "aurora_import_assume_role" {
  statement {
    effect  = "Allow"
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["rds.amazonaws.com"]
    }

    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [data.aws_caller_identity.current.account_id]
    }

    condition {
      test     = "StringEquals"
      variable = "aws:SourceArn"
      values   = [module.aurora_postgres.cluster_arn]
    }
  }
}

data "aws_iam_policy_document" "aurora_import" {
  statement {
    sid       = "ListLanding"
    actions   = ["s3:ListBucket"]
    resources = [local.acquisition_bucket_arn]

    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["${local.acquisition_landing_prefix}*"]
    }
  }

  statement {
    sid       = "ReadLanding"
    actions   = ["s3:GetObject", "s3:GetObjectVersion"]
    resources = ["${local.acquisition_bucket_arn}/${local.acquisition_landing_prefix}*"]
  }

  statement {
    sid       = "DecryptLanding"
    actions   = ["kms:Decrypt"]
    resources = [data.aws_kms_key.parameters.arn]

    condition {
      test     = "StringEquals"
      variable = "kms:ViaService"
      values   = ["s3.${var.aws_region}.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "aurora_import" {
  name               = "address-lookup-${var.environment}-s3-import"
  assume_role_policy = data.aws_iam_policy_document.aurora_import_assume_role.json
  tags               = merge(module.iac_tags.tags, module.owner_tags.tags)
}

resource "aws_iam_role_policy" "aurora_import" {
  name   = "landing-read"
  role   = aws_iam_role.aurora_import.id
  policy = data.aws_iam_policy_document.aurora_import.json
}

# Standalone: terraform-modules aws/aurora role_associations declares feature_service but reads
# feature_name (1.0.453). Move into the module when fixed.
resource "aws_rds_cluster_role_association" "aurora_import" {
  db_cluster_identifier = module.aurora_postgres.cluster_id
  feature_name          = "s3Import"
  role_arn              = aws_iam_role.aurora_import.arn

  depends_on = [aws_iam_role_policy.aurora_import]
}
