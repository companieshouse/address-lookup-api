variable "aws_profile" {
  type        = string
  description = "The AWS profile to use for authentication, defined in environments vars."
}

variable "environment" {
  type        = string
  description = "The environment name, defined in environments vars."
}

variable "aws_region" {
  type        = string
  description = "The region in which to provision resources"
  default     = "eu-west-2"
}

variable "instances" {
  type        = map(object({}))
  description = "Map of instance configurations for the Aurora cluster"
  default = {
    primary = {}
  }
}

variable "deletion_protection" {
  type        = bool
  description = "Whether the Aurora cluster can be deleted. Set per environment in the profile vars; see the README's rebuild steps."
  default     = true
}

variable "release_bucket_name" {
  type        = string
  description = "The S3 bucket holding the db-bootstrap Lambda release artefact"
}

variable "db_bootstrap_release_artifact_key" {
  type        = string
  description = "Key of the db-bootstrap Lambda code (address-lookup-db-bootstrap-<version>.zip) in the release bucket"
}

variable "db_bootstrap_memory_size" {
  type        = number
  description = "Memory, in megabytes, for the db-bootstrap Lambda"
  default     = 512
}

variable "db_bootstrap_timeout_seconds" {
  type        = number
  description = "Timeout, in seconds, for the db-bootstrap Lambda"
  default     = 1800
}

variable "db_operation_function_name" {
  type        = string
  description = "function_name of the DB Operation Lambda (terraform/groups/db-operation); its role may read the schema-owner parameter through the SSM endpoint"
  default     = "address-lookup-db-operation"
}

variable "db_migrate_function_name" {
  type        = string
  description = "function_name of the superseded db-migrate Lambda (terraform/groups/db-migrate); its role may still read the schema-owner parameter until that group is destroyed. Set null to remove it"
  default     = "address-lookup-db-migrate"
}

variable "upload_enabled" {
  type        = bool
  description = "Whether to write the acquisition Upload Lambda's credentials parameter and let its role read it through the SSM endpoint. Needs upload_username and upload_password in Vault; set true when the Upload Lambda is released"
  default     = false
}

variable "upload_function_name" {
  type        = string
  description = "function_name of the acquisition Upload Lambda (terraform/groups/acquisition); its role may read the upload parameter through the SSM endpoint"
  default     = "address-lookup-upload"
}
