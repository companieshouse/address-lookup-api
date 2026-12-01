locals {
  bucket_prefix = "address-lookup-${var.environment}"
  kms_key_id    = var.kms_key_id != null ? var.kms_key_id : "alias/${var.aws_profile}/environment-services-kms"

  account_id     = data.aws_caller_identity.current.account_id
  control_prefix = "control/"
  landing_prefix = "landing/"
}
