terraform {
  backend "s3" {
  }

  required_version = ">= 1.3, < 2.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "6.75.0"
    }

    vault = {
      source  = "hashicorp/vault"
      version = "5.14.0"
    }
  }
}

provider "aws" {
  region = var.aws_region
}

module "iac_tags" {
  source = "git@github.com:companieshouse/terraform-modules//aws/tagging/iac?ref=1.0.442"

  group           = "acquisition"
  source_code_url = "https://github.com/companieshouse/address-lookup-api.git"
}

module "owner_tags" {
  source = "git@github.com:companieshouse/terraform-modules//aws/tagging/owner?ref=1.0.442"

  platform_owner = "development"
}

# Vault stays the source of truth. Terraform copies the OS Data Hub API key into
# the SecureString /address-lookup/<environment>/acquisition/os-api-key, as the
# ecs-service and aurora groups do. Download reads it at run time.
module "secrets" {
  count = local.download_enabled ? 1 : 0

  source = "git@github.com:companieshouse/terraform-modules//aws/parameter-store?ref=1.0.442"

  name_prefix = local.acquisition_parameter_prefix
  kms_key_id  = data.aws_kms_key.environment.id
  secrets = {
    "os-api-key" = data.vault_generic_secret.acquisition_secrets[0].data["os_api_key"]
  }
}
