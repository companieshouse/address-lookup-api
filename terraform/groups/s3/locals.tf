locals {
  bucket_prefix = "address-lookup-${var.environment}"
  kms_key_id    = var.kms_key_id != null ? var.kms_key_id : "alias/${var.aws_profile}/environment-services-kms"

  account_id     = data.aws_caller_identity.current.account_id
  control_prefix = "control/"
  landing_prefix = "landing/"

  guardduty_service_principal = "malware-protection-plan.guardduty.amazonaws.com"
  guardduty_rule_arn          = "arn:aws:events:${var.aws_region}:${local.account_id}:rule/DO-NOT-DELETE-AmazonGuardDutyMalwareProtectionS3*"
  guardduty_object_arn        = "${aws_s3_bucket.acquisition.arn}/${local.landing_prefix}*"
}
