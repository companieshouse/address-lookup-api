mock_provider "aws" {
  mock_data "aws_caller_identity" {
    defaults = {
      account_id = "123456789012"
    }
  }

  mock_data "aws_vpc_dhcp_options" {
    defaults = {
      domain_name_servers = ["10.0.0.2"]
    }
  }

  mock_data "aws_subnets" {
    defaults = {
      ids = ["subnet-0123456789abcdef0"]
    }
  }

  mock_data "aws_prefix_list" {
    defaults = {
      id = "pl-0123456789abcdef0"
    }
  }

  mock_data "aws_iam_policy_document" {
    defaults = {
      json = "{\"Version\":\"2012-10-17\",\"Statement\":[]}"
    }
  }
}

mock_provider "vault" {
  mock_data "vault_generic_secret" {
    defaults = {
      data = {
        vpc_name              = "test-vpc"
        data_subnet_pattern   = "test-data-*"
        master_username       = "test_master"
        master_password       = "test-only-password"
        schema_owner_username = "test_owner"
        schema_owner_password = "test-only-password"
      }
    }
  }
}

override_module {
  target = module.aurora_postgres
  outputs = {
    cluster_id        = "test-address-rds"
    cluster_endpoint  = "writer.example.test"
    reader_endpoint   = "reader.example.test"
    security_group_id = "sg-0123456789abcdef0"
  }
}

override_module {
  target = module.db_bootstrap
  outputs = {
    lambda_function_name = "test-db-bootstrap"
    lambda_role_arn      = "arn:aws:iam::123456789012:role/test-db-bootstrap"
    security_group_id    = "sg-1123456789abcdef0"
  }
}

override_module {
  target  = module.credentials
  outputs = {}
}

override_module {
  target  = module.iac_tags
  outputs = { tags = {} }
}

override_module {
  target  = module.owner_tags
  outputs = { tags = {} }
}

run "uses_regional_s3_prefix_list_without_endpoint_discovery" {
  command = plan

  variables {
    aws_profile                       = "staging-eu-west-2"
    environment                       = "staging"
    release_bucket_name               = "test-releases"
    db_bootstrap_release_artifact_key = "test-bootstrap.zip"
    hashicorp_vault_username          = "test-user"
    hashicorp_vault_password          = "test-only-password"
  }

  assert {
    condition = (
      aws_vpc_security_group_egress_rule.aurora_to_s3.prefix_list_id == "pl-0123456789abcdef0" &&
      aws_vpc_security_group_egress_rule.aurora_to_s3.security_group_id == module.aurora_postgres.security_group_id &&
      aws_vpc_security_group_egress_rule.aurora_to_s3.ip_protocol == "tcp" &&
      aws_vpc_security_group_egress_rule.aurora_to_s3.from_port == 443 &&
      aws_vpc_security_group_egress_rule.aurora_to_s3.to_port == 443
    )
    error_message = "Aurora S3 HTTPS egress must use the regional prefix list without discovering a unique VPC endpoint."
  }

  assert {
    condition = anytrue([
      for setting in local.cluster_parameter_group_settings :
      setting.name == "rds.allowed_extensions" &&
      alltrue([for extension in ["postgis", "aws_s3", "aws_commons"] : contains(split(",", setting.value), extension)])
    ]) && jsondecode(aws_lambda_invocation.db_bootstrap.input).enableS3Import
    error_message = "Aurora must allow the S3 import extensions and request their installation during bootstrap."
  }
}
