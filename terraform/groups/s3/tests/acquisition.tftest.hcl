mock_provider "aws" {
  mock_data "aws_caller_identity" {
    defaults = {
      account_id = "123456789012"
      id         = "123456789012"
    }
  }

  mock_data "aws_kms_key" {
    defaults = {
      arn = "arn:aws:kms:eu-west-2:123456789012:key/example"
    }
  }

  mock_data "aws_iam_policy_document" {
    defaults = {
      json = "{\"Version\":\"2012-10-17\",\"Statement\":[]}"
    }
  }
}

mock_provider "vault" {}

variables {
  aws_profile = "development-eu-west-2"
  environment = "cidev"
}

run "expires_all_landing_objects_without_tags" {
  command = plan

  assert {
    condition = alltrue([
      for rule in aws_s3_bucket_lifecycle_configuration.acquisition.rule :
      rule.filter[0].prefix == "landing/" &&
      length(rule.filter[0].and) == 0 &&
      length(rule.filter[0].tag) == 0 &&
      rule.expiration[0].days == 30 &&
      rule.noncurrent_version_expiration[0].noncurrent_days == 30
      if rule.id == "expire-landing-objects"
      ]) && length([
      for rule in aws_s3_bucket_lifecycle_configuration.acquisition.rule : rule
      if rule.id == "expire-landing-objects"
    ]) == 1
    error_message = "All Landing objects and old versions must expire without requiring upload tags."
  }

  assert {
    condition = anytrue([
      for rule in aws_s3_bucket_lifecycle_configuration.acquisition.rule :
      rule.filter[0].prefix == "landing/" && rule.expiration[0].expired_object_delete_marker
      if rule.id == "remove-landing-delete-markers"
    ])
    error_message = "Expired Landing delete markers must be removed separately from age-based expiry."
  }

  assert {
    condition = anytrue([
      for rule in aws_s3_bucket_lifecycle_configuration.acquisition.rule :
      rule.filter[0].prefix == "control/" &&
      length(rule.expiration) == 0 &&
      rule.noncurrent_version_expiration[0].noncurrent_days == 365
      if rule.id == "expire-control-history"
    ])
    error_message = "Current Control objects must remain retained while old versions expire."
  }
}

run "honours_explicit_landing_retention" {
  command = plan

  variables {
    landing_retention_days    = 45
    noncurrent_retention_days = 90
  }

  assert {
    condition = anytrue([
      for rule in aws_s3_bucket_lifecycle_configuration.acquisition.rule :
      rule.expiration[0].days == 45 &&
      rule.noncurrent_version_expiration[0].noncurrent_days == 90
      if rule.id == "expire-landing-objects"
    ])
    error_message = "Landing retention overrides must apply to current and noncurrent versions."
  }
}

run "rejects_namespaced_root" {
  command = plan

  variables {
    acquisition_root_prefix = "address-lookup/cidev"
  }

  expect_failures = [var.acquisition_root_prefix]
}
