data "aws_iam_policy_document" "guardduty_assume_role" {
  statement {
    sid     = "GuardDutyMalwareProtectionAssumeRole"
    effect  = "Allow"
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = [local.guardduty_service_principal]
    }

    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [local.account_id]
    }

    condition {
      test     = "ArnLike"
      variable = "aws:SourceArn"
      values   = ["arn:aws:guardduty:${var.aws_region}:${local.account_id}:malware-protection-plan/*"]
    }
  }
}

data "aws_iam_policy_document" "guardduty" {
  statement {
    sid       = "ManageGuardDutyEventBridgeRule"
    effect    = "Allow"
    actions   = ["events:PutRule", "events:DeleteRule", "events:PutTargets", "events:RemoveTargets"]
    resources = [local.guardduty_rule_arn]

    condition {
      test     = "StringLike"
      variable = "events:ManagedBy"
      values   = [local.guardduty_service_principal]
    }
  }

  statement {
    sid       = "MonitorGuardDutyEventBridgeRule"
    effect    = "Allow"
    actions   = ["events:DescribeRule", "events:ListTargetsByRule"]
    resources = [local.guardduty_rule_arn]
  }

  statement {
    sid       = "EnableS3EventBridgeEvents"
    effect    = "Allow"
    actions   = ["s3:PutBucketNotification", "s3:GetBucketNotification"]
    resources = [aws_s3_bucket.acquisition.arn]
  }

  statement {
    sid       = "CheckBucketOwnership"
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = [aws_s3_bucket.acquisition.arn]
  }

  statement {
    sid       = "PutValidationObject"
    effect    = "Allow"
    actions   = ["s3:PutObject"]
    resources = ["${aws_s3_bucket.acquisition.arn}/malware-protection-resource-validation-object"]
  }

  statement {
    sid       = "ScanLandingObjects"
    effect    = "Allow"
    actions   = ["s3:GetObject", "s3:GetObjectVersion"]
    resources = [local.guardduty_object_arn]
  }

  statement {
    sid    = "TagScannedLandingObjects"
    effect = "Allow"
    actions = [
      "s3:GetObjectTagging",
      "s3:GetObjectVersionTagging",
      "s3:PutObjectTagging",
      "s3:PutObjectVersionTagging",
    ]
    resources = [local.guardduty_object_arn]
  }

  statement {
    sid       = "DecryptLandingObjects"
    effect    = "Allow"
    actions   = ["kms:Decrypt", "kms:GenerateDataKey"]
    resources = [data.aws_kms_key.acquisition.arn]

    condition {
      test     = "StringEquals"
      variable = "kms:ViaService"
      values   = ["s3.${var.aws_region}.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "guardduty" {
  name               = "${local.bucket_prefix}-guardduty-malware-scan"
  description        = "Assumed by GuardDuty Malware Protection to scan and tag landing/ objects"
  assume_role_policy = data.aws_iam_policy_document.guardduty_assume_role.json
  tags               = merge(module.iac_tags.tags, module.owner_tags.tags)

  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_iam_role_policy" "guardduty" {
  name   = "malware-protection-landing"
  role   = aws_iam_role.guardduty.id
  policy = data.aws_iam_policy_document.guardduty.json

  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_guardduty_malware_protection_plan" "landing" {
  role = aws_iam_role.guardduty.arn

  protected_resource {
    s3_bucket {
      bucket_name     = aws_s3_bucket.acquisition.id
      object_prefixes = [local.landing_prefix]
    }
  }

  actions {
    tagging {
      status = "ENABLED"
    }
  }

  tags = merge(module.iac_tags.tags, module.owner_tags.tags)

  lifecycle {
    prevent_destroy = true
  }

  depends_on = [aws_iam_role_policy.guardduty]
}
