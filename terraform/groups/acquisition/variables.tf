
# ---------------- MANDATORY VARIABLES ----------------
variable "aws_profile" {
  type        = string
  description = "The AWS profile name; used as a prefix for Vault secrets"
}

variable "environment" {
  type        = string
  description = "The environment name to be used when creating AWS resources"
}

variable "release_bucket_name" {
  type        = string
  description = "The name of the S3 bucket containing the Lambda release artefacts"
}

variable "extraction_artifact_key" {
  type        = string
  description = "Key of the Extraction Lambda code (address-lookup-api/address-lookup-extraction-<version>.zip) in the release bucket. Both Extraction functions (cou, monthly) use it"
}

# ---------------- OPTIONAL VARIABLES ----------------
# Download and Upload are created only once their release is passed in.
variable "download_artifact_key" {
  type        = string
  description = "Key of the Download Lambda code (address-lookup-api/address-lookup-download-<version>.zip) in the release bucket. Both Download functions (cou, monthly) use it. Null: the Download functions are not created"
  default     = null
}

variable "upload_artifact_key" {
  type        = string
  description = "Key of the Upload Lambda code (address-lookup-api/address-lookup-upload-<version>.zip) in the release bucket. Null until its code is released; the function is created only when set"
  default     = null
}

variable "os_package_ids" {
  type = object({
    cou     = string
    monthly = string
  })
  description = "OS Data Hub package IDs: cou is the daily change-only update (COU) package, monthly the monthly FULL package"
  default = {
    cou     = "26088"
    monthly = "26094"
  }
}

variable "os_api_key_secret_name" {
  type        = string
  description = "Name of the Secrets Manager secret holding the OS Data Hub API key, read by the Download functions. Defaults to address-lookup/<environment>/os-api-key"
  default     = null
}

variable "aws_region" {
  type        = string
  description = "The AWS region in which resources will be created"
  default     = "eu-west-2"
}

variable "bucket_kms_key_id" {
  type        = string
  description = "The acquisition bucket's SSE-KMS key (ARN, ID or alias). Defaults to alias/<aws_profile>/environment-services-kms, as terraform/groups/s3 does"
  default     = null
}

variable "lambda_runtime" {
  type        = string
  description = "The Lambda managed runtime of every function"
  default     = "java25"
}

variable "lambda_logs_retention_days" {
  type        = number
  description = "The number of days to retain each function's logs in CloudWatch"
  default     = 90
}

variable "download_handler" {
  type        = string
  description = "The Download Lambda entrypoint"
  default     = "uk.gov.companieshouse.addresslookup.lambda.download.Handler::handleRequest"
}

variable "download_memory_size" {
  type        = number
  description = "Download Lambda memory in MB (design: max, for multipart streaming)"
  default     = 10240
}

variable "download_timeout_seconds" {
  type        = number
  description = "Download Lambda timeout. It stops itself before the cut-off and resumes on the next run"
  default     = 1800
}

variable "extraction_handler" {
  type        = string
  description = "The Extraction Lambda entrypoint"
  default     = "uk.gov.companieshouse.addresslookup.lambda.extraction.Handler::handleRequest"
}

variable "extraction_memory_size" {
  type        = number
  description = "Extraction Lambda memory in MB (design: max)"
  default     = 10240
}

variable "extraction_timeout_seconds" {
  type        = number
  description = "Extraction Lambda timeout. It stops itself before the cut-off and resumes on the next run"
  default     = 1800
}

variable "extraction_ephemeral_storage_size" {
  type        = number
  description = "Extraction Lambda /tmp size in MB (512 to 10240). Extraction streams the zips from S3 (S3ZipChannel) and writes no temp files, so the 512 MB minimum is enough"
  default     = 512

  validation {
    condition     = var.extraction_ephemeral_storage_size >= 512 && var.extraction_ephemeral_storage_size <= 10240
    error_message = "extraction_ephemeral_storage_size must be between 512 and 10240 MB."
  }
}

variable "upload_handler" {
  type        = string
  description = "The Upload Lambda entrypoint"
  default     = "uk.gov.companieshouse.addresslookup.lambda.upload.Handler::handleRequest"
}

variable "upload_memory_size" {
  type        = number
  description = "Upload Lambda memory in MB (design: 4 GB)"
  default     = 4096
}

variable "upload_timeout_seconds" {
  type        = number
  description = "Upload Lambda timeout. Must stay above the JDBC socketTimeout (1740 s)"
  default     = 1800
}

variable "upload_reserved_concurrency" {
  type        = number
  description = "Upload Lambda reserved concurrency. Each run holds one database connection"
  default     = 1
}

variable "alarm_topic_name" {
  type        = string
  description = "The SNS topic the Errors alarms notify. Defaults to the stack's common-services-<environment>-cloudwatch-alarms-notify-topic"
  default     = null
}
