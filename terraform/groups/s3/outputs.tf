output "source_bucket" {
  description = "SOURCE_BUCKET for acquisition Lambdas and the importer"
  value       = aws_s3_bucket.acquisition.id
}

output "acquisition_prefixes" {
  description = "Control and landing key prefixes"
  value       = { control = local.control_prefix, landing = local.landing_prefix }
}

output "kms_key_arn" {
  description = "Existing customer-managed KMS key used for acquisition bucket encryption"
  value       = data.aws_kms_key.acquisition.arn
}
