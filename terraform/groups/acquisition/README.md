# acquisition

Deploys the acquisition Lambdas and their IAM roles (ALS-140,
ALS-145). The `address-lookup-deploy-lambdas` pipeline applies it.

Download and Extraction each run as two functions from one artefact, one per
feed: `cou` (COU, package `26088`, `landing/daily_cou/`) and `monthly` (monthly
FULL, package `26094`, `landing/monthly_full/`). The function reads its feed
and package from its environment.

A function is created only when its release artefact key is set. Extraction is
released (`extraction_artifact_key` is required). `download_artifact_key` and
`upload_artifact_key` default to `null`, so those functions, roles, alarms,
network rules and the OS key lookup are not created until the
pipeline passes a key. Upload also needs `upload_enabled = true` in
`terraform/groups/aurora` first.

| Function | Network | Memory / timeout | Reads | Writes |
|---|---|---|---|---|
| `address-lookup-download-cou-<env>` | No VPC (egress to `api.os.uk`) | 10240 MB / 1800 s | Cursors `26088.json` and `26088.extraction.json`, `landing/daily_cou/26088/`, OS API key | Cursors `26088.json` and `26088.extraction.json`, `landing/daily_cou/26088/` (multipart) |
| `address-lookup-download-monthly-<env>` | No VPC | 10240 MB / 1800 s | Cursors `26094.json` and `26094.extraction.json`, `landing/monthly_full/26094/`, OS API key | Cursors `26094.json` and `26094.extraction.json`, `landing/monthly_full/26094/` (multipart) |
| `address-lookup-extraction-cou-<env>` | No VPC | 10240 MB / 1800 s | Cursor `26088.extraction.json`, `landing/daily_cou/26088/` and its tags | Cursor `26088.extraction.json`, `landing/daily_cou/26088/` (unpacked CSVs) |
| `address-lookup-extraction-monthly-<env>` | No VPC | 10240 MB / 1800 s | Cursor `26094.extraction.json`, `landing/monthly_full/26094/` and its tags | Cursor `26094.extraction.json`, `landing/monthly_full/26094/` (unpacked CSVs) |
| `address-lookup-upload-<env>` | Aurora data subnets | 4096 MB / 1800 s | `landing/daily_cou/26088/` and its tags, upload DB credentials | PostgreSQL (direct, no RDS Proxy) |

Each package has two cursors in `control/cursors/`: `<package>.json`, the last
version Download fully downloaded, and `<package>.extraction.json`, the version
Extraction is unpacking. Download writes both (HANDOVER, ALS-153), Extraction
reads and writes only its own (ALS-154), and Upload has none (ALS-155).
Every function has reserved concurrency 1, because the
cursor is not locked, and async retries of 0: the next run resumes from the
cursor. Each function has an `Errors > 0` alarm to
`common-services-<env>-cloudwatch-alarms-notify-topic`.

All five are plain `aws_lambda_function` resources, as in
`companieshouse/s3-av-scanner`, not `terraform-modules` `aws/lambda`: that module
always attaches a VPC and grants `logs:*` actions and `ssm:GetParameters` on
`Resource "*"`. Each function writes only to its own log group.

## Schedules

This group creates no schedules. Each function's EventBridge Scheduler schedule
(its expression, payload and retry policy) is added by its own ticket: COU
Download ALS-153, COU Extraction ALS-154, Upload ALS-155 and the monthly
functions ALS-157.

## Contract for the Lambda code

| Variable | Functions | Value |
|---|---|---|
| `CONTROL_BUCKET`, `LANDING_BUCKET` | all | `address-lookup-<env>-acquisition` (one bucket, `terraform/groups/s3`) |
| `FEED` | all | `COU` or `MONTHLY` |
| `OS_PACKAGE_ID` | all | `26088` (COU) or `26094` (monthly), from `os_package_ids` |
| `OS_PACKAGES` | all | `<package>=<feed prefix>`, for example `26088=daily_cou`. What the code on main reads until it moves to `FEED` and `OS_PACKAGE_ID`; remove it then |
| `OS_API_KEY` | download | The SecureString **name** `/address-lookup/<env>/acquisition/os-api-key`, not the key. The code reads the parameter |
| `DB_CREDENTIALS_PARAMETER` | upload | `/address-lookup/<env>/db/upload` (SecureString `{"username","password","jdbcUrl"}`) |
| `AWS_ENDPOINT_URL_SSM` | upload | The aurora group's SSM endpoint (private DNS is off) |

IAM limits each function to:

* its package's cursors: both for Download, the extraction cursor for
  Extraction, none for Upload;
* its own package under its feed, `landing/<feed>/<package>/*`. Packages,
  manifests and unpacked CSVs must live there. Upload only reads;
* `s3:ListBucket` only with a `prefix` of its cursors or its package prefix;
* versioned reads (`s3:GetObjectVersion`, and `s3:GetObjectVersionTagging` for
  the GuardDuty tag check in Extraction and Upload), because the code reads by
  `versionId`;
* `s3:PutObjectTagging` for Download, which tags each ZIP `retention=download`
  so the `terraform/groups/s3` lifecycle rule expires it;
* for Download, `ssm:GetParameter` on `/address-lookup/<env>/acquisition/os-api-key`
  and `kms:Decrypt` on the environment KMS key through SSM only.

## Deviations from the design

* Names are `address-lookup-<name>-<env>`, the `<function_name>-<environment>`
  form of `aws/lambda`, so all five match the other groups.
* Upload runs in the Aurora data subnets, not the application subnets. The data
  subnets are proven to reach Aurora and the S3 gateway endpoint (db-operation).
* The policies in this group have no `s3:*` and no `Resource "*"`, with one
  exception. Upload is in a VPC, so the Lambda service needs the network
  interface actions (`ec2:CreateNetworkInterface`, `ec2:DescribeNetworkInterfaces`
  and others), which AWS requires on `*`. A Deny with `lambda:SourceFunctionArn`
  stops Upload's own code from using them. The policy comes from
  `terraform/groups/module-lambda-vpc-access`, shared with the aurora and
  db-operation groups.
* Trivy `AVD-AWS-0017` (log group CMK) and `AVD-AWS-0066` (X-Ray) are ignored
  inline, with the reason. `AVD-AWS-0057` (the network interface actions above)
  is ignored in the shared module.

## Before the first apply

1. `terraform/groups/s3` (ALS-139) applied: the bucket lookup fails the plan until then.
   It is applied by the `address-lookup-api-data` pipeline.

When Download is released:

2. Vault `applications/<profile>/<env>/common-services-stack/address-lookup-acquisition`
   has the key `os_api_key`. The plan fails until it exists. This group copies it
   to the SecureString `/address-lookup/<env>/acquisition/os-api-key`, as the
   ecs-service and aurora groups do. To rotate, change Vault and apply this group.

When Upload is released:

The Aurora, VPC, subnet, SSM endpoint and `address-rds` Vault lookups are read
only when `upload_artifact_key` is set. Download and Extraction do not need
`terraform/groups/aurora`.

3. Vault `.../common-services-stack/address-rds` has `upload_username` and
   `upload_password`, and `terraform/groups/aurora` is applied with `upload_enabled = true` (it writes
   `/address-lookup/<env>/db/upload` and lets the Upload role read it through
   the SSM endpoint).
4. The database role `upload_username` exists with the grants the Upload code needs.

## Invoke with a sample event (acceptance check)

Extraction unpacks one monthly FULL version that Download has already landed:

```shell
aws lambda invoke --function-name "address-lookup-extraction-monthly-cidev" \
  --cli-read-timeout 1860 --cli-binary-format raw-in-base64-out \
  --payload '{"mode":"FULL","versions":{"data_package":"26094","version_id":"<version>"}}' \
  /tmp/extraction.json && cat /tmp/extraction.json
```

The Supply pipeline (ALS-150) sends the same event to
`address-lookup-download-monthly-<env>` and then to
`address-lookup-extraction-monthly-<env>`.

<!-- BEGIN_TF_DOCS -->
## Requirements

| Name | Version |
|------|---------|
| <a name="requirement_terraform"></a> [terraform](#requirement\_terraform) | >= 1.3, < 2.0 |
| <a name="requirement_aws"></a> [aws](#requirement\_aws) | 6.75.0 |
| <a name="requirement_vault"></a> [vault](#requirement\_vault) | 5.14.0 |

## Providers

| Name | Version |
|------|---------|
| <a name="provider_aws"></a> [aws](#provider\_aws) | 6.75.0 |
| <a name="provider_vault"></a> [vault](#provider\_vault) | 5.14.0 |

## Modules

| Name | Source | Version |
|------|--------|---------|
| <a name="module_iac_tags"></a> [iac\_tags](#module\_iac\_tags) | git@github.com:companieshouse/terraform-modules//aws/tagging/iac | 1.0.442 |
| <a name="module_owner_tags"></a> [owner\_tags](#module\_owner\_tags) | git@github.com:companieshouse/terraform-modules//aws/tagging/owner | 1.0.442 |
| <a name="module_secrets"></a> [secrets](#module\_secrets) | git@github.com:companieshouse/terraform-modules//aws/parameter-store | 1.0.442 |
| <a name="module_upload_vpc_access"></a> [upload\_vpc\_access](#module\_upload\_vpc\_access) | ../module-lambda-vpc-access | n/a |

## Resources

| Name | Type |
|------|------|
| [aws_cloudwatch_log_group.download_extraction](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/cloudwatch_log_group) | resource |
| [aws_cloudwatch_log_group.upload](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/cloudwatch_log_group) | resource |
| [aws_cloudwatch_metric_alarm.errors](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/cloudwatch_metric_alarm) | resource |
| [aws_iam_role.download_extraction](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/iam_role) | resource |
| [aws_iam_role.upload](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/iam_role) | resource |
| [aws_iam_role_policy.download_extraction](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/iam_role_policy) | resource |
| [aws_iam_role_policy.upload](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/iam_role_policy) | resource |
| [aws_lambda_function.download_extraction](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/lambda_function) | resource |
| [aws_lambda_function.upload](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/lambda_function) | resource |
| [aws_lambda_function_event_invoke_config.download_extraction](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/lambda_function_event_invoke_config) | resource |
| [aws_lambda_function_event_invoke_config.upload](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/lambda_function_event_invoke_config) | resource |
| [aws_security_group.upload](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/security_group) | resource |
| [aws_vpc_security_group_egress_rule.lambda_dns](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/vpc_security_group_egress_rule) | resource |
| [aws_vpc_security_group_egress_rule.lambda_to_aurora](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/vpc_security_group_egress_rule) | resource |
| [aws_vpc_security_group_egress_rule.lambda_to_s3](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/vpc_security_group_egress_rule) | resource |
| [aws_vpc_security_group_egress_rule.lambda_to_ssm_endpoint](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/vpc_security_group_egress_rule) | resource |
| [aws_vpc_security_group_ingress_rule.aurora_from_lambda](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/vpc_security_group_ingress_rule) | resource |
| [aws_vpc_security_group_ingress_rule.ssm_endpoint_from_lambda](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/vpc_security_group_ingress_rule) | resource |
| [aws_caller_identity.current](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/caller_identity) | data source |
| [aws_iam_policy_document.acquisition](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/iam_policy_document) | data source |
| [aws_iam_policy_document.lambda_assume_role](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/iam_policy_document) | data source |
| [aws_kms_key.environment](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/kms_key) | data source |
| [aws_rds_cluster.aurora](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/rds_cluster) | data source |
| [aws_s3_bucket.acquisition](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/s3_bucket) | data source |
| [aws_security_group.aurora](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/security_group) | data source |
| [aws_security_group.ssm_endpoint](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/security_group) | data source |
| [aws_sns_topic.alarms](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/sns_topic) | data source |
| [aws_subnets.data](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/subnets) | data source |
| [aws_vpc.vpc](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/vpc) | data source |
| [aws_vpc_dhcp_options.vpc](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/vpc_dhcp_options) | data source |
| [aws_vpc_endpoint.s3](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/vpc_endpoint) | data source |
| [aws_vpc_endpoint.ssm](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/vpc_endpoint) | data source |
| [vault_generic_secret.acquisition_secrets](https://registry.terraform.io/providers/hashicorp/vault/latest/docs/data-sources/generic_secret) | data source |
| [vault_generic_secret.database_secrets](https://registry.terraform.io/providers/hashicorp/vault/latest/docs/data-sources/generic_secret) | data source |
| [vault_generic_secret.stack_secrets](https://registry.terraform.io/providers/hashicorp/vault/latest/docs/data-sources/generic_secret) | data source |

## Inputs

| Name | Description | Type | Default | Required |
|------|-------------|------|---------|:--------:|
| <a name="input_alarm_topic_name"></a> [alarm\_topic\_name](#input\_alarm\_topic\_name) | The SNS topic the Errors alarms notify. Defaults to the stack's common-services-<environment>-cloudwatch-alarms-notify-topic | `string` | `null` | no |
| <a name="input_aws_profile"></a> [aws\_profile](#input\_aws\_profile) | The AWS profile name; used as a prefix for Vault secrets | `string` | n/a | yes |
| <a name="input_aws_region"></a> [aws\_region](#input\_aws\_region) | The AWS region in which resources will be created | `string` | `"eu-west-2"` | no |
| <a name="input_bucket_kms_key_id"></a> [bucket\_kms\_key\_id](#input\_bucket\_kms\_key\_id) | The acquisition bucket's SSE-KMS key (ARN, ID or alias). Defaults to alias/<aws\_profile>/environment-services-kms, as terraform/groups/s3 does | `string` | `null` | no |
| <a name="input_download_artifact_key"></a> [download\_artifact\_key](#input\_download\_artifact\_key) | Key of the Download Lambda code (address-lookup-api/address-lookup-download-<version>.zip) in the release bucket. Both Download functions (cou, monthly) use it. Null: the Download functions are not created | `string` | `null` | no |
| <a name="input_download_handler"></a> [download\_handler](#input\_download\_handler) | The Download Lambda entrypoint | `string` | `"uk.gov.companieshouse.addresslookup.lambda.download.Handler::handleRequest"` | no |
| <a name="input_download_memory_size"></a> [download\_memory\_size](#input\_download\_memory\_size) | Download Lambda memory in MB (design: max, for multipart streaming) | `number` | `10240` | no |
| <a name="input_download_timeout_seconds"></a> [download\_timeout\_seconds](#input\_download\_timeout\_seconds) | Download Lambda timeout. It stops itself before the cut-off and resumes on the next run | `number` | `1800` | no |
| <a name="input_environment"></a> [environment](#input\_environment) | The environment name to be used when creating AWS resources | `string` | n/a | yes |
| <a name="input_extraction_artifact_key"></a> [extraction\_artifact\_key](#input\_extraction\_artifact\_key) | Key of the Extraction Lambda code (address-lookup-api/address-lookup-extraction-<version>.zip) in the release bucket. Both Extraction functions (cou, monthly) use it | `string` | n/a | yes |
| <a name="input_extraction_ephemeral_storage_size"></a> [extraction\_ephemeral\_storage\_size](#input\_extraction\_ephemeral\_storage\_size) | Extraction Lambda /tmp size in MB (512 to 10240). Extraction streams the zips from S3 (S3ZipChannel) and writes no temp files, so the 512 MB minimum is enough | `number` | `512` | no |
| <a name="input_extraction_handler"></a> [extraction\_handler](#input\_extraction\_handler) | The Extraction Lambda entrypoint | `string` | `"uk.gov.companieshouse.addresslookup.lambda.extraction.Handler::handleRequest"` | no |
| <a name="input_extraction_memory_size"></a> [extraction\_memory\_size](#input\_extraction\_memory\_size) | Extraction Lambda memory in MB (design: max) | `number` | `10240` | no |
| <a name="input_extraction_timeout_seconds"></a> [extraction\_timeout\_seconds](#input\_extraction\_timeout\_seconds) | Extraction Lambda timeout. It stops itself before the cut-off and resumes on the next run | `number` | `1800` | no |
| <a name="input_hashicorp_vault_password"></a> [hashicorp\_vault\_password](#input\_hashicorp\_vault\_password) | The password used when retrieving configuration from Hashicorp Vault | `string` | n/a | yes |
| <a name="input_hashicorp_vault_username"></a> [hashicorp\_vault\_username](#input\_hashicorp\_vault\_username) | The username used when retrieving configuration from Hashicorp Vault | `string` | n/a | yes |
| <a name="input_lambda_logs_retention_days"></a> [lambda\_logs\_retention\_days](#input\_lambda\_logs\_retention\_days) | The number of days to retain each function's logs in CloudWatch | `number` | `90` | no |
| <a name="input_lambda_runtime"></a> [lambda\_runtime](#input\_lambda\_runtime) | The Lambda managed runtime of every function | `string` | `"java25"` | no |
| <a name="input_os_package_ids"></a> [os\_package\_ids](#input\_os\_package\_ids) | OS Data Hub package IDs: cou is the daily change-only update (COU) package, monthly the monthly FULL package | <pre>object({<br>    cou     = string<br>    monthly = string<br>  })</pre> | <pre>{<br>  "cou": "26088",<br>  "monthly": "26094"<br>}</pre> | no |
| <a name="input_release_bucket_name"></a> [release\_bucket\_name](#input\_release\_bucket\_name) | The name of the S3 bucket containing the Lambda release artefacts | `string` | n/a | yes |
| <a name="input_upload_artifact_key"></a> [upload\_artifact\_key](#input\_upload\_artifact\_key) | Key of the Upload Lambda code (address-lookup-api/address-lookup-upload-<version>.zip) in the release bucket. Null until its code is released; the function is created only when set | `string` | `null` | no |
| <a name="input_upload_handler"></a> [upload\_handler](#input\_upload\_handler) | The Upload Lambda entrypoint | `string` | `"uk.gov.companieshouse.addresslookup.lambda.upload.Handler::handleRequest"` | no |
| <a name="input_upload_memory_size"></a> [upload\_memory\_size](#input\_upload\_memory\_size) | Upload Lambda memory in MB (design: 4 GB) | `number` | `4096` | no |
| <a name="input_upload_reserved_concurrency"></a> [upload\_reserved\_concurrency](#input\_upload\_reserved\_concurrency) | Upload Lambda reserved concurrency. Each run holds one database connection | `number` | `1` | no |
| <a name="input_upload_timeout_seconds"></a> [upload\_timeout\_seconds](#input\_upload\_timeout\_seconds) | Upload Lambda timeout. Must stay above the JDBC socketTimeout (1740 s) | `number` | `1800` | no |

## Outputs

| Name | Description |
|------|-------------|
| <a name="output_cursor_keys"></a> [cursor\_keys](#output\_cursor\_keys) | Each function's cursors in Control: Download <package>.json and <package>.extraction.json, Extraction <package>.extraction.json, Upload none |
| <a name="output_lambda_function_arns"></a> [lambda\_function\_arns](#output\_lambda\_function\_arns) | The deployed functions' ARNs |
| <a name="output_lambda_function_names"></a> [lambda\_function\_names](#output\_lambda\_function\_names) | The deployed acquisition functions; the Supply pipeline invokes these |
| <a name="output_lambda_role_names"></a> [lambda\_role\_names](#output\_lambda\_role\_names) | The deployed functions' execution roles, for later tickets that add workload permissions |
| <a name="output_upload_security_group_id"></a> [upload\_security\_group\_id](#output\_upload\_security\_group\_id) | The Upload function's security group, or null until Upload is deployed; Aurora admits it on the database port |
<!-- END_TF_DOCS -->
