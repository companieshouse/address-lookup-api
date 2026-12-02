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
