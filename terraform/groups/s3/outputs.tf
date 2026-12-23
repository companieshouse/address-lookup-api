output "source_bucket" {
  description = "SOURCE_BUCKET for the acquisition Lambdas and the Upload Lambda"
  value       = aws_s3_bucket.acquisition.id
}

output "acquisition_prefixes" {
  description = "Control and landing key prefixes"
  value       = { control = local.control_prefix, landing = local.landing_prefix }
}

output "guardduty_malware_protection_plan_id" {
  description = "GuardDuty Malware Protection plan ID for the landing/ prefix"
  value       = aws_guardduty_malware_protection_plan.landing.id
}

output "guardduty_role_arn" {
  description = "IAM role ARN assumed by GuardDuty Malware Protection"
  value       = aws_iam_role.guardduty.arn
}

output "kms_key_arn" {
  description = "Existing customer-managed KMS key used for acquisition bucket encryption"
  value       = data.aws_kms_key.acquisition.arn
}
